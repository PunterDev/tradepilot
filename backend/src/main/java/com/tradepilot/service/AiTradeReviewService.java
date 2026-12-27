package com.tradepilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.billing.AsyncAiCreditService;
import com.tradepilot.billing.AsyncAiCreditService.JobKind;
import com.tradepilot.billing.AiCreditLimitExceededException;
import com.tradepilot.billing.FeatureAccessException;
import com.tradepilot.billing.UsageLimitService;
import com.tradepilot.billing.UsageType;
import com.tradepilot.ai.memory.service.TradeMemoryIndexPublisher;
import com.tradepilot.ai.strategy.StrategyContext;
import com.tradepilot.ai.strategy.StrategyContextService;
import com.tradepilot.dto.ai.AiTradeReviewJobResponse;
import com.tradepilot.dto.ai.AiTradeReviewRequest;
import com.tradepilot.dto.ai.AiTradeReviewResponse;
import com.tradepilot.entity.AiTradeReview;
import com.tradepilot.entity.Trade;
import com.tradepilot.entity.User;
import com.tradepilot.exception.ResourceNotFoundException;
import com.tradepilot.observability.ObservabilityService;
import com.tradepilot.repository.AiTradeReviewRepository;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import com.tradepilot.dto.ai.TradeSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class AiTradeReviewService {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiTradeReviewService.class);
    private static final String REVIEW_VERSION = "trade-review-v1";
    private final ObjectMapper objectMapper;
    private final AiTradeReviewRepository aiTradeReviewRepository;
    private final AiTradeReviewGeneratorService generatorService;
    private final AiTradeReviewAsyncWorker asyncWorker;
    private final TradeService tradeService;
    private final UsageLimitService usageLimitService;
    private final AsyncAiCreditService asyncCredits;
    private final ObservabilityService observabilityService;
    private final TradeMemoryIndexPublisher tradeMemoryIndexPublisher;
    private final StrategyContextService strategyContextService;

    public AiTradeReviewResponse reviewTrade(User user, AiTradeReviewRequest request) {
        Long userId = requireUserId(user);
        Trade ownedTrade = resolveOwnedTrade(user, request.getTradeId());
        request.setTrade(TradeSnapshot.fromSaved(ownedTrade));
        applyStrategyContext(userId, request, ownedTrade);
        Instant start = Instant.now();
        Long tradeId = request.getTradeId();
        String reviewHash = buildReviewHash(request);
        log.info("AI trade review requested. tradeId={}, symbol={}", tradeId, request.getTrade() != null ? request.getTrade().getSymbol() : null);
        if (tradeId != null) {
            var existingReview = aiTradeReviewRepository.findByUserIdAndTradeIdAndReviewVersionAndReviewHash(userId, tradeId, REVIEW_VERSION, reviewHash);
            if (existingReview.isPresent()) {
                observabilityService.recordCacheEvent("AI Reviews", true);
                long elapsedMs = Duration.between(start, Instant.now()).toMillis();
                log.info("AI trade review cache hit. tradeId={}, reviewVersion={}, reviewHash={}, elapsedMs={}", tradeId, REVIEW_VERSION, reviewHash, elapsedMs);
                if (!"COMPLETED".equals(existingReview.get().getStatus())) {
                    throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                            "Check the existing review status before retrying.");
                }
                return toResponse(existingReview.get());
            }
            log.info("AI trade review cache miss. tradeId={}, reviewVersion={}, reviewHash={}", tradeId, REVIEW_VERSION, reviewHash);
            observabilityService.recordCacheEvent("AI Reviews", false);
        }
        try {
            usageLimitService.enforceAiUsage(user, UsageType.AI_TRADE_REVIEW);
            AiTradeReviewResponse aiResponse = generatorService.generateFreshReview(request, userId);
            AiTradeReview savedReview = saveReview(userId, ownedTrade, request, aiResponse, reviewHash);
            tradeMemoryIndexPublisher.requestIndexAfterCommit(userId, savedReview.getTradeId());
            usageLimitService.recordAiUsage(user, UsageType.AI_TRADE_REVIEW, tradeId);
            long elapsedMs = Duration.between(start, Instant.now()).toMillis();
            log.info("AI trade review completed. tradeId={}, grade={}, elapsedMs={}", tradeId, aiResponse.getGrade(), elapsedMs);
            return aiResponse;
        } catch (Exception e) {
            if (e instanceof RuntimeException runtimeException && (runtimeException instanceof FeatureAccessException || runtimeException instanceof AiCreditLimitExceededException)) {
                throw runtimeException;
            }
            long elapsedMs = Duration.between(start, Instant.now()).toMillis();
            log.error("AI trade review failed. tradeId={}, elapsedMs={}", tradeId, elapsedMs, e);
            throw com.tradepilot.billing.UsableAnalysis.failure();
        }
    }

    public AiTradeReviewJobResponse startAsyncReview(User user, AiTradeReviewRequest request) {
        return asyncCredits.create(creation -> createReview(user, request, creation));
    }

    private AiTradeReviewJobResponse createReview(User user, AiTradeReviewRequest request, AsyncAiCreditService.Creation creation) {
        Long userId = requireUserId(user);
        Trade ownedTrade = resolveOwnedTrade(user, request.getTradeId());
        request.setTrade(TradeSnapshot.fromSaved(ownedTrade));
        applyStrategyContext(userId, request, ownedTrade);
        Long tradeId = request.getTradeId();
        String reviewHash = buildReviewHash(request);
        asyncCredits.lockOwner(userId);
        var existingReview = aiTradeReviewRepository.findByUserIdAndTradeIdAndReviewVersionAndReviewHash(
                userId, tradeId, REVIEW_VERSION, reviewHash);
        if (existingReview.isPresent() && !"FAILED".equals(existingReview.get().getStatus())) {
            return toJobResponse(existingReview.get(), "Existing AI review found.");
        }
        usageLimitService.enforceAiUsage(user, UsageType.AI_TRADE_REVIEW);
        var trade = request.getTrade();
        AiTradeReview pendingReview = existingReview.orElseGet(() -> AiTradeReview.builder()
                .userId(userId).tradeId(tradeId).accountId(ownedTrade.getAccount() == null ? null : ownedTrade.getAccount().getId())
                .reviewVersion(REVIEW_VERSION).reviewHash(reviewHash).symbol(trade.getSymbol()).pnl(trade.getPnl())
                .createdAt(Instant.now()).build());
        pendingReview.setStatus("PENDING");
        pendingReview.setErrorMessage(null);
        AiTradeReview saved = aiTradeReviewRepository.save(pendingReview);
        creation.reserve(user, JobKind.TRADE_REVIEW, saved.getId(),
                debitId -> asyncWorker.generateAsync(debitId, saved.getId(), request, reviewHash));
        return AiTradeReviewJobResponse.builder().reviewId(saved.getId()).tradeId(tradeId).status("PENDING").message("AI review generation started.").build();
    }

    private AiTradeReviewJobResponse toJobResponse(AiTradeReview review, String message) {
        return AiTradeReviewJobResponse.builder().reviewId(review.getId()).tradeId(review.getTradeId()).status(review.getStatus()).review("COMPLETED".equals(review.getStatus()) ? toResponse(review) : null).message(message).build();
    }

    public AiTradeReviewJobResponse getReviewStatus(User user, Long reviewId) {
        Long userId = requireUserId(user);
        AiTradeReview review = aiTradeReviewRepository.findByIdAndUserId(reviewId, userId).orElseThrow(() -> new ResourceNotFoundException("AI review not found"));
        return AiTradeReviewJobResponse.builder().reviewId(review.getId()).tradeId(review.getTradeId()).status(review.getStatus()).review("COMPLETED".equals(review.getStatus()) ? toResponse(review) : null).message(review.getErrorMessage()).build();
    }

    public AiTradeReviewResponse getLatestCompletedReviewForTrade(User user, Long tradeId) {
        Long userId = requireUserId(user);
        Trade trade = tradeService.getOwnedTrade(user, tradeId);
        return aiTradeReviewRepository.findTopByUserIdAndTradeIdAndStatusOrderByCreatedAtDesc(userId, tradeId, "COMPLETED")
                .map(saved -> {
                    var result = toResponse(saved);
                    result.setRecordedResultChanged(saved.getPnl() != null && trade.getPnlAmount() != null &&
                            Double.compare(saved.getPnl(), trade.getPnlAmount().doubleValue()) != 0);
                    return result;
                }).orElse(null);
    }

    public void fillReviewEntity(AiTradeReview review, AiTradeReviewRequest request, AiTradeReviewResponse response, String reviewHash) throws Exception {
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

    private AiTradeReview saveReview(Long userId, Trade ownedTrade, AiTradeReviewRequest request, AiTradeReviewResponse response, String reviewHash) {
        try {
            AiTradeReview review = AiTradeReview.builder().userId(userId).accountId(ownedTrade == null || ownedTrade.getAccount() == null ? null : ownedTrade.getAccount().getId()).status("COMPLETED").createdAt(Instant.now()).build();
            fillReviewEntity(review, request, response, reviewHash);
            AiTradeReview saved = aiTradeReviewRepository.save(review);
            log.info("AI trade review saved. tradeId={}, grade={}", request.getTradeId(), response.getGrade());
            return saved;
        } catch (Exception e) {
            log.error("Failed to save AI trade review. tradeId={}", request.getTradeId(), e);
            throw com.tradepilot.billing.UsableAnalysis.failure();
        }
    }

    private AiTradeReviewResponse toResponse(AiTradeReview review) {
        try {
            var result = AiTradeReviewResponse.builder().grade(review.getGrade()).summary(review.getSummary()).mistakes(objectMapper.readValue(safeJsonArray(review.getMistakesJson()), objectMapper.getTypeFactory().constructCollectionType(List.class, String.class))).strengths(objectMapper.readValue(safeJsonArray(review.getStrengthsJson()), objectMapper.getTypeFactory().constructCollectionType(List.class, String.class))).improvementPlan(objectMapper.readValue(safeJsonArray(review.getImprovementPlanJson()), objectMapper.getTypeFactory().constructCollectionType(List.class, String.class))).tags(objectMapper.readValue(safeJsonArray(review.getTagsJson()), objectMapper.getTypeFactory().constructCollectionType(List.class, String.class))).build();
            result.setSavedAt(completionTime(review));
            return result;
        } catch (Exception e) {
            log.error("Failed to parse saved AI trade review. reviewId={}, tradeId={}", review.getId(), review.getTradeId(), e);
            throw new IllegalStateException("Saved review cannot be read");
        }
    }

    Instant completionTime(AiTradeReview review) {
        if (!"COMPLETED".equals(review.getStatus()) || review.getId() == null || review.getUserId() == null) {
            return null;
        }
        try {
            var times = aiTradeReviewRepository.successfulCompletions(review.getUserId(), review.getId());
            if (times.size() != 1 || times.get(0) == null) return null;
            Instant completed = times.get(0).toInstant(java.time.ZoneOffset.UTC);
            return review.getCreatedAt() != null && completed.isBefore(review.getCreatedAt()) ? null : completed;
        } catch (org.springframework.dao.DataAccessException unavailable) {
            log.warn("Trade review completion time unavailable for review {}", review.getId());
            return null;
        }
    }

    private String safeJsonArray(String json) {
        return json == null || json.isBlank() ? "[]" : json;
    }

    private Long requireUserId(User user) {
        if (user == null || user.getId() == null) {
            throw new ResourceNotFoundException("User not found");
        }
        return user.getId();
    }

    private Trade resolveOwnedTrade(User user, Long tradeId) {
        if (tradeId == null) {
            throw new IllegalArgumentException("tradeId is required for AI Trade Review.");
        }
        Trade trade = tradeService.getOwnedTrade(user, tradeId);
        validateReviewableTrade(trade);
        return trade;
    }

    private void applyStrategyContext(Long userId, AiTradeReviewRequest request, Trade trade) {
        if (request == null) {
            return;
        }
        StrategyContext context = strategyContextService.resolve(userId, trade, request.getJournalText());
        request.setStrategyContext(context);
    }

    private void validateReviewableTrade(Trade trade) {
        if (trade == null) {
            throw new ResourceNotFoundException("Trade not found");
        }
        if (trade.getSymbol() == null || trade.getSymbol().isBlank() || trade.getTradeDate() == null || trade.getPnlAmount() == null) {
            log.info("AI skipped for Trade Review: insufficient trade data. tradeId={}, symbol={}, tradeDate={}, pnlPresent={}", trade.getId(), trade.getSymbol(), trade.getTradeDate(), trade.getPnlAmount() != null);
            throw new IllegalArgumentException("Trade has insufficient data for AI review.");
        }
    }

    private String buildReviewHash(AiTradeReviewRequest request) {
        try {
            Map<String, Object> hashInput = new HashMap<>();
            hashInput.put("trade", request.getTrade());
            hashInput.put("journalText", request.getJournalText() == null ? "" : request.getJournalText());
            hashInput.put("reviewVersion", REVIEW_VERSION);
            String raw = objectMapper.writeValueAsString(hashInput);
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            log.error("Failed to build AI review hash. tradeId={}", request.getTradeId(), e);
            return "hash-error";
        }
    }

    @java.lang.SuppressWarnings("all")
    public AiTradeReviewService(final ObjectMapper objectMapper, final AiTradeReviewRepository aiTradeReviewRepository, final AiTradeReviewGeneratorService generatorService, final AiTradeReviewAsyncWorker asyncWorker, final TradeService tradeService, final UsageLimitService usageLimitService, AsyncAiCreditService asyncCredits, final ObservabilityService observabilityService, final TradeMemoryIndexPublisher tradeMemoryIndexPublisher, final StrategyContextService strategyContextService) {
        this.objectMapper = objectMapper;
        this.aiTradeReviewRepository = aiTradeReviewRepository;
        this.generatorService = generatorService;
        this.asyncWorker = asyncWorker;
        this.tradeService = tradeService;
        this.usageLimitService = usageLimitService;
        this.asyncCredits = asyncCredits;
        this.observabilityService = observabilityService;
        this.tradeMemoryIndexPublisher = tradeMemoryIndexPublisher;
        this.strategyContextService = strategyContextService;
    }
}
