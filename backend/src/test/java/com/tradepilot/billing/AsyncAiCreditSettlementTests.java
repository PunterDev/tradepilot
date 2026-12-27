package com.tradepilot.billing;

import com.tradepilot.entity.User;
import com.tradepilot.dto.admin.AdminPlanChangeRequest;
import com.tradepilot.enums.UserRole;
import com.tradepilot.seoanalytics.SeoAnalyticsService;
import com.tradepilot.service.AdminUserService;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import com.tradepilot.activation.UserFeaturePreviewService;
import com.tradepilot.coach.dto.CoachAiResponse;
import com.tradepilot.dto.ai.AiTradeReviewResponse;
import com.tradepilot.coach.dto.CoachGenerateRequest;
import com.tradepilot.coach.service.AiCoachService;
import com.tradepilot.coach.service.CoachAiGeneratorService;
import com.tradepilot.dto.ai.AiTradeReviewRequest;
import com.tradepilot.service.AiTradeAnalysisGeneratorService;
import com.tradepilot.service.AiTradeAnalysisService;
import com.tradepilot.service.AiTradeReviewGeneratorService;
import com.tradepilot.service.AiTradeReviewService;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import java.time.Duration;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.doAnswer;
import com.tradepilot.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static com.tradepilot.billing.AsyncAiCreditService.JobKind.TRADE_REVIEW;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "SPRING_DATASOURCE_DRIVER_CLASS_NAME", matches = "org\\.postgresql\\.Driver")
class AsyncAiCreditSettlementTests {
    @Autowired AsyncAiCreditService settlements;
    @Autowired AsyncAiTiming timing;
    @Autowired AdminUserService admins;
    @MockitoSpyBean SeoAnalyticsService seoAnalytics;
    @Autowired FeatureAccessService access;
    @Autowired UsageLimitService usage;
    @Autowired UserRepository users;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntityManager entityManager;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired TransactionTemplate transactions;
    @Autowired HikariDataSource dataSource;
    @Autowired AiTradeReviewService reviews;
    @Autowired AiTradeAnalysisService analyses;
    @Autowired AiCoachService coach;
    @Autowired UserFeaturePreviewService previews;
    @MockitoBean AiTradeReviewGeneratorService reviewGenerator;
    @MockitoBean AiTradeAnalysisGeneratorService analysisGenerator;
    @MockitoBean CoachAiGeneratorService coachGenerator;
    private final LocalDateTime start = LocalDateTime.of(2025, 1, 31, 15, 0);
    private Object originalClock;

    @BeforeEach
    void fixTime() {
        originalClock = ReflectionTestUtils.getField(access, "clock");
        setTime(start.plusDays(2));
    }

    @AfterEach
    void restoreTime() {
        ReflectionTestUtils.setField(access, "clock", originalClock);
    }

    @Test
    void adminUpgradeAndPurchasedRefundPreserveBothCommittedUpdates() throws Exception {
        var owner = owner(1);
        var admin = owner(0);
        admin.setRole(UserRole.ADMIN);
        users.save(admin);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 100);
        var execution = reserve(owner, ignored -> {});
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isZero();

        var adminRead = new CountDownLatch(1);
        var allowAdminFlush = new CountDownLatch(1);
        var refundStarted = new CountDownLatch(1);
        doAnswer(invocation -> {
            adminRead.countDown();
            assertThat(allowAdminFlush.await(10, TimeUnit.SECONDS)).isTrue();
            return invocation.callRealMethod();
        }).when(seoAnalytics).markProConverted(argThat(user -> owner.getId().equals(user.getId())), any());

