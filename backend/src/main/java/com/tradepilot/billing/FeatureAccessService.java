package com.tradepilot.billing;

import com.tradepilot.entity.User;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Set;

@Service
public class FeatureAccessService {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FeatureAccessService.class);
    private static final Set<Feature> FREE_FEATURES = Set.of(Feature.CSV_IMPORT, Feature.PNL_CALENDAR, Feature.BASIC_ANALYTICS, Feature.AI_TRADE_REVIEW);
    private final Clock clock;

    public FeatureAccessService() {
        this(Clock.systemUTC());
    }

    FeatureAccessService(Clock clock) {
        this.clock = clock;
    }

    LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), java.time.ZoneOffset.UTC).truncatedTo(ChronoUnit.MICROS);
    }

    public boolean hasFeature(User user, Feature feature) {
        return hasFeature(user, feature, now());
    }

    private boolean hasFeature(User user, Feature feature, LocalDateTime at) {
        return isPro(user, at) || FREE_FEATURES.contains(feature);
    }

    public void requireFeature(User user, Feature feature) {
        requireFeature(user, feature, now());
    }

    void requireFeature(User user, Feature feature, LocalDateTime at) {
        if (hasFeature(user, feature, at)) {
            return;
        }
        log.warn("Feature access blocked. userId={}, feature={}", user == null ? null : user.getId(), feature);
        throw new FeatureAccessException(feature, "Upgrade to Pro to access " + label(feature) + ".");
    }

    public boolean isPro(User user) {
        return isPro(user, now());
    }

    boolean isPro(User user, LocalDateTime at) {
        if (user == null || user.getPlan() != PlanType.PRO) {
            return false;
        }
        if (!StringUtils.hasText(user.getStripeSubscriptionId())) {
            // Admin-issued Pro grants clear all Stripe identifiers.
            return !StringUtils.hasText(user.getStripeCustomerId())
                    && (user.getProUntil() == null || at.isBefore(user.getProUntil()));
        }
        var status = user.getSubscriptionStatus();
        if (status != SubscriptionStatus.ACTIVE && status != SubscriptionStatus.TRIALING
                && status != SubscriptionStatus.PAST_DUE) {
            return false;
        }
        var start = user.getCurrentPeriodStart();
        var end = user.getCurrentPeriodEnd();
        var cancelAt = user.getStripeCancelAt();
        return start != null && end != null && !at.isBefore(start) && at.isBefore(end)
                && (cancelAt == null || at.isBefore(cancelAt));
    }

    private String label(Feature feature) {
        return switch (feature) {
            case CSV_IMPORT -> "CSV Import";
            case PNL_CALENDAR -> "PnL Calendar";
            case BASIC_ANALYTICS -> "Basic Analytics";
            case AI_TRADE_REVIEW -> "AI Trade Review";
            case SESSION_REVIEW -> "Session Review";
            case DAILY_COACH -> "Daily Coach";
            case WEEKLY_COACH -> "Weekly Coach";
            case TRADING_DNA -> "Trading DNA";
            case AI_LEAK_DETECTOR -> "AI Leak Detector";
            case PERFORMANCE_TIMELINE -> "AI Performance Timeline";
            case PLAYBOOK -> "AI Trading Playbook";
            case TRADING_MEMORY -> "AI Trading Memory";
            case TRADE_REPLAY -> "AI Trade Replay";
            case ADVANCED_ANALYTICS -> "Advanced Analytics";
            case ACCOUNT_SURVIVAL -> "Account Survival";
        };
    }
}
