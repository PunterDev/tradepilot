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
    private static final int RECOVERY_BATCH = 50;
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
    private final FeatureAccessService access;
    private final TransactionTemplate creationTransaction;
    private final TransactionTemplate settlementTransaction;
    private final boolean recoveryEnabled;
    private final PaidGeneration paid;
    private final AsyncAiTiming timing;
    private final PaidWorkRecovery recovery;
    private final Clock clock = Clock.systemUTC();
    private RecoverySweep recoverySweep;

    public AsyncAiCreditService(EntityManager entityManager, JdbcTemplate jdbc, UserRepository users,
                                UsageLimitService usage, FeatureAccessService access, PlatformTransactionManager transactions,
                                AsyncAiTiming timing, PaidGeneration paid,
                                @Value("${app.ai.settlement.recovery-enabled:false}") boolean recoveryEnabled) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.users = users;
        this.usage = usage;
        this.access = access;
        this.recoveryEnabled = recoveryEnabled;
        this.timing = timing;
        this.recovery = new PaidWorkRecovery(jdbc, usage);
        log.info("Paid asynchronous producer {}", PaidWorkRecovery.PRODUCER);
        this.paid = paid;
        this.creationTransaction = new TransactionTemplate(transactions);
        this.settlementTransaction = new TransactionTemplate(transactions);
        settlementTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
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
            usage.lockGeneration();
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

    private boolean settle(org.springframework.transaction.support.TransactionCallback<Boolean> work) {
        return paid.withSettlementSlot(() -> Boolean.TRUE.equals(settlementTransaction.execute(work)));
    }

    private boolean prepareDispatch(long debitId) {
        return settle(status -> {
            var locked = lock(debitId);
            if (locked == null || locked.settlement().state != QUEUED
                    || !now().isBefore(locked.settlement().deadline)) {
                return false;
            }
            locked.settlement().deadline = now().plus(timing.queue());
            return true;
        });
    }

    public boolean claim(long debitId, JobKind kind, long resourceId) {
        try {
            return settle(status -> {
                var locked = lock(debitId);
                if (locked == null || !matches(locked.settlement(), kind, resourceId)
                        || locked.settlement().state != QUEUED || !now().isBefore(locked.settlement().deadline)) {
                    return false;
                }
                locked.settlement().state = RUNNING;
                locked.settlement().deadline = now().plus(timing.execution());
                return true;
            });
        } catch (org.springframework.transaction.CannotCreateTransactionException unavailable) {
            // This worker never acquired a transaction or started generation. Only
            // compensate an unclaimed job. A racing successful claim wins.
            try {
                reconcile(debitId, null, kind, resourceId);
            } catch (RuntimeException deferred) {
                unavailable.addSuppressed(deferred);
            }
            throw unavailable;
        }
    }

    public boolean complete(long debitId, JobKind kind, long resourceId, Runnable publish) {
        return settle(status -> {
            var locked = lock(debitId);
            if (locked == null || !matches(locked.settlement(), kind, resourceId)
                    || locked.settlement().state != RUNNING) {
                return false;
            }
            var settlement = locked.settlement();
            publish.run();
            entityManager.flush();
            if (!hasDurableResult(locked)) {
                throw new IllegalStateException("AI completion did not persist a usable result");
            }
            settlement.state = SUCCEEDED;
            settlement.settledAt = now();
            return true;
        });
    }

    public void fail(long debitId, JobKind kind, long resourceId) {
        settle(status -> {
            var locked = lock(debitId);
            if (locked != null && matches(locked.settlement(), kind, resourceId)) {
                return reverse(locked);
            }
            return false;
        });
    }

    PaidWorkRecovery.Observation inspect(long debitId) {
        return recovery.inspect(debitId);
    }

    List<PaidWorkRecovery.Observation> pendingAfter(long cursor) {
        return recovery.pendingAfter(cursor);
    }

    // Package-only controlled operation. The stop must be independently verified
    // against the originating JVM, never inferred from age or missing telemetry.
    boolean recoverStopped(PaidWorkRecovery.ConfirmedStop stop) {
        return reconcile(stop.observed().debit(), stop, null, 0);
    }

    private boolean reconcile(long debitId, PaidWorkRecovery.ConfirmedStop stop,
                              JobKind failedClaim, long resourceId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Recovery requires independent admission");
        }
        return settle(status -> {
            jdbc.execute("set local lock_timeout = '1s'");
            var locked = lock(debitId);
            if (locked == null) return false;
            var job = locked.settlement();
            if (job.state != QUEUED && job.state != RUNNING) return false;
            // Serialize against resource deletion and recheck all evidence after locking.
            jdbc.queryForList("select id from " + job.jobKind.table
                    + " where id = ? and user_id = ? for update", Long.class, job.resourceId, locked.owner().getId());
            var current = inspect(debitId);
            if (current.decision() != PaidWorkRecovery.Decision.UNCLAIMABLE
                    && current.decision() != PaidWorkRecovery.Decision.PENDING) return false;
            if (stop != null) {
                if (!stop.observed().equals(current)) return false;
            } else if (failedClaim != null) {
                if (job.state != QUEUED || !matches(job, failedClaim, resourceId)) return false;
            } else if (current.decision() != PaidWorkRecovery.Decision.UNCLAIMABLE) {
                return false;
            }
            UsageLimitService.requireKnownSubscription(locked.owner());
            return reverse(locked);
        });
    }

    @Scheduled(fixedDelay = 60_000)
    void recoverScheduled() {
        if (recoveryEnabled) {
            recoverExpired();
        }
    }

    int recoverExpired() {
        int recovered = 0;
        for (var candidate : nextRecoveryBatch()) {
            long debitId = candidate.debitId();
            try {
                if (reconcile(debitId, null, null, 0)) {
                    recovered++;
                }
            } catch (RuntimeException ex) {
                log.error("AI credit recovery failed for debit {}", debitId, ex);
            }
        }
        return recovered;
    }

    private synchronized List<RecoveryCandidate> nextRecoveryBatch() {
        if (recoverySweep == null) {
            recoverySweep = openSweep();
        }
        var batch = recoveryBatch(recoverySweep);
        if (batch.isEmpty() && recoverySweep.cursor() != null) {
            recoverySweep = openSweep();
            batch = recoveryBatch(recoverySweep);
        }
        if (!batch.isEmpty()) {
            recoverySweep = new RecoverySweep(recoverySweep.cutoff(), recoverySweep.maxDebitId(), batch.get(batch.size() - 1));
        } else {
            recoverySweep = null;
        }
        return batch;
    }

    private RecoverySweep openSweep() {
        var cutoff = now();
        // The ID ceiling also excludes new rows with backdated or equal deadlines.
        // A sweep can only visit a finite set of existing debits before retrying its prefix.
        long ceiling = jdbc.queryForObject("select coalesce(max(debit_id), 0) from async_ai_credit_settlement", Long.class);
        return new RecoverySweep(cutoff, ceiling, null);
    }

    private List<RecoveryCandidate> recoveryBatch(RecoverySweep sweep) {
        String prefix = """
                select debit_id, deadline from async_ai_credit_settlement
                where state = 'QUEUED' and deadline <= ? and debit_id <= ?
                """;
        String order = " order by deadline, debit_id limit ?";
        var mapper = (org.springframework.jdbc.core.RowMapper<RecoveryCandidate>) (row, index) ->
                new RecoveryCandidate(row.getLong(1), row.getObject(2, LocalDateTime.class));
        var cursor = sweep.cursor();
        if (cursor == null) {
            return jdbc.query(prefix + order, mapper, sweep.cutoff(), sweep.maxDebitId(), RECOVERY_BATCH);
        }
        return jdbc.query(prefix + " and (deadline, debit_id) > (?, ?)" + order, mapper,
                sweep.cutoff(), sweep.maxDebitId(), cursor.deadline(), cursor.debitId(), RECOVERY_BATCH);
    }

    private LockedSettlement lock(long debitId) {
        // Select only a scalar before taking the owner lock, so the settlement is read fresh under the lock.
        var ownerIds = entityManager.createQuery("""
                select s.debit.userId from AsyncAiCreditSettlement s where s.debitId = :id
                """, Long.class).setParameter("id", debitId).getResultList();
        if (ownerIds.isEmpty()) {
            return null;
        }
        return users.findByIdForUpdate(ownerIds.get(0))
                .flatMap(owner -> java.util.Optional.ofNullable(entityManager.find(AsyncAiCreditSettlement.class, debitId))
                        .map(settlement -> new LockedSettlement(settlement, owner)))
                .orElse(null);
    }

    private boolean reverse(LockedSettlement locked) {
        var settlement = locked.settlement();
        if (settlement.state != QUEUED && settlement.state != RUNNING) {
            return false;
        }
        if (hasDurableResult(locked)) {
            log.error("AI debit {} already has a usable result without a terminal settlement", settlement.debitId);
            return false;
        }
        var owner = locked.owner();
        var effectiveTime = access.now();
        boolean pro = access.isPro(owner, effectiveTime);
        var window = usage.period(owner, effectiveTime, pro);
        settlement.monthlyRestored = settlement.debit.getMonthlyCredits() > 0
                && (settlement.allowancePlan == PlanType.PRO) == pro
                && window.start().equals(settlement.allowanceStart)
                && !effectiveTime.isBefore(settlement.allowanceStart)
                && effectiveTime.isBefore(settlement.allowanceEnd);
        int purchased = settlement.debit.getPurchasedCredits();
        if (purchased > 0) {
            Integer balance = owner.getPurchasedAiCreditsBalance();
            owner.setPurchasedAiCreditsBalance(Math.addExact(balance == null ? 0 : balance, purchased));
        }
        settlement.state = REVERSED;
        settlement.settledAt = now();
        String message = purchased > 0 || settlement.monthlyRestored
                ? "AI generation failed. Eligible credits were returned."
                : "AI generation failed. The original recurring allowance has expired.";
        // The table is selected only by the persisted enum. Ownership is checked even if the result was deleted.
        jdbc.update("update " + settlement.jobKind.table
                        + " set status = 'FAILED', error_message = ? where id = ? and user_id = ? and status in ('PENDING', 'PROCESSING')" + settlement.jobKind.resourceFilter(),
                message, settlement.resourceId, owner.getId());
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                usage.invalidateUsageCache(owner.getId());
            }
        });
        return true;
    }

    private boolean hasDurableResult(LockedSettlement locked) {
        var settlement = locked.settlement();
        var kind = settlement.jobKind;
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from " + kind.table
                        + " where id = ? and user_id = ? and status = 'COMPLETED'"
                        + " and nullif(trim(" + kind.usableOutputColumn() + "), '') is not null"
                        + kind.resourceFilter() + ")",
                Boolean.class, settlement.resourceId, locked.owner().getId()));
    }

    private static boolean matches(AsyncAiCreditSettlement settlement, JobKind kind, long resourceId) {
        return settlement.jobKind == kind && settlement.resourceId == resourceId;
    }

    private LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    private record RecoveryCandidate(long debitId, LocalDateTime deadline) {}

    private record RecoverySweep(LocalDateTime cutoff, long maxDebitId, RecoveryCandidate cursor) {}

    private record LockedSettlement(AsyncAiCreditSettlement settlement, User owner) {}
}
