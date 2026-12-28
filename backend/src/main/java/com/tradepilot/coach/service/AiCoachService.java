package com.tradepilot.coach.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.billing.AsyncAiCreditService;
import com.tradepilot.billing.AsyncAiCreditService.JobKind;
import com.tradepilot.activation.UserFeaturePreview;
import com.tradepilot.activation.UserFeaturePreviewService;
import com.tradepilot.billing.Feature;
import com.tradepilot.billing.FeatureAccessService;
import com.tradepilot.billing.UsageLimitService;
import com.tradepilot.billing.UsageType;
import com.tradepilot.coach.dto.CoachGenerateRequest;
import com.tradepilot.coach.dto.CoachDeterministicSummary;
import com.tradepilot.coach.dto.CoachSnapshotDto;
import com.tradepilot.coach.entity.AiCoachSnapshot;
import com.tradepilot.coach.entity.CoachSnapshotStatus;
import com.tradepilot.coach.entity.CoachSnapshotType;
import com.tradepilot.coach.repository.AiCoachSnapshotRepository;
import com.tradepilot.entity.User;
import com.tradepilot.exception.ResourceNotFoundException;
import com.tradepilot.featureusage.FeatureKey;
import com.tradepilot.featureusage.FeatureUsageAction;
import com.tradepilot.featureusage.FeatureUsageEventType;
import com.tradepilot.featureusage.FeatureUsageService;
import com.tradepilot.leakdetector.dto.LeakResultDto;
import com.tradepilot.leakdetector.dto.LeakType;
import com.tradepilot.leakdetector.repository.AiLeakDetectorSnapshotRepository;
import com.tradepilot.observability.ObservabilityService;
import com.tradepilot.service.TradingAccountService;
import org.springframework.stereotype.Service;
import java.text.DecimalFormat;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

