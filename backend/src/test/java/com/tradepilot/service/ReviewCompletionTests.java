package com.tradepilot.service;

import com.tradepilot.entity.AiTradeReview;
import com.tradepilot.repository.AiTradeReviewRepository;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class ReviewCompletionTests {
    private final AiTradeReviewRepository repository = mock(AiTradeReviewRepository.class);
    private final AiTradeReviewService service = new AiTradeReviewService(null, repository, null, null,
            null, null, null, null, null, null);
    private final AiTradeReview review = AiTradeReview.builder().id(42L).userId(7L)
            .status("COMPLETED").createdAt(Instant.parse("2026-03-02T23:55:00Z")).build();
    private final LocalDateTime success = LocalDateTime.parse("2026-03-03T00:10:00");

    @Test void onlyOneProvenCompletionCanDateAReusedRecord() {
        when(repository.successfulCompletions(7L, 42L)).thenReturn(List.of())
                .thenReturn(List.of(success, success)).thenReturn(List.of(success.minusDays(1)))
                .thenThrow(new DataAccessResourceFailureException("offline")).thenReturn(List.of(success));
        for (int i = 0; i < 4; i++) assertThat(service.completionTime(review)).isNull();
        assertThat(service.completionTime(review)).isEqualTo(Instant.parse("2026-03-03T00:10:00Z"));
    }

    @Test void unfinishedAttemptsHaveNoSuccessfulTime() {
        for (String state : List.of("PENDING", "FAILED")) {
            review.setStatus(state);
            assertThat(service.completionTime(review)).isNull();
        }
        verifyNoInteractions(repository);
    }
}
