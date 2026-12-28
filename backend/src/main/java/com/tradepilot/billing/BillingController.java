package com.tradepilot.billing;

import com.tradepilot.entity.User;
import com.stripe.exception.StripeException;
import jakarta.validation.Valid;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/billing")
public class BillingController {
    private final UsageLimitService usageLimitService;
    private final StripeBillingService stripeBillingService;

    @GetMapping("/subscription")
    public SubscriptionView subscription(@AuthenticationPrincipal User user) {
        return usageLimitService.currentSubscription(user);
    }

    @GetMapping("/usage")
    public BillingUsageResponse usage(@AuthenticationPrincipal User user) {
        return usageLimitService.currentUsage(user);
    }

    @PostMapping("/create-checkout-session")
    public CheckoutSessionResponse createCheckoutSession(@AuthenticationPrincipal User user, @RequestParam(defaultValue = "monthly") String billingCycle) throws StripeException {
        return new CheckoutSessionResponse(stripeBillingService.createCheckoutSession(user, billingCycle));
    }

    @PostMapping("/create-credit-pack-checkout-session")
    public CheckoutSessionResponse createCreditPackCheckoutSession(@AuthenticationPrincipal User user, @Valid @RequestBody CreditPackCheckoutRequest request) throws StripeException {
        return new CheckoutSessionResponse(stripeBillingService.createCreditPackCheckoutSession(user, request.packId(), request.after()));
    }

    @GetMapping("/checkout-status")
    public CheckoutStatus checkoutStatus(@AuthenticationPrincipal User user) throws StripeException {
        return stripeBillingService.checkoutStatus(user, false);
    }

    @PostMapping("/reconcile-checkout")
    public CheckoutStatus reconcileCheckout(@AuthenticationPrincipal User user) throws StripeException {
        return stripeBillingService.checkoutStatus(user, true);
    }

    @GetMapping("/credit-pack-fulfillment")
    public java.util.Map<String, Boolean> creditPackFulfillment(@AuthenticationPrincipal User user, @RequestParam String sessionId) {
        return java.util.Map.of("fulfilled", stripeBillingService.isCreditPackFulfilled(user, sessionId));
    }

    @PostMapping("/create-portal-session")
    public PortalSessionResponse createPortalSession(@AuthenticationPrincipal User user) throws StripeException {
        return new PortalSessionResponse(stripeBillingService.createPortalSession(user));
    }

    @java.lang.SuppressWarnings("all")
    public BillingController(final UsageLimitService usageLimitService, final StripeBillingService stripeBillingService) {
        this.usageLimitService = usageLimitService;
        this.stripeBillingService = stripeBillingService;
    }
}