@Service
public class AiCoachService {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiCoachService.class);
    private static final DecimalFormat MONEY_FORMAT = new DecimalFormat("#,##0.00");
    private final AiCoachSnapshotRepository repository;
    private final CoachSnapshotMapper mapper;
    private final AiCoachAsyncWorker asyncWorker;
    private final TradingAccountService tradingAccountService;
    private final UsageLimitService usageLimitService;
    private final AsyncAiCreditService asyncCredits;
    private final FeatureAccessService featureAccessService;
    private final ObservabilityService observabilityService;
    private final AiLeakDetectorSnapshotRepository leakDetectorSnapshotRepository;
    private final ObjectMapper objectMapper;
    private final CoachAnalyticsAggregator analyticsAggregator;
    private final CoachHashService hashService;
    private final UserFeaturePreviewService previewService;
    private final FeatureUsageService featureUsageService;

    public CoachSnapshotDto getDailyCoach(User user, Long accountId, LocalDate date) {
        return asyncCredits.create(creation -> {
            Long userId = requireUserId(user);
            featureAccessService.requireFeature(user, Feature.DAILY_COACH);
            asyncCredits.lockOwner(userId);
            validateOwnedAccount(user, accountId);
            CoachSnapshotDto snapshot = findOrCreateCachedSnapshot(user, userId, accountId, CoachSnapshotType.DAILY, date, date, false, false, null, creation, true);
            return enrichWithTopLeak(snapshot, userId, accountId);
        });
    }

    public CoachSnapshotDto getWeeklyCoach(User user, Long accountId, LocalDate weekStart) {
        return asyncCredits.create(creation -> {
            Long userId = requireUserId(user);
            featureAccessService.requireFeature(user, Feature.WEEKLY_COACH);
            asyncCredits.lockOwner(userId);
            validateOwnedAccount(user, accountId);
            LocalDate weekEnd = weekStart.plusDays(6);
            CoachSnapshotDto snapshot = findOrCreateCachedSnapshot(user, userId, accountId, CoachSnapshotType.WEEKLY, weekStart, weekEnd, false, false, null, creation, true);
            return enrichWithTopLeak(snapshot, userId, accountId);
        });
    }

    public CoachSnapshotDto generateDailyCoach(User user, CoachGenerateRequest request) {
        return asyncCredits.create(creation -> {
            Long userId = requireUserId(user);
            featureAccessService.requireFeature(user, Feature.DAILY_COACH);
            asyncCredits.lockOwner(userId);
            validateOwnedAccount(user, request.getAccountId());
            LocalDate date = request.getPeriodStart();
            CoachSnapshotDto snapshot = findOrCreateCachedSnapshot(user, userId, request.getAccountId(), CoachSnapshotType.DAILY, date, date, Boolean.TRUE.equals(request.getForceRefresh()), creation);
            return enrichWithTopLeak(snapshot, userId, request.getAccountId());
        });
    }

    public CoachSnapshotDto generateWeeklyCoach(User user, CoachGenerateRequest request) {
        return asyncCredits.create(creation -> {
            Long userId = requireUserId(user);
            featureAccessService.requireFeature(user, Feature.WEEKLY_COACH);
            asyncCredits.lockOwner(userId);
            validateOwnedAccount(user, request.getAccountId());
            LocalDate weekStart = request.getPeriodStart();
            LocalDate weekEnd = request.getPeriodEnd() != null ? request.getPeriodEnd() : weekStart.plusDays(6);
            CoachSnapshotDto snapshot = findOrCreateCachedSnapshot(user, userId, request.getAccountId(), CoachSnapshotType.WEEKLY, weekStart, weekEnd, Boolean.TRUE.equals(request.getForceRefresh()), false, null, creation);
            return enrichWithTopLeak(snapshot, userId, request.getAccountId());
        });
    }

    public CoachSnapshotDto generateWeeklyCoachPreview(User user, CoachGenerateRequest request) {
        return asyncCredits.create(creation -> {
            Long userId = requireUserId(user);
            asyncCredits.lockOwner(userId);
            validateOwnedAccount(user, request.getAccountId());
            LocalDate weekStart = request.getPeriodStart();
            LocalDate weekEnd = request.getPeriodEnd() != null ? request.getPeriodEnd() : weekStart.plusDays(6);
            UserFeaturePreview preview = previewService.reserveWeeklyCoachPreview(user);
            try {
                CoachSnapshotDto snapshot = findOrCreateCachedSnapshot(user, userId, request.getAccountId(), CoachSnapshotType.WEEKLY, weekStart, weekEnd, Boolean.TRUE.equals(request.getForceRefresh()), true, preview.getId(), creation);
                return snapshot;
            } catch (RuntimeException ex) {
                previewService.releasePreview(preview.getId());
                throw ex;
            }
        });
    }

    private CoachSnapshotDto findOrCreateCachedSnapshot(User user, Long userId, Long accountId, CoachSnapshotType type, LocalDate periodStart, LocalDate periodEnd, boolean forceRefresh, AsyncAiCreditService.Creation creation) {
        return findOrCreateCachedSnapshot(user, userId, accountId, type, periodStart, periodEnd, forceRefresh, false, null, creation);
    }

    private CoachSnapshotDto findOrCreateCachedSnapshot(User user, Long userId, Long accountId, CoachSnapshotType type, LocalDate periodStart, LocalDate periodEnd, boolean forceRefresh, boolean previewMode, Long previewId, AsyncAiCreditService.Creation creation) {
        return findOrCreateCachedSnapshot(user, userId, accountId, type, periodStart, periodEnd, forceRefresh, previewMode, previewId, creation, false);
    }

    private CoachSnapshotDto findOrCreateCachedSnapshot(User user, Long userId, Long accountId, CoachSnapshotType type,
            LocalDate periodStart, LocalDate periodEnd, boolean forceRefresh, boolean previewMode, Long previewId,
            AsyncAiCreditService.Creation creation, boolean viewing) {
        Long normalizedAccountId = accountId == null ? 0L : accountId;
        AiCoachSnapshot existing = repository.findTopByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartAndPeriodEndOrderByCreatedAtDesc(userId, normalizedAccountId, type, periodStart, periodEnd).orElse(null);
        if (existing != null && (existing.getStatus() == CoachSnapshotStatus.PROCESSING
                || existing.getStatus() == CoachSnapshotStatus.PENDING)) {
            observabilityService.recordCacheEvent(type == CoachSnapshotType.DAILY ? "Daily Coach" : "Weekly Coach", true);
            releaseUnusedPreview(previewMode, previewId);
            return mapper.toDto(existing);
        }
        var inputs = analyticsAggregator.inputs(userId, normalizedAccountId, periodStart, periodEnd);
        CoachDeterministicSummary summary = analyticsAggregator.summarize(inputs, type, periodStart, false);
        if (viewing && existing != null && existing.getStatus() == CoachSnapshotStatus.FAILED) {
            var saved = repository.findTopByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartAndPeriodEndAndStatusOrderByCreatedAtDesc(
                    userId, normalizedAccountId, type, periodStart, periodEnd, CoachSnapshotStatus.COMPLETED);
            var result = saved.map(s -> mapper.currentView(s, summary, hashService.toJson(summary))).orElseGet(() -> mapper.toDto(existing));
            result.setStatus(CoachSnapshotStatus.FAILED);
            var kind = type == CoachSnapshotType.DAILY ? JobKind.DAILY_COACH : JobKind.WEEKLY_COACH;
            String notice = repository.fullyReversed(userId, kind.name(), existing.getId())
                    ? "The latest attempt failed. Your credits were restored. Please try again."
                    : "The latest attempt failed. Check your credit balance before retrying.";
            result.setErrorMessage(saved.isPresent() ? notice + " Showing your earlier report." : notice);
            return result;
        }
        if (!forceRefresh && existing != null && existing.getStatus() == CoachSnapshotStatus.COMPLETED
                && existing.getAiResponseJson() != null && !existing.getAiResponseJson().isBlank()) {
            // A read of a paid result never authorizes regeneration, even after a trade edit.
            boolean hit = viewing || hashService.hash(summary).equals(existing.getReviewHash())
                    || (hashService.hash(summary) + ":" + existing.getId()).equals(existing.getReviewHash());
            if (!hit && hashService.isPriorFormat(existing.getDeterministicSummaryJson())) {
                var previous = analyticsAggregator.summarize(inputs, type, periodStart, true);
                hit = hashService.matchesPrior(previous, existing.getDeterministicSummaryJson(), existing.getReviewHash());
            }
            if (!hit && existing.getDeterministicSummaryJson() != null) {
                var previous = analyticsAggregator.previousSummary(inputs, type, periodStart);
                hit = hashService.hash(previous).equals(existing.getReviewHash())
                        && hashService.toJson(previous).equals(existing.getDeterministicSummaryJson());
            }
            if (hit) {
                observabilityService.recordCacheEvent(type == CoachSnapshotType.DAILY ? "Daily Coach" : "Weekly Coach", true);
                releaseUnusedPreview(previewMode, previewId);
                // Use current numbers for the response only. Never rewrite historical paid content.
                return mapper.currentView(existing, summary, hashService.toJson(summary));
            }
        }
        if (viewing || (summary.getTotalTrades() != null && summary.getTotalTrades() == 0)) {
            releaseUnusedPreview(previewMode, previewId);
            return mapper.toDto(deterministicView(userId, normalizedAccountId, type, periodStart, periodEnd, summary));
        }
        observabilityService.recordCacheEvent(type == CoachSnapshotType.DAILY ? "Daily Coach" : "Weekly Coach", false);
        UsageType usageType = type == CoachSnapshotType.DAILY ? UsageType.DAILY_COACH : UsageType.WEEKLY_COACH;
        if (!previewMode) {
            var previous = repository.findTopByUserIdAndAccountIdAndSnapshotTypeAndPeriodStartAndPeriodEndAndStatusOrderByCreatedAtDesc(
                    userId, normalizedAccountId, type, periodStart, periodEnd, CoachSnapshotStatus.COMPLETED);
            com.tradepilot.billing.PaidGeneration.requirePrevious(previous.filter(s -> s.getAiResponseJson() != null
                    && !s.getAiResponseJson().isBlank()).map(AiCoachSnapshot::getId).orElse(null));
            usageLimitService.enforceAiUsage(user, usageType);
        }
        // Each attempt owns its job. A failure must not destroy the previous report.
        AiCoachSnapshot snapshot = AiCoachSnapshot.builder().userId(userId).accountId(normalizedAccountId).snapshotType(type).periodStart(periodStart).periodEnd(periodEnd).status(CoachSnapshotStatus.PENDING).build();
        AiCoachSnapshot saved = repository.save(snapshot);
        queueCoachGeneration(user, saved, usageType, previewMode, previewId, creation);
        return mapper.toDto(saved);
    }

    public List<CoachSnapshotDto> getSnapshots(User user, Long accountId, CoachSnapshotType type) {
        Long userId = requireUserId(user);
        featureAccessService.requireFeature(user, type == CoachSnapshotType.DAILY ? Feature.DAILY_COACH : Feature.WEEKLY_COACH);
        validateOwnedAccount(user, accountId);
        return repository.findTop20ByUserIdAndAccountIdAndSnapshotTypeOrderByPeriodStartDesc(userId, accountId, type).stream().map(mapper::toDto).toList();
    }

    private void queueCoachGeneration(User user, AiCoachSnapshot saved, UsageType usageType, boolean previewMode, Long previewId, AsyncAiCreditService.Creation creation) {
        if (previewMode) {
            previewService.attachReservedResource(previewId, saved.getId());
            featureUsageService.track(user, FeatureKey.ACTIVATION, FeatureUsageAction.PRO_PREVIEW_GENERATION_STARTED, FeatureUsageEventType.AI_GENERATION, saved.getAccountId(), "AI_COACH_SNAPSHOT", saved.getId().toString(), "coach_preview", "{\"feature\":\"WEEKLY_COACH\"}");
            creation.dispatchPreview(() -> asyncWorker.generateAsync(saved.getId()));
        } else {
            var kind = usageType == UsageType.DAILY_COACH ? JobKind.DAILY_COACH : JobKind.WEEKLY_COACH;
            creation.reserve(user, kind, saved.getId(),
                    debitId -> asyncWorker.generatePaidAsync(debitId, kind, saved.getId()));
        }
    }

    private void releaseUnusedPreview(boolean previewMode, Long previewId) {
        if (previewMode && previewId != null) {
            previewService.releasePreview(previewId);
        }
    }

    private AiCoachSnapshot deterministicView(Long userId, Long accountId, CoachSnapshotType type, LocalDate periodStart, LocalDate periodEnd, CoachDeterministicSummary summary) {
        AiCoachSnapshot snapshot = new AiCoachSnapshot();
        snapshot.setUserId(userId);
        snapshot.setAccountId(accountId);
        snapshot.setSnapshotType(type);
        snapshot.setPeriodStart(periodStart);
        snapshot.setPeriodEnd(periodEnd);
        snapshot.setStatus(CoachSnapshotStatus.COMPLETED);
        snapshot.setErrorMessage(null);
        applySummary(snapshot, summary);
        snapshot.setAiResponseJson(null);
        snapshot.setDeterministicSummaryJson(hashService.toJson(summary));
        snapshot.setReviewHash(hashService.hash(summary));
        return snapshot;
    }

    private void applySummary(AiCoachSnapshot snapshot, CoachDeterministicSummary summary) {
        snapshot.setTotalTrades(summary.getTotalTrades());
        snapshot.setNetPnl(summary.getNetPnl());
        snapshot.setWinRate(summary.getWinRate());
        // The numeric(8,2) projection cannot hold every ratio. Keep the full value in summary JSON.
        var factor = summary.getProfitFactor();
        snapshot.setProfitFactor(factor != null && factor.precision() <= 8 ? factor : null);
        snapshot.setBestSetup(summary.getBestSetup());
        snapshot.setWorstSetup(summary.getWorstSetup());
        snapshot.setBestSession(summary.getBestSession());
        snapshot.setWorstSession(summary.getWorstSession());
        snapshot.setBiggestMistake(summary.getBiggestMistake());
    }

    private Long requireUserId(User user) {
        if (user == null || user.getId() == null) {
            throw new ResourceNotFoundException("User not found");
        }
        return user.getId();
    }

    private CoachSnapshotDto enrichWithTopLeak(CoachSnapshotDto dto, Long userId, Long accountId) {
        topLeak(userId, accountId).ifPresent(leak -> {
            dto.setTopLeakToWatch(leak);
            boolean appliesToday = historicalPatternAppliesToPeriod(dto, leak);
            dto.setHistoricalPatternAppliesToday(appliesToday);
            dto.setHistoricalPatternToWatch(historicalPatternMessage(leak, appliesToday));
        });
        return dto;
    }

    private boolean historicalPatternAppliesToPeriod(CoachSnapshotDto dto, LeakResultDto leak) {
        if (dto.getSnapshotType() != CoachSnapshotType.DAILY || leak.getLeakType() == null) {
            return true;
        }
        if (leak.getLeakType() == LeakType.LONG_SHORT_BIAS) {
            String title = leak.getTitle() == null ? "" : leak.getTitle().toUpperCase();
            if (title.contains("SHORT")) {
                return dto.getShortTradeCount() != null && dto.getShortTradeCount() > 0;
            }
            if (title.contains("LONG")) {
                return dto.getLongTradeCount() != null && dto.getLongTradeCount() > 0;
            }
        }
        return true;
    }

    private String historicalPatternMessage(LeakResultDto leak, boolean appliesToday) {
        if (leak.getBehavioralFinding() != null) {
            var finding = leak.getBehavioralFinding();
            if (!finding.qualified()) {
                return "Account-level pattern: Not enough evidence yet to treat this as a confirmed behavioral leak.";
            }
            String observed = leak.getTitle() + " was observed " + finding.occurrenceCount() + " times across " + finding.tradeSampleSize() + " analyzed trades.";
            if (!finding.counterfactual().supported() || finding.counterfactual().netHistoricalImpact().signum() < 0) {
                return "Account-level pattern: " + observed + " The tested counterfactual would not have improved historical results in the analyzed sample.";
            }
            return "Account-level pattern: " + observed;
        }
        String summary = leak.getSummary() == null || leak.getSummary().isBlank() ? leak.getTitle() : leak.getSummary();
        String pattern = accountLevelPatternSummary(leak, summary);
        if (appliesToday) {
            return "Account-level pattern: " + pattern;
        }
        return "Account-level pattern: " + pattern + " This did not apply today.";
    }

    private String accountLevelPatternSummary(LeakResultDto leak, String fallback) {
        if (leak.getLeakType() == LeakType.LONG_SHORT_BIAS && leak.getTitle() != null) {
            if (leak.getTotalPnl() == null) return "Recorded P&L is unavailable for this direction.";
            String title = leak.getTitle().toUpperCase();
            if (title.contains("SHORT")) {
                return "Recent account history shows short-side trades have underperformed by " + money(leak.getTotalPnl()) + " across " + countLabel(leak.getTradeCount()) + ".";
            }
            if (title.contains("LONG")) {
                return "Recent account history shows long-side trades have underperformed by " + money(leak.getTotalPnl()) + " across " + countLabel(leak.getTradeCount()) + ".";
            }
        }
        return fallback;
    }

    private String money(BigDecimal value) {
        BigDecimal amount = value == null ? BigDecimal.ZERO : value.setScale(2, RoundingMode.HALF_UP);
        return (amount.compareTo(BigDecimal.ZERO) < 0 ? "-$" : "$") + MONEY_FORMAT.format(amount.abs());
    }

    private String countLabel(Integer tradeCount) {
        int count = tradeCount == null ? 0 : tradeCount;
        return count + (count == 1 ? " trade" : " trades");
    }

    private Optional<LeakResultDto> topLeak(Long userId, Long accountId) {
        return leakDetectorSnapshotRepository.findTopByUserIdAndAccountIdOrderByUpdatedAtDesc(userId, accountId).flatMap(snapshot -> {
            try {
                List<LeakResultDto> leaks = objectMapper.readValue(snapshot.getResultJson(), new TypeReference<>() {
                });
                return leaks.stream()
                        .filter(leak -> leak.getBehavioralFinding() == null || leak.getBehavioralFinding().qualified())
                        .max(Comparator.comparing((LeakResultDto leak) -> leak.getSeverity() == null ? 0 : leak.getSeverity().ordinal()).thenComparing(leak -> leak.getConfidenceScore() == null ? 0 : leak.getConfidenceScore()));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }

    private void validateOwnedAccount(User user, Long accountId) {
        if (accountId == null || accountId <= 0) {
            throw new IllegalArgumentException("accountId is required");
        }
        tradingAccountService.getAccountForImport(user, accountId);
    }

    @java.lang.SuppressWarnings("all")
    public AiCoachService(final AiCoachSnapshotRepository repository, final CoachSnapshotMapper mapper, final AiCoachAsyncWorker asyncWorker, final TradingAccountService tradingAccountService, final UsageLimitService usageLimitService, AsyncAiCreditService asyncCredits, final FeatureAccessService featureAccessService, final ObservabilityService observabilityService, final AiLeakDetectorSnapshotRepository leakDetectorSnapshotRepository, final ObjectMapper objectMapper, final CoachAnalyticsAggregator analyticsAggregator, final CoachHashService hashService, final UserFeaturePreviewService previewService, final FeatureUsageService featureUsageService) {
        this.repository = repository;
        this.mapper = mapper;
        this.asyncWorker = asyncWorker;
        this.tradingAccountService = tradingAccountService;
        this.usageLimitService = usageLimitService;
        this.asyncCredits = asyncCredits;
        this.featureAccessService = featureAccessService;
        this.observabilityService = observabilityService;
        this.leakDetectorSnapshotRepository = leakDetectorSnapshotRepository;
        this.objectMapper = objectMapper;
        this.analyticsAggregator = analyticsAggregator;
        this.hashService = hashService;
        this.previewService = previewService;
        this.featureUsageService = featureUsageService;
    }
}
