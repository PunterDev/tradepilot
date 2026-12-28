package com.tradepilot.billing;

import com.tradepilot.entity.User;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class BillingPeriodBoundaryTests {
    @Test
    void annualWindowsRecoverTheirAnchorAfterFebruaryAndClipAtRenewal() {
        var anchor = LocalDateTime.parse("2024-01-31T17:00:00");
        var end = anchor.plusYears(1);
        var february = anchor.plusMonths(1);
        assertThat(february).isEqualTo("2024-02-29T17:00:00");
        assertThat(UsageLimitService.anchoredPeriod(anchor, end, february.minusNanos(1000)))
                .isEqualTo(new UsageLimitService.Period(anchor, february));
        assertThat(UsageLimitService.anchoredPeriod(anchor, end, february))
                .isEqualTo(new UsageLimitService.Period(february, anchor.plusMonths(2)));
        assertThat(UsageLimitService.anchoredPeriod(anchor, end, end.minusNanos(1000)).end()).isEqualTo(end);
        assertThat(UsageLimitService.anchoredPeriod(end, end.plusYears(1), end).start()).isEqualTo(end);
    }

    @Test
    void cancellationAndFailedRenewalAreBoundedByVerifiedPaidEnd() {
        var start = LocalDateTime.parse("2026-12-01T12:00:00");
        var end = start.plusMonths(1);
        var user = User.builder().plan(PlanType.PRO).subscriptionStatus(SubscriptionStatus.ACTIVE)
                .stripeCustomerId("cus_boundary").stripeSubscriptionId("sub_boundary")
                .currentPeriodStart(start).currentPeriodEnd(end).stripeCancelAtPeriodEnd(true).build();
        var before = accessAt(end.minusNanos(1000));
        var atEnd = accessAt(end);
        assertThat(before.hasFeature(user, Feature.ACCOUNT_SURVIVAL)).isTrue();
        assertThat(atEnd.hasFeature(user, Feature.ACCOUNT_SURVIVAL)).isFalse();
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        assertThat(before.isPro(user)).isTrue();
        assertThat(atEnd.isPro(user)).isFalse();
        assertThat(atEnd.hasFeature(user, Feature.AI_TRADE_REVIEW)).isTrue();
        user.setCurrentPeriodEnd(null);
        assertThat(before.isPro(user)).isFalse();
    }

    private FeatureAccessService accessAt(LocalDateTime time) {
        return new FeatureAccessService(Clock.fixed(time.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }
}
