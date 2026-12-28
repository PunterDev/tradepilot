package com.tradepilot.billing;

import com.tradepilot.entity.User;
import com.tradepilot.repository.UserRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubscriptionViewTests {
    private final LocalDateTime start = LocalDateTime.parse("2024-01-31T14:00");
    private final LocalDateTime end = start.plusYears(1);
    private final User owner = User.builder().plan(PlanType.PRO).subscriptionStatus(SubscriptionStatus.ACTIVE)
            .stripeCustomerId("local").stripeSubscriptionId("fixture")
            .currentPeriodStart(start).currentPeriodEnd(end).build();
    private final UserRepository users = mock(UserRepository.class);

    private UsageLimitService at(LocalDateTime now) {
        owner.setId(42L);
        when(users.findById(42L)).thenReturn(Optional.of(owner));
        return new UsageLimitService(null, null, null, null, users, null, null,
                new FeatureAccessService(Clock.fixed(now.toInstant(ZoneOffset.UTC), ZoneOffset.UTC)), null);
    }

    @Test
    void paidWindowAndEarlyCancellationUseTheExclusiveServerCutoff() {
        var cutoff = start.plusMonths(2);
        owner.setStripeCancelAt(cutoff);
        var access = at(cutoff.minusNanos(1000)).currentSubscription(owner);
        assertThat(access.plan()).isEqualTo(PlanType.PRO);
        assertThat(access.cancelAtPeriodEnd()).isTrue();
        assertThat(access.entitlementEndsAt()).isEqualTo(cutoff.toInstant(ZoneOffset.UTC));
        assertThat(at(cutoff).currentSubscription(owner).plan()).isEqualTo(PlanType.FREE);
        assertThat(at(cutoff.plusNanos(1000)).currentSubscription(owner).plan()).isEqualTo(PlanType.FREE);
        owner.setStripeCancelAt(null);
        owner.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        assertThat(at(end.minusNanos(1000)).currentSubscription(owner).plan()).isEqualTo(PlanType.PRO);
        assertThat(at(end).currentSubscription(owner).plan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void incompletePaidPeriodAndUnknownBalanceCannotAuthorizeSpending() {
        var service = at(start);
        owner.setCurrentPeriodEnd(null);
        assertThatThrownBy(() -> service.currentSubscription(owner)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.currentUsage(owner)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.requireCredits(owner, 1)).isInstanceOf(ResponseStatusException.class);
        owner.setCurrentPeriodEnd(end);
        owner.setPurchasedAiCreditsBalance(null);
        assertThatThrownBy(() -> service.getPurchasedCreditsBalance(owner)).isInstanceOf(ResponseStatusException.class);
        assertThat(service.currentSubscription(owner).plan()).isEqualTo(PlanType.PRO);
    }

    @Test
    void ownerIsReloadedWithoutReadingCreditsOrTrustingCallerPlan() {
        User input = new User();
        input.setId(42L);
        var service = at(start);
        String meta = """
                {"billingCycle":"YEARLY","source":"STRIPE","stripeEventType":"checkout.session.completed"}
                """;
        when(users.activationMetadata(42L, "fixture")).thenReturn(List.of(meta));
        assertThat(service.currentSubscription(input).activationCycle()).isEqualTo("YEARLY");
        assertThat(service.currentSubscription(input).ownerId()).isEqualTo(42L);
        assertThat(SubscriptionView.cycle(List.of(meta, meta))).isNull();
        assertThat(SubscriptionView.cycle(List.of("{"))).isNull();
        assertThat(SubscriptionView.cycle(List.of("{}"))).isNull();
        when(users.hasPendingCheckout(42L)).thenReturn(true);
        owner.setPlan(PlanType.FREE);
        owner.setSubscriptionStatus(SubscriptionStatus.CANCELED);
        assertThat(service.currentSubscription(input).checkoutPending()).isTrue();
        assertThat(service.currentSubscription(input).plan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void incompleteBindingDoesNotClaimFreeOrAllowACharge() {
        var service = at(start);
        owner.setStripeCustomerId(null);
        when(users.findByIdForUpdate(42L)).thenReturn(Optional.of(owner));
        assertThatThrownBy(() -> service.consumeCredits(owner, Feature.AI_TRADE_REVIEW, 1))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.currentSubscription(owner)).isInstanceOf(ResponseStatusException.class);
        owner.setStripeSubscriptionId(null);
        owner.setPlan(PlanType.FREE);
        assertThatThrownBy(() -> service.currentUsage(owner)).isInstanceOf(ResponseStatusException.class);
        owner.setSubscriptionStatus(SubscriptionStatus.NONE);
        assertThat(service.currentSubscription(owner).plan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void terminalCancellationAndStaleActivationCannotGrantAccess() {
        var service = at(start.plusDays(5));
        owner.setPlan(PlanType.FREE);
        owner.setSubscriptionStatus(SubscriptionStatus.CANCELED);
        assertThat(service.currentSubscription(owner).plan()).isEqualTo(PlanType.FREE);
        assertThat(SubscriptionView.cycle(List.of(""))).isNull();
        assertThat(SubscriptionView.cycle(List.of("""
                {"billingCycle":"YEARLY","source":"client","stripeEventType":"checkout.session.completed"}
                """))).isNull();
    }

    @Test
    void grantDoesNotRequireAnExternalSubscriptionAndEndsAtItsOwnCutoff() {
        owner.setStripeSubscriptionId(null);
        owner.setStripeCustomerId(null);
        owner.setProUntil(end);
        var service = at(start);
        assertThat(service.currentSubscription(owner).managed()).isFalse();
        assertThat(service.currentSubscription(owner).plan()).isEqualTo(PlanType.PRO);
        assertThat(at(end).currentSubscription(owner).plan()).isEqualTo(PlanType.FREE);
    }
}
