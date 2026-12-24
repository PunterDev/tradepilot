package com.tradepilot.coach.service;

import com.tradepilot.activation.UserFeaturePreviewService;
import com.tradepilot.coach.dto.CoachAiResponse;
import com.tradepilot.coach.dto.CoachDeterministicSummary;
import com.tradepilot.coach.entity.AiCoachSnapshot;
import com.tradepilot.coach.entity.CoachSnapshotStatus;
import com.tradepilot.coach.repository.AiCoachSnapshotRepository;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.leakdetector.dto.LeakResultDto;
import com.tradepilot.leakdetector.repository.AiLeakDetectorSnapshotRepository;
import org.springframework.scheduling.annotation.Async;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import com.tradepilot.billing.AsyncAiCreditService;
import com.tradepilot.billing.AsyncAiCreditService.JobKind;
import org.springframework.util.StringUtils;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

@Service
public class AiCoachAsyncWorker {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AiCoachAsyncWorker.class);
    private final AsyncAiCreditService asyncCredits;
    private final AiCoachSnapshotRepository repository;
    private final CoachAnalyticsAggregator analyticsAggregator;
    private final CoachAiGeneratorService aiGeneratorService;
    private final CoachHashService hashService;
    private final CoachOutputConsistencyService consistencyService;
    private final UserFeaturePreviewService previewService;
    private final AiLeakDetectorSnapshotRepository leakSnapshotRepository;
    private final ObjectMapper objectMapper;

    @Async("aiTaskExecutor")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void generateAsync(Long snapshotId) {
        AiCoachSnapshot snapshot = repository.findById(snapshotId).orElseThrow(() -> new IllegalArgumentException("Coach snapshot not found: " + snapshotId));
        try {
            log.info("AI Coach generation started. snapshotId={}, type={}, accountId={}", snapshot.getId(), snapshot.getSnapshotType(), snapshot.getAccountId());
            snapshot.setStatus(CoachSnapshotStatus.PROCESSING);
            repository.save(snapshot);
            fillSnapshot(snapshot, false);
            snapshot.setStatus(CoachSnapshotStatus.COMPLETED);
            snapshot.setErrorMessage(null);
            repository.save(snapshot);
            previewService.consumeReservedWeeklyCoachPreview(snapshot.getUserId(), snapshot.getId());
            log.info("AI Coach generation completed. snapshotId={}", snapshot.getId());
        } catch (Exception e) {
            log.error("AI Coach generation failed. snapshotId={}", snapshotId, e);
            snapshot.setStatus(CoachSnapshotStatus.FAILED);
            snapshot.setErrorMessage(e.getMessage());
            repository.save(snapshot);
            previewService.releaseReservedWeeklyCoachPreview(snapshot.getUserId(), snapshot.getId());
            return;
        }
        // A preview bookkeeping error must not rewrite an already-published result or a later refresh.
        previewService.consumeReservedWeeklyCoachPreview(snapshot.getUserId(), snapshot.getId());
        log.info("AI Coach generation completed. snapshotId={}", snapshotId);
    }

    @Async("aiTaskExecutor")
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void generatePaidAsync(long debitId, JobKind kind, Long snapshotId) {
        if (!asyncCredits.claim(debitId, kind, snapshotId)) {
            return;
        }
        try {
            var snapshot = repository.findById(snapshotId).orElseThrow();
            fillSnapshot(snapshot, true);
            snapshot.setStatus(CoachSnapshotStatus.COMPLETED);
            snapshot.setErrorMessage(null);
            asyncCredits.complete(debitId, kind, snapshotId, () -> repository.save(snapshot));
        } catch (Exception ex) {
            log.error("Paid AI Coach generation failed. snapshotId={}", snapshotId, ex);
            asyncCredits.fail(debitId, kind, snapshotId);
        }
    }

    private void fillSnapshot(AiCoachSnapshot snapshot, boolean paid) throws Exception {
        CoachDeterministicSummary summary = analyticsAggregator.aggregate(snapshot.getUserId(), snapshot.getAccountId(), snapshot.getSnapshotType(), snapshot.getPeriodStart(), snapshot.getPeriodEnd());
        String reviewHash = hashService.hash(summary);
        CoachAiResponse aiResponse = aiGeneratorService.generate(snapshot.getSnapshotType(), summary, snapshot.getUserId(), topQualifiedBehavioralLeak(snapshot.getUserId(), snapshot.getAccountId()).orElse(null));
        aiResponse = consistencyService.enforce(snapshot.getSnapshotType(), summary, aiResponse, snapshot.getUserId(), snapshot.getAccountId(), snapshot.getPeriodStart());
        if (paid && (aiResponse == null || !StringUtils.hasText(aiResponse.getHeadline()))) {
            throw new IllegalStateException("AI Coach returned no usable headline");
        }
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
        snapshot.setDeterministicSummaryJson(hashService.toJson(summary));
        snapshot.setAiResponseJson(hashService.toJson(aiResponse));
        snapshot.setReviewHash(reviewHash + ":" + snapshot.getId());
    }

    private Optional<LeakResultDto> topQualifiedBehavioralLeak(Long userId, Long accountId) {
        return leakSnapshotRepository.findTopByUserIdAndAccountIdOrderByUpdatedAtDesc(userId, accountId).flatMap(snapshot -> {
            try {
                List<LeakResultDto> leaks = objectMapper.readValue(snapshot.getResultJson(), new TypeReference<>() {});
                return leaks.stream()
                        .filter(leak -> leak.getBehavioralFinding() != null && leak.getBehavioralFinding().qualified())
                        .max(Comparator.comparing(leak -> leak.getBehavioralFinding().evidenceStrength().ordinal()));
            } catch (Exception ignored) {
                return Optional.empty();
            }
        });
    }

    @java.lang.SuppressWarnings("all")
    public AiCoachAsyncWorker(AsyncAiCreditService asyncCredits, final AiCoachSnapshotRepository repository, final CoachAnalyticsAggregator analyticsAggregator, final CoachAiGeneratorService aiGeneratorService, final CoachHashService hashService, final CoachOutputConsistencyService consistencyService, final UserFeaturePreviewService previewService, final AiLeakDetectorSnapshotRepository leakSnapshotRepository, final ObjectMapper objectMapper) {
        this.asyncCredits = asyncCredits;
        this.repository = repository;
        this.analyticsAggregator = analyticsAggregator;
        this.aiGeneratorService = aiGeneratorService;
        this.hashService = hashService;
        this.consistencyService = consistencyService;
        this.previewService = previewService;
        this.leakSnapshotRepository = leakSnapshotRepository;
        this.objectMapper = objectMapper;
    }
}
