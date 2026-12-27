package com.tradepilot.repository;

import com.tradepilot.entity.AiTradeReview;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface AiTradeReviewRepository extends JpaRepository<AiTradeReview, Long> {

    Optional<AiTradeReview> findByUserIdAndTradeIdAndReviewVersionAndReviewHash(
            Long userId,
            Long tradeId,
            String reviewVersion,
            String reviewHash
    );

    // A failed attempt can share the review ID. Only one successful publication
    // by this owner is usable. AsyncAiCreditService.complete writes UTC after flush.
    @Query(value = """
            select s.settled_at
            from async_ai_credit_settlement s
            join ai_credit_usage u on u.id = s.debit_id
            where u.user_id = :owner and u.request_id = :review and u.feature = 'AI_TRADE_REVIEW'
              and s.resource_id = :review and s.job_kind = 'TRADE_REVIEW'
              and s.state = 'SUCCEEDED'
            limit 2
            """, nativeQuery = true)
    List<java.time.LocalDateTime> successfulCompletions(@Param("owner") Long owner, @Param("review") Long review);

    Optional<AiTradeReview> findByIdAndUserId(Long id, Long userId);

    Optional<AiTradeReview> findTopByUserIdAndTradeIdAndStatusOrderByCreatedAtDesc(
            Long userId,
            Long tradeId,
            String status
    );

    List<AiTradeReview> findByUserIdAndAccountIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            Long userId,
            Long accountId,
            Instant start,
            Instant end
    );

    List<AiTradeReview> findByUserIdAndCreatedAtBetweenOrderByCreatedAtDesc(
            Long userId,
            Instant start,
            Instant end
    );

    long countByStatus(String status);

    long countByUserId(Long userId);

    @Query("""
            select r.userId, count(r)
            from AiTradeReview r
            where r.userId in :userIds
            group by r.userId
            """)
    List<Object[]> countByUserIds(@Param("userIds") List<Long> userIds);

    List<AiTradeReview> findByUserId(Long userId);

    @Query("""
            select r from AiTradeReview r
            where r.status = 'COMPLETED'
              and r.tradeId is not null
            order by r.createdAt desc
            """)
    List<AiTradeReview> findCompletedReviewedTrades(Pageable pageable);

    long countByUserIdAndTradeIdIn(Long userId, List<Long> tradeIds);

    long deleteByUserIdAndTradeIdIn(Long userId, List<Long> tradeIds);

    void deleteByUserId(Long userId);
}
