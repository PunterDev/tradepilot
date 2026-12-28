package com.tradepilot.survival;

import com.tradepilot.analytics.TradeChronology;
import com.tradepilot.entity.*;
import com.tradepilot.exception.ResourceNotFoundException;
import com.tradepilot.importing.TradingSessionPolicy;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.repository.TradingAccountRepository;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.service.TradingAccountService;
import com.tradepilot.survival.dto.*;
import com.tradepilot.survival.entity.*;
import com.tradepilot.survival.repository.*;
import java.math.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;

@Service
public class AccountSurvivalService {
    private static final Logger log = LoggerFactory.getLogger(AccountSurvivalService.class);
    public static final String CALCULATION_VERSION = "account-survival-v1";
    private static final Duration RAPID_REENTRY_WINDOW = Duration.ofMinutes(10);
    private static final int DEFAULT_HISTORY_LIMIT = 20;
    private static final int MAX_HISTORY_LIMIT = 50;
    private final TradingAccountService accountService;
    private final TradingAccountRepository tradingAccountRepository;
    private final UserRepository userRepository;
    private final TradeRepository tradeRepository;
    private final AccountRiskProfileRepository profileRepository;
    private final NextSessionProtectionCommitmentRepository commitmentRepository;
    private final NextSessionProtectionEvaluationRepository evaluationRepository;
    private final NextSessionProtectionRuleResultRepository ruleResultRepository;
    private final ProtectionCommitmentEvaluator commitmentEvaluator;
    private final CrossAccountContinuationDetector crossAccountContinuationDetector;
    private final AccountSurvivalAccessService accessService;

    public AccountSurvivalService(TradingAccountService accountService, TradingAccountRepository tradingAccountRepository,
            UserRepository userRepository,
            TradeRepository tradeRepository,
            AccountRiskProfileRepository profileRepository, NextSessionProtectionCommitmentRepository commitmentRepository, NextSessionProtectionEvaluationRepository evaluationRepository, NextSessionProtectionRuleResultRepository ruleResultRepository, ProtectionCommitmentEvaluator commitmentEvaluator, CrossAccountContinuationDetector crossAccountContinuationDetector, AccountSurvivalAccessService accessService) {
        this.accountService = accountService; this.tradingAccountRepository = tradingAccountRepository; this.userRepository = userRepository;
        this.tradeRepository = tradeRepository;
        this.profileRepository = profileRepository; this.commitmentRepository = commitmentRepository; this.evaluationRepository=evaluationRepository; this.ruleResultRepository=ruleResultRepository; this.commitmentEvaluator=commitmentEvaluator; this.crossAccountContinuationDetector=crossAccountContinuationDetector; this.accessService=accessService;
    }

    @Transactional(readOnly = true)
    public AccountSurvivalAccessResponse access(User user, Long accountId) {
        accountService.getAccountForImport(user, accountId);
        return accessService.response(user);
    }

    @Transactional(readOnly = true)
    public AccountRiskProfileResponse profile(User user, Long accountId) {
        accountService.getAccountForImport(user, accountId);
        return profileRepository.findByAccount_IdAndUser(accountId, user).map(this::profileResponse).orElse(null);
    }

    @Transactional
    public AccountRiskProfileResponse saveProfile(User user, Long accountId, AccountRiskProfileRequest request) {
        TradingAccount account = accountService.getAccountForImport(user, accountId);
        validateProfile(request);
        AccountRiskProfile profile = profileRepository.findByAccount_IdAndUser(accountId, user).orElseGet(AccountRiskProfile::new);
        profile.setUser(user); profile.setAccount(account); profile.setCurrentBalance(request.currentBalance());
        profile.setFailureThreshold(request.failureThreshold()); profile.setDailyLossLimit(request.dailyLossLimit());
        profile.setPlannedRiskPerTrade(request.plannedRiskPerTrade()); profile.setPersonalMaxContracts(request.personalMaxContracts());
        profile.setFirmMaxContracts(request.firmMaxContracts()); profile.setPrimaryWindowStart(request.primaryWindowStart());
        profile.setPrimaryWindowEnd(request.primaryWindowEnd()); profile.setRenewalDate(request.renewalDate()); profile.setPayoutTarget(request.payoutTarget());
        profile.setPayoutDate(request.payoutDate()); profile.setTimezone(blankToNull(request.timezone())); profile.setAccountStage(request.accountStage());
        profile.setEffectiveDate(request.effectiveDate() == null ? LocalDate.now() : request.effectiveDate());
        return profileResponse(profileRepository.save(profile));
    }

