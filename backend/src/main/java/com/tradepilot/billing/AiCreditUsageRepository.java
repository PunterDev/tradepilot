package com.tradepilot.billing;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;

public interface AiCreditUsageRepository extends JpaRepository<AiCreditUsage, Long> {
    @Query("""
            select coalesce(sum(coalesce(u.monthlyCredits, u.credits)), 0)
            from AiCreditUsage u
            where u.userId = :userId and u.createdAt >= :start and u.createdAt < :end
              and not exists (select 1 from AsyncAiCreditSettlement s
                  where s.debitId = u.id and s.monthlyRestored = true and s.allowanceStart = :start and s.allowancePlan = :plan)
            """)
    long sumCreditsByUserBetween(
            @Param("userId") Long userId,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end,
            @Param("plan") PlanType plan
    );

    @Query("""
            select coalesce(sum(coalesce(u.monthlyCredits, u.credits)), 0)
            from AiCreditUsage u
            where u.userId = :userId and u.feature = :feature and u.createdAt >= :start and u.createdAt < :end
              and not exists (select 1 from AsyncAiCreditSettlement s
                  where s.debitId = u.id and s.monthlyRestored = true and s.allowanceStart = :start and s.allowancePlan = :plan)
            """)
    long sumCreditsByUserAndFeatureBetween(
            @Param("userId") Long userId,
            @Param("feature") Feature feature,
            @Param("start") LocalDateTime start,
            @Param("end") LocalDateTime end,
            @Param("plan") PlanType plan
    );

    java.util.Optional<AiCreditUsage> findFirstByUserIdAndMetadataStartingWith(Long userId, String prefix);

    void deleteByUserId(Long userId);
}
