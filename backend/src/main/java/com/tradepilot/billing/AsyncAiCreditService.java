package com.tradepilot.billing;

import com.tradepilot.entity.User;
import com.tradepilot.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

import static com.tradepilot.billing.AsyncAiCreditSettlement.State.*;

@Service
public class AsyncAiCreditService {
    private static final Logger log = LoggerFactory.getLogger(AsyncAiCreditService.class);
    private static final int UNDISPATCHED_MINUTES = 15;

    public enum JobKind {
        TRADE_REVIEW("ai_trade_reviews", UsageType.AI_TRADE_REVIEW),
        TRADE_ANALYSIS("ai_trade_analyses", UsageType.AI_TRADE_REVIEW),
        DAILY_COACH("ai_coach_snapshot", UsageType.DAILY_COACH),
        WEEKLY_COACH("ai_coach_snapshot", UsageType.WEEKLY_COACH);

        final String table;
        final UsageType usageType;

        JobKind(String table, UsageType usageType) {
            this.table = table;
            this.usageType = usageType;
        }

        String usableOutputColumn() {
            return switch (this) {
                case DAILY_COACH, WEEKLY_COACH -> "ai_response_json";
                case TRADE_REVIEW, TRADE_ANALYSIS -> "summary";
            };
        }

        String resourceFilter() {
            return switch (this) {
                case DAILY_COACH -> " and snapshot_type = 'DAILY'";
                case WEEKLY_COACH -> " and snapshot_type = 'WEEKLY'";
                case TRADE_REVIEW, TRADE_ANALYSIS -> "";
            };
        }
    }

    private final EntityManager entityManager;
    private final JdbcTemplate jdbc;
    private final UserRepository users;
    private final UsageLimitService usage;
    private final TransactionTemplate creationTransaction;
    private final TransactionTemplate settlementTransaction;
    private final boolean recoveryEnabled;
    private final AsyncAiTiming timing;
    private final Clock clock = Clock.systemUTC();
    private final AsyncAiCreditRecovery recovery;

    public AsyncAiCreditService(EntityManager entityManager, JdbcTemplate jdbc, UserRepository users,
                                UsageLimitService usage, FeatureAccessService access, PlatformTransactionManager transactions,
                                AsyncAiTiming timing,
                                @Value("${app.ai.settlement.recovery-enabled:false}") boolean recoveryEnabled) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.users = users;
        this.usage = usage;
        this.recoveryEnabled = recoveryEnabled;
        this.timing = timing;
        this.creationTransaction = new TransactionTemplate(transactions);
        this.settlementTransaction = new TransactionTemplate(transactions);
        settlementTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        recovery = new AsyncAiCreditRecovery(entityManager, jdbc, access, settlementTransaction,
                users::findByIdForUpdate, User::setPurchasedAiCreditsBalance, usage::invalidateUsageCache);
    }

    public User lockOwner(long userId) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("An async job must be created in a transaction");
        }
        return users.findByIdForUpdate(userId).orElseThrow();
    }

    public <T> T create(Function<Creation, T> work) {
        if (TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("AI job creation must own its transaction");
        }
        var creation = new Creation();
        T result = creationTransaction.execute(status -> {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    creation.committed = true;
                }
            });
            return work.apply(creation);
        });
        // execute returns after resource cleanup. The callback only confirms commit.
        if (creation.committed) {
            creation.dispatches.forEach(Runnable::run);
        }
        return result;
    }

    public final class Creation {
        private final List<Runnable> dispatches = new ArrayList<>(1);
        private boolean committed;

        private Creation() {}

        public void reserve(User owner, JobKind kind, long resourceId, Consumer<Long> dispatch) {
            long debitId = recordReservation(owner, kind, resourceId);
            dispatches.add(() -> dispatchPaid(debitId, kind, resourceId, dispatch));
        }

        public void dispatchPreview(Runnable dispatch) {
            dispatches.add(dispatch);
        }
    }

    private long recordReservation(User owner, JobKind kind, long resourceId) {
        lockOwner(owner.getId());
        entityManager.flush();
        if (!Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from " + kind.table
                + " where id = ? and user_id = ? and status = 'PENDING'" + kind.resourceFilter() + ")",
                Boolean.class, resourceId, owner.getId()))) {
            throw new IllegalArgumentException("No pending AI job belongs to this owner");
        }
        var debit = usage.debitAsync(owner, kind.usageType, resourceId);
        var settlement = new AsyncAiCreditSettlement(debit.usage(), kind, resourceId, debit.period(), debit.plan(),
                now().plusMinutes(UNDISPATCHED_MINUTES));
        entityManager.persist(settlement);
        return debit.usage().getId();
    }

    private void dispatchPaid(long debitId, JobKind kind, long resourceId, Consumer<Long> dispatch) {
        try {
            if (prepareDispatch(debitId)) {
                dispatch.accept(debitId);
            }
        } catch (RuntimeException ex) {
            log.warn("AI dispatch failed for debit {}", debitId, ex);
            try {
                fail(debitId, kind, resourceId);
            } catch (RuntimeException reversalFailure) {
                log.error("AI dispatch reversal deferred to recovery for debit {}", debitId, reversalFailure);
            }
        }
    }

    private boolean prepareDispatch(long debitId) {
        return Boolean.TRUE.equals(settlementTransaction.execute(status -> {
            var locked = recovery.lock(debitId);
            if (locked == null || locked.settlement().state != QUEUED
                    || !now().isBefore(locked.settlement().deadline)) {
                return false;
            }
            locked.settlement().deadline = now().plus(timing.queue());
            return true;
        }));
    }

    public boolean claim(long debitId, JobKind kind, long resourceId) {
        return Boolean.TRUE.equals(settlementTransaction.execute(status -> {
            var locked = recovery.lock(debitId);
            if (locked == null || !matches(locked.settlement(), kind, resourceId)
                    || locked.settlement().state != QUEUED || !now().isBefore(locked.settlement().deadline)) {
                return false;
            }
            locked.settlement().state = RUNNING;
            locked.settlement().deadline = now().plus(timing.execution());
            return true;
        }));
    }

    public boolean complete(long debitId, JobKind kind, long resourceId, Runnable publish) {
        return Boolean.TRUE.equals(settlementTransaction.execute(status -> {
            var locked = recovery.lock(debitId);
            if (locked == null || !matches(locked.settlement(), kind, resourceId)
                    || locked.settlement().state != RUNNING) {
                return false;
            }
            var settlement = locked.settlement();
            publish.run();
            entityManager.flush();
            if (!recovery.hasDurableResult(locked)) {
                throw new IllegalStateException("AI completion did not persist a usable result");
            }
            settlement.state = SUCCEEDED;
            settlement.settledAt = now();
            return true;
        }));
    }

    public void fail(long debitId, JobKind kind, long resourceId) {
        settlementTransaction.executeWithoutResult(status -> {
            var locked = recovery.lock(debitId);
            if (locked != null && matches(locked.settlement(), kind, resourceId)) {
                recovery.reverse(locked);
            }
        });
    }

    @Scheduled(fixedDelay = 60_000)
    void recoverScheduled() {
        if (recoveryEnabled) {
            recoverExpired();
        }
    }

    int recoverExpired() {
        return recovery.recoverExpired();
    }

    private static boolean matches(AsyncAiCreditSettlement settlement, JobKind kind, long resourceId) {
        return settlement.jobKind == kind && settlement.resourceId == resourceId;
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

}