    @Transactional(readOnly = true)
    public AccountSurvivalAssessmentResponse assessment(User user, Long accountId, LocalDate sessionDate) {
        accountService.getAccountForImport(user, accountId);
        AccountRiskProfile profile = profileRepository.findByAccount_IdAndUser(accountId, user).orElse(null);
        List<Trade> all = tradeRepository.findByUserAndAccount_IdOrderByTradeDateAscEntryTimeAscIdAsc(user, accountId);
        List<Trade> session = sessionDate == null ? List.of() : all.stream().filter(t -> sessionDate.equals(t.getTradeDate())).toList();
        List<Trade> userSession = session;
        if (sessionDate != null && accessService.decision(user).premiumAccess()) {
            userSession = tradeRepository.findByUserOrderByTradeDateAscEntryTimeAscIdAsc(user).stream()
                    .filter(t -> sessionDate.equals(t.getTradeDate())).toList();
        }
        List<String> missing = new ArrayList<>();
        if (profile == null) missing.add("Complete your account risk profile to calculate account survival.");
        BigDecimal balance = profile == null ? null : profile.getCurrentBalance();
        BigDecimal threshold = profile == null ? null : profile.getFailureThreshold();
        if (!AccountSurvivalCalculator.valid(balance)) missing.add("Current account balance is required.");
        if (threshold == null) missing.add("Failure or drawdown threshold is required.");
        BigDecimal buffer = balance != null && threshold != null ? balance.subtract(threshold) : null;
        List<BigDecimal> recentLosses = all.stream().filter(t -> pnl(t).signum() < 0).sorted(Comparator.comparing(Trade::getTradeDate).thenComparing(Trade::getEntryTime, Comparator.nullsFirst(Comparator.naturalOrder())).reversed()).limit(AccountSurvivalCalculator.RECENT_LOSS_SAMPLE_SIZE).map(t -> pnl(t).abs()).toList();
        BigDecimal typical = AccountSurvivalCalculator.medianLoss(recentLosses);
        if (typical == null) missing.add("At least " + AccountSurvivalCalculator.MIN_LOSS_EVIDENCE + " realized losses are required to estimate typical loss.");
        BigDecimal planned = profile == null ? null : profile.getPlannedRiskPerTrade();
        BigDecimal plannedPct = AccountSurvivalCalculator.percent(planned, buffer);
        BigDecimal typicalPct = AccountSurvivalCalculator.percent(typical, buffer);
        BigDecimal capacity = AccountSurvivalCalculator.lossCapacity(buffer, typical);
        Integer sustainable = sustainableSize(buffer, typical, all, profile);
        AccountSurvivalState state = buffer != null && buffer.signum() <= 0 ? AccountSurvivalState.CRITICAL
                : missing.isEmpty() ? AccountSurvivalCalculator.state(buffer, typicalPct, capacity) : AccountSurvivalState.INSUFFICIENT_DATA;
        SessionTurningPointResponse turning = sessionDate == null ? noTurningPoint("No session date was selected.") : turningPoint(session, profile, userSession, accountId);
        String threat = primaryThreat(state, turning, typicalPct, missing);
        String evidence = evidenceStrength(recentLosses.size());
        log.info("Account survival calculated. accountId={}, state={}, lossEvidence={}, turningPoint={}", accountId, state, recentLosses.size(), turning.detected());
        return new AccountSurvivalAssessmentResponse(accountId, sessionDate, state, balance, threshold, buffer, planned, typical,
                recentLosses.size(), plannedPct, typicalPct, capacity, profile == null ? null : profile.getFirmMaxContracts(),
                profile == null ? null : profile.getPersonalMaxContracts(), sustainable, threat, evidence, List.copyOf(missing),
                turning, LocalDateTime.now(), CALCULATION_VERSION);
    }

    @Transactional(readOnly = true)
    public ProtectionCommitmentResponse commitment(User user, Long accountId, LocalDate date) {
        accountService.getAccountForImport(user, accountId);
        return commitmentRepository.findByAccount_IdAndUserAndEffectiveSessionDate(accountId, user, date).map(this::commitmentResponse).orElse(null);
    }

    @Transactional
    public ProtectionCommitmentResponse saveCommitment(User user, Long accountId, ProtectionCommitmentRequest request) {
        accountService.getAccountForImport(user, accountId);
        accessService.requirePremiumMutation(user);
        if (request.effectiveSessionDate() == null) throw new IllegalArgumentException("Effective session date is required");
        validateCommitment(request);
        AccountSurvivalAssessmentResponse assessment = assessment(user, accountId, request.effectiveSessionDate());
        TradingAccount account = lockOwnedAccount(user, accountId);
        NextSessionProtectionCommitment commitment = commitmentRepository
                .findForUpdate(accountId, user, request.effectiveSessionDate())
                .orElseGet(NextSessionProtectionCommitment::new);
        if (commitment.getId() != null
                && (commitment.getAcceptedAt() != null || commitment.getStatus() != ProtectionCommitmentStatus.DRAFT)) {
            throw new ProtectionCommitmentLifecycleException(
                    "Accepted protection commitments are locked. Create a new commitment for a future session.");
        }
        commitment.setUser(user); commitment.setAccount(account); commitment.setEffectiveSessionDate(request.effectiveSessionDate());
        commitment.setMaxNormalizedExposure(request.maxNormalizedExposure()); commitment.setMaxAttempts(request.maxAttempts());
        commitment.setMaxSessionLoss(request.maxSessionLoss()); commitment.setPostLossPauseMinutes(request.postLossPauseMinutes());
        commitment.setAllowedWindowStart(request.allowedWindowStart()); commitment.setAllowedWindowEnd(request.allowedWindowEnd());
        commitment.setRequireFreshSetupConfirmation(request.requireFreshSetupConfirmation());
        commitment.setSource(commitment.getId() == null ? ProtectionCommitmentSource.SYSTEM_RECOMMENDED : ProtectionCommitmentSource.USER_MODIFIED);
        commitment.setStatus(ProtectionCommitmentStatus.DRAFT);
        if (request.maxSessionLoss() == null && assessment.typicalLoss() != null) commitment.setMaxSessionLoss(assessment.typicalLoss().multiply(BigDecimal.valueOf(2)));
        return commitmentResponse(commitmentRepository.save(commitment));
    }

