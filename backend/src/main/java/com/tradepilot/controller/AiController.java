package com.tradepilot.controller;

import com.tradepilot.dto.ai.AiTradeReviewJobResponse;
import com.tradepilot.dto.ai.AiTradeReviewRequest;
import com.tradepilot.dto.ai.AiTradeReviewResponse;
import com.tradepilot.entity.User;
import com.tradepilot.featureusage.FeatureKey;
import com.tradepilot.featureusage.FeatureUsageAction;
import com.tradepilot.featureusage.FeatureUsageEventType;
import com.tradepilot.featureusage.FeatureUsageService;
import com.tradepilot.service.AiTradeReviewService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/ai")
public class AiController {
    @org.springframework.beans.factory.annotation.Autowired
    private com.tradepilot.billing.PaidGeneration paid;

    private final AiTradeReviewService aiTradeReviewService;
    private final FeatureUsageService featureUsageService;

    @PostMapping("/trade-review")
    public AiTradeReviewResponse reviewTrade(@AuthenticationPrincipal User user, @RequestBody AiTradeReviewRequest request) {
        featureUsageService.track(user, FeatureKey.ACTIVATION, FeatureUsageAction.FIRST_INSIGHT_GENERATION_STARTED, FeatureUsageEventType.AI_GENERATION, null, "TRADE", request.getTradeId() == null ? null : request.getTradeId().toString(), "trade_review", null);
        AiTradeReviewResponse response = paid.sync(user, "trade", request,
                () -> aiTradeReviewService.reviewTrade(user, request));
        featureUsageService.track(user, FeatureKey.AI_REVIEW);
        return response;
    }

    @PostMapping("/trade-review/async")
    public AiTradeReviewJobResponse startAsyncTradeReview(@AuthenticationPrincipal User user, @RequestBody AiTradeReviewRequest request) {
        featureUsageService.track(user, FeatureKey.ACTIVATION, FeatureUsageAction.FIRST_INSIGHT_GENERATION_STARTED, FeatureUsageEventType.AI_GENERATION, null, "TRADE", request.getTradeId() == null ? null : request.getTradeId().toString(), "trade_review_async", null);
        AiTradeReviewJobResponse response = paid.admit(user, "trade-async", request,
                () -> aiTradeReviewService.startAsyncReview(user, request));
        featureUsageService.track(user, FeatureKey.AI_REVIEW);
        return response;
    }

    @GetMapping("/trade-review/status/{reviewId}")
    public AiTradeReviewJobResponse getTradeReviewStatus(@AuthenticationPrincipal User user, @PathVariable Long reviewId) {
        return aiTradeReviewService.getReviewStatus(user, reviewId);
    }

    @java.lang.SuppressWarnings("all")
    public AiController(final AiTradeReviewService aiTradeReviewService, final FeatureUsageService featureUsageService) {
        this.aiTradeReviewService = aiTradeReviewService;
        this.featureUsageService = featureUsageService;
    }
}
