package com.tradepilot.playbook.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.billing.Feature;
import com.tradepilot.billing.FeatureAccessService;
import com.tradepilot.billing.UsageLimitService;
import com.tradepilot.entity.User;
import com.tradepilot.exception.ResourceNotFoundException;
import com.tradepilot.playbook.dto.*;
import com.tradepilot.playbook.entity.PlaybookAnalysisSnapshot;
import com.tradepilot.playbook.entity.PlaybookChecklistItem;
import com.tradepilot.playbook.entity.PlaybookSetup;
import com.tradepilot.playbook.entity.TradePlaybookAssignment;
import com.tradepilot.playbook.enums.PlaybookStatusRecommendation;
import com.tradepilot.playbook.exception.PlaybookAiReviewIneligibleException;
import com.tradepilot.playbook.repository.PlaybookAnalysisSnapshotRepository;
import com.tradepilot.playbook.repository.PlaybookChecklistItemRepository;
import com.tradepilot.playbook.repository.PlaybookSetupRepository;
import com.tradepilot.playbook.repository.TradePlaybookAssignmentRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

@Service
public class PlaybookAnalysisService {
    private final FeatureAccessService featureAccessService;
    private final UsageLimitService usageLimitService;
    private final PlaybookSetupRepository setupRepository;
    private final PlaybookChecklistItemRepository checklistRepository;
    private final TradePlaybookAssignmentRepository assignmentRepository;
    private final PlaybookAnalysisSnapshotRepository snapshotRepository;
    private final PlaybookMetricsService metricsService;
    private final PlaybookHealthScoreService healthScoreService;
    private final PlaybookBehaviorComparisonService behaviorComparisonService;
    private final PlaybookEligibilityService eligibilityService;
    private final PlaybookHashService hashService;
    private final ObjectMapper objectMapper;

    public PlaybookAnalysisService(FeatureAccessService featureAccessService, UsageLimitService usageLimitService, PlaybookSetupRepository setupRepository, PlaybookChecklistItemRepository checklistRepository, TradePlaybookAssignmentRepository assignmentRepository, PlaybookAnalysisSnapshotRepository snapshotRepository, PlaybookMetricsService metricsService, PlaybookHealthScoreService healthScoreService, PlaybookBehaviorComparisonService behaviorComparisonService, PlaybookEligibilityService eligibilityService, PlaybookHashService hashService, ObjectMapper objectMapper) {
        this.featureAccessService = featureAccessService;
        this.usageLimitService = usageLimitService;
        this.setupRepository = setupRepository;
        this.checklistRepository = checklistRepository;
        this.assignmentRepository = assignmentRepository;
        this.snapshotRepository = snapshotRepository;
        this.metricsService = metricsService;
        this.healthScoreService = healthScoreService;
        this.behaviorComparisonService = behaviorComparisonService;
        this.eligibilityService = eligibilityService;
        this.hashService = hashService;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public PlaybookAnalysisResponse getAnalysis(User user, Long setupId) {
        featureAccessService.requireFeature(user, Feature.PLAYBOOK);
        PlaybookSetup setup = setup(user, setupId);
        return build(user, setup, false);
    }

    @Transactional
    public PlaybookAnalysisResponse regenerate(User user, Long setupId) {
        featureAccessService.requireFeature(user, Feature.PLAYBOOK);
        PlaybookSetup setup = setup(user, setupId);
        List<PlaybookChecklistItem> items = checklistRepository.findBySetup_IdOrderByChecklistTypeAscDisplayOrderAscIdAsc(setupId);
        List<TradePlaybookAssignment> assignments = assignmentRepository.findBySetup_IdOrderByTrade_TradeDateDescTrade_EntryTimeDescIdDesc(setupId);
        PlaybookEligibilityResponse eligibility = eligibilityService.evaluate(setup, items, assignments);
        if (!eligibility.aiReviewEligible()) {
            throw new PlaybookAiReviewIneligibleException(
                    "Link and review at least " + eligibility.aiReviewMinimumTrades() + " trades before generating an AI performance review.",
                    eligibility.aiReviewMinimumTrades(),
                    eligibility.reviewedTradeCount()
            );
        }
        // This path previously sold a hard-coded fallback as a generated report.
        throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                "Paid review is unavailable. Your saved playbook is unchanged.");
    }