    @Transactional
    public ProtectionCommitmentResponse acceptCommitment(User user, Long accountId, LocalDate date) {
        lockOwnedAccount(user, accountId);
        accessService.requirePremiumMutation(user);
        NextSessionProtectionCommitment commitment = commitmentRepository.findForUpdate(accountId, user, date)
                .orElseThrow(() -> new ResourceNotFoundException("Protection commitment not found"));
        if (commitment.getAcceptedAt() != null) {
            if (commitment.getStatus() == ProtectionCommitmentStatus.DRAFT) {
                throw new ProtectionCommitmentLifecycleException("Protection commitment lifecycle state is inconsistent.");
            }
            return commitmentResponse(commitment);
        }
        if (commitment.getStatus() != ProtectionCommitmentStatus.DRAFT) {
            throw new ProtectionCommitmentLifecycleException("Only draft protection commitments can be accepted.");
        }
        commitment.setStatus(ProtectionCommitmentStatus.ACCEPTED);
        commitment.setAcceptedAt(LocalDateTime.now().truncatedTo(ChronoUnit.MICROS));
        return commitmentResponse(commitmentRepository.save(commitment));
    }
    @Transactional
    public CommitmentEvaluationResponse evaluateCommitment(User user, Long accountId, LocalDate date) {
        return evaluateCommitment(user, accountId, date, CALCULATION_VERSION);
    }

    CommitmentEvaluationResponse evaluateCommitmentForCalculationVersion(
            User user, Long accountId, LocalDate date, String calculationVersion) {
        return evaluateCommitment(user, accountId, date, calculationVersion);
    }

    private CommitmentEvaluationResponse evaluateCommitment(
            User user, Long accountId, LocalDate date, String calculationVersion) {
        if (calculationVersion == null || calculationVersion.isBlank()) {
            throw new IllegalArgumentException("Calculation version is required.");
        }
        accountService.getAccountForImport(user, accountId);
        accessService.requirePremiumMutation(user);
        NextSessionProtectionCommitment c = commitmentRepository.findForEvaluation(accountId, user, date)
                .orElseThrow(() -> new ResourceNotFoundException("Protection commitment not found"));
        if (c.getStatus() == ProtectionCommitmentStatus.DRAFT || c.getAcceptedAt() == null) {
            throw new ProtectionCommitmentLifecycleException("Accept the commitment before evaluating it.");
        }
        List<Trade> all = tradeRepository.findByUserAndAccount_IdOrderByTradeDateAscEntryTimeAscIdAsc(user, accountId);
        // accepted_at is persisted in the server's wall time. For a repeated DST hour,
        // use the later possible instant so uncertain ordering cannot authorize grading.
        Instant acceptedAt = c.getAcceptedAt().atZone(ZoneId.systemDefault()).withLaterOffsetAtOverlap().toInstant();
        Instant now = Instant.now();
        Map<LocalDate, List<Trade>> sessions = new TreeMap<>();
        for (Trade trade : all) {
            LocalDate sessionDate = trade.getTradeDate();
            if (sessionDate != null && sessionDate.isAfter(c.getEffectiveSessionDate())) {
                sessions.computeIfAbsent(sessionDate, ignored -> new ArrayList<>()).add(trade);
            }
        }
        CommitmentEvaluationResponse latest = null;
        for (var session : sessions.entrySet()) {
            Instant start = earliestSessionStart(session.getKey());
            if (start.isAfter(acceptedAt) && !start.isAfter(now)
                    && session.getValue().stream().allMatch(trade -> isPostAcceptanceExecution(trade, acceptedAt, now))) {
                latest = evaluateSession(user, c, session.getKey(), session.getValue(), calculationVersion);
            }
        }
        if (latest == null) {
            return new CommitmentEvaluationResponse(false, null, ProtectionCommitmentStatus.ACCEPTED, CALCULATION_VERSION,
                    List.of(), "No later eligible imported session exists yet.");
        }
        c.setStatus(latest.overallStatus());
        commitmentRepository.save(c);
        return latest;
    }

    private static Instant earliestSessionStart(LocalDate tradeDate) {
        // A broker trading-date bucket can include the previous evening's ASIA window.
        // Require the entire bucket to be prospective rather than grading a partial session.
        return tradeDate.minusDays(1).atTime(TradingSessionPolicy.ASIA_START)
                .atZone(TradingSessionPolicy.MARKET_ZONE).toInstant();
    }

    private static boolean isPostAcceptanceExecution(Trade trade, Instant acceptedAt, Instant now) {
        LocalDateTime entry = trade.getEntryTime();
        LocalDateTime exit = trade.getExitTime();
        if (entry == null || exit == null) {
            return false;
        }

        String key = trade.getExternalTradeKey();
        if (key != null && key.startsWith("TOPSTEP|")) {
            TopstepExecution execution = resolveTopstepExecution(key);
            return execution != null
                    && execution.opened().toLocalDateTime().equals(entry)
                    && execution.closed().toLocalDateTime().equals(exit)
                    && isPostAcceptanceInterval(execution.opened().toInstant(), execution.closed().toInstant(),
                            acceptedAt, now);
        }

        ZoneId sourceZone = key != null && key.startsWith("TRADOVATE_PERFORMANCE|")
                ? TradingSessionPolicy.TRADOVATE_BROKER_ZONE : TradingSessionPolicy.MARKET_ZONE;
        List<ZoneOffset> entryOffsets = sourceZone.getRules().getValidOffsets(entry);
        List<ZoneOffset> exitOffsets = sourceZone.getRules().getValidOffsets(exit);
        return entryOffsets.size() == 1 && exitOffsets.size() == 1
                && isPostAcceptanceInterval(entry.toInstant(entryOffsets.get(0)), exit.toInstant(exitOffsets.get(0)),
                        acceptedAt, now);
    }

