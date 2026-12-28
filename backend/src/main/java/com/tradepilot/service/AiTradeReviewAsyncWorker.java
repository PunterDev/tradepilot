package com.tradepilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.dto.ai.AiTradeReviewRequest;
import com.tradepilot.dto.ai.AiTradeReviewResponse;
import com.tradepilot.entity.AiTradeReview;
import com.tradepilot.ai.memory.service.TradeMemoryIndexPublisher;
import com.tradepilot.repository.AiTradeReviewRepository;
import org.springframework.scheduling.annotation.Async;
import com.tradepilot.billing.AsyncAiCreditService;
import com.tradepilot.billing.AsyncAiCreditService.JobKind;
import org.springframework.util.StringUtils;
import org.springframework.stereotype.Service;
import java.util.List;

@Service
public class AiTradeReviewAsyncWorker {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiTradeReviewAsyncWorker.class);
    private static final String REVIEW_VERSION = "trade-review-v1";
    private final AsyncAiCreditService asyncCredits;
    private final AiTradeReviewRepository aiTradeReviewRepository;
    private final AiTradeReviewGeneratorService generatorService;
    private final ObjectMapper objectMapper;
    private final TradeMemoryIndexPublisher tradeMemoryIndexPublisher;

    // Dispatch runs after creation cleanup, including CallerRuns. Claim and settlement
    // own their transactions. Even NOT_SUPPORTED would open a synchronization scope
    // that can retain a repository connection during inline post-settlement indexing.
    @Async("aiTaskExecutor")
    public void generateAsync(long debitId, Long reviewId, AiTradeReviewRequest request, String reviewHash) {
        if (!asyncCredits.claim(debitId, JobKind.TRADE_REVIEW, reviewId)) {
            return;
        }
        AiTradeReview review;
        try {
            review = aiTradeReviewRepository.findById(reviewId).orElseThrow();
            AiTradeReviewResponse response = generatorService.generateAsyncReview(request, review.getUserId());
            if (response == null || !StringUtils.hasText(response.getSummary())) {
                throw new IllegalStateException("AI review returned no usable summary");
            }
            fillReviewEntity(review, request, response, reviewHash);
            review.setStatus("COMPLETED");
            review.setErrorMessage(null);
            if (!asyncCredits.complete(debitId, JobKind.TRADE_REVIEW, reviewId,
                    () -> aiTradeReviewRepository.save(review))) {
                return;
            }
        } catch (Exception ex) {
            log.error("Async AI trade review failed. reviewId={}", reviewId, ex);
            asyncCredits.fail(debitId, JobKind.TRADE_REVIEW, reviewId);
            return;
        }
        tradeMemoryIndexPublisher.requestIndexAfterCommit(review.getUserId(), review.getTradeId());
    }

    private void fillReviewEntity(AiTradeReview review, AiTradeReviewRequest request, AiTradeReviewResponse response, String reviewHash) throws Exception {
        var trade = request.getTrade();
        review.setTradeId(request.getTradeId());
        review.setReviewVersion(REVIEW_VERSION);
        review.setReviewHash(reviewHash);
        review.setSymbol(trade != null ? trade.getSymbol() : null);
        review.setPnl(trade != null ? trade.getPnl() : null);
        review.setGrade(response.getGrade());
        review.setSummary(response.getSummary());
        review.setMistakesJson(objectMapper.writeValueAsString(response.getMistakes() == null ? List.of() : response.getMistakes()));
        review.setStrengthsJson(objectMapper.writeValueAsString(response.getStrengths() == null ? List.of() : response.getStrengths()));
        review.setImprovementPlanJson(objectMapper.writeValueAsString(response.getImprovementPlan() == null ? List.of() : response.getImprovementPlan()));
        review.setTagsJson(objectMapper.writeValueAsString(response.getTags() == null ? List.of() : response.getTags()));
    }

    @java.lang.SuppressWarnings("all")
    public AiTradeReviewAsyncWorker(AsyncAiCreditService asyncCredits, final AiTradeReviewRepository aiTradeReviewRepository, final AiTradeReviewGeneratorService generatorService, final ObjectMapper objectMapper, final TradeMemoryIndexPublisher tradeMemoryIndexPublisher) {
        this.asyncCredits = asyncCredits;
        this.aiTradeReviewRepository = aiTradeReviewRepository;
        this.generatorService = generatorService;
        this.objectMapper = objectMapper;
        this.tradeMemoryIndexPublisher = tradeMemoryIndexPublisher;
    }
}
