package com.tradepilot.billing;

import com.tradepilot.entity.User;
import jakarta.persistence.EntityManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongPredicate;

import static com.tradepilot.billing.AsyncAiCreditSettlement.State.*;

final class AsyncAiCreditRecovery {
    private static final Logger log = LoggerFactory.getLogger(AsyncAiCreditRecovery.class);
    private static final int RECOVERY_BATCH = 50;

    private final EntityManager entityManager;
    private final JdbcTemplate jdbc;
    private final FeatureAccessService access;
    private final TransactionTemplate settlementTransaction;
    private final Function<Long, Optional<User>> lockOwner;
    private final BiConsumer<User, Integer> restoreBalance;
    private final Consumer<Long> afterCommit;
    private RecoverySweep recoverySweep;

    AsyncAiCreditRecovery(EntityManager entityManager, JdbcTemplate jdbc, FeatureAccessService access,
                          TransactionTemplate settlementTransaction, Function<Long, Optional<User>> lockOwner,
                          BiConsumer<User, Integer> restoreBalance, Consumer<Long> afterCommit) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.access = access;
        this.settlementTransaction = settlementTransaction;
        this.lockOwner = lockOwner;
        this.restoreBalance = restoreBalance;
        this.afterCommit = afterCommit;
    }

    LockedSettlement lock(long debitId) {
        // Select only a scalar before taking the owner lock, so the settlement is read fresh under the lock.
        var ownerIds = entityManager.createQuery("""
                select s.debit.userId from AsyncAiCreditSettlement s where s.debitId = :id
                """, Long.class).setParameter("id", debitId).getResultList();
        if (ownerIds.isEmpty()) {
            return null;
        }
        return lockOwner.apply(ownerIds.get(0))
                .flatMap(owner -> java.util.Optional.ofNullable(entityManager.find(AsyncAiCreditSettlement.class, debitId))
                        .map(settlement -> new LockedSettlement(settlement, owner)))
                .orElse(null);
    }

    int recoverExpired() {
        int recovered = 0;
        for (var candidate : nextRecoveryBatch()) {
            long debitId = candidate.debitId();
            try {
                if (Boolean.TRUE.equals(settlementTransaction.execute(status -> {
                    jdbc.execute("set local lock_timeout = '1s'");
                    var locked = lock(debitId);
                    return locked != null && !locked.settlement().deadline.isAfter(now()) && reverse(locked);
                }))) {
                    recovered++;
                }
            } catch (RuntimeException ex) {
                log.error("AI credit recovery failed for debit {}", debitId, ex);
            }
        }
        return recovered;
    }

    static int recoverSweep(JdbcTemplate jdbc, Runnable requireOwner, LongPredicate reverse) {
        var cutoff = jdbc.queryForObject("select transaction_timestamp() at time zone 'UTC'", LocalDateTime.class);
        var sweep = openSweep(jdbc, cutoff);
        int recovered = 0;
        while (true) {
            requireOwner.run();
            var batch = recoveryBatch(jdbc, sweep);
            if (batch.isEmpty()) {
                return recovered;
            }
            for (var candidate : batch) {
                if (reverse.test(candidate.debitId())) {
                    recovered++;
                }
            }
            sweep = new RecoverySweep(sweep.cutoff(), sweep.maxDebitId(), batch.get(batch.size() - 1));
        }
    }

    private synchronized List<RecoveryCandidate> nextRecoveryBatch() {
        if (recoverySweep == null) {
            recoverySweep = openSweep(jdbc, now());
        }
        var batch = recoveryBatch(jdbc, recoverySweep);
        if (batch.isEmpty() && recoverySweep.cursor() != null) {
            recoverySweep = openSweep(jdbc, now());
            batch = recoveryBatch(jdbc, recoverySweep);
        }
        if (!batch.isEmpty()) {
            recoverySweep = new RecoverySweep(recoverySweep.cutoff(), recoverySweep.maxDebitId(), batch.get(batch.size() - 1));
        } else {
            recoverySweep = null;
        }
        return batch;
    }

    private static RecoverySweep openSweep(JdbcTemplate jdbc, LocalDateTime cutoff) {
        // The ID ceiling also excludes new rows with backdated or equal deadlines.
        // A sweep can only visit a finite set of existing debits before retrying its prefix.
        long ceiling = jdbc.queryForObject("select coalesce(max(debit_id), 0) from async_ai_credit_settlement", Long.class);
        return new RecoverySweep(cutoff, ceiling, null);
    }

    private static List<RecoveryCandidate> recoveryBatch(JdbcTemplate jdbc, RecoverySweep sweep) {
        String prefix = """
                select debit_id, deadline from async_ai_credit_settlement
                where state in ('QUEUED', 'RUNNING') and deadline <= ? and debit_id <= ?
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

    boolean reverse(LockedSettlement locked) {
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
        var window = UsageLimitService.period(owner, effectiveTime, pro);
        settlement.monthlyRestored = settlement.debit.getMonthlyCredits() > 0
                && (settlement.allowancePlan == PlanType.PRO) == pro
                && window.start().equals(settlement.allowanceStart)
                && !effectiveTime.isBefore(settlement.allowanceStart)
                && effectiveTime.isBefore(settlement.allowanceEnd);
        int purchased = settlement.debit.getPurchasedCredits();
        if (purchased > 0) {
            Integer balance = owner.getPurchasedAiCreditsBalance();
            restoreBalance.accept(owner, Math.addExact(balance == null ? 0 : balance, purchased));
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
                afterCommit.accept(owner.getId());
            }
        });
        return true;
    }

    boolean hasDurableResult(LockedSettlement locked) {
        var settlement = locked.settlement();
        var kind = settlement.jobKind;
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists(select 1 from " + kind.table
                        + " where id = ? and user_id = ? and status = 'COMPLETED'"
                        + " and nullif(trim(" + kind.usableOutputColumn() + "), '') is not null"
                        + kind.resourceFilter() + ")",
                Boolean.class, settlement.resourceId, locked.owner().getId()));
    }

    private LocalDateTime now() {
        return LocalDateTime.now(ZoneOffset.UTC);
    }

    private record RecoveryCandidate(long debitId, LocalDateTime deadline) {}

    private record RecoverySweep(LocalDateTime cutoff, long maxDebitId, RecoveryCandidate cursor) {}

    record LockedSettlement(AsyncAiCreditSettlement settlement, User owner) {}
}
