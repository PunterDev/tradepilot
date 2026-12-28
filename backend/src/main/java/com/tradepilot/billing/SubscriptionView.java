package com.tradepilot.billing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;

/** A fresh, authenticated entitlement decision. Billing cadence at activation is descriptive only. */
public record SubscriptionView(
        long ownerId, PlanType plan, SubscriptionStatus subscriptionStatus, boolean managed,
        boolean cancelAtPeriodEnd, Instant entitlementEndsAt, Instant checkedAt,
        boolean checkoutPending, String activationCycle, String checkoutReference) {
    private static final ObjectMapper JSON = new ObjectMapper();

    static String cycle(List<String> events) {
        if (events.size() != 1 || events.get(0) == null) return null;
        try {
            var event = JSON.readTree(events.get(0));
            if (event == null || !"STRIPE".equals(event.path("source").asText())
                    || !"checkout.session.completed".equals(event.path("stripeEventType").asText())) return null;
            String cycle = event.path("billingCycle").asText();
            return "MONTHLY".equals(cycle) || "YEARLY".equals(cycle) ? cycle : null;
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }
}