    public PlaybookAnalysisResponse build(User user, PlaybookSetup setup, boolean includeAiReview) {
        List<PlaybookChecklistItem> items = checklistRepository.findBySetup_IdOrderByChecklistTypeAscDisplayOrderAscIdAsc(setup.getId());
        List<TradePlaybookAssignment> assignments = assignmentRepository.findBySetup_IdOrderByTrade_TradeDateDescTrade_EntryTimeDescIdDesc(setup.getId());
        PlaybookMetricsResponse metrics = metricsService.calculate(assignments);
        PlaybookHealthScoreResponse health = healthScoreService.score(setup, items, assignments, metrics);
        List<PlaybookBehaviorComparisonResponse> comparisons = behaviorComparisonService.compare(items, assignments);
        PlaybookEligibilityResponse eligibility = eligibilityService.evaluate(setup, items, assignments);
        String hash = hashService.hash(setup, items, assignments);
        Optional<PlaybookAnalysisSnapshot> cached = snapshotRepository.findBySetup_IdAndUser_Id(setup.getId(), user.getId());
        PlaybookAiReviewResponse aiReview = cached.map(this::readReview).orElse(null);
        boolean stale = cached.isPresent() && !hash.equals(cached.get().getDataHash()) && cached.get().getAiReviewJson() != null;
        if (!stale && (cached.isEmpty() || !hash.equals(cached.get().getDataHash()))) {
            saveSnapshot(user, setup, new PlaybookAnalysisResponse(setup.getId(), metrics, health, comparisons, null, false, stale, 0, hash, LocalDateTime.now(), eligibility), null);
        }
        return new PlaybookAnalysisResponse(setup.getId(), metrics, health, comparisons, aiReview, cached.isPresent() && !stale, stale, 0, hash, cached.map(PlaybookAnalysisSnapshot::getGeneratedAt).orElse(LocalDateTime.now()), eligibility);
    }

    private void saveSnapshot(User user, PlaybookSetup setup, PlaybookAnalysisResponse analysis, PlaybookAiReviewResponse review) {
        PlaybookAnalysisSnapshot snapshot = snapshotRepository.findBySetup_IdAndUser_Id(setup.getId(), user.getId()).orElseGet(PlaybookAnalysisSnapshot::new);
        snapshot.setUser(user);
        snapshot.setAccountId(setup.getAccount() == null ? null : setup.getAccount().getId());
        snapshot.setSetup(setup);
        snapshot.setMetricsJson(write(analysis.metrics()));
        snapshot.setBehaviorComparisonJson(write(analysis.behaviorComparisons()));
        snapshot.setHealthScore(analysis.healthScore().score());
        snapshot.setHealthScoreConfidence(com.tradepilot.playbook.enums.PlaybookConfidence.valueOf(analysis.healthScore().confidence()));
        if (review != null) snapshot.setAiReviewJson(write(review));
        snapshot.setPromptVersion(PlaybookHashService.PROMPT_VERSION);
        snapshot.setCalculationVersion(PlaybookHashService.CALCULATION_VERSION);
        snapshot.setDataHash(analysis.dataHash());
        snapshot.setGeneratedAt(LocalDateTime.now());
        snapshotRepository.save(snapshot);
    }

    private String write(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize playbook analysis.", ex);
        }
    }

    private PlaybookAiReviewResponse readReview(PlaybookAnalysisSnapshot snapshot) {
        if (snapshot.getAiReviewJson() == null) return null;
        try {
            return objectMapper.readValue(snapshot.getAiReviewJson(), PlaybookAiReviewResponse.class);
        } catch (Exception ex) {
            return null;
        }
    }

    private PlaybookSetup setup(User user, Long setupId) {
        return setupRepository.findByIdAndUser_Id(setupId, user.getId()).orElseThrow(() -> new ResourceNotFoundException("Playbook setup not found"));
    }
}