    private static TopstepExecution resolveTopstepExecution(String key) {
        String[] fields = key.split("\\|", -1);
        TopstepExecution resolved = null;
        // The key keeps the original offsets. Account, contract and execution IDs can contain
        // pipes, so look for the direction, two offset timestamps and positive quantity together.
        // Keep room for the prefix, account ID, account, contract and at least one execution ID.
        // Resolve ambiguity from the key alone, before considering editable execution times.
        for (int direction = 4; direction + 4 < fields.length; direction++) {
            if ((!fields[direction].equals("LONG") && !fields[direction].equals("SHORT"))
                    || !fields[direction + 3].matches("[1-9][0-9]*")) {
                continue;
            }
            try {
                var candidate = new TopstepExecution(OffsetDateTime.parse(fields[direction + 1]),
                        OffsetDateTime.parse(fields[direction + 2]));
                if (resolved != null) {
                    return null;
                }
                resolved = candidate;
            } catch (DateTimeException ex) {
                // Free text may contain direction-like fields without a timestamp pair.
            }
        }
        return resolved;
    }

    private record TopstepExecution(OffsetDateTime opened, OffsetDateTime closed) {}

    private static boolean isPostAcceptanceInterval(Instant entry, Instant exit, Instant acceptedAt, Instant now) {
        return entry.isAfter(acceptedAt) && exit.isAfter(entry) && !exit.isAfter(now);
    }