        var workers = Executors.newFixedThreadPool(2);
        try {
            var upgrade = workers.submit(() -> {
                SecurityContextHolder.getContext().setAuthentication(
                        new UsernamePasswordAuthenticationToken(admin, null, admin.getAuthorities()));
                try {
                    return admins.upgradeToPro(admin, owner.getId(),
                            new AdminPlanChangeRequest("Synthetic concurrent plan change", start.plusYears(2)));
                } finally {
                    SecurityContextHolder.clearContext();
                }
            });
            assertThat(adminRead.await(8, TimeUnit.SECONDS)).isTrue();
            var refund = workers.submit(() -> {
                refundStarted.countDown();
                fail(execution);
            });
            assertThat(refundStarted.await(3, TimeUnit.SECONDS)).isTrue();
            try {
                refund.get(750, TimeUnit.MILLISECONDS);
            } catch (TimeoutException expectedWhileAdminOwnsRow) {
                // The corrected admin transaction owns the row until it commits.
            } finally {
                allowAdminFlush.countDown();
            }
            upgrade.get(8, TimeUnit.SECONDS);
            refund.get(8, TimeUnit.SECONDS);
        } finally {
            allowAdminFlush.countDown();
            workers.shutdownNow();
        }
        assertThat(reload(owner).getProUntil()).isEqualTo(start.plusYears(2));
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(1);
        assertThat(state(execution)).isEqualTo("REVERSED");
    }

    @Test
    void acceptedExecutorQueueSurvivesOldDeadlineAndOnlyAbandonedWorkReverses() throws Exception {
        var executor = (org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor)
                new com.tradepilot.config.AsyncConfig().aiTaskExecutor(2, 6, 50);
        var occupied = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var owner = owner(1);
        var execution = new java.util.concurrent.atomic.AtomicReference<Execution>();
        var workerClaimed = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            Runnable precedingWork = () -> {
                occupied.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            };
            executor.execute(precedingWork);
            executor.execute(precedingWork);
            assertThat(occupied.await(5, TimeUnit.SECONDS)).isTrue();
            var admitted = reserve(owner, debitId -> executor.execute(() -> {
                try {
                    var job = execution.get();
                    if (settlements.claim(debitId, TRADE_REVIEW, job.jobId())) {
                        workerClaimed.set(complete(job));
                    }
                } finally {
                    finished.countDown();
                }
            }));
            execution.set(admitted);
            assertThat(executor.getThreadPoolExecutor().getQueue()).hasSize(1);
            jdbc.update("update async_ai_credit_settlement set deadline = deadline - interval '16 minutes' where debit_id = ?",
                    admitted.debitId());
            var abandoned = reserve(owner, ignored -> {});
            expire(abandoned);
            assertThat(settlements.recoverExpired()).isEqualTo(1);
            assertThat(state(abandoned)).isEqualTo("REVERSED");
            assertThat(state(admitted)).isEqualTo("QUEUED");
            assertThat(settlements.recoverExpired()).isZero();

            release.countDown();
            assertThat(finished.await(8, TimeUnit.SECONDS)).isTrue();
            assertThat(workerClaimed).isTrue();
            assertThat(state(admitted)).isEqualTo("SUCCEEDED");
            assertThat(state(abandoned)).isEqualTo("REVERSED");
            assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
        } finally {
            release.countDown();
            executor.shutdown();
        }
    }

    @Test
    void recoveryRotatesPastFiftyPersistentFailuresAndReturnsForRetries() {
        var blockedOwner = owner(50);
        usage.consumeCredits(blockedOwner, Feature.AI_TRADE_REVIEW, 100);
        var blocked = new java.util.ArrayList<Execution>();
        for (int i = 0; i < 50; i++) {
            var job = reserve(blockedOwner, ignored -> {});
            expire(job);
            blocked.add(job);
        }
        jdbc.update("update users set purchased_ai_credits_balance = ? where id = ?", Integer.MAX_VALUE, blockedOwner.getId());

        var healthyOwner = owner(1);
        usage.consumeCredits(healthyOwner, Feature.AI_TRADE_REVIEW, 100);
        var later = reserve(healthyOwner, ignored -> {});
        expire(later);
        var recovery = restartedService();
        assertThat(recovery.recoverExpired()).isZero();
        assertThat(state(later)).isEqualTo("QUEUED");
        assertThat(recovery.recoverExpired()).isEqualTo(1);
        assertThat(state(later)).isEqualTo("REVERSED");
        assertThat(reload(healthyOwner).getPurchasedAiCreditsBalance()).isEqualTo(1);

        jdbc.update("update users set purchased_ai_credits_balance = 0 where id = ?", blockedOwner.getId());
        assertThat(recovery.recoverExpired()).isEqualTo(50);
        assertThat(blocked).allSatisfy(job -> assertThat(state(job)).isEqualTo("REVERSED"));
        assertThat(reload(blockedOwner).getPurchasedAiCreditsBalance()).isEqualTo(50);
        assertThat(recovery.recoverExpired()).isZero();
        assertThat(reload(healthyOwner).getPurchasedAiCreditsBalance()).isEqualTo(1);
    }

    @Test
    void fixedSweepRevisitsEarlierFailuresWhileBackdatedWorkKeepsArriving() {
        var blockedOwner = owner(50);
        usage.consumeCredits(blockedOwner, Feature.AI_TRADE_REVIEW, 100);
        var prefix = new java.util.ArrayList<Execution>();
        for (int i = 0; i < 50; i++) {
            var job = reserve(blockedOwner, ignored -> {});
            expire(job);
            prefix.add(job);
        }
        jdbc.update("update users set purchased_ai_credits_balance = ? where id = ?",
                Integer.MAX_VALUE, blockedOwner.getId());

        var ordinaryOwner = owner(0);
        var originallyLater = reserve(ordinaryOwner, ignored -> {});
        expire(originallyLater);
        var recovery = restartedService();
        assertThat(recovery.recoverExpired()).isZero();
        assertThat(state(originallyLater)).isEqualTo("QUEUED");

        var arrivals = new java.util.ArrayList<Execution>();
        for (int i = 0; i < 52; i++) {
            var arrival = reserve(ordinaryOwner, ignored -> {});
            expire(arrival);
            arrivals.add(arrival);
        }
        assertThat(recovery.recoverExpired()).isEqualTo(1);
        assertThat(state(originallyLater)).isEqualTo("REVERSED");
        assertThat(arrivals).allSatisfy(job -> assertThat(state(job)).isEqualTo("QUEUED"));

        var nextArrival = reserve(ordinaryOwner, ignored -> {});
        expire(nextArrival);
        arrivals.add(nextArrival);
        jdbc.update("update users set purchased_ai_credits_balance = 0 where id = ?", blockedOwner.getId());
        assertThat(recovery.recoverExpired()).isEqualTo(50);
        assertThat(prefix).allSatisfy(job -> assertThat(state(job)).isEqualTo("REVERSED"));
        assertThat(reload(blockedOwner).getPurchasedAiCreditsBalance()).isEqualTo(50);
        assertThat(recovery.recoverExpired()).isEqualTo(50);
        assertThat(recovery.recoverExpired()).isEqualTo(3);
        assertThat(recovery.recoverExpired()).isZero();
        assertThat(arrivals).allSatisfy(job -> assertThat(state(job)).isEqualTo("REVERSED"));
        assertThat(usage.getCreditsRemaining(reload(ordinaryOwner))).isEqualTo(100);
        assertThat(reload(blockedOwner).getPurchasedAiCreditsBalance()).isEqualTo(50);
    }

    @Test
    void restartedSchedulerContextOnlyRecoversWhenExplicitlyEnabled() throws Exception {
        var owner = owner(1);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 100);
        var execution = reserve(owner, ignored -> {});
        expire(execution);

        try (var disabled = recoveryContext(false)) {
            var service = disabled.getBean(AsyncAiCreditService.class);
            assertThat(ReflectionTestUtils.getField(service, "recoveryEnabled")).isEqualTo(false);
            service.recoverScheduled();
            assertThat(state(execution)).isEqualTo("QUEUED");
            assertThat(reload(owner).getPurchasedAiCreditsBalance()).isZero();
        }

        try (var enabled = recoveryContext(true)) {
            awaitSettlements(owner.getId(), "REVERSED", 1);
            assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(1);
            assertThat(enabled.getBean(AsyncAiCreditService.class).recoverExpired()).isZero();
            org.mockito.Mockito.verifyNoInteractions(reviewGenerator, analysisGenerator, coachGenerator);
        }
    }

    private org.springframework.context.annotation.AnnotationConfigApplicationContext recoveryContext(boolean enabled) {
        var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext();
        var beans = context.getBeanFactory();
        beans.registerSingleton("entityManager", entityManager);
        beans.registerSingleton("jdbcTemplate", jdbc);
        beans.registerSingleton("userRepository", users);
        beans.registerSingleton("usageLimitService", usage);
        beans.registerSingleton("featureAccessService", access);
        beans.registerSingleton("transactionManager", transactionManager);
        beans.registerSingleton("asyncAiTiming", timing);
        beans.registerSingleton("paidGeneration", paid);
        if (enabled) {
            context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource(
                    "synthetic-restart", java.util.Map.of("app.ai.settlement.recovery-enabled", "true")));
        }
        context.register(AsyncAiCreditService.class, org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor.class);
        context.refresh();
        return context;
    }

    @Test
    void rollbackLeavesNoJobDebitOrDispatch() {
        var owner = owner(0);
        var job = new AtomicLong();
        var dispatch = new AtomicLong();
        assertThatThrownBy(() -> settlements.create(creation -> {
            job.set(pendingReview(owner));
            creation.reserve(owner, TRADE_REVIEW, job.get(), dispatch::set);
            assertThat(dispatch.get()).isZero();
            throw new IllegalStateException("Force rollback");
        })).hasMessage("Force rollback");
        assertThat(dispatch.get()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ai_trade_reviews where id = ?", Long.class, job.get())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from ai_credit_usage where user_id = ?", Long.class, owner.getId())).isZero();
    }

    @Test
    void successfulDispatchClaimsCommittedJobAndPublishesExactlyOnce() {
        var owner = owner(0);
        var dispatch = new AtomicLong();
        var job = new AtomicLong();
        settlements.create(creation -> {
            job.set(pendingReview(owner));
            creation.reserve(owner, TRADE_REVIEW, job.get(), debit -> {
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(dataSource)).isFalse();
                assertThat(settlements.claim(debit, TRADE_REVIEW, job.get())).isTrue();
                dispatch.set(debit);
            });
            assertThat(dispatch.get()).isZero();
            return null;
        });
        assertThat(dispatch.get()).isPositive();
        var execution = new Execution(job.get(), dispatch.get());
        assertThat(complete(execution)).isTrue();
        assertThat(complete(execution)).isFalse();
        fail(execution);
        assertThat(state(execution)).isEqualTo("SUCCEEDED");
        assertThat(reviewStatus(execution)).isEqualTo("COMPLETED");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
    }

    @Test
    void simultaneousCreationAtDefaultPoolCapacityDispatchesAndChargesExactlyOnce() throws Exception {
        int poolSize = 5;
        assertThat(dataSource.getMaximumPoolSize()).isEqualTo(poolSize);
        var owners = new java.util.ArrayList<User>();
        for (int i = 0; i < poolSize; i++) {
            owners.add(owner(0));
        }
        var readyToCommit = new CyclicBarrier(poolSize, () ->
                assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isEqualTo(poolSize));
        var workers = Executors.newFixedThreadPool(poolSize);
        try {
            var results = new java.util.ArrayList<Future<Execution>>();
            for (var owner : owners) {
                results.add(workers.submit(() -> {
                    var dispatchedDebit = new AtomicLong();
                    long job = settlements.create(creation -> {
                        long id = pendingReview(owner);
                        creation.reserve(owner, TRADE_REVIEW, id, debit -> {
                            assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.hasResource(dataSource)).isFalse();
                            assertThat(settlements.claim(debit, TRADE_REVIEW, id)).isTrue();
                            assertThat(complete(new Execution(id, debit))).isTrue();
                            dispatchedDebit.set(debit);
                        });
                        try {
                            readyToCommit.await(8, TimeUnit.SECONDS);
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("Synthetic saturation barrier interrupted", ex);
                        } catch (BrokenBarrierException | TimeoutException ex) {
                            throw new IllegalStateException("Synthetic saturation barrier did not fill", ex);
                        }
                        return id;
                    });
                    return new Execution(job, dispatchedDebit.get());
                }));
            }
            for (int i = 0; i < poolSize; i++) {
                var execution = results.get(i).get(15, TimeUnit.SECONDS);
                assertThat(execution.debitId()).isPositive();
                assertThat(state(execution)).isEqualTo("SUCCEEDED");
                assertThat(reviewStatus(execution)).isEqualTo("COMPLETED");
                assertThat(usage.getCreditsRemaining(reload(owners.get(i)))).isEqualTo(99);
                assertThat(jdbc.queryForObject("select count(*) from ai_credit_usage where user_id = ?",
                        Long.class, owners.get(i).getId())).isEqualTo(1);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void executorRejectionRestoresRecurringCreditAndPreservesHistoricalDebit() {
        var owner = owner(0);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 7);
        var job = new AtomicLong();
        var execution = settlements.create(creation -> {
            job.set(pendingReview(owner));
            creation.reserve(owner, TRADE_REVIEW, job.get(), debit -> {
                throw new RejectedExecutionException("Synthetic rejection");
            });
            long debit = jdbc.queryForObject("select id from ai_credit_usage where user_id = ? and request_id = ?",
                    Long.class, owner.getId(), job.get());
            return new Execution(job.get(), debit);
        });
        assertThat(state(execution)).isEqualTo("REVERSED");
        assertThat(reviewStatus(execution)).isEqualTo("FAILED");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(93);
        assertThat(jdbc.queryForObject("select count(*) from ai_credit_usage where user_id = ?", Long.class, owner.getId())).isEqualTo(2);
    }

    @Test
    void duplicateFailureRestoresPurchasedCreditAgainstDebtAndKeepsOriginalDebit() throws Exception {
        var owner = owner(5);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 100);
        var execution = reserve(owner, ignored -> {});
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(4);
        jdbc.update("update users set purchased_ai_credits_balance = -4 where id = ?", owner.getId());
        race(() -> fail(execution), () -> fail(execution));
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(-3);
        assertThat(usage.getPurchasedCreditsBalance(reload(owner))).isZero();
        assertThat(state(execution)).isEqualTo("REVERSED");
        assertThat(allocation(execution, "purchased_credits")).isEqualTo(1);
        assertThat(allocation(execution, "monthly_credits")).isZero();
    }

    @Test
    void expiredRecurringDebitCannotIncreaseNewAllowanceAndRestartRecoversOnlyAbandonedJobs() throws Exception {
        var owner = owner(0);
        var abandoned = reserve(owner, ignored -> {});
        var active = reserve(owner, ignored -> {});
        assertThat(settlements.claim(active.debitId(), TRADE_REVIEW, active.jobId())).isTrue();
        expire(abandoned);
        setTime(start.plusMonths(1));
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 9);
        var restarted = restartedService();
        race(restarted::recoverExpired, restartedService()::recoverExpired);
        assertThat(state(abandoned)).isEqualTo("REVERSED");
        assertThat(state(active)).isEqualTo("RUNNING");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(91);
        assertThat(complete(abandoned)).isFalse();
        assertThat(restartedService().recoverExpired()).isZero();
        assertThat(complete(active)).isTrue();
        expire(active);
        assertThat(restartedService().recoverExpired()).isZero();
        assertThat(reviewStatus(active)).isEqualTo("COMPLETED");
    }

    @Test
    void concurrentCompletionAndFailureCanOnlyPublishOneTerminalOutcome() throws Exception {
        var owner = owner(0);
        var execution = reserve(owner, ignored -> {});
        assertThat(settlements.claim(execution.debitId(), TRADE_REVIEW, execution.jobId())).isTrue();
        race(() -> complete(execution), () -> fail(execution));
        if ("SUCCEEDED".equals(state(execution))) {
            assertThat(reviewStatus(execution)).isEqualTo("COMPLETED");
            assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
        } else {
            assertThat(state(execution)).isEqualTo("REVERSED");
            assertThat(reviewStatus(execution)).isEqualTo("FAILED");
            assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(100);
        }
    }

    @Test
    void resultPublicationRollsBackAndRecoveryRejectsLateCompletion() {
        var owner = owner(0);
        var execution = reserve(owner, ignored -> {});
        assertThat(settlements.claim(execution.debitId(), TRADE_REVIEW, execution.jobId())).isTrue();
        assertThatThrownBy(() -> settlements.complete(execution.debitId(), TRADE_REVIEW, execution.jobId(), () -> {
            writeResult(execution);
            throw new IllegalStateException("Synthetic save failure");
        })).hasMessage("Synthetic save failure");
        assertThat(reviewStatus(execution)).isEqualTo("PENDING");
        assertThat(state(execution)).isEqualTo("RUNNING");
        expire(execution);
        // An expired RUNNING attempt is still publishable. The worker knows its
        // publication rolled back and explicitly reports that failure.
        assertThat(restartedService().recoverExpired()).isZero();
        assertThat(state(execution)).isEqualTo("RUNNING");
        fail(execution);
        assertThat(state(execution)).isEqualTo("REVERSED");
        assertThat(complete(execution)).isFalse();
        assertThat(reviewStatus(execution)).isEqualTo("FAILED");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(100);
    }

    @Test
    void overdueRunningWorkerCanStillPublish() {
        var customer = owner(0);
        var job = reserve(customer, ignored -> {});
        assertThat(settlements.claim(job.debitId(), TRADE_REVIEW, job.jobId())).isTrue();
        expire(job);
        assertThat(restartedService().recoverExpired()).isZero();
        assertThat(state(job)).isEqualTo("RUNNING");
        assertThat(complete(job)).isTrue();
        assertThat(usage.getTotalCreditsAvailable(reload(customer))).isEqualTo(99);
    }

    @Test
    void interruptedWorkerCheckoutDoesNotLeaveAnUnclaimedReservation() throws Exception {
        var customer = owner(1);
        usage.consumeCredits(customer, Feature.AI_TRADE_REVIEW, 100);
        var job = reserve(customer, ignored -> {});
        var held = new java.util.ArrayList<java.sql.Connection>();
        var result = new CompletableFuture<Throwable>();
        Thread worker = new Thread(() -> {
            try {
                settlements.claim(job.debitId(), TRADE_REVIEW, job.jobId());
                result.complete(null);
            } catch (RuntimeException ex) {
                result.complete(ex);
            }
        });
        try {
            for (int i = 0; i < dataSource.getMaximumPoolSize(); i++) held.add(dataSource.getConnection());
            worker.start();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> dataSource.getHikariPoolMXBean().getThreadsAwaitingConnection() == 1);
            worker.interrupt();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> result.isDone() || java.util.Arrays.stream(worker.getStackTrace())
                            .anyMatch(frame -> frame.getMethodName().equals("reconcile")));
        } finally {
            for (var connection : held) connection.close();
        }
        assertThat(result.get(10, TimeUnit.SECONDS))
                .isInstanceOf(org.springframework.transaction.CannotCreateTransactionException.class);
        assertThat(state(job)).isEqualTo("REVERSED");
        assertThat(reviewStatus(job)).isEqualTo("FAILED");
        assertThat(reload(customer).getPurchasedAiCreditsBalance()).isEqualTo(1);
        assertThat(complete(job)).isFalse();
        assertThat(((Semaphore) ReflectionTestUtils.getField(paid, "admissionSlots")).availablePermits()).isEqualTo(4);
    }

    @Test
    void inspectionDistinguishesAttemptsAndCannotAuthorizeActiveProducer() {
        var customer = owner(0);
        var job = reserve(customer, ignored -> {});
        var first = settlements.inspect(job.debitId());
        assertThat(first.decision()).isEqualTo(PaidWorkRecovery.Decision.PENDING);
        assertThat(settlements.pendingAfter(job.debitId() - 1)).contains(first);
        assertThat(settlements.inspect(-1).decision()).isEqualTo(PaidWorkRecovery.Decision.NO_DEBIT);
        assertThatThrownBy(() -> new PaidWorkRecovery.ConfirmedStop(first, first.producer(), "live"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PaidWorkRecovery.ConfirmedStop(first, UUID.randomUUID(), "wrong"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(settlements.inspect(job.debitId())).isEqualTo(first);
        assertThat(usage.getCreditsRemaining(reload(customer))).isEqualTo(99);
        fail(job);
        assertThat(settlements.inspect(job.debitId()).decision()).isEqualTo(PaidWorkRecovery.Decision.REVERSED);
        fail(job);
        assertThat(usage.getCreditsRemaining(reload(customer))).isEqualTo(100);
        var next = reserve(customer, ignored -> {});
        assertThat(settlements.claim(next.debitId(), TRADE_REVIEW, next.jobId())).isTrue();
        assertThat(complete(next)).isTrue();
        assertThat(settlements.inspect(next.debitId()).decision()).isEqualTo(PaidWorkRecovery.Decision.PUBLISHED);
    }

    @Test
    void inconsistentPublicationOrDebitBlocksFinancialRecovery() {
        var customer = owner(1);
        var job = reserve(customer, ignored -> {});
        expire(job);
        jdbc.update("update ai_trade_reviews set summary='contradictory' where id=?", job.jobId());
        assertThat(settlements.inspect(job.debitId()).decision()).isEqualTo(PaidWorkRecovery.Decision.REVIEW);
        assertThat(settlements.recoverExpired()).isZero();
        jdbc.update("update ai_trade_reviews set summary=null where id=?", job.jobId());
        jdbc.update("update ai_credit_usage set request_id=null where id=?", job.debitId());
        assertThat(settlements.recoverExpired()).isZero();
        assertThat(state(job)).isEqualTo("QUEUED");
        assertThat(usage.getCreditsRemaining(reload(customer))).isEqualTo(99);
        jdbc.update("update ai_credit_usage set request_id=? where id=?", job.jobId(), job.debitId());
        assertThat(settlements.recoverExpired()).isEqualTo(1);
        assertThat(settlements.recoverExpired()).isZero();
        assertThat(usage.getTotalCreditsAvailable(reload(customer))).isEqualTo(101);
    }

    @Test
    void confirmedProducerExitRestoresOnceAndFencesLatePublication() throws Exception {
        var customer = owner(20);
        usage.consumeCredits(customer, Feature.AI_TRADE_REVIEW, 100);
        var job = reserve(customer, ignored -> {});
        assertThat(settlements.claim(job.debitId(), TRADE_REVIEW, job.jobId())).isTrue();
        // Synthetic prior JVM. Actual process death is tested outside the permanent suite.
        var departed = UUID.randomUUID();
        jdbc.update("update ai_credit_usage set metadata=? where id=?",
                PaidWorkRecovery.PREFIX + departed, job.debitId());
        var proof = new PaidWorkRecovery.ConfirmedStop(settlements.inspect(job.debitId()), departed, "exit-1");
        assertThat(reload(customer).getPurchasedAiCreditsBalance()).isEqualTo(19);
        var winners = new AtomicLong();
        Runnable attempt = () -> {
            if (restartedService().recoverStopped(proof)) winners.incrementAndGet();
        };
        race(attempt, attempt);
        assertThat(winners.get()).isEqualTo(1);
        assertThat(complete(job)).isFalse();
        fail(job);
        assertThat(settlements.recoverStopped(proof)).isFalse();
        assertThat(reload(customer).getPurchasedAiCreditsBalance()).isEqualTo(20);
        assertThat(state(job)).isEqualTo("REVERSED");
        assertThat(reviewStatus(job)).isEqualTo("FAILED");
    }

    @Test
    void changedAttemptOrPublicationInvalidatesPriorEvidence() {
        var customer = owner(0);
        var job = reserve(customer, ignored -> {});
        var prior = UUID.randomUUID();
        jdbc.update("update ai_credit_usage set metadata=? where id=?", PaidWorkRecovery.PREFIX + prior, job.debitId());
        var stale = new PaidWorkRecovery.ConfirmedStop(settlements.inspect(job.debitId()), prior, "prior-snapshot");
        assertThat(settlements.claim(job.debitId(), TRADE_REVIEW, job.jobId())).isTrue();
        assertThat(settlements.recoverStopped(stale)).isFalse();
        var observed = new PaidWorkRecovery.ConfirmedStop(settlements.inspect(job.debitId()), prior, "prior-snapshot");
        assertThat(complete(job)).isTrue();
        assertThat(settlements.recoverStopped(observed)).isFalse();
        assertThat(reviewStatus(job)).isEqualTo("COMPLETED");
        assertThat(usage.getTotalCreditsAvailable(reload(customer))).isEqualTo(99);
    }

    @Test
    void expiredQueueRecoveryRespectsOriginalMonthlyWindowAndPurchasedAllocation() {
        for (boolean reset : new boolean[]{false, true}) {
            setTime(start.plusDays(2));
            var customer = owner(20);
            usage.consumeCredits(customer, Feature.AI_TRADE_REVIEW, 99);
            long trade = syntheticTrade(customer);
            long account = jdbc.queryForObject("select account_id from trades where id=?", Long.class, trade);
            var debit = new AtomicLong();
            long snapshot = settlements.create(creation -> {
                long id = jdbc.queryForObject("""
                        insert into ai_coach_snapshot (user_id, account_id, snapshot_type, period_start, period_end)
                        values (?, ?, 'WEEKLY', ?, ?) returning id
                        """, Long.class, customer.getId(), account, start.toLocalDate(), start.toLocalDate());
                creation.reserve(customer, AsyncAiCreditService.JobKind.WEEKLY_COACH, id, debit::set);
                return id;
            });
            var observed = settlements.inspect(debit.get());
            assertThat(observed.monthly()).isEqualTo(1);
            assertThat(observed.purchased()).isEqualTo(3);
            assertThat(reload(customer).getPurchasedAiCreditsBalance()).isEqualTo(17);
            expire(new Execution(snapshot, debit.get()));
            if (reset) setTime(start.plusMonths(1).plusDays(2));
            assertThat(settlements.recoverExpired()).isEqualTo(1);
            assertThat(settlements.recoverExpired()).isZero();
            assertThat(settlements.inspect(debit.get()).monthlyRestored()).isEqualTo(!reset);
            assertThat(reload(customer).getPurchasedAiCreditsBalance()).isEqualTo(20);
            assertThat(usage.getCreditsRemaining(reload(customer))).isEqualTo(reset ? 100 : 1);
        }
    }

    @Test
    void aJobOwnedByAnotherUserCannotBeChargedOrSettled() {
        var owner = owner(0);
        var other = owner(0);
        long job = pendingReview(owner);
        assertThatThrownBy(() -> settlements.create(creation -> {
            creation.reserve(other, TRADE_REVIEW, job, ignored -> {});
            return null;
        }))
                .isInstanceOf(IllegalArgumentException.class);
        var execution = reserve(owner, ignored -> {});
        settlements.fail(execution.debitId(), TRADE_REVIEW, job);
        assertThat(state(execution)).isEqualTo("QUEUED");
        assertThat(usage.getCreditsRemaining(reload(other))).isEqualTo(100);
    }

    @Test
    void activeExecutionUniquenessRollsBackADuplicateDebit() {
        var owner = owner(0);
        var execution = reserve(owner, ignored -> {});
        assertThatThrownBy(() -> settlements.create(creation -> {
            creation.reserve(owner, TRADE_REVIEW, execution.jobId(), ignored -> {});
            return null;
        }))
                .hasStackTraceContaining("uq_async_ai_settlement_active_resource");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
    }

    @Test
    void failedReversalRollsBackAndLaterRecoveryReturnsPurchasedCreditOnce() {
        var owner = owner(2);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 100);
        var execution = reserve(owner, ignored -> {});
        jdbc.update("update users set purchased_ai_credits_balance = ? where id = ?", Integer.MAX_VALUE, owner.getId());
        assertThatThrownBy(() -> fail(execution)).isInstanceOf(ArithmeticException.class);
        assertThat(state(execution)).isEqualTo("QUEUED");
        assertThat(reviewStatus(execution)).isEqualTo("PENDING");
        jdbc.update("update users set purchased_ai_credits_balance = 1 where id = ?", owner.getId());
        expire(execution);
        assertThat(restartedService().recoverExpired()).isEqualTo(1);
        assertThat(restartedService().recoverExpired()).isZero();
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(2);
    }

    @Test
    void reversalRacingNewWindowSpendCannotChangeTheNewAllowance() throws Exception {
        var owner = owner(0);
        var execution = reserve(owner, ignored -> {});
        setTime(start.plusMonths(1));
        race(() -> fail(execution), () -> usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 10));
        assertThat(state(execution)).isEqualTo("REVERSED");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(90);
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isZero();
    }

    @Test
    void shorteningCoverageAndReversingPurchasedCreditPreserveBothUpdates() throws Exception {
        var owner = owner(1);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 100);
        var execution = reserve(owner, ignored -> {});
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isZero();
        var cutoff = start.plusDays(2);
        race(() -> transactions.executeWithoutResult(status -> {
            var updated = users.findByStripeCustomerIdForUpdate(owner.getStripeCustomerId()).orElseThrow();
            updated.setCurrentPeriodEnd(cutoff);
            updated.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        }), () -> fail(execution));
        var updated = reload(owner);
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(cutoff);
        assertThat(access.isPro(updated)).isFalse();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(1);
        assertThat(state(execution)).isEqualTo("REVERSED");
    }

    @Test
    void retryUsesSuccessfulCompletionAndKeepsOriginalReviewIdentity() throws Exception {
        var owner = owner(0);
        var request = new AiTradeReviewRequest();
        request.setTradeId(syntheticTrade(owner));
        when(reviewGenerator.generateAsyncReview(any(), eq(owner.getId())))
                .thenThrow(new IllegalStateException("Synthetic interruption"))
                .thenReturn(AiTradeReviewResponse.builder().summary("Saved on retry").build());
        var failed = reviews.startAsyncReview(reload(owner), request);
        awaitSettlements(owner.getId(), "REVERSED", 1);
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(100);
        var lowerBound = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        var retry = reviews.startAsyncReview(reload(owner), request);
        assertThat(retry.getReviewId()).isEqualTo(failed.getReviewId());
        awaitSettlements(owner.getId(), "SUCCEEDED", 1);
        var saved = reviews.getReviewStatus(owner, retry.getReviewId()).getReview();
        assertThat(saved.getSavedAt()).isBetween(lowerBound, java.time.Instant.now());
        assertThat(reviews.getLatestCompletedReviewForTrade(owner, request.getTradeId()).getSavedAt())
                .isEqualTo(saved.getSavedAt());
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
    }

    @Test
    void mockProviderCanCompleteAReviewWhileDuplicateRequestsShareTheOriginalDebit() throws Exception {
        var owner = owner(0);
        long trade = syntheticTrade(owner);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(reviewGenerator.generateAsyncReview(any(), eq(owner.getId()))).thenAnswer(invocation -> {
            started.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Synthetic completion did not release");
            }
            return AiTradeReviewResponse.builder().summary("A usable synthetic result").build();
        });
        var review = new AiTradeReviewRequest();
        review.setTradeId(trade);
        var job = reviews.startAsyncReview(reload(owner), review);
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var duplicate = reviews.startAsyncReview(reload(owner), review);
            assertThat(duplicate.getReviewId()).isEqualTo(job.getReviewId());
            assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
            assertThat(restartedService().recoverExpired()).isZero();
        } finally {
            release.countDown();
        }
        awaitSettlements(owner.getId(), "SUCCEEDED", 1);
        assertThat(reviews.getReviewStatus(owner, job.getReviewId()).getReview().getSummary())
                .isEqualTo("A usable synthetic result");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
    }

    @Test
    void allFourActualWorkflowsReverseAProviderFailureWithSeparateDebitIdentities() throws Exception {
        var owner = owner(12);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 99);
        long trade = syntheticTrade(owner);
        long account = jdbc.queryForObject("select account_id from trades where id = ?", Long.class, trade);
        when(reviewGenerator.generateAsyncReview(any(), eq(owner.getId())))
                .thenThrow(new IllegalStateException("Synthetic provider failure"));
        when(analysisGenerator.generate(any(), isNull(), isNull()))
                .thenThrow(new IllegalStateException("Synthetic provider failure"));
        when(coachGenerator.generate(any(), any(), eq(owner.getId()), any()))
                .thenThrow(new IllegalStateException("Synthetic provider failure"));

        var review = new AiTradeReviewRequest();
        review.setTradeId(trade);
        var reviewJob = reviews.startAsyncReview(reload(owner), review);
        var analysisJob = analyses.startAsync(reload(owner), "{\"tradeId\":" + trade + "}", null);
        var coachRequest = new CoachGenerateRequest();
        coachRequest.setAccountId(account);
        coachRequest.setPeriodStart(start.toLocalDate());
        coach.generateDailyCoach(reload(owner), coachRequest);
        coach.generateWeeklyCoach(reload(owner), coachRequest);

        awaitSettlements(owner.getId(), "REVERSED", 4);
        assertThat(reviews.getReviewStatus(owner, reviewJob.getReviewId()).getStatus()).isEqualTo("FAILED");
        assertThat(analyses.getStatus(owner, analysisJob.getAnalysisId()).getStatus()).isEqualTo("FAILED");
        assertThat(jdbc.queryForList("""
                select s.job_kind from async_ai_credit_settlement s
                join ai_credit_usage u on u.id = s.debit_id where u.user_id = ? order by s.job_kind
                """, String.class, owner.getId()))
                .containsExactly("DAILY_COACH", "TRADE_ANALYSIS", "TRADE_REVIEW", "WEEKLY_COACH");
        assertThat(jdbc.queryForObject("""
                select count(*) from ai_coach_snapshot where user_id = ? and status = 'FAILED'
                """, Long.class, owner.getId())).isEqualTo(2);
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(1);
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(12);
    }

    @Test
    void synchronousReviewRetainsItsChargeWithoutCreatingAnAsyncSettlement() throws Exception {
        var owner = owner(0);
        var request = new AiTradeReviewRequest();
        request.setTradeId(syntheticTrade(owner));
        when(reviewGenerator.generateFreshReview(any(), eq(owner.getId())))
                .thenReturn(AiTradeReviewResponse.builder().summary("Synchronous synthetic result").build());
        assertThat(reviews.reviewTrade(owner, request).getSummary()).isEqualTo("Synchronous synthetic result");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(99);
        assertThat(asyncSettlementCount(owner.getId())).isZero();
    }

    @Test
    void weeklyCoachPreviewConsumesThePreviewWithoutChargingCredits() throws Exception {
        var owner = owner(0);
        owner.setPlan(PlanType.FREE);
        users.save(owner);
        var preview = previews.ensureWeeklyCoachPreviewUnlocked(owner, true);
        assertThat(preview).isNotNull();
        long trade = syntheticTrade(owner);
        long account = jdbc.queryForObject("select account_id from trades where id = ?", Long.class, trade);
        when(coachGenerator.generate(any(), any(), eq(owner.getId()), any()))
                .thenReturn(CoachAiResponse.builder().headline("Synthetic Coach preview").build());
        var request = new CoachGenerateRequest();
        request.setAccountId(account);
        request.setPeriodStart(start.toLocalDate());
        coach.generateWeeklyCoachPreview(owner, request);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        String state;
        do {
            state = jdbc.queryForObject("select status from user_feature_previews where id = ?", String.class, preview.getId());
            if ("CONSUMED".equals(state)) {
                break;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertThat(state).isEqualTo("CONSUMED");
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(10);
        assertThat(asyncSettlementCount(owner.getId())).isZero();
    }

    private long asyncSettlementCount(long ownerId) {
        return jdbc.queryForObject("""
                select count(*) from async_ai_credit_settlement s join ai_credit_usage u on u.id = s.debit_id
                where u.user_id = ?
                """, Long.class, ownerId);
    }

    @Test
    void mixedRefundAfterPaidExpiryRestoresOnlyThePurchasedAllocation() {
        var owner = owner(4);
        usage.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 99);
        long account = jdbc.queryForObject("""
                insert into trading_accounts (user_id, name, prop_firm)
                values (?, 'Synthetic', 'TOPSTEP') returning id
                """, Long.class, owner.getId());
        var debit = new AtomicLong();
        Long job = settlements.create(creation -> {
            long id = jdbc.queryForObject("""
                    insert into ai_coach_snapshot (user_id, account_id, snapshot_type, period_start, period_end)
                    values (?, ?, 'DAILY', ?, ?) returning id
                    """, Long.class, owner.getId(), account, start.toLocalDate(), start.toLocalDate());
            creation.reserve(owner, AsyncAiCreditService.JobKind.DAILY_COACH, id, debit::set);
            return id;
        });
        var execution = new Execution(job, debit.get());
        assertThat(allocation(execution, "monthly_credits")).isEqualTo(1);
        assertThat(allocation(execution, "purchased_credits")).isEqualTo(1);
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(3);
        jdbc.update("update users set current_period_end = ? where id = ?", start.plusDays(3), owner.getId());
        setTime(start.plusDays(3));
        settlements.fail(execution.debitId(), AsyncAiCreditService.JobKind.DAILY_COACH, job);
        assertThat(reload(owner).getPurchasedAiCreditsBalance()).isEqualTo(4);
        assertThat(state(execution)).isEqualTo("REVERSED");
        assertThat(jdbc.queryForObject("select monthly_restored from async_ai_credit_settlement where debit_id = ?",
                Boolean.class, execution.debitId())).isFalse();
        assertThat(usage.getCreditsRemaining(reload(owner))).isEqualTo(0);
    }

    @Test
    void upgradesV031WithHistoricalDebitAndRollsBackAFailedV032() {
        String jdbcUrl = dataSource.getJdbcUrl();
        assertThat(jdbcUrl).startsWith("jdbc:postgresql://127.0.0.1:").contains("/billing?");
        assertThat(dataSource.getUsername()).isEqualTo("synthetic");
        String database = "billing_upgrade_" + UUID.randomUUID().toString().replace("-", "");
        jdbc.execute("create database " + database);
        try {
            var isolated = new DriverManagerDataSource(jdbcUrl.replace("/billing?", "/" + database + "?"),
                    dataSource.getUsername(), dataSource.getPassword());
            var scratch = new JdbcTemplate(isolated);
            Flyway.configure().dataSource(isolated)
                    .configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).target("31").load().migrate();
            assertThat(scratch.queryForObject("select checksum from flyway_schema_history where version = '031'",
                    Integer.class)).isEqualTo(-1052806882);
            scratch.update("""
                    insert into ai_credit_usage (user_id, feature, credits, monthly_credits, purchased_credits, request_id)
                    values (9123, 'AI_TRADE_REVIEW', 3, 2, 1, 100)
                    """);
            var original = scratch.queryForMap("select * from ai_credit_usage");
            scratch.execute("create index idx_async_ai_settlement_recovery on ai_credit_usage (request_id)");
            Flyway upgrade = Flyway.configure().dataSource(isolated)
                    .configuration(java.util.Map.of("flyway.postgresql.transactional.lock", "false")).load();
            assertThatThrownBy(upgrade::migrate).hasMessageContaining("idx_async_ai_settlement_recovery");
            assertThat(scratch.queryForObject("select to_regclass('async_ai_credit_settlement') is null", Boolean.class)).isTrue();
            assertThat(scratch.queryForObject("select count(*) from flyway_schema_history where version = '032'", Long.class)).isZero();
            scratch.execute("drop index idx_async_ai_settlement_recovery");
            assertThat(upgrade.migrate().migrationsExecuted).isEqualTo(1);
            upgrade.validate();
            assertThat(scratch.queryForMap("select * from ai_credit_usage")).isEqualTo(original);
            assertThat(scratch.queryForObject("select count(*) from async_ai_credit_settlement", Long.class)).isZero();
            assertThat(scratch.queryForObject("select relrowsecurity from pg_class where relname = 'async_ai_credit_settlement'",
                    Boolean.class)).isTrue();
            assertThat(scratch.queryForObject("""
                    select count(*) from pg_indexes where indexname in
                        ('idx_async_ai_settlement_recovery', 'uq_async_ai_settlement_active_resource')
                    """, Long.class)).isEqualTo(2);
        } finally {
            jdbc.execute("drop database " + database);
        }
    }

    private void awaitSettlements(long ownerId, String state, int expected) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        int actual;
        do {
            actual = jdbc.queryForObject("""
                    select count(*) from async_ai_credit_settlement s join ai_credit_usage u on u.id = s.debit_id
                    where s.state = ? and u.user_id = ?
                    """, Integer.class, state, ownerId);
            if (actual == expected) {
                return;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        assertThat(actual).isEqualTo(expected);
    }

    @Autowired PaidGeneration paid;

    private <T> T pricedReview(User user, java.util.function.Supplier<T> work) {
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.addHeader("Idempotency-Key", UUID.randomUUID().toString());
        var previous = org.springframework.web.context.request.RequestContextHolder.getRequestAttributes();
        try {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(
                    new org.springframework.web.context.request.ServletRequestAttributes(request));
            return paid.sync(user, "trade", "fixture", work);
        } finally {
            org.springframework.web.context.request.RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test
    void competingAuthenticatedReviewsCannotSpendOnePurchasedCreditTwiceAtProvider() throws Exception {
        var customer = owner(1);
        usage.consumeCredits(customer, Feature.AI_TRADE_REVIEW, 100);
        var principals = java.util.List.of(reload(customer), reload(customer), reload(customer));
        var ready = new CyclicBarrier(principals.size());
        var pool = Executors.newFixedThreadPool(principals.size());
        var provider = new java.util.concurrent.atomic.AtomicInteger();
        try {
            var results = new java.util.ArrayList<Future<Boolean>>();
            for (var principal : principals) {
                results.add(pool.submit(() -> {
                    ready.await(10, TimeUnit.SECONDS);
                    try {
                        return pricedReview(principal, () -> {
                            usage.enforceAiUsage(principal, UsageType.AI_TRADE_REVIEW);
                            provider.incrementAndGet();
                            usage.recordAiUsage(principal, UsageType.AI_TRADE_REVIEW, null);
                            return true;
                        });
                    } catch (AiCreditLimitExceededException denied) {
                        return false;
                    }
                }));
            }
            int successes = 0;
            for (var result : results) if (result.get(15, TimeUnit.SECONDS)) successes++;
            assertThat(successes).isOne();
            assertThat(provider.get()).isOne();
            assertThat(usage.getTotalCreditsAvailable(reload(customer))).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void simultaneousPaidTransactionsLeaveRoomForANestedConnection() throws Exception {
        int size = dataSource.getMaximumPoolSize();
        assertThat(size).isEqualTo(5);
        var entered = new CountDownLatch(size - 1);
        var release = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(size);
        var futures = new java.util.ArrayList<Future<Boolean>>();
        try {
            for (int i = 0; i < size; i++) {
                var customer = owner(0);
                futures.add(pool.submit(() -> pricedReview(customer, () -> {
                    entered.countDown();
                    try {
                        return release.await(15, TimeUnit.SECONDS);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                })));
            }
            assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
            var poolStats = dataSource.getHikariPoolMXBean();
            org.awaitility.Awaitility.await().during(Duration.ofMillis(300)).atMost(Duration.ofSeconds(2))
                    .untilAsserted(() -> assertThat(poolStats.getActiveConnections()).isLessThan(size));
            release.countDown();
            for (var result : futures) assertThat(result.get(10, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void returningSettlementAndFourReviewsLeaveReadersAbleToProgress() throws Exception {
        mixedSettlement(false, false, false);
        mixedSettlement(true, false, false);
    }

    @Test
    void readersFinishBeforeAnyProviderIsReleased() throws Exception {
        mixedSettlement(false, true, false);
        mixedSettlement(true, true, false);
        mixedSettlement(false, true, true);
    }

    private void mixedSettlement(boolean reverse, boolean holdAll, boolean independent) throws Exception {
        var shared = owner(2);
        if (reverse) usage.consumeCredits(shared, Feature.AI_TRADE_REVIEW, 100);
        var reader = owner(0);
        var owners = java.util.List.of(shared, owner(0), owner(0), owner(0));
        var detached = owner(0);
        var other = owner(0);
        boolean pair = holdAll && (reverse || independent);
        int workers = pair ? 2 : 1;
        var started = new CountDownLatch(workers);
        var slots = (java.util.concurrent.Semaphore)
                org.springframework.test.util.ReflectionTestUtils.getField(paid, "admissionSlots");
        var synchronizedWorkers = new AtomicLong();
        var returningThreads = new java.util.concurrent.ConcurrentLinkedQueue<Thread>();
        var returning = new CountDownLatch(1);
        var inside = new CountDownLatch(4);
        var releaseOne = new CountDownLatch(1);
        var releaseRest = new CountDownLatch(1);
        var blocker = new AtomicLong();
        var calls = new AtomicLong();
        var executor = Executors.newFixedThreadPool(8);
        var observer = new JdbcTemplate(new DriverManagerDataSource(
                dataSource.getJdbcUrl(), dataSource.getUsername(), dataSource.getPassword()));
        doAnswer(invocation -> {
            calls.incrementAndGet();
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                synchronizedWorkers.incrementAndGet();
            }
            returningThreads.add(Thread.currentThread());
            started.countDown();
            assertThat(returning.await(15, TimeUnit.SECONDS)).isTrue();
            if (reverse) throw new IllegalStateException("Synthetic generation failure");
            return AiTradeReviewResponse.builder().summary("Async result").build();
        }).when(reviewGenerator).generateAsyncReview(any(), anyLong());
        doAnswer(invocation -> {
            calls.incrementAndGet();
            Long id = invocation.getArgument(1);
            if (shared.getId().equals(id)) blocker.set(jdbc.queryForObject("select pg_backend_pid()", Long.class));
            inside.countDown();
            var gate = owners.get(1).getId().equals(id) ? releaseOne : releaseRest;
            assertThat(gate.await(15, TimeUnit.SECONDS)).isTrue();
            return AiTradeReviewResponse.builder().summary("Sync result").build();
        }).when(reviewGenerator).generateFreshReview(any(), anyLong());
        try {
            if (pair) {
                var extra = new AiTradeReviewRequest();
                extra.setTradeId(syntheticTrade(other));
                reviews.startAsyncReview(other, extra);
            }
            var async = new AiTradeReviewRequest();
            async.setTradeId(syntheticTrade(independent ? detached : shared));
            reviews.startAsyncReview(independent ? detached : shared, async);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var jobs = new java.util.ArrayList<Future<AiTradeReviewResponse>>();
            for (var user : owners) {
                var request = new AiTradeReviewRequest();
                request.setTradeId(syntheticTrade(user));
                jobs.add(executor.submit(() -> pricedReview(user, () -> reviews.reviewTrade(user, request))));
            }
            assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
            returning.countDown();
            // Both versions must reach settlement. R1 parks in PostgreSQL, R3 before checkout.
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                    slots.getQueueLength() == workers || observer.queryForObject("""
                            select exists(select from pg_stat_activity where datname=current_database()
                              and wait_event_type='Lock' and ? = any(pg_blocking_pids(pid)))
                            """, Boolean.class, blocker.intValue()));
            if (!holdAll) {
                // Retain the one-release control. A worker can now take the released slot
                // and must actually wait on the still-locked shared customer.
                releaseOne.countDown();
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                        observer.queryForObject("""
                                select exists(select from pg_stat_activity where datname=current_database()
                                  and wait_event_type='Lock' and ? = any(pg_blocking_pids(pid)))
                                """, Boolean.class, blocker.intValue()));
            }
            var reads = new java.util.ArrayList<Future<Integer>>();
            for (int i = 0; i < 4; i++) {
                reads.add(executor.submit(() -> usage.getTotalCreditsAvailable(reload(reader))));
            }
            for (var read : reads) assertThat(read.get(5, TimeUnit.SECONDS)).isEqualTo(100);
            // Check the indexing boundary only after proving the original reader-progress condition.
            assertThat(synchronizedWorkers.get()).isZero();
            Future<Boolean> competitor = null;
            if (holdAll) {
                assertThat(jobs).allMatch(job -> !job.isDone());
                assertThat(slots.getQueueLength()).isEqualTo(workers);
                assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isEqualTo(4);
                if (reverse) returningThreads.forEach(Thread::interrupt);
                // A later admission must not bypass a funded waiter.
                competitor = executor.submit(() -> pricedReview(reader, () -> true));
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                        .until(() -> slots.getQueueLength() == workers + 1);
                releaseOne.countDown();
                if (!pair) {
                    org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5)).until(() ->
                            observer.queryForObject("""
                                    select exists(select from pg_stat_activity where datname=current_database()
                                      and wait_event_type='Lock' and ? = any(pg_blocking_pids(pid)))
                                    """, Boolean.class, blocker.intValue()));
                    assertThat(competitor.isDone()).isFalse();
                }
            }
            assertThat(jobs.get(0).isDone()).isFalse();
            releaseRest.countDown();
            for (var job : jobs) assertThat(job.get(5, TimeUnit.SECONDS).getSummary()).isEqualTo("Sync result");
            if (competitor != null) assertThat(competitor.get(5, TimeUnit.SECONDS)).isTrue();
            if (pair) {
                awaitSettlements(other.getId(), reverse ? "REVERSED" : "SUCCEEDED", 1);
                assertThat(usage.getTotalCreditsAvailable(reload(other))).isEqualTo(reverse ? 100 : 99);
            }
            awaitSettlements((independent ? detached : shared).getId(), reverse ? "REVERSED" : "SUCCEEDED", 1);
            assertThat(calls.get()).isEqualTo(4 + workers);
            assertThat(usage.getTotalCreditsAvailable(reload(shared))).isEqualTo(reverse ? 1 : independent ? 101 : 100);
            for (var user : owners.subList(1, 4)) {
                assertThat(usage.getTotalCreditsAvailable(reload(user))).isEqualTo(99);
            }
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> slots.availablePermits() == 4 && !slots.hasQueuedThreads());
        } finally {
            returning.countDown();
            releaseOne.countDown();
            releaseRest.countDown();
            executor.shutdownNow();
        }
    }

    private long syntheticTrade(User owner) {
        long account = jdbc.queryForObject("""
                insert into trading_accounts (user_id, name, prop_firm)
                values (?, 'Synthetic', 'TOPSTEP') returning id
                """, Long.class, owner.getId());
        return jdbc.queryForObject("""
                insert into trades (user_id, account_id, symbol, market, trade_date, side, session,
                    outcome, pnl_amount, quantity, entry_price, exit_price)
                values (?, ?, 'ES', 'FUTURES', ?, 'LONG', 'NY_AM', 'WIN', 10, 1, 100, 110) returning id
                """, Long.class, owner.getId(), account, start.toLocalDate());
    }

    private User owner(int purchases) {
        String unique = UUID.randomUUID().toString();
        return users.save(User.builder().email(unique + "@example.invalid").name("Synthetic").passwordHash("test")
                .plan(PlanType.PRO).subscriptionStatus(SubscriptionStatus.ACTIVE).stripeSubscriptionId("sub_" + unique)
                .stripeCustomerId("cus_" + unique)
                .currentPeriodStart(start).currentPeriodEnd(start.plusYears(1)).purchasedAiCreditsBalance(purchases).build());
    }

    private User reload(User user) {
        return users.findById(user.getId()).orElseThrow();
    }

    private long pendingReview(User user) {
        return jdbc.queryForObject("insert into ai_trade_reviews (user_id, status) values (?, 'PENDING') returning id",
                Long.class, user.getId());
    }

    private Execution reserve(User owner, Consumer<Long> dispatch) {
        var debitId = new AtomicLong();
        Long job = settlements.create(creation -> {
            long id = pendingReview(owner);
            creation.reserve(owner, TRADE_REVIEW, id, debit -> {
                debitId.set(debit);
                dispatch.accept(debit);
            });
            return id;
        });
        return new Execution(job, debitId.get());
    }

    private void fail(Execution execution) {
        settlements.fail(execution.debitId(), TRADE_REVIEW, execution.jobId());
    }

    private boolean complete(Execution execution) {
        return settlements.complete(execution.debitId(), TRADE_REVIEW, execution.jobId(), () -> writeResult(execution));
    }

    private void writeResult(Execution execution) {
        jdbc.update("update ai_trade_reviews set status = 'COMPLETED', summary = 'synthetic result' where id = ?",
                execution.jobId());
    }

    private String state(Execution execution) {
        return jdbc.queryForObject("select state from async_ai_credit_settlement where debit_id = ?", String.class, execution.debitId());
    }

    private String reviewStatus(Execution execution) {
        return jdbc.queryForObject("select status from ai_trade_reviews where id = ?", String.class, execution.jobId());
    }

    private int allocation(Execution execution, String column) {
        return jdbc.queryForObject("select " + column + " from ai_credit_usage where id = ?", Integer.class, execution.debitId());
    }

    private void expire(Execution execution) {
        jdbc.update("update async_ai_credit_settlement set deadline = timestamp '2024-01-01 00:00:00' where debit_id = ?",
                execution.debitId());
    }

    private void setTime(LocalDateTime time) {
        ReflectionTestUtils.setField(access, "clock", Clock.fixed(time.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }

    private AsyncAiCreditService restartedService() {
        return new AsyncAiCreditService(entityManager, jdbc, users, usage, access, transactionManager, timing, paid, false);
    }

    private void race(Runnable first, Runnable second) throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        var startGate = new CountDownLatch(1);
        try {
            var left = executor.submit(() -> { startGate.await(); first.run(); return null; });
            var right = executor.submit(() -> { startGate.await(); second.run(); return null; });
            startGate.countDown();
            left.get(10, TimeUnit.SECONDS);
            right.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private record Execution(long jobId, long debitId) {}
}
