package com.tradepilot.billing;

import com.tradepilot.entity.User;
import com.tradepilot.repository.TradeRepository;
import com.tradepilot.repository.TradingAccountRepository;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.service.AggregateCacheService;
import com.tradepilot.service.PerformanceCacheInvalidationService;
import com.tradepilot.featureusage.FeatureKey;
import com.tradepilot.featureusage.FeatureUsageAction;
import com.tradepilot.featureusage.FeatureUsageEventType;
import com.tradepilot.featureusage.FeatureUsageService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import java.time.Duration;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class UsageLimitService {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(UsageLimitService.class);
    private static final int UNLIMITED = -1;
    private static final Duration BILLING_USAGE_TTL = Duration.ofSeconds(45);
    public static final int DESCRIPTION_DRAFT_COST = 1;
    public static final int TRADE_DRAFT_COST = 2;
    private static final int FREE_MONTHLY_AI_CREDITS = 10;
    private static final int PRO_MONTHLY_AI_CREDITS = 100;
    private final AiUsageEventRepository usageEventRepository;
    private final AiCreditUsageRepository creditUsageRepository;
    private final TradingAccountRepository tradingAccountRepository;
    private final TradeRepository tradeRepository;
    private final UserRepository userRepository;
    private final AggregateCacheService aggregateCacheService;
    private final PerformanceCacheInvalidationService cacheInvalidationService;
    private final FeatureAccessService featureAccessService;
    private final FeatureUsageService featureUsageService;

    public void enforceAccountCreation(User user) {
        if (plan(user) == PlanType.PRO) {
            return;
        }
        long count = tradingAccountRepository.countByUser(user);
        if (count >= 1) {
            log.warn("Account creation plan limit exceeded. userId={}, plan={}, existingAccounts={}", user.getId(), plan(user), count);
            throw limit("You have reached your free plan limit for trading accounts.");
        }
    }

    public void enforceTradeImport(User user, int eligible, int existingDuplicates, int repeats) {
        if (eligible == 0 || plan(user) == PlanType.PRO) {
            return;
        }
        long stored = tradeRepository.countByUser(user);
        long remaining = Math.max(0, 100 - stored);
        if (eligible > remaining) {
            throw limit("Free storage limit exceeded for manual and imported trades. Stored across accounts: " + stored
                    + " of 100. Remaining spaces: " + remaining + ". New trades: " + eligible
                    + ". Already stored: " + existingDuplicates + ". Repeats in submission: " + repeats
                    + ". No trades were added. Review stored trades or submit fewer new trades.");
        }
    }

    public void enforceAiUsage(User user, UsageType usageType) {
        // Authentication can predate a competing debit. Use the owner already locked
        // by lockGeneration in this transaction, including its current purchased balance.
        var intent = PaidGeneration.current();
        if (intent != null) {
            if (user.getId() != intent.owner()) throw new IllegalStateException("Unexpected credit owner");
            user = userRepository.findById(intent.owner()).orElseThrow();
        }
        Feature feature = featureFor(usageType);
        featureAccessService.requireFeature(user, feature);
        try {
            requireCredits(user, creditsFor(feature));
        } catch (AiCreditLimitExceededException ex) {
            if (feature == Feature.DAILY_COACH) {
                featureUsageService.track(user, FeatureKey.DAILY_COACH, FeatureUsageAction.INSUFFICIENT_CREDIT_STATE_VIEWED,
                        FeatureUsageEventType.PAGE_VIEW, null, "AI_CREDIT_LIMIT", null, "server", null);
            }
            throw ex;
        }
    }

    public int getMonthlyCreditLimit(User user) {
        return monthlyLimit(plan(user));
    }

    private int monthlyLimit(PlanType plan) {
        return plan == PlanType.PRO ? PRO_MONTHLY_AI_CREDITS : FREE_MONTHLY_AI_CREDITS;
    }

    public int getCreditsUsedThisMonth(User user) {
        var at = featureAccessService.now();
        boolean pro = featureAccessService.isPro(user, at);
        return creditsUsed(user, period(user, at, pro), pro ? PlanType.PRO : PlanType.FREE);
    }

    private int creditsUsed(User user, Period period, PlanType plan) {
        return Math.toIntExact(Math.min(Integer.MAX_VALUE, creditUsageRepository.sumCreditsByUserBetween(user.getId(), period.start(), period.end(), plan)));
    }

    public int getCreditsRemaining(User user) {
        var at = featureAccessService.now();
        boolean pro = featureAccessService.isPro(user, at);
        return Math.max(0, monthlyLimit(pro ? PlanType.PRO : PlanType.FREE) - creditsUsed(user, period(user, at, pro), pro ? PlanType.PRO : PlanType.FREE));
    }

    public int getPurchasedCreditsBalance(User user) {
        Integer balance = user.getPurchasedAiCreditsBalance();
        if (balance == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Credit balance unavailable.");
        return Math.max(0, balance);
    }

    public int getTotalCreditsAvailable(User user) {
        return getCreditsRemaining(user) + getPurchasedCreditsBalance(user);
    }

    public void requireCredits(User user, int requiredCredits) {
        requireKnownSubscription(user);
        var at = featureAccessService.now();
        boolean pro = featureAccessService.isPro(user, at);
        int limit = monthlyLimit(pro ? PlanType.PRO : PlanType.FREE);
        int used = creditsUsed(user, period(user, at, pro), pro ? PlanType.PRO : PlanType.FREE);
        int remaining = Math.max(0, limit - used);
        int purchasedBalance = getPurchasedCreditsBalance(user);
        int totalAvailable = remaining + purchasedBalance;
        if (totalAvailable < requiredCredits) {
            log.warn("AI credit limit exceeded. userId={}, plan={}, used={}, limit={}, monthlyRemaining={}, purchasedBalance={}, totalAvailable={}, requested={}", user.getId(), plan(user), used, limit, remaining, purchasedBalance, totalAvailable, requiredCredits);
            throw new AiCreditLimitExceededException(used, limit, totalAvailable);
        }
    }

    @Transactional
    public void recordAiUsage(User user, UsageType usageType, Long relatedResourceId) {
        usageEventRepository.save(AiUsageEvent.builder().userId(user.getId()).usageType(usageType).relatedResourceId(relatedResourceId).build());
        consumeCredits(user, featureFor(usageType), creditsFor(featureFor(usageType)), relatedResourceId, null);
        log.info("AI usage recorded. userId={}, usageType={}, relatedResourceId={}", user.getId(), usageType, relatedResourceId);
    }

    @Transactional
    public void consumeCredits(User user, Feature feature, int credits) {
        consumeCredits(user, feature, credits, null, null);
    }

    @Transactional
    public void consumeCredits(User user, Feature feature, int credits, Long requestId, String metadata) {
        if (credits > 0) {
            debit(user, feature, credits, requestId, metadata);
        }
    }

    record Debit(AiCreditUsage usage, Period period, PlanType plan) {}

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    Debit debitAsync(User user, UsageType usageType, long resourceId) {
        usageEventRepository.save(AiUsageEvent.builder().userId(user.getId()).usageType(usageType)
                .relatedResourceId(resourceId).build());
        var feature = featureFor(usageType);
        return debit(user, feature, creditsFor(feature), resourceId,
                PaidWorkRecovery.PREFIX + PaidWorkRecovery.PRODUCER);
    }

    // The same owner row serializes competing admission, reservations and final debits.
    void lockGeneration() {
        var intent = PaidGeneration.current();
        if (intent != null) {
            userRepository.findByIdForUpdate(intent.owner()).orElseThrow();
            intent.check(intent.owner(), creditUsageRepository);
        }
    }

    void lockDraftOwner(long id) {
        userRepository.findByIdForUpdate(id).orElseThrow();
        if (PaidGeneration.current() == null || PaidGeneration.current().owner() != id) {
            throw new IllegalStateException("Missing draft owner");
        }
    }

    // An identical deterministic draft can be reconstructed after a lost reply, even at zero balance.
    // The receipt stores only digests. A changed rendering is never billed again on the same key.
    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public boolean chargeDraft(User owner, boolean fromTrades, String rendered) {
        lockDraftOwner(owner.getId());
        var intent = PaidGeneration.current();
        int cost = fromTrades ? TRADE_DRAFT_COST : DESCRIPTION_DRAFT_COST;
        String receipt = (fromTrades ? "PLAYBOOK_DRAFT_TRADES:" : "PLAYBOOK_DRAFT_DESCRIPTION:")
                + PaidGeneration.digest(rendered.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        var old = creditUsageRepository.findFirstByUserIdAndMetadataStartingWith(owner.getId(), intent.prefix());
        if (old.isPresent()) {
            if (old.get().getFeature() != Feature.PLAYBOOK || old.get().getCredits() != cost
                    || !old.get().getMetadata().equals(intent.marker() + receipt)) {
                throw new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.CONFLICT, "This request belongs to another action or draft.");
            }
            return false;
        }
        debit(owner, Feature.PLAYBOOK, cost, null, receipt);
        return true;
    }

    private Debit debit(User user, Feature feature, int credits, Long requestId, String metadata) {
        User managedUser = userRepository.findByIdForUpdate(user.getId()).orElseThrow();
        var intent = PaidGeneration.current();
        if (intent != null) intent.check(managedUser.getId(), creditUsageRepository);
        String attribution = intent == null ? metadata : intent.marker() + (metadata == null ? "" : metadata);
        // Sample time after obtaining the same lock used by subscription updates.
        LocalDateTime at = featureAccessService.now();
        requireKnownSubscription(managedUser);
        featureAccessService.requireFeature(managedUser, feature, at);
        boolean pro = featureAccessService.isPro(managedUser, at);
        PlanType plan = pro ? PlanType.PRO : PlanType.FREE;
        int monthlyLimit = monthlyLimit(plan);
        var window = period(managedUser, at, pro);
        int monthlyUsed = creditsUsed(managedUser, window, plan);
        int monthlyRemaining = Math.max(0, monthlyLimit - monthlyUsed);
        int purchasedBalance = getPurchasedCreditsBalance(managedUser);
        int totalAvailable = monthlyRemaining + purchasedBalance;
        if (totalAvailable < credits) {
            log.warn("AI credit limit exceeded during locked deduction. userId={}, pro={}, used={}, limit={}, monthlyRemaining={}, purchasedBalance={}, totalAvailable={}, requested={}", managedUser.getId(), pro, monthlyUsed, monthlyLimit, monthlyRemaining, purchasedBalance, totalAvailable, credits);
            throw new AiCreditLimitExceededException(monthlyUsed, monthlyLimit, totalAvailable);
        }
        int monthlyCredits = Math.min(monthlyRemaining, credits);
        int purchasedCredits = credits - monthlyCredits;
        if (purchasedCredits > 0) {
            managedUser.setPurchasedAiCreditsBalance(purchasedBalance - purchasedCredits);
            userRepository.save(managedUser);
            user.setPurchasedAiCreditsBalance(managedUser.getPurchasedAiCreditsBalance());
        }
        var usage = creditUsageRepository.save(AiCreditUsage.builder().userId(user.getId()).feature(feature).credits(credits).monthlyCredits(monthlyCredits).purchasedCredits(purchasedCredits).createdAt(at).requestId(requestId).metadata(attribution).build());
        if (feature == Feature.DAILY_COACH) {
            featureUsageService.trackAuthoritative(managedUser, FeatureKey.DAILY_COACH, FeatureUsageAction.CREDITS_USED,
                    FeatureUsageEventType.AI_GENERATION, "AI_CREDIT_USAGE", requestId == null ? null : requestId.toString(), "server", metadata);
        }
        log.info("AI credits consumed. userId={}, feature={}, credits={}, monthlyCredits={}, purchasedCredits={}, requestId={}", user.getId(), feature, credits, monthlyCredits, purchasedCredits, requestId);
        cacheInvalidationService.invalidateBillingUsage(user.getId());
        var anchor = managedUser.getCurrentPeriodStart();
        var allowance = pro && anchor != null && managedUser.getCurrentPeriodEnd() != null
                && !at.isBefore(anchor) && at.isBefore(managedUser.getCurrentPeriodEnd())
                ? anchoredPeriod(anchor, LocalDateTime.MAX, at) : window;
        return new Debit(usage, allowance, plan);
    }

    // A failed paid-period lookup is not evidence of a downgrade.
    static void requireKnownSubscription(User user) {
        boolean linked = StringUtils.hasText(user.getStripeSubscriptionId());
        boolean eligibleStatus = user.getSubscriptionStatus() == SubscriptionStatus.ACTIVE
                || user.getSubscriptionStatus() == SubscriptionStatus.TRIALING
                || user.getSubscriptionStatus() == SubscriptionStatus.PAST_DUE;
        var start = user.getCurrentPeriodStart();
        var end = user.getCurrentPeriodEnd();
        if (user.getPlan() == null || user.getSubscriptionStatus() == null
                || user.getStripeCancelAtPeriodEnd() == null
                || (!linked && (user.getStripeCancelAtPeriodEnd() || user.getStripeCancelAt() != null))
                || (!linked && user.getPlan() == PlanType.PRO && (StringUtils.hasText(user.getStripeCustomerId())
                    || user.getSubscriptionStatus() != SubscriptionStatus.ACTIVE))
                || (!linked && user.getPlan() == PlanType.FREE && eligibleStatus)
                || (linked && !StringUtils.hasText(user.getStripeCustomerId()))
                || (linked && user.getSubscriptionStatus() == SubscriptionStatus.NONE)
                || (user.getPlan() == PlanType.PRO && linked && !eligibleStatus)
                || (linked && eligibleStatus && (user.getPlan() != PlanType.PRO
                    || start == null || end == null || !end.isAfter(start)))) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Subscription details unavailable.");
        }
    }

    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public SubscriptionView currentSubscription(User user) {
        User owner = userRepository.findById(user.getId()).orElseThrow();
        requireKnownSubscription(owner);
        boolean linked = StringUtils.hasText(owner.getStripeSubscriptionId());
        var cycle = linked ? SubscriptionView.cycle(userRepository.activationMetadata(
                owner.getId(), owner.getStripeSubscriptionId())) : null;
        boolean pending = userRepository.hasPendingCheckout(owner.getId());
        var at = featureAccessService.now();
        boolean pro = featureAccessService.isPro(owner, at);
        var end = entitlementEnd(owner);
        return new SubscriptionView(owner.getId(), pro ? PlanType.PRO : PlanType.FREE, owner.getSubscriptionStatus(),
                linked, owner.getStripeCancelAtPeriodEnd() || (linked && owner.getStripeCancelAt() != null),
                end == null ? null : end.toInstant(ZoneOffset.UTC), at.toInstant(ZoneOffset.UTC), pending, cycle,
                pending ? null : userRepository.checkoutReference(owner.getId()).map(Object::toString).orElse(null));
    }

    // A balance shown before consent or immediately after settlement cannot rely on a TTL cache.
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public BillingUsageResponse currentUsage(User user) {
        User owner = userRepository.findById(user.getId()).orElseThrow();
        requireKnownSubscription(owner);
        var at = featureAccessService.now();
        boolean pro = featureAccessService.isPro(owner, at);
        return buildUsage(owner, pro ? PlanType.PRO : PlanType.FREE, period(owner, at, pro), at);
    }

    public BillingUsageResponse getUsage(User user) {
        requireKnownSubscription(user);
        var at = featureAccessService.now();
        boolean pro = featureAccessService.isPro(user, at);
        PlanType plan = pro ? PlanType.PRO : PlanType.FREE;
        Period period = period(user, at, pro);
        return aggregateCacheService.get(usageCacheKey(user, plan, period), BILLING_USAGE_TTL, () -> buildUsage(user, plan, period, at));
    }

    public Map<String, Integer> getAiFeatureCreditCosts() {
        Map<String, Integer> costs = new LinkedHashMap<>();
        costs.put(Feature.AI_TRADE_REVIEW.name(), creditsFor(Feature.AI_TRADE_REVIEW));
        costs.put(Feature.SESSION_REVIEW.name(), creditsFor(Feature.SESSION_REVIEW));
        costs.put(Feature.DAILY_COACH.name(), creditsFor(Feature.DAILY_COACH));
        costs.put(Feature.WEEKLY_COACH.name(), creditsFor(Feature.WEEKLY_COACH));
        costs.put(Feature.TRADING_DNA.name(), creditsFor(Feature.TRADING_DNA));
        costs.put(Feature.AI_LEAK_DETECTOR.name(), creditsFor(Feature.AI_LEAK_DETECTOR));
        costs.put(Feature.PERFORMANCE_TIMELINE.name(), creditsFor(Feature.PERFORMANCE_TIMELINE));
        costs.put(Feature.PLAYBOOK.name(), creditsFor(Feature.PLAYBOOK));
        costs.put("PLAYBOOK_DRAFT", DESCRIPTION_DRAFT_COST);
        costs.put("PLAYBOOK_TRADE_DRAFT", TRADE_DRAFT_COST);
        return costs;
    }

    public void invalidateUsageCache(Long userId) {
        cacheInvalidationService.invalidateBillingUsage(userId);
    }

    private BillingUsageResponse buildUsage(User user, PlanType plan, Period period, LocalDateTime at) {
        log.trace("Billing usage requested. userId={}, plan={}", user.getId(), plan);
        Map<String, Integer> limits = new LinkedHashMap<>();
        Map<String, Integer> used = new LinkedHashMap<>();
        Map<String, Integer> remaining = new LinkedHashMap<>();
        limits.put("TRADING_ACCOUNTS", plan == PlanType.PRO ? UNLIMITED : 1);
        limits.put("IMPORTED_TRADES", plan == PlanType.PRO ? UNLIMITED : 100);
        used.put("TRADING_ACCOUNTS", Math.toIntExact(Math.min(Integer.MAX_VALUE, tradingAccountRepository.countByUser(user))));
        used.put("IMPORTED_TRADES", Math.toIntExact(Math.min(Integer.MAX_VALUE, tradeRepository.countByUser(user))));
        int monthlyLimit = monthlyLimit(plan);
        limits.put("AI_CREDITS", monthlyLimit);
        int monthlyUsed = creditsUsed(user, period, plan);
        int monthlyRemaining = Math.max(0, monthlyLimit - monthlyUsed);
        int purchasedBalance = getPurchasedCreditsBalance(user);
        int totalAvailable = monthlyRemaining + purchasedBalance;
        used.put("AI_CREDITS", monthlyUsed);
        for (UsageType type : UsageType.values()) {
            Feature feature = featureFor(type);
            int featureCredits = Math.toIntExact(Math.min(Integer.MAX_VALUE, creditUsageRepository.sumCreditsByUserAndFeatureBetween(user.getId(), feature, period.start(), period.end(), plan)));
            limits.put(type.name(), monthlyLimit);
            used.put(type.name(), featureCredits);
        }
        limits.forEach((key, limit) -> {
            int count = used.getOrDefault(key, 0);
            remaining.put(key, limit == UNLIMITED ? UNLIMITED : Math.max(0, limit - count));
        });
        remaining.put("AI_CREDITS", totalAvailable);
        BillingUsageResponse response = new BillingUsageResponse();
        response.setOwnerId(user.getId());
        response.setCheckedAt(at.toInstant(ZoneOffset.UTC));
        response.setAllowanceEndsAt(period.end().toInstant(ZoneOffset.UTC));
        response.setPlan(plan);
        response.setSubscriptionStatus(user.getSubscriptionStatus());
        response.setLimits(limits);
        response.setUsageThisMonth(used);
        response.setRemaining(remaining);
        response.setResetDate(period.end().toLocalDate().toString());
        response.setEntitlementEndsAt(plan == PlanType.PRO
                ? entitlementEnd(user) : null);
        response.setCancelAtPeriodEnd(Boolean.TRUE.equals(user.getStripeCancelAtPeriodEnd())
                || (StringUtils.hasText(user.getStripeSubscriptionId()) && user.getStripeCancelAt() != null));
        response.setMonthlyAiCredits(monthlyLimit);
        response.setMonthlyAiCreditsUsed(monthlyUsed);
        response.setMonthlyAiCreditsRemaining(monthlyRemaining);
        response.setPurchasedAiCreditsBalance(purchasedBalance);
        response.setTotalAiCreditsAvailable(totalAvailable);
        response.setFeatureCosts(getAiFeatureCreditCosts());
        return response;
    }

    private String usageCacheKey(User user, PlanType plan, Period period) {
        return "billing-usage:" + user.getId() + ":" + plan + ":" + subscriptionStatus(user) + ":"
                + period + ":" + entitlementEnd(user) + ":" + user.getStripeCancelAtPeriodEnd() + ":" + getPurchasedCreditsBalance(user);
    }

    private SubscriptionStatus subscriptionStatus(User user) {
        return user.getSubscriptionStatus() == null ? SubscriptionStatus.NONE : user.getSubscriptionStatus();
    }

    private PlanType plan(User user) {
        return featureAccessService.isPro(user) ? PlanType.PRO : PlanType.FREE;
    }

    private LocalDateTime entitlementEnd(User user) {
        if (!StringUtils.hasText(user.getStripeSubscriptionId())) {
            return user.getProUntil();
        }
        var end = user.getCurrentPeriodEnd();
        var cancelAt = user.getStripeCancelAt();
        return end != null && cancelAt != null && cancelAt.isBefore(end) ? cancelAt : end;
    }

    Period period(User user, LocalDateTime at, boolean pro) {
        var paidStart = user.getCurrentPeriodStart();
        var paidEnd = user.getCurrentPeriodEnd();
        if (pro && paidStart != null && paidEnd != null && !at.isBefore(paidStart) && at.isBefore(paidEnd)) {
            return anchoredPeriod(paidStart, paidEnd, at);
        }
        YearMonth current = YearMonth.from(at);
        return new Period(current.atDay(1).atStartOfDay(), current.plusMonths(1).atDay(1).atStartOfDay());
    }

    static Period anchoredPeriod(LocalDateTime anchor, LocalDateTime paidEnd, LocalDateTime at) {
        long months = ChronoUnit.MONTHS.between(YearMonth.from(anchor), YearMonth.from(at));
        if (at.isBefore(anchor.plusMonths(months))) {
            months--;
        }
        var next = anchor.plusMonths(months + 1);
        return new Period(anchor.plusMonths(months), next.isBefore(paidEnd) ? next : paidEnd);
    }

    Feature featureFor(UsageType usageType) {
        return switch (usageType) {
            case AI_TRADE_REVIEW -> Feature.AI_TRADE_REVIEW;
            case DAILY_COACH -> Feature.DAILY_COACH;
            case WEEKLY_COACH -> Feature.WEEKLY_COACH;
            case TRADING_DNA -> Feature.TRADING_DNA;
            case AI_LEAK_DETECTOR -> Feature.AI_LEAK_DETECTOR;
            case PERFORMANCE_TIMELINE -> Feature.PERFORMANCE_TIMELINE;
            case SESSION_REVIEW -> Feature.SESSION_REVIEW;
            case PLAYBOOK_AI_DRAFT, PLAYBOOK_AI_REVIEW -> Feature.PLAYBOOK;
        };
    }

    int creditsFor(Feature feature) {
        return switch (feature) {
            case AI_TRADE_REVIEW -> 1;
            case SESSION_REVIEW, DAILY_COACH -> 2;
            case TRADING_DNA, AI_LEAK_DETECTOR, PERFORMANCE_TIMELINE, PLAYBOOK -> 3;
            case WEEKLY_COACH -> 4;
            default -> 0;
        };
    }

    private PlanLimitExceededException limit(String message) {
        return new PlanLimitExceededException(message);
    }

    private String messageFor(UsageType usageType) {
        return switch (usageType) {
            case AI_TRADE_REVIEW -> "You have reached your free plan limit for AI trade reviews.";
            case DAILY_COACH -> "You have reached your free plan limit for Daily Coach generations.";
            case WEEKLY_COACH -> "You have reached your free plan limit for Weekly Coach generations.";
            case TRADING_DNA -> "You have reached your free plan limit for Trading DNA generations.";
            case AI_LEAK_DETECTOR -> "You have reached your free plan limit for AI Leak Detector generations.";
            case PERFORMANCE_TIMELINE -> "You have reached your free plan limit for AI Performance Timeline generations.";
            case SESSION_REVIEW -> "You have reached your free plan limit for Session Review generations.";
            case PLAYBOOK_AI_DRAFT, PLAYBOOK_AI_REVIEW -> "You have reached your AI Trading Playbook generation limit.";
        };
    }


    record Period(LocalDateTime start, LocalDateTime end) {
    }

    @java.lang.SuppressWarnings("all")
    public UsageLimitService(final AiUsageEventRepository usageEventRepository, final AiCreditUsageRepository creditUsageRepository, final TradingAccountRepository tradingAccountRepository, final TradeRepository tradeRepository, final UserRepository userRepository, final AggregateCacheService aggregateCacheService, final PerformanceCacheInvalidationService cacheInvalidationService, final FeatureAccessService featureAccessService, final FeatureUsageService featureUsageService) {
        this.usageEventRepository = usageEventRepository;
        this.creditUsageRepository = creditUsageRepository;
        this.tradingAccountRepository = tradingAccountRepository;
        this.tradeRepository = tradeRepository;
        this.userRepository = userRepository;
        this.aggregateCacheService = aggregateCacheService;
        this.cacheInvalidationService = cacheInvalidationService;
        this.featureAccessService = featureAccessService;
        this.featureUsageService = featureUsageService;
    }
}