    private CommitmentEvaluationResponse evaluateSession(User user, NextSessionProtectionCommitment commitment,
            LocalDate eligible, List<Trade> trades, String calculationVersion) {
        String fingerprint = fingerprint(commitment, eligible, trades, calculationVersion);
        List<NextSessionProtectionEvaluation> current = evaluationRepository
                .findByCommitment_IdAndEvaluatedSessionDateAndIsCurrentTrue(commitment.getId(), eligible);
        Optional<NextSessionProtectionEvaluation> equivalentCurrent = current.stream()
                .filter(stored -> fingerprint.equals(stored.getSourceFingerprint()))
                .findFirst();
        if (equivalentCurrent.isPresent()) {
            return evaluationResponse(equivalentCurrent.get());
        }
        ZoneId zone = evaluationZone(user, commitment.getAccount().getId());
        ProtectionCommitmentEvaluator.Evaluation evaluation = commitmentEvaluator.evaluate(commitment, trades, zone);
        current.forEach(previous -> previous.setIsCurrent(false));
        evaluationRepository.flush();
        NextSessionProtectionEvaluation stored = new NextSessionProtectionEvaluation();
        stored.setUser(user); stored.setAccount(commitment.getAccount()); stored.setCommitment(commitment); stored.setEvaluatedSessionDate(eligible);
        stored.setOverallStatus(evaluation.overallStatus()); stored.setSourceFingerprint(fingerprint); stored.setEvaluationVersion(calculationVersion);
        stored.setEvidenceCoverage(evaluation.rules().size()); stored.setIsCurrent(true); stored = evaluationRepository.saveAndFlush(stored);
        for (CommitmentEvaluationResponse.RuleResult result : evaluation.rules()) {
            NextSessionProtectionRuleResult row = new NextSessionProtectionRuleResult(); row.setEvaluation(stored); row.setRuleType(result.rule()); row.setResult(result.status());
            row.setConfiguredValue(result.configuredValue()); row.setObservedValue(result.observedValue()); row.setEvidence(result.message()); row.setEvidenceCount(trades.size()); row.setCalculationVersion(calculationVersion); ruleResultRepository.save(row);
        }
        return evaluationResponse(stored);
    }
    @Transactional(readOnly = true)
    public CommitmentEvaluationResponse currentEvaluation(User user, Long accountId, LocalDate date) {
        accountService.getAccountForImport(user, accountId);
        NextSessionProtectionCommitment commitment = commitmentRepository.findByAccount_IdAndUserAndEffectiveSessionDate(accountId, user, date)
                .orElseThrow(() -> new ResourceNotFoundException("Protection commitment not found"));
        return evaluationRepository.findTopByCommitment_IdAndIsCurrentTrueOrderByEvaluatedSessionDateDescIdDesc(commitment.getId())
                .map(this::evaluationResponse)
                .orElseGet(() -> new CommitmentEvaluationResponse(false, null, commitment.getStatus(), CALCULATION_VERSION, List.of(), "No durable evaluation exists yet."));
    }
    @Transactional(readOnly = true)
    public CommitmentEvaluationHistoryResponse evaluationHistory(User user, Long accountId, LocalDate date, Integer requestedLimit) {
        accountService.getAccountForImport(user, accountId);
        NextSessionProtectionCommitment commitment = commitmentRepository
                .findByAccount_IdAndUserAndEffectiveSessionDate(accountId, user, date)
                .orElseThrow(() -> new ResourceNotFoundException("Protection commitment not found"));
        int limit = requestedLimit == null ? DEFAULT_HISTORY_LIMIT : requestedLimit;
        if (limit <= 0 || limit > MAX_HISTORY_LIMIT) {
            throw new IllegalArgumentException("History limit must be between 1 and " + MAX_HISTORY_LIMIT + ".");
        }
        List<NextSessionProtectionEvaluation> rows = evaluationRepository
                .findByCommitment_IdOrderByIdDesc(commitment.getId(), PageRequest.of(0, limit + 1));
        boolean hasMore = rows.size() > limit;
        List<NextSessionProtectionEvaluation> selected = rows.stream().limit(limit).toList();
        Map<Long, List<NextSessionProtectionRuleResult>> rulesByEvaluation = selected.isEmpty() ? Map.of()
                : ruleResultRepository.findByEvaluation_IdInOrderByEvaluation_IdAscIdAsc(
                        selected.stream().map(NextSessionProtectionEvaluation::getId).toList()).stream()
                        .collect(java.util.stream.Collectors.groupingBy(
                                NextSessionProtectionRuleResult::getEvaluationId, LinkedHashMap::new,
                                java.util.stream.Collectors.toList()));
        List<CommitmentEvaluationHistoryResponse.Entry> history = selected.stream()
                .map(e -> new CommitmentEvaluationHistoryResponse.Entry(e.getId(), e.getEvaluatedSessionDate(),
                        e.getCreatedAt(), e.getOverallStatus(), e.getEvaluationVersion(),
                        Boolean.TRUE.equals(e.getIsCurrent()), rulesByEvaluation.getOrDefault(e.getId(), List.of()).stream()
                                .map(this::ruleResponse).toList()))
                .toList();
        return new CommitmentEvaluationHistoryResponse(accountId, commitment.getId(),
                commitment.getEffectiveSessionDate(), limit, hasMore, history);
    }
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void evaluateEligibleAfterImport(Long userId, Long accountId) {
        // The import callback crosses a transaction boundary. Reload current authority in a fresh persistence context;
        // never authorize from the User entity captured by the completed import transaction.
        User user = userRepository.findById(userId).orElse(null);
        if (user == null) {
            log.info("Account survival post-import evaluation skipped because the user no longer exists. accountId={}", accountId);
            return;
        }
        try {
            accountService.getAccountForImport(user, accountId);
        } catch (ResourceNotFoundException ex) {
            log.info("Account survival post-import evaluation skipped because ownership is no longer valid. accountId={}", accountId);
            return;
        }
        if (!accessService.decision(user).premiumAccess()) {
            log.info("Account survival post-import evaluation skipped because premium access is unavailable. accountId={}", accountId);
            return;
        }
        commitmentRepository.findByAccount_IdAndUserAndStatusNot(accountId, user, ProtectionCommitmentStatus.DRAFT).forEach(c -> {
                    try { evaluateCommitment(user, accountId, c.getEffectiveSessionDate()); }
                    catch (RuntimeException ex) { log.warn("Account survival post-import evaluation failed safely. accountId={}, commitmentId={}, reason={}", accountId, c.getId(), ex.getClass().getSimpleName()); }
                });
    }
    private CommitmentEvaluationResponse evaluationResponse(NextSessionProtectionEvaluation e){return new CommitmentEvaluationResponse(true,e.getEvaluatedSessionDate(),e.getOverallStatus(),e.getEvaluationVersion(),ruleResultRepository.findByEvaluation_IdOrderById(e.getId()).stream().map(this::ruleResponse).toList(),null);}
    private CommitmentEvaluationResponse.RuleResult ruleResponse(NextSessionProtectionRuleResult r){return new CommitmentEvaluationResponse.RuleResult(r.getRuleType(),r.getResult(),r.getConfiguredValue(),r.getObservedValue(),r.getEvidence());}
    private ZoneId evaluationZone(User user, Long accountId) { String zone = profileRepository.findByAccount_IdAndUser(accountId, user).map(AccountRiskProfile::getTimezone).orElse(null); try { return zone == null || zone.isBlank() ? com.tradepilot.importing.TradingSessionPolicy.MARKET_ZONE : ZoneId.of(zone); } catch (DateTimeException ex) { return com.tradepilot.importing.TradingSessionPolicy.MARKET_ZONE; } }
    private String fingerprint(NextSessionProtectionCommitment commitment, LocalDate date, List<Trade> trades,
            String calculationVersion) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            fingerprintField(digest, "format", "protection-evaluation-fingerprint-v2");
            fingerprintField(digest, "calculationVersion", calculationVersion);
            fingerprintField(digest, "commitmentId", commitment.getId());
            fingerprintField(digest, "evaluatedSessionDate", date);
            fingerprintField(digest, "maxAttempts", commitment.getMaxAttempts());
            fingerprintField(digest, "maxNormalizedExposure", canonicalDecimal(commitment.getMaxNormalizedExposure()));
            fingerprintField(digest, "maxSessionLoss", canonicalDecimal(commitment.getMaxSessionLoss()));
            fingerprintField(digest, "postLossPauseMinutes", commitment.getPostLossPauseMinutes());
            fingerprintField(digest, "allowedWindowStart", commitment.getAllowedWindowStart());
            fingerprintField(digest, "allowedWindowEnd", commitment.getAllowedWindowEnd());
            fingerprintField(digest, "requireFreshSetupConfirmation", commitment.getRequireFreshSetupConfirmation());
            List<Trade> ordered = trades.stream()
                    .sorted(Comparator.comparing(Trade::getEntryTime, Comparator.nullsLast(Comparator.naturalOrder()))
                            .thenComparing(Trade::getExitTime, Comparator.nullsLast(Comparator.naturalOrder()))
                            .thenComparing(Trade::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList();
            fingerprintField(digest, "tradeCount", ordered.size());
            for (int index = 0; index < ordered.size(); index++) {
                Trade trade = ordered.get(index);
                String prefix = "trade[" + index + "].";
                fingerprintField(digest, prefix + "id", trade.getId());
                fingerprintField(digest, prefix + "tradeDate", trade.getTradeDate());
                fingerprintField(digest, prefix + "entryTime", trade.getEntryTime());
                fingerprintField(digest, prefix + "exitTime", trade.getExitTime());
                fingerprintField(digest, prefix + "quantity", trade.getQuantity());
                fingerprintField(digest, prefix + "symbol", trade.getSymbol());
                fingerprintField(digest, prefix + "pnlAmount", canonicalDecimal(trade.getPnlAmount()));
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is unavailable", ex);
        }
    }

    private void fingerprintField(MessageDigest digest, String name, Object value) {
        updateLengthPrefixed(digest, name);
        updateLengthPrefixed(digest, value == null ? null : value.toString());
    }

    private void updateLengthPrefixed(MessageDigest digest, String value) {
        if (value == null) {
            digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(-1).array());
            return;
        }
        byte[] encoded = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(encoded.length).array());
        digest.update(encoded);
    }

    private String canonicalDecimal(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros().toPlainString();
    }

    private SessionTurningPointResponse turningPoint(List<Trade> trades, AccountRiskProfile profile, List<Trade> userSession, Long accountId) {
        if (trades.isEmpty()) return noTurningPoint("No imported trades are available for this session.");
        if (trades.stream().anyMatch(t -> t.getPnlAmount() == null)) {
            return noTurningPoint("Comparison unavailable because some session trades have no recorded P&L.");
        }
        List<Trade> ordered = TradeChronology.orderedEntries(trades);
        boolean uncertain = ordered.isEmpty();
        BigDecimal running = BigDecimal.ZERO; BigDecimal peak = BigDecimal.ZERO;
        List<SessionTurningPointResponse> candidates = new ArrayList<>();
        Trade prior = null;
        for (int i = 0; i < ordered.size();) {
            Trade current = ordered.get(i);
            int end = settledEnd(ordered, i);
            if (end < 0) {
                uncertain = true;
                break;
            }
            boolean atLimit = prior != null && profile != null && profile.getDailyLossLimit() != null
                    && running.compareTo(profile.getDailyLossLimit().negate()) <= 0;
            boolean giveback = prior != null && peak.signum() > 0 && running.compareTo(peak) < 0;
            if (end > i + 1) {
                // Only non-losses can be folded: every realization order has the same
                // ending balance and peak. No candidate may already qualify at entry.
                var group = ordered.subList(i, end);
                if (atLimit || giveback || !immaterialGroup(group, prior)) {
                    uncertain = true;
                    break;
                }
                for (Trade trade : group) running = running.add(pnl(trade));
                prior = null; // No unique predecessor, and none was a loss.
            } else {
                TurningPointType type = postLossRule(prior, current);
                String fact = null;
                if (type == TurningPointType.POST_LOSS_SIZE_ESCALATION) {
                    fact = escalationFact(prior, current);
                } else if (type == TurningPointType.RAPID_SAME_FAMILY_REENTRY) {
                    fact = "A realized loss was followed by a same-family entry within "
                            + Duration.between(prior.getExitTime(), current.getEntryTime()).toMinutes() + " minutes.";
                } else if (atLimit) {
                    type = TurningPointType.PERSONAL_LOSS_BOUNDARY_CONTINUED;
                    fact = "The configured session-loss boundary had been reached before this entry.";
                } else if (giveback) {
                    type = TurningPointType.PROFIT_GIVEBACK_CONTINUATION;
                    fact = "Trading continued after the session moved below an earlier realized P&L peak.";
                }
                if (type != null) {
                    long minutes = Duration.between(prior.getExitTime(), current.getEntryTime()).toMinutes();
                    candidates.add(turning(type, current, prior, running, ordered.subList(end, ordered.size()),
                            List.of(fact), minutes));
                    break;
                }
                running = running.add(pnl(current));
                prior = current;
            }
            peak = peak.max(running);
            i = end;
        }
        for (var candidate : crossAccountContinuationDetector.detect(userSession, accountId)) {
            var comparison = crossAccountTurning(candidate, userSession);
            if (comparison != null) candidates.add(comparison);
            else uncertain = true;
        }
        if (candidates.isEmpty() && uncertain) {
            return noTurningPoint("Comparison unavailable. Insufficient timing information to confirm which trades closed before the next entry.");
        }
        if (candidates.isEmpty()) {
            return noTurningPoint("No evidence-backed turning point was detected for this session.");
        }
        // Keep the existing preference for a single-account signal at the same instant.
        // Never use the first persisted trade to choose between competing cross-account signals.
        var first = candidates.stream().min(Comparator.comparing(SessionTurningPointResponse::timestamp)
                .thenComparing(response -> response.type() == TurningPointType.CROSS_ACCOUNT_CONTINUATION)).orElseThrow();
        if (first.type() == TurningPointType.CROSS_ACCOUNT_CONTINUATION && candidates.stream()
                .anyMatch(other -> other != first && other.timestamp().equals(first.timestamp()))) {
            return noTurningPoint("Comparison unavailable. Insufficient timing information to distinguish simultaneous account changes.");
        }
        return first;
    }

    // Exclusive end of a connected block. A close at the next entry is not proof
    // of precedence. Only visit blocks up to the first trigger, never its later tail.
    private int settledEnd(List<Trade> ordered, int start) {
        LocalDateTime through = ordered.get(start).getEntryTime();
        int end = start;
        while (end < ordered.size() && !ordered.get(end).getEntryTime().isAfter(through)) {
            Trade trade = ordered.get(end++);
            if (!TradeChronology.completed(trade)) return -1;
            if (trade.getExitTime().isAfter(through)) through = trade.getExitTime();
        }
        return end;
    }

    private boolean immaterialGroup(List<Trade> group, Trade prior) {
        for (Trade trade : group) {
            if (pnl(trade).signum() < 0 || postLossRule(prior, trade) != null) return false;
        }
        return true;
    }

    private TurningPointType postLossRule(Trade prior, Trade current) {
        if (prior == null || pnl(prior).signum() >= 0) return null;
        if (normalizedExposure(current).compareTo(normalizedExposure(prior)) > 0) {
            return TurningPointType.POST_LOSS_SIZE_ESCALATION;
        }
        long minutes = Duration.between(prior.getExitTime(), current.getEntryTime()).toMinutes();
        return sameFamily(prior, current) && minutes <= RAPID_REENTRY_WINDOW.toMinutes()
                ? TurningPointType.RAPID_SAME_FAMILY_REENTRY : null;
    }

    private String escalationFact(Trade prior, Trade current) {
        String size = Objects.equals(prior.getSymbol(), current.getSymbol())
                && prior.getQuantity() != null && current.getQuantity() != null
                ? " (" + prior.getQuantity() + " to " + current.getQuantity() + " contracts)" : "";
        Duration elapsed = Duration.between(prior.getExitTime(), current.getEntryTime());
        long minutes = elapsed.toMinutes();
        String delay = minutes == 0 ? "less than a minute" : minutes + (minutes == 1 ? " minute" : " minutes");
        if (minutes > 0 && !elapsed.equals(Duration.ofMinutes(minutes))) delay = "over " + delay;
        return "A larger normalized exposure" + size + " followed the realized loss " + delay + " later.";
    }

    private SessionTurningPointResponse turning(TurningPointType type, Trade current, Trade prior,
            BigDecimal before, List<Trade> later, List<String> facts, long minutes) {
        // The triggering action is the continuation entry, not the preceding realized loss.
        var subsequent = com.tradepilot.analytics.RealizedMetrics.from(later.stream().map(Trade::getPnlAmount).toList());
        BigDecimal trigger = current.getPnlAmount();
        BigDecimal afterTrigger = before.add(trigger);
        BigDecimal actual = afterTrigger.add(subsequent.total());
        BigDecimal grossLosses = subsequent.lossesUsd().abs().add(trigger.min(BigDecimal.ZERO).abs());
        BigDecimal grossWins = subsequent.gains().add(trigger.max(BigDecimal.ZERO));
        var breakdown = new SessionTurningPointResponse.ActionBreakdown(trigger, afterTrigger,
                subsequent.lossesUsd(), subsequent.gains(), subsequent.total());
        return new SessionTurningPointResponse(true, type, current.getEntryTime(), current.getId(),
                current.getAccount() == null ? null : current.getAccount().getName(), facts,
                normalizedExposure(prior), normalizedExposure(current), minutes, before, actual, before,
                grossLosses, grossWins, before.subtract(actual), "INSUFFICIENT",
                List.of("This is a single-session observed sequence; it does not infer intent or predict an outcome."),
                CALCULATION_VERSION, null, breakdown);
    }

    private SessionTurningPointResponse crossAccountTurning(CrossAccountContinuationDetector.Candidate candidate, List<Trade> session) {
        var loss = candidate.loss(); var later = candidate.later();
        Set<Long> scopeAccountIds = new HashSet<>(loss.accountIds()); scopeAccountIds.addAll(later.accountIds());
        List<Trade> scope = session.stream().filter(trade -> trade.getAccount() != null && scopeAccountIds.contains(trade.getAccount().getId())).toList();
        LocalDateTime actionAt = later.entryAt();
        if (scope.stream().anyMatch(t -> !TradeChronology.completed(t) || t.getPnlAmount() == null ||
                (t.getEntryTime().isBefore(actionAt) && !t.getExitTime().isBefore(actionAt)))) return null;
        BigDecimal before = scope.stream().filter(trade -> trade.getExitTime().isBefore(actionAt)).map(this::pnl).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal finalPnl = scope.stream().map(this::pnl).reduce(BigDecimal.ZERO, BigDecimal::add);
        List<Trade> after = scope.stream().filter(trade -> !trade.getEntryTime().isBefore(actionAt)).toList();
        BigDecimal laterPnl = after.stream().map(this::pnl).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal lossesAvoided = after.stream().map(this::pnl).filter(value -> value.signum() < 0).map(BigDecimal::abs).reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal winnersForgone = after.stream().map(this::pnl).filter(value -> value.signum() > 0).reduce(BigDecimal.ZERO, BigDecimal::add);
        CrossAccountContinuationEvidence evidence = new CrossAccountContinuationEvidence(loss.accountNames(), later.accountNames(),
                loss.symbols(), later.symbols(), later.family(), later.direction(), candidate.elapsedSeconds(), loss.pnl(),
                loss.exposure(), later.exposure(), candidate.exposureDifference(), candidate.exposureMultiplier(), "SECOND", candidate.confidence(),
                candidate.limitations(), CALCULATION_VERSION);
        List<String> facts = List.of("Cross-account continuation detected.",
                "A losing " + later.direction().toLowerCase(Locale.ROOT) + " " + later.family() + " attempt was followed "
                        + candidate.elapsedSeconds() + " seconds later by a new attempt across another participating account.",
                "Normalized exposure changed from " + loss.exposure().stripTrailingZeros().toPlainString() + " to " + later.exposure().stripTrailingZeros().toPlainString() + " units.");
        Long tradeId = later.attempts().size() == 1 ? later.attempts().get(0).tradeId() : null;
        return new SessionTurningPointResponse(true, TurningPointType.CROSS_ACCOUNT_CONTINUATION, actionAt, tradeId,
                String.join(", ", later.accountNames()), facts, loss.exposure(), later.exposure(), candidate.elapsedSeconds() / 60,
                before, finalPnl, before, lossesAvoided, winnersForgone, laterPnl.negate(), candidate.confidence(), candidate.limitations(),
                CALCULATION_VERSION, evidence, null);
    }
    private SessionTurningPointResponse noTurningPoint(String limitation) { return new SessionTurningPointResponse(false,null,null,null,null,List.of(),null,null,null,null,null,null,null,null,null,"INSUFFICIENT",List.of(limitation),CALCULATION_VERSION,null,null); }
    private Integer sustainableSize(BigDecimal buffer, BigDecimal typical, List<Trade> trades, AccountRiskProfile profile) {
        if(!AccountSurvivalCalculator.valid(buffer)||!AccountSurvivalCalculator.valid(typical)||trades.isEmpty()) return null;
        BigDecimal medianQty=trades.stream().map(Trade::getQuantity).filter(Objects::nonNull).map(BigDecimal::valueOf).sorted().skip(Math.max(0,trades.size()/2)).findFirst().orElse(null);
        if(!AccountSurvivalCalculator.valid(medianQty)) return null;
        int result=buffer.multiply(new BigDecimal("0.10")).divide(typical.divide(medianQty,6,RoundingMode.HALF_UP),0,RoundingMode.DOWN).intValue();
        if(profile.getPersonalMaxContracts()!=null) result=Math.min(result,profile.getPersonalMaxContracts()); if(profile.getFirmMaxContracts()!=null) result=Math.min(result,profile.getFirmMaxContracts()); return Math.max(0,result);
    }
    private BigDecimal normalizedExposure(Trade trade) { int qty=trade.getQuantity()==null?0:trade.getQuantity(); String s=trade.getSymbol()==null?"":trade.getSymbol().toUpperCase(Locale.ROOT); return BigDecimal.valueOf(qty*(s.startsWith("NQ")||s.startsWith("ES")?10:1)); }
    private boolean sameFamily(Trade a, Trade b){return family(a.getSymbol()).equals(family(b.getSymbol()));} private String family(String s){if(s==null)return"";s=s.toUpperCase(Locale.ROOT);return s.startsWith("MNQ")||s.startsWith("NQ")?"NQ":s.startsWith("MES")||s.startsWith("ES")?"ES":s;}
    private String primaryThreat(AccountSurvivalState state, SessionTurningPointResponse turning, BigDecimal lossPct,List<String> missing){if(!missing.isEmpty())return"Configuration or observed-loss evidence is incomplete.";if(turning.detected())return humanize(turning.type());if(lossPct!=null)return"Typical realized loss uses " + lossPct.setScale(1,RoundingMode.HALF_UP)+"% of the remaining buffer.";return state.name();}
    private String evidenceStrength(int n){return n<5?"INSUFFICIENT":n<10?"WEAK":n<20?"MODERATE":"STRONG";} private String humanize(Enum<?> e){return e.name().toLowerCase(Locale.ROOT).replace('_',' ');}
    private BigDecimal pnl(Trade t){return t.getPnlAmount()==null?BigDecimal.ZERO:t.getPnlAmount();}
    private AccountRiskProfileResponse profileResponse(AccountRiskProfile p){return new AccountRiskProfileResponse(p.getAccount().getId(),p.getCurrentBalance(),p.getFailureThreshold(),p.getDailyLossLimit(),p.getPlannedRiskPerTrade(),p.getPersonalMaxContracts(),p.getFirmMaxContracts(),p.getPrimaryWindowStart(),p.getPrimaryWindowEnd(),p.getRenewalDate(),p.getPayoutTarget(),p.getPayoutDate(),p.getTimezone(),p.getAccountStage(),p.getEffectiveDate(),p.getUpdatedAt());}
    private ProtectionCommitmentResponse commitmentResponse(NextSessionProtectionCommitment c){return new ProtectionCommitmentResponse(c.getId(),c.getEffectiveSessionDate()==null?null:c.getAccount().getId(),c.getEffectiveSessionDate(),c.getMaxNormalizedExposure(),c.getMaxAttempts(),c.getMaxSessionLoss(),c.getPostLossPauseMinutes(),c.getAllowedWindowStart(),c.getAllowedWindowEnd(),c.getRequireFreshSetupConfirmation(),c.getSource(),c.getStatus(),c.getAcceptedAt());}
    private void validateProfile(AccountRiskProfileRequest r){for(BigDecimal v:java.util.stream.Stream.of(r.currentBalance(),r.failureThreshold(),r.dailyLossLimit(),r.plannedRiskPerTrade(),r.payoutTarget()).filter(Objects::nonNull).toList())if(v.signum()<=0)throw new IllegalArgumentException("Risk-profile monetary values must be greater than zero");if(r.personalMaxContracts()!=null&&r.personalMaxContracts()<=0||r.firmMaxContracts()!=null&&r.firmMaxContracts()<=0)throw new IllegalArgumentException("Maximum contracts must be greater than zero");if(r.primaryWindowStart()!=null&&r.primaryWindowEnd()!=null&&!r.primaryWindowStart().isBefore(r.primaryWindowEnd()))throw new IllegalArgumentException("Primary trading window end must be after start");}
    private void validateCommitment(ProtectionCommitmentRequest r){if(r.maxNormalizedExposure()!=null&&r.maxNormalizedExposure().signum()<=0||r.maxSessionLoss()!=null&&r.maxSessionLoss().signum()<=0||r.maxAttempts()!=null&&r.maxAttempts()<=0||r.postLossPauseMinutes()!=null&&r.postLossPauseMinutes()<0)throw new IllegalArgumentException("Commitment limits must be positive");}
    private String blankToNull(String v){return v==null||v.isBlank()?null:v.trim();}
    private TradingAccount lockOwnedAccount(User user, Long accountId) {
        return tradingAccountRepository.findByIdAndUserForUpdate(accountId, user)
                .orElseThrow(() -> new ResourceNotFoundException("Trading account not found"));
    }
}
