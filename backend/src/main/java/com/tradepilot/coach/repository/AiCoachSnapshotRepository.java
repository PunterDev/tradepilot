package com.tradepilot.coach.repository;

import com.tradepilot.coach.entity.AiCoachSnapshot;
import com.tradepilot.coach.entity.CoachSnapshotStatus;
import com.tradepilot.coach.entity.CoachSnapshotType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

public interface AiCoachSnapshotRepository extends JpaRepository<AiCoachSnapshot, Long> {

    Optional<AiCoachSnapshot> findTopByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartAndPeriodEndOrderByCreatedAtDesc(
            Long userId,
            Long accountId,
            CoachSnapshotType snapshotType,
            LocalDate periodStart,
            LocalDate periodEnd
    );

    Optional<AiCoachSnapshot> findTopByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartAndPeriodEndAndStatusOrderByCreatedAtDesc(
            Long userId,
            Long accountId,
            CoachSnapshotType snapshotType,
            LocalDate periodStart,
            LocalDate periodEnd,
            CoachSnapshotStatus status
    );

    List<AiCoachSnapshot> findTop20ByUserIdAndAccountIdAndSnapshotTypeOrderByPeriodStartDesc(
            Long userId,
            Long accountId,
            CoachSnapshotType snapshotType
    );

    List<AiCoachSnapshot> findByUserIdAndAccountIdAndPeriodStartGreaterThanEqualOrderByPeriodStartDesc(
            Long userId,
            Long accountId,
            LocalDate periodStart
    );

    List<AiCoachSnapshot> findByUserIdAndPeriodStartGreaterThanEqualOrderByPeriodStartDesc(
            Long userId,
            LocalDate periodStart
    );

    List<AiCoachSnapshot> findByUserId(Long userId);

    long countByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartLessThanEqualAndPeriodEndGreaterThanEqual(
            Long userId,
            Long accountId,
            CoachSnapshotType snapshotType,
            LocalDate endDate,
            LocalDate startDate
    );

    long deleteByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartLessThanEqualAndPeriodEndGreaterThanEqual(
            Long userId,
            Long accountId,
            CoachSnapshotType snapshotType,
            LocalDate endDate,
            LocalDate startDate
    );

    // Each paid Coach attempt has its own snapshot. A failed status alone cannot confirm a refund.
    @Query(value = """
            select count(*) = 1 and count(case when s.state = 'REVERSED' and s.settled_at is not null
                and d.user_id = :userId and d.request_id = s.resource_id
                and (d.monthly_credits = 0 or s.monthly_restored) then 1 end) = 1
            from async_ai_credit_settlement s join ai_credit_usage d on d.id = s.debit_id
            where s.job_kind = :kind and s.resource_id = :snapshotId
            """, nativeQuery = true)
    boolean fullyReversed(Long userId, String kind, Long snapshotId);

    void deleteByUserId(Long userId);
}
