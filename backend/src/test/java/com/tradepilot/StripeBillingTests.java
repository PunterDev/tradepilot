package com.tradepilot;

import com.tradepilot.billing.AiCreditPack;
import com.tradepilot.billing.AiCreditPurchase;
import com.tradepilot.billing.AiCreditPurchaseRepository;
import com.tradepilot.billing.AiCreditPurchaseStatus;
import com.tradepilot.billing.AiCreditLimitExceededException;
import com.tradepilot.billing.Feature;
import com.tradepilot.billing.PlanLimitExceededException;
import com.tradepilot.billing.PlanType;
import com.tradepilot.billing.ProcessedStripeEventRepository;
import com.tradepilot.billing.StripeApiClient;
import com.tradepilot.billing.StripeBillingService;
import com.tradepilot.billing.StripeCheckoutAttempt;
import com.tradepilot.billing.StripeCheckoutAttemptRepository;
import com.tradepilot.billing.StripeCheckoutAttemptStatus;
import com.tradepilot.billing.SubscriptionStatus;
import com.tradepilot.billing.UsageLimitService;
import com.tradepilot.billing.UsageType;
import com.stripe.exception.InvalidRequestException;
import com.stripe.model.Charge;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import com.stripe.model.checkout.Session;
import com.tradepilot.dto.admin.AdminPlanChangeRequest;
import com.tradepilot.dto.account.TradingAccountRequest;
import com.tradepilot.dto.account.TradingAccountResponse;
import com.tradepilot.entity.User;
import com.tradepilot.featureusage.FeatureKey;
import com.tradepilot.featureusage.FeatureUsageAction;
import com.tradepilot.featureusage.FeatureUsageEvent;
import com.tradepilot.featureusage.FeatureUsageEventType;
import com.tradepilot.featureusage.FeatureUsageRepository;
import com.tradepilot.featurefunnel.FeatureFunnelCalculationMode;
import com.tradepilot.featurefunnel.FeatureFunnelKey;
import com.tradepilot.featurefunnel.FeatureFunnelService;
import com.tradepilot.featurefunnel.dto.FeatureFunnelSummaryResponse;
import com.tradepilot.enums.PropFirmType;
import com.tradepilot.enums.TradingAccountStatus;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.service.AdminUserService;
import com.tradepilot.service.TradingAccountService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.stripe.webhook-secret=whsec_test",
        "app.stripe.secret-key=sk_test_mock",
        "app.stripe.pro-price-id=price_test_pro",
        "app.stripe.pro-yearly-price-id=price_test_pro_yearly"
})
class StripeBillingTests {
    @Autowired MockMvc mockMvc;
    @Autowired org.springframework.jdbc.core.JdbcTemplate billingJdbc;
    @Autowired UserRepository userRepository;
    @Autowired TradingAccountService tradingAccountService;
    @Autowired AdminUserService adminUserService;
    @Autowired StripeBillingService stripeBillingService;
    @Autowired ProcessedStripeEventRepository processedStripeEventRepository;
    @Autowired StripeCheckoutAttemptRepository stripeCheckoutAttemptRepository;
    @Autowired AiCreditPurchaseRepository aiCreditPurchaseRepository;
    @Autowired FeatureUsageRepository featureUsageRepository;
    @Autowired FeatureFunnelService featureFunnelService;
    @Autowired UsageLimitService usageLimitService;
    @MockitoBean StripeApiClient stripeApiClient;
    @Autowired com.tradepilot.billing.AiCreditUsageRepository billingCreditUsage;
    @Autowired com.tradepilot.billing.FeatureAccessService billingAccess;
    @Autowired org.springframework.transaction.support.TransactionTemplate billingTransactions;

    @Test
    void lockedDebitsSelectTheWindowAtChargeTimeAcrossMonthlyResetAndExpiry() throws Exception {
        var anchor = LocalDateTime.of(2024, 1, 31, 23, 30);
        var monthlyReset = anchor.plusMonths(1);
        var paidEnd = anchor.plusYears(1);
        User annual = createProStripeUser("boundary-lock@example.invalid", "cus_boundary_lock");
        annual.setCurrentPeriodStart(anchor);
        annual.setCurrentPeriodEnd(paidEnd);
        userRepository.save(annual);

        var time = new java.util.concurrent.atomic.AtomicReference<Instant>();
        var mutable = new java.time.Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public java.time.Clock withZone(java.time.ZoneId zone) { return java.time.Clock.fixed(instant(), zone); }
            @Override public Instant instant() { return time.get(); }
        };
        var original = ReflectionTestUtils.getField(billingAccess, "clock");
        ReflectionTestUtils.setField(billingAccess, "clock", mutable);
        try {
            debitAcrossBoundary(annual, time, monthlyReset, false);
            assertThat(billingCreditUsage.sumCreditsByUserBetween(annual.getId(), anchor, monthlyReset, PlanType.PRO)).isEqualTo(100);
            assertThat(billingCreditUsage.sumCreditsByUserBetween(annual.getId(), monthlyReset, anchor.plusMonths(2), PlanType.PRO)).isEqualTo(100);
            debitAcrossBoundary(annual, time, paidEnd, true);
            assertThat(billingCreditUsage.sumCreditsByUserBetween(annual.getId(), paidEnd, paidEnd.plusMonths(1), PlanType.PRO)).isZero();
        } finally {
            ReflectionTestUtils.setField(billingAccess, "clock", original);
        }
    }

    private void debitAcrossBoundary(User user, java.util.concurrent.atomic.AtomicReference<Instant> time,
            LocalDateTime boundary, boolean expires) throws Exception {
        time.set(boundary.minusNanos(1000).toInstant(ZoneOffset.UTC));
        var firstDebit = new CountDownLatch(1);
        var secondStarted = new CountDownLatch(1);
        runConcurrently(List.of(
                () -> billingTransactions.executeWithoutResult(status -> {
                    usageLimitService.consumeCredits(user, Feature.DAILY_COACH, 100);
                    firstDebit.countDown();
                    try {
                        if (!secondStarted.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("second debit did not start");
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(ex);
                    }
                    time.set(boundary.toInstant(ZoneOffset.UTC));
                }),
                () -> {
                    assertThat(firstDebit.await(5, TimeUnit.SECONDS)).isTrue();
                    secondStarted.countDown();
                    if (expires) {
                        assertThatThrownBy(() -> usageLimitService.consumeCredits(user, Feature.DAILY_COACH, 100))
                                .isInstanceOf(com.tradepilot.billing.FeatureAccessException.class);
                    } else {
                        usageLimitService.consumeCredits(user, Feature.DAILY_COACH, 100);
                    }
                }));
    }

    @Test
    void annualCheckoutExcludesPriorAllowanceUsageAndPreservesPurchasedCredits() throws Exception {
        User user = createUser("annual-allowance-regression@example.invalid");
        prepareValidSubscriptionCheckout(user, "price_test_pro_yearly");
        var start = LocalDateTime.now(ZoneOffset.UTC).minusMonths(2).minusDays(2).withNano(0);
        when(stripeApiClient.retrieveSubscription("sub_test_123")).thenReturn(paidSubscription(
                "sub_test_123", "cus_test_123", "price_test_pro_yearly",
                start.toEpochSecond(ZoneOffset.UTC), start.plusYears(1).toEpochSecond(ZoneOffset.UTC)));
        postWebhook(checkoutCompletedPayload(user.getId()));
        User pro = userRepository.findById(user.getId()).orElseThrow();
        pro.setPurchasedAiCreditsBalance(23);
        userRepository.save(pro);
        billingCreditUsage.save(com.tradepilot.billing.AiCreditUsage.builder().userId(pro.getId())
                .feature(Feature.AI_TRADE_REVIEW).credits(100).monthlyCredits(100).purchasedCredits(0)
                .createdAt(start.plusMonths(1).plusDays(3)).build());
        assertThat(usageLimitService.getCreditsRemaining(pro)).isEqualTo(100);
        assertThat(usageLimitService.getUsage(pro).getResetDate()).isEqualTo(start.plusMonths(3).toLocalDate().toString());
        assertThat(usageLimitService.getUsage(pro).getEntitlementEndsAt()).isEqualTo(start.plusYears(1));
        usageLimitService.consumeCredits(pro, Feature.AI_TRADE_REVIEW, 100);
        assertThat(usageLimitService.getCreditsRemaining(pro)).isZero();
        assertThat(usageLimitService.getPurchasedCreditsBalance(pro)).isEqualTo(23);
    }

    @Test
    void expiredPaidPeriodCannotAuthorizeOrHideRecurringDebits() throws Exception {
        User user = createProStripeUser("expired-billing-regression@example.invalid", "cus_expired_regression");
        var end = LocalDateTime.now(ZoneOffset.UTC).minusDays(1);
        user.setCurrentPeriodStart(end.minusMonths(1));
        user.setCurrentPeriodEnd(end);
        user.setStripeCancelAtPeriodEnd(true);
        user.setPurchasedAiCreditsBalance(7);
        userRepository.save(user);
        postWebhook(invoicePaymentFailedPayload("evt_expired_regression", 21_000L, user.getStripeCustomerId(), user.getStripeSubscriptionId()));
        User expired = userRepository.findById(user.getId()).orElseThrow();
        assertThat(billingAccess.hasFeature(expired, Feature.DAILY_COACH)).isFalse();
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> usageLimitService.consumeCredits(expired, Feature.DAILY_COACH, 100))
                    .isInstanceOf(com.tradepilot.billing.FeatureAccessException.class);
            assertThatThrownBy(() -> usageLimitService.consumeCredits(expired, Feature.AI_TRADE_REVIEW, 100))
                    .isInstanceOf(AiCreditLimitExceededException.class);
        }
        usageLimitService.consumeCredits(expired, Feature.AI_TRADE_REVIEW, 1);
        assertThat(usageLimitService.getCreditsRemaining(expired)).isEqualTo(9);
        assertThat(usageLimitService.getPurchasedCreditsBalance(expired)).isEqualTo(7);
    }

    @Test
    void concurrentLastRecurringDebitIsCountedOnce() throws Exception {
        User user = createProStripeUser("locked-credit-regression@example.invalid", "cus_locked_credit_regression");
        usageLimitService.consumeCredits(user, Feature.AI_TRADE_REVIEW, 99);
        var debits = new java.util.concurrent.atomic.AtomicInteger();
        WebhookTask spend = () -> {
            try {
                usageLimitService.consumeCredits(userRepository.findById(user.getId()).orElseThrow(), Feature.AI_TRADE_REVIEW, 1);
                debits.incrementAndGet();
            } catch (AiCreditLimitExceededException expected) {
                // The second request sees the first debit in the ledger under the user lock.
            }
        };
        runConcurrently(List.of(spend, spend));
        assertThat(debits.get()).isEqualTo(1);
        assertThat(usageLimitService.getCreditsRemaining(user)).isZero();
    }

    @Test
    void standalonePaidInvoiceCannotActivateKnownFreeCustomer() throws Exception {
        User user = createUser("standalone-invoice-regression@example.invalid");
        user.setStripeCustomerId("cus_standalone_regression");
        userRepository.save(user);
        postWebhook("""
            {"id":"evt_standalone_regression","type":"invoice.payment_succeeded","data":{"object":{
            "id":"in_standalone_regression","status":"paid","billing_reason":"manual","customer":"cus_standalone_regression"}}}
            """);
        User verified = userRepository.findById(user.getId()).orElseThrow();
        assertThat(verified.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(verified.getStripeSubscriptionId()).isNull();
        assertThat(usageLimitService.getMonthlyCreditLimit(verified)).isEqualTo(10);
        verify(stripeApiClient, never()).retrieveSubscription(anyString());
    }

    @Test
    void supersededSubscriptionEventsCannotChangeReplacement() throws Exception {
        User user = createProStripeUser("superseded-billing-regression@example.invalid", "cus_replace_regression");
        String customer = user.getStripeCustomerId();
        String replacement = "sub_replacement_regression";
        saveCheckoutAttempt(user, "cs_old_regression", "monthly", LocalDateTime.now().plusMinutes(1));
        var old = paidSubscription(user.getStripeSubscriptionId(), customer, "price_test_pro", 1_780_272_000L, 1_782_864_000L);
        old.setStatus("canceled");
        when(stripeApiClient.retrieveSubscription(old.getId())).thenReturn(old);
        postWebhook(subscriptionDeletedPayload("evt_initial_deletion_regression", customer, old.getId()));
        assertThat(billingAccess.isPro(userRepository.findById(user.getId()).orElseThrow())).isFalse();
        when(stripeApiClient.retrieveCustomer(customer)).thenReturn(customer(customer, false));
        when(stripeApiClient.retrieveCheckoutSession("cs_old_regression")).thenReturn(
                verified(user, stripeCheckoutSession("cs_old_regression", customer, "subscription", "complete", null, old.getId())));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq(customer), eq("price_test_pro"), anyString(), anyLong()))
                .thenReturn(stripeCheckoutSession("cs_replacement_regression", customer, "subscription",
                        "open", "https://checkout.test/replacement", replacement));
        assertThat(stripeBillingService.createCheckoutSession(userRepository.findById(user.getId()).orElseThrow()))
                .isEqualTo("https://checkout.test/replacement");
        when(stripeApiClient.retrieveSubscription(replacement)).thenReturn(subscription(replacement, customer, "active"));
        postWebhook(checkoutCompletedPayload(user.getId()).replace("cs_test_123", "cs_replacement_regression")
                .replace("sub_test_123", replacement).replace("cus_test_123", customer));
        assertThat(userRepository.findById(user.getId()).orElseThrow().getStripeSubscriptionId()).isEqualTo(replacement);
        old.setStatus("active");
        when(stripeApiClient.retrieveSubscription(old.getId())).thenReturn(old);
        runConcurrently(List.of(
                () -> postWebhook(invoicePaymentSucceededPayload("evt_old_invoice_regression", 1000L, customer, old.getId())),
                () -> postWebhook(invoicePaymentFailedPayload("evt_old_failed_regression", 1001L, customer, old.getId())),
                () -> postWebhook(subscriptionDeletedPayload("evt_old_deleted_regression", customer, old.getId()))));
        old.setStatus("canceled");
        postWebhook(subscriptionUpdatedPayload("evt_old_update_regression", 2001L, customer, old.getId(), "active"));
        postWebhook(subscriptionDeletedPayload("evt_old_canceled_again_regression", 2002L, customer, old.getId()));
        User unchanged = userRepository.findById(user.getId()).orElseThrow();
        assertThat(unchanged.getStripeSubscriptionId()).isEqualTo(replacement);
        assertThat(billingAccess.isPro(unchanged)).isTrue();
        when(stripeApiClient.retrieveSubscription(replacement)).thenReturn(subscription(replacement, customer, "canceled"));
        String currentDeletion = subscriptionDeletedPayload("evt_current_deleted_regression",
                Instant.now().getEpochSecond() + 1, customer, replacement);
        postWebhook(currentDeletion);
        postWebhook(currentDeletion);
        assertThat(billingAccess.isPro(userRepository.findById(user.getId()).orElseThrow())).isFalse();
    }

    @Test
    void annualRenewalKeepsMonthlyAllowanceAfterCycleChange() throws Exception {
        var anchor = LocalDateTime.of(2025, 1, 1, 0, 0);
        var switchTime = anchor.plusDays(14);
        var renewal = switchTime.plusYears(1);
        User user = createProStripeUser("review-annual-reset@example.invalid", "cus_review_annual_reset");
        user.setCurrentPeriodStart(anchor);
        user.setCurrentPeriodEnd(anchor.plusMonths(1));
        userRepository.save(user);
        var original = ReflectionTestUtils.getField(billingAccess, "clock");
        try {
            reviewPaidInvoice(user, "evt_review_annual_switch", switchTime, renewal, "price_test_pro_yearly");
            var converted = userRepository.findById(user.getId()).orElseThrow();
            assertThat(converted.getCurrentPeriodStart()).isEqualTo(anchor);
            assertThat(converted.getCurrentPeriodEnd()).isEqualTo(renewal);
            reviewSetClock(anchor.plusYears(1).plusDays(1));
            usageLimitService.consumeCredits(converted, Feature.AI_TRADE_REVIEW, 100);
            assertThat(usageLimitService.getCreditsRemaining(converted)).isZero();
            reviewSetClock(renewal);
            reviewPaidInvoice(converted, "evt_review_annual_renewal", renewal, renewal.plusYears(1), "price_test_pro_yearly");
            var renewed = userRepository.findById(user.getId()).orElseThrow();
            assertThat(renewed.getCurrentPeriodStart()).isEqualTo(anchor);
            assertThat(usageLimitService.getCreditsRemaining(renewed)).isZero();
            reviewPaidInvoice(renewed, "evt_review_annual_renewal", renewal, renewal.plusYears(1), "price_test_pro_yearly");
            assertThat(usageLimitService.getCreditsRemaining(userRepository.findById(user.getId()).orElseThrow())).isZero();
            reviewSetClock(anchor.plusYears(1).plusMonths(1));
            assertThat(usageLimitService.getCreditsRemaining(renewed)).isEqualTo(100);
        } finally {
            ReflectionTestUtils.setField(billingAccess, "clock", original);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void verifiedMonthlyConversionEndsAtFailedRenewalRegardlessOfDeliveryOrder(boolean failureFirst) throws Exception {
        String suffix = failureFirst ? "delayed" : "ordered";
        User user = createProStripeUser("conversion-" + suffix + "@example.invalid", "cus_conversion_" + suffix);
        var annualStart = LocalDateTime.of(2025, 1, 1, 0, 0);
        var monthlyStart = annualStart.plusMonths(6);
        var verifiedEnd = monthlyStart.plusMonths(1);
        var unpaidEnd = verifiedEnd.plusMonths(1);
        user.setCurrentPeriodStart(annualStart);
        user.setCurrentPeriodEnd(annualStart.plusYears(1));
        userRepository.save(user);
        String paidId = "evt_conversion_paid_" + suffix;
        String failedId = "evt_conversion_failed_" + suffix;
        String invoiceId = "in_" + failedId;
        String paid = invoicePaymentSucceededPayload(paidId, monthlyStart.toEpochSecond(ZoneOffset.UTC),
                user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("1780272000", Long.toString(monthlyStart.toEpochSecond(ZoneOffset.UTC)))
                .replace("1782864000", Long.toString(verifiedEnd.toEpochSecond(ZoneOffset.UTC)));
        String failure = invoicePaymentFailedPayload(failedId, verifiedEnd.toEpochSecond(ZoneOffset.UTC),
                user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("1780272000", Long.toString(verifiedEnd.toEpochSecond(ZoneOffset.UTC)))
                .replace("1782864000", Long.toString(unpaidEnd.toEpochSecond(ZoneOffset.UTC)))
                .replace("\"status\": \"open\"", "\"status\": \"open\", \"billing_reason\": \"subscription_cycle\", \"paid\": false");
        var active = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro",
                monthlyStart.toEpochSecond(ZoneOffset.UTC), verifiedEnd.toEpochSecond(ZoneOffset.UTC));
        active.setLatestInvoice("in_" + paidId);
        var pastDue = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro",
                verifiedEnd.toEpochSecond(ZoneOffset.UTC), unpaidEnd.toEpochSecond(ZoneOffset.UTC));
        pastDue.setLatestInvoice(invoiceId);
        pastDue.setStatus("past_due");
        var failureObject = new com.fasterxml.jackson.databind.ObjectMapper().readTree(failure).path("data").path("object");
        when(stripeApiClient.retrieveInvoice(invoiceId))
                .thenReturn(com.stripe.net.ApiResource.GSON.fromJson(failureObject.toString(), Invoice.class));

        var original = ReflectionTestUtils.getField(billingAccess, "clock");
        try {
            if (!failureFirst) {
                reviewSetClock(monthlyStart);
                when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(active);
                postWebhook(paid);
            }
            reviewSetClock(verifiedEnd);
            when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(pastDue);
            postWebhook(failure);
            if (failureFirst) {
                String nonAdjacent = paid.replace(paidId, "evt_conversion_non_adjacent")
                        .replace(Long.toString(monthlyStart.toEpochSecond(ZoneOffset.UTC)),
                                Long.toString(monthlyStart.minusMonths(1).toEpochSecond(ZoneOffset.UTC)))
                        .replace(Long.toString(verifiedEnd.toEpochSecond(ZoneOffset.UTC)),
                                Long.toString(monthlyStart.toEpochSecond(ZoneOffset.UTC)));
                postWebhook(nonAdjacent);
                assertThat(userRepository.findById(user.getId()).orElseThrow().getCurrentPeriodEnd())
                        .isEqualTo(annualStart.plusYears(1));
                postWebhook(paid);
            }
            var reconciled = userRepository.findById(user.getId()).orElseThrow();
            assertThat(reconciled.getCurrentPeriodEnd()).isEqualTo(verifiedEnd);
            assertThat(reconciled.getCurrentPeriodStart()).isEqualTo(annualStart);
            assertThat(reconciled.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
            assertThat(billingAccess.isPro(reconciled)).isFalse();
            assertThat(usageLimitService.getCreditsRemaining(reconciled)).isEqualTo(10);
            postWebhook(paid);
            assertThat(usageLimitService.getCreditsRemaining(userRepository.findById(user.getId()).orElseThrow())).isEqualTo(10);
            var unrelated = paidSubscription("sub_unrelated_" + suffix, user.getStripeCustomerId(), "price_test_pro",
                    monthlyStart.toEpochSecond(ZoneOffset.UTC), unpaidEnd.toEpochSecond(ZoneOffset.UTC));
            when(stripeApiClient.retrieveSubscription(unrelated.getId())).thenReturn(unrelated);
            postWebhook(paid.replace(paidId, "evt_unrelated_" + suffix)
                    .replace(user.getStripeSubscriptionId(), unrelated.getId()));
            var current = userRepository.findById(user.getId()).orElseThrow();
            assertThat(current.getStripeSubscriptionId()).isEqualTo(user.getStripeSubscriptionId());
            assertThat(current.getCurrentPeriodEnd()).isEqualTo(verifiedEnd);
            assertThat(billingAccess.isPro(current)).isFalse();
        } finally {
            ReflectionTestUtils.setField(billingAccess, "clock", original);
        }
    }

    @Test
    void verifiedMonthlyConversionCanNarrowCoverageAfterNewerLifecycleUpdate() throws Exception {
        var annualStart = LocalDateTime.of(2025, 1, 1, 0, 0);
        var switchTime = annualStart.plusMonths(6);
        var monthlyEnd = switchTime.plusMonths(1);
        User user = createProStripeUser("conversion-active-delay@example.invalid", "cus_conversion_active_delay");
        user.setCurrentPeriodStart(annualStart);
        user.setCurrentPeriodEnd(annualStart.plusYears(1));
        userRepository.save(user);
        var verified = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro",
                switchTime.toEpochSecond(ZoneOffset.UTC), monthlyEnd.toEpochSecond(ZoneOffset.UTC));
        verified.setLatestInvoice("in_evt_conversion_active_paid");
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(verified);
        postWebhook(subscriptionUpdatedPayload("evt_conversion_active_update",
                switchTime.plusSeconds(1).toEpochSecond(ZoneOffset.UTC), user.getStripeCustomerId(),
                user.getStripeSubscriptionId(), "active"));
        postWebhook(invoicePaymentSucceededPayload("evt_conversion_active_paid", switchTime.toEpochSecond(ZoneOffset.UTC),
                user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("1780272000", Long.toString(switchTime.toEpochSecond(ZoneOffset.UTC)))
                .replace("1782864000", Long.toString(monthlyEnd.toEpochSecond(ZoneOffset.UTC))));
        var persisted = userRepository.findById(user.getId()).orElseThrow();
        assertThat(persisted.getCurrentPeriodEnd()).isEqualTo(monthlyEnd);
        assertThat(persisted.getCurrentPeriodStart()).isEqualTo(annualStart);
        assertThat(persisted.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void shorterVerifiedCoverageExpiresExactlyAndRejectsOlderPaidInvoices() throws Exception {
        var start = LocalDateTime.of(2025, 1, 1, 0, 0);
        var switchTime = start.plusMonths(6);
        var monthlyEnd = switchTime.plusMonths(1);
        User user = createProStripeUser("review-shorter-period@example.invalid", "cus_review_shorter_period");
        user.setCurrentPeriodStart(start);
        user.setCurrentPeriodEnd(start.plusYears(1));
        userRepository.save(user);
        var original = ReflectionTestUtils.getField(billingAccess, "clock");
        try {
            reviewSetClock(switchTime);
            reviewPaidInvoice(user, "evt_review_monthly_switch", switchTime, monthlyEnd, "price_test_pro");
            var persisted = userRepository.findById(user.getId()).orElseThrow();
            assertThat(persisted.getCurrentPeriodEnd()).isEqualTo(monthlyEnd);
            reviewPaidInvoice(user, "evt_review_monthly_switch", switchTime, monthlyEnd, "price_test_pro");
            reviewSetClock(monthlyEnd.minusNanos(1000));
            assertThat(billingAccess.isPro(persisted)).isTrue();
            var pastDue = new Subscription();
            pastDue.setId(user.getStripeSubscriptionId());
            pastDue.setCustomer(user.getStripeCustomerId());
            pastDue.setStatus("past_due");
            when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(pastDue);
            reviewSetClock(monthlyEnd);
            postWebhook(invoicePaymentFailedPayload("evt_review_monthly_failed", monthlyEnd.toEpochSecond(ZoneOffset.UTC),
                    user.getStripeCustomerId(), user.getStripeSubscriptionId()));
            persisted = userRepository.findById(user.getId()).orElseThrow();
            assertThat(persisted.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
            assertThat(billingAccess.isPro(persisted)).isFalse();
            assertThat(usageLimitService.getCreditsRemaining(persisted)).isEqualTo(10);
            reviewPaidInvoice(user, "evt_review_old_annual", start, start.plusYears(1), "price_test_pro_yearly");
            var afterStale = userRepository.findById(user.getId()).orElseThrow();
            assertThat(afterStale.getCurrentPeriodEnd()).isEqualTo(monthlyEnd);
            assertThat(billingAccess.isPro(afterStale)).isFalse();
        } finally {
            ReflectionTestUtils.setField(billingAccess, "clock", original);
        }
    }

    @Test
    void inFlightSameSecondPaidInvoiceCannotRestoreSupersededCoverage() throws Exception {
        User user = createProStripeUser("review-tied-paid@example.invalid", "cus_review_tied_paid");
        var originalStart = LocalDateTime.of(2025, 1, 1, 0, 0);
        var switchTime = originalStart.plusMonths(6);
        var shorterEnd = switchTime.plusMonths(1);
        user.setCurrentPeriodStart(originalStart);
        user.setCurrentPeriodEnd(originalStart.plusYears(1));
        userRepository.save(user);
        long created = switchTime.toEpochSecond(ZoneOffset.UTC);
        var old = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro_yearly",
                originalStart.toEpochSecond(ZoneOffset.UTC), originalStart.plusYears(1).toEpochSecond(ZoneOffset.UTC));
        old.setLatestInvoice("in_evt_tied_old_paid");
        var current = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro",
                created, shorterEnd.toEpochSecond(ZoneOffset.UTC));
        current.setLatestInvoice("in_evt_tied_current_paid");
        var firstRead = new java.util.concurrent.CountDownLatch(1);
        var deliverOld = new java.util.concurrent.CountDownLatch(1);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenAnswer(ignored -> {
            if (reads.incrementAndGet() == 1) {
                firstRead.countDown();
                if (!deliverOld.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Synthetic event ordering timed out");
                }
                return old;
            }
            return current;
        });
        String oldInvoice = invoicePaymentSucceededPayload("evt_tied_old_paid", created,
                user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("price_test_pro", "price_test_pro_yearly")
                .replace("1780272000", Long.toString(originalStart.toEpochSecond(ZoneOffset.UTC)))
                .replace("1782864000", Long.toString(originalStart.plusYears(1).toEpochSecond(ZoneOffset.UTC)));
        String currentInvoice = invoicePaymentSucceededPayload("evt_tied_current_paid", created,
                user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("1780272000", Long.toString(created))
                .replace("1782864000", Long.toString(shorterEnd.toEpochSecond(ZoneOffset.UTC)));
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var delayed = worker.submit(() -> { postWebhook(oldInvoice); return null; });
            assertThat(firstRead.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            postWebhook(currentInvoice);
            deliverOld.countDown();
            delayed.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(userRepository.findById(user.getId()).orElseThrow().getCurrentPeriodEnd()).isEqualTo(shorterEnd);
            assertThat(reads.get()).isEqualTo(3);
        } finally {
            deliverOld.countDown();
            worker.shutdownNow();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void delayedTiedNegativeSnapshotCannotRevokeVerifiedCoverage(boolean lifecycle) throws Exception {
        String id = "tied_negative_" + lifecycle;
        User user = createProStripeUser(id + "@example.invalid", "cus_" + id);
        var from = LocalDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0);
        var to = from.plusMonths(1);
        user.setCurrentPeriodStart(from);
        user.setCurrentPeriodEnd(to);
        userRepository.save(user);
        long start = from.toEpochSecond(ZoneOffset.UTC);
        long end = to.toEpochSecond(ZoneOffset.UTC);
        long created = Instant.now().getEpochSecond();
        var current = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro", start, end);
        current.setLatestInvoice("in_evt_paid_" + id);
        var unpaid = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro", start, end);
        unpaid.setStatus("unpaid");
        var oldSnapshotRead = new CountDownLatch(1);
        var resumeOldEvent = new CountDownLatch(1);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenAnswer(ignored -> {
            if (reads.incrementAndGet() == 1) {
                oldSnapshotRead.countDown();
                assertThat(resumeOldEvent.await(8, TimeUnit.SECONDS)).isTrue();
                return unpaid;
            }
            return current;
        });
        String outdated = lifecycle
                ? subscriptionUpdatedPayload("evt_old_" + id, created, user.getStripeCustomerId(), user.getStripeSubscriptionId(), "unpaid")
                : invoicePaymentFailedPayload("evt_old_" + id, created, user.getStripeCustomerId(), user.getStripeSubscriptionId());
        String verified = invoicePaymentSucceededPayload("evt_paid_" + id, created,
                user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("1780272000", Long.toString(start)).replace("1782864000", Long.toString(end));

        var executor = Executors.newSingleThreadExecutor();
        try {
            var delayed = executor.submit(() -> { postWebhook(outdated); return null; });
            assertThat(oldSnapshotRead.await(5, TimeUnit.SECONDS)).isTrue();
            postWebhook(verified);
            resumeOldEvent.countDown();
            delayed.get(8, TimeUnit.SECONDS);
            var preserved = userRepository.findById(user.getId()).orElseThrow();
            assertThat(preserved.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
            assertThat(billingAccess.isPro(preserved)).isTrue();
            assertThat(reads.get()).isEqualTo(3);

            when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(unpaid);
            postWebhook(invoicePaymentFailedPayload("evt_authoritative_" + id, created + 1,
                    user.getStripeCustomerId(), user.getStripeSubscriptionId()));
            var failed = userRepository.findById(user.getId()).orElseThrow();
            assertThat(failed.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
            assertThat(billingAccess.isPro(failed)).isFalse();
        } finally {
            resumeOldEvent.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void tiedFailureWithUnavailableFreshAuthorityRemainsRetryable() throws Exception {
        User user = createProStripeUser("tied-retry@example.invalid", "cus_tied_retry");
        var from = LocalDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0);
        var end = from.plusMonths(1);
        user.setCurrentPeriodStart(from);
        user.setCurrentPeriodEnd(end);
        userRepository.save(user);
        long created = from.toEpochSecond(ZoneOffset.UTC);
        reviewPaidInvoice(user, "evt_tied_retry_paid", from, end, "price_test_pro");
        var active = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro",
                created, end.toEpochSecond(ZoneOffset.UTC));
        var old = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro",
                created, end.toEpochSecond(ZoneOffset.UTC));
        old.setStatus("unpaid");
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(old, null, active, active);
        String failure = invoicePaymentFailedPayload("evt_tied_retry_failed", created,
                user.getStripeCustomerId(), user.getStripeSubscriptionId());
        postWebhookExpect(failure, status().isInternalServerError());
        assertThat(processedStripeEventRepository.existsByEventId("evt_tied_retry_failed")).isFalse();
        assertThat(billingAccess.isPro(userRepository.findById(user.getId()).orElseThrow())).isTrue();
        postWebhook(failure);
        assertThat(processedStripeEventRepository.existsByEventId("evt_tied_retry_failed")).isTrue();
        assertThat(billingAccess.isPro(userRepository.findById(user.getId()).orElseThrow())).isTrue();
    }

    @Test
    void backwardOverlappingProviderPeriodKeepsExhaustedAllowanceUntilOriginalReset() throws Exception {
        var anchor = LocalDateTime.of(2025, 1, 15, 0, 0);
        var originalEnd = anchor.plusMonths(1);
        var earlier = anchor.minusDays(21);
        var correctedEnd = earlier.plusYears(1);
        User user = createProStripeUser("backward-overlap@example.invalid", "cus_backward_overlap");
        user.setCurrentPeriodStart(anchor);
        user.setCurrentPeriodEnd(originalEnd);
        user.setPurchasedAiCreditsBalance(11);
        userRepository.save(user);
        var original = ReflectionTestUtils.getField(billingAccess, "clock");
        try {
            reviewSetClock(anchor.plusDays(1));
            usageLimitService.consumeCredits(user, Feature.AI_TRADE_REVIEW, 100);
            long created = anchor.plusDays(2).toEpochSecond(ZoneOffset.UTC);
            var corrected = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro_yearly",
                    earlier.toEpochSecond(ZoneOffset.UTC), correctedEnd.toEpochSecond(ZoneOffset.UTC));
            corrected.setLatestInvoice("in_evt_backward_paid");
            when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(corrected);
            String invoice = invoicePaymentSucceededPayload("evt_backward_paid", created,
                    user.getStripeCustomerId(), user.getStripeSubscriptionId()).replace("price_test_pro", "price_test_pro_yearly")
                    .replace("1780272000", Long.toString(earlier.toEpochSecond(ZoneOffset.UTC)))
                    .replace("1782864000", Long.toString(correctedEnd.toEpochSecond(ZoneOffset.UTC)));
            postWebhook(invoice);
            postWebhook(invoice);
            postWebhook(invoice.replace("evt_backward_paid", "evt_backward_older")
                    .replace(Long.toString(created), Long.toString(created - 1)));
            var reloaded = userRepository.findById(user.getId()).orElseThrow();
            assertThat(reloaded.getCurrentPeriodEnd()).isEqualTo(correctedEnd);
            reviewSetClock(earlier.plusMonths(1));
            assertThat(usageLimitService.getCreditsRemaining(reloaded)).isZero();
            reviewSetClock(originalEnd.minusNanos(1000));
            assertThat(usageLimitService.getCreditsRemaining(reloaded)).isZero();
            reviewSetClock(originalEnd);
            assertThat(usageLimitService.getCreditsRemaining(reloaded)).isEqualTo(100);
            assertThat(reloaded.getPurchasedAiCreditsBalance()).isEqualTo(11);

            var afterGap = correctedEnd.plusDays(2);
            reviewSetClock(afterGap);
            reviewPaidInvoice(user, "evt_backward_after_gap", afterGap, afterGap.plusMonths(1), "price_test_pro");
            var restarted = userRepository.findById(user.getId()).orElseThrow();
            assertThat(restarted.getCurrentPeriodStart()).isEqualTo(afterGap);
            assertThat(usageLimitService.getCreditsRemaining(restarted)).isEqualTo(100);
        } finally {
            ReflectionTestUtils.setField(billingAccess, "clock", original);
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(
            named = "SPRING_DATASOURCE_DRIVER_CLASS_NAME", matches = "org\\.postgresql\\.Driver")
    void concurrentFirstCheckoutAndInvoiceShareCustomerLockBeforeSubscriptionState() throws Exception {
        User user = createUser("deadlock-checkout-invoice@example.invalid");
        user.setStripeCustomerId("cus_first_checkout_and_invoice");
        userRepository.save(user);
        String subscriptionId = "sub_first_checkout_and_invoice";
        long created = Instant.now().getEpochSecond();
        long start = created - 60;
        long end = start + 2_592_000;
        var verified = paidSubscription(subscriptionId, user.getStripeCustomerId(), "price_test_pro", start, end);
        verified.setLatestInvoice("in_evt_first_invoice_lock_order");
        var checkoutInProvider = new CountDownLatch(1);
        var releaseCheckout = new CountDownLatch(1);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        when(stripeApiClient.retrieveSubscription(subscriptionId)).thenAnswer(ignored -> {
            if (reads.incrementAndGet() == 1) {
                checkoutInProvider.countDown();
                assertThat(releaseCheckout.await(8, TimeUnit.SECONDS)).isTrue();
            }
            return verified;
        });
        String checkout = checkoutCompletedPayload(user.getId()).replace("cus_test_123", user.getStripeCustomerId())
                .replace("sub_test_123", subscriptionId).replace("cs_test_123", "cs_first_checkout_and_invoice")
                .replaceFirst("\"created\": \\d+", "\"created\": " + created);
        String invoice = invoicePaymentSucceededPayload("evt_first_invoice_lock_order", created, user.getStripeCustomerId(), subscriptionId)
                .replace("1780272000", Long.toString(start)).replace("1782864000", Long.toString(end));

        var executor = Executors.newFixedThreadPool(2);
        try {
            var checkoutResult = executor.submit(() -> { postWebhook(checkout); return null; });
            assertThat(checkoutInProvider.await(5, TimeUnit.SECONDS)).isTrue();
            var invoiceResult = executor.submit(() -> { postWebhook(invoice); return null; });
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
            int waiting;
            do {
                waiting = billingJdbc.queryForObject("""
                        select count(*) from pg_stat_activity where datname = current_database()
                            and wait_event_type = 'Lock'
                            and (query ilike '%users%' or query ilike '%stripe_subscription_states%')
                        """, Integer.class);
                if (waiting > 0) break;
                Thread.sleep(20);
            } while (System.nanoTime() < deadline);
            assertThat(waiting).isPositive();
            releaseCheckout.countDown();
            checkoutResult.get(8, TimeUnit.SECONDS);
            invoiceResult.get(8, TimeUnit.SECONDS);

            User active = userRepository.findById(user.getId()).orElseThrow();
            assertThat(active.getStripeSubscriptionId()).isEqualTo(subscriptionId);
            assertThat(active.getCurrentPeriodEnd()).isEqualTo(LocalDateTime.ofEpochSecond(end, 0, ZoneOffset.UTC));
            assertThat(billingAccess.isPro(active)).isTrue();
            assertThat(usageLimitService.getCreditsRemaining(active)).isEqualTo(100);
            assertThat(processedStripeEventRepository.existsByEventId("evt_checkout_" + user.getId())).isTrue();
            assertThat(processedStripeEventRepository.existsByEventId("evt_first_invoice_lock_order")).isTrue();
            assertThat(billingJdbc.queryForObject("select count(*) from stripe_subscription_states where subscription_id = ?",
                    Long.class, subscriptionId)).isEqualTo(1);
        } finally {
            releaseCheckout.countDown();
            executor.shutdownNow();
        }
    }

    private void reviewSetClock(LocalDateTime time) {
        ReflectionTestUtils.setField(billingAccess, "clock", java.time.Clock.fixed(time.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
    }

    private void reviewPaidInvoice(User user, String eventId, LocalDateTime start, LocalDateTime end, String price) throws Exception {
        long from = start.toEpochSecond(ZoneOffset.UTC);
        long to = end.toEpochSecond(ZoneOffset.UTC);
        var subscription = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), price, from, to);
        subscription.setLatestInvoice("in_" + eventId);
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(subscription);
        postWebhook(invoicePaymentSucceededPayload(eventId, from, user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("price_test_pro", price)
                .replace("1780272000", Long.toString(from))
                .replace("1782864000", Long.toString(to)));
    }

    @Test
    void overlappingAnnualPlanChangePreservesTheAlreadySpentMonthlyAllowance() throws Exception {
        User user = createProStripeUser("cycle-transition-regression@example.invalid", "cus_cycle_transition");
        var start = LocalDateTime.now(ZoneOffset.UTC).minusDays(2).withNano(0);
        user.setCurrentPeriodStart(start);
        user.setCurrentPeriodEnd(start.plusMonths(1));
        userRepository.save(user);
        usageLimitService.consumeCredits(user, Feature.AI_TRADE_REVIEW, 100);
        var annualStart = start.plusDays(1);
        long from = annualStart.toEpochSecond(ZoneOffset.UTC);
        long to = annualStart.plusYears(1).toEpochSecond(ZoneOffset.UTC);
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId())).thenReturn(
                paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro_yearly", from, to));
        String payload = invoicePaymentSucceededPayload("evt_cycle_transition", 1200L,
                user.getStripeCustomerId(), user.getStripeSubscriptionId()).replace("price_test_pro", "price_test_pro_yearly")
                .replace("1780272000", Long.toString(from)).replace("1782864000", Long.toString(to));
        postWebhook(payload);
        User changed = userRepository.findById(user.getId()).orElseThrow();
        assertThat(changed.getCurrentPeriodStart()).isEqualTo(start);
        assertThat(changed.getCurrentPeriodEnd()).isEqualTo(annualStart.plusYears(1));
        assertThat(usageLimitService.getCreditsRemaining(changed)).isZero();
    }

    @Test
    void annualPaidRenewalVerifiesInvoicePriceAndCanRetryAfterLookupFailure() throws Exception {
        User user = createUser("annual-renewal-regression@example.invalid");
        user.setStripeCustomerId("cus_annual_renewal_regression");
        user.setStripeSubscriptionId("sub_annual_renewal_regression");
        userRepository.save(user);
        var start = LocalDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0);
        long from = start.toEpochSecond(ZoneOffset.UTC);
        long to = start.plusYears(1).toEpochSecond(ZoneOffset.UTC);
        var verified = paidSubscription(user.getStripeSubscriptionId(), user.getStripeCustomerId(), "price_test_pro_yearly", from, to);
        when(stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId()))
                .thenThrow(new InvalidRequestException("test provider timeout", null, null, null, 503, null))
                .thenReturn(verified);
        String eventId = "evt_annual_renewal_regression";
        String payload = invoicePaymentSucceededPayload(eventId, 1200L, user.getStripeCustomerId(), user.getStripeSubscriptionId())
                .replace("price_test_pro", "price_test_pro_yearly")
                .replace("1780272000", Long.toString(from)).replace("1782864000", Long.toString(to));
        assertThatThrownBy(() -> stripeBillingService.handleWebhook(payload, stripeSignature(payload)))
                .hasMessageContaining("Stripe subscription reconciliation failed");
        assertThat(processedStripeEventRepository.existsByEventId(eventId)).isFalse();
        postWebhook(payload.replace(eventId, "evt_unrelated_price").replace("price_test_pro_yearly", "price_unrelated"));
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPlan()).isEqualTo(PlanType.FREE);
        postWebhook(payload);
        postWebhook(payload);
        User active = userRepository.findById(user.getId()).orElseThrow();
        assertThat(billingAccess.isPro(active)).isTrue();
        assertThat(active.getCurrentPeriodEnd()).isEqualTo(start.plusYears(1));
    }

    @Test
    void createCheckoutRequiresAuth() throws Exception {
        mockMvc.perform(post("/api/billing/create-checkout-session"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void webhookRejectsInvalidSignature() throws Exception {
        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", "t=1,v1=not-valid")
                        .content(checkoutCompletedPayload(999L)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void webhookPostIsPublicAndInvalidSignatureReturnsBadRequestNotForbidden() throws Exception {
        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest());
    }

    @Test
    void checkoutCompletedUpgradesUserToPro() throws Exception {
        User user = createUser("stripe-checkout@example.com");
        prepareValidSubscriptionCheckout(user, "price_test_pro");
        StripeCheckoutAttempt attempt = saveCheckoutAttempt(user, "cs_test_123", "monthly", LocalDateTime.now().plusMinutes(1));
        String payload = checkoutCompletedPayload(user.getId());

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_test_123");
        assertThat(updated.getStripeSubscriptionId()).isEqualTo("sub_test_123");
        assertThat(processedStripeEventRepository.existsByEventId("evt_checkout_" + user.getId())).isTrue();
        assertThat(stripeCheckoutAttemptRepository.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo(StripeCheckoutAttemptStatus.COMPLETED);
        assertLifecycleEventCount(user, FeatureKey.PLAYBOOK, FeatureUsageAction.CHECKOUT_COMPLETED, 1);
        assertLifecycleEventCount(user, FeatureKey.PLAYBOOK, FeatureUsageAction.SUBSCRIPTION_ACTIVATED, 1);
    }

    @Test
    void checkoutCompletedWithYearlyProPriceUpgradesUserToPro() throws Exception {
        User user = createUser("stripe-checkout-yearly@example.com");
        prepareValidSubscriptionCheckout(user, "price_test_pro_yearly");

        postWebhook(checkoutCompletedPayload(user.getId()));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(lifecycleEvents(user, FeatureUsageAction.SUBSCRIPTION_ACTIVATED)).singleElement()
                .extracting(FeatureUsageEvent::getMetadataJson).asString().contains("YEARLY");
    }

    @Test
    void authoritativeSubscriptionEventsCompleteTheExistingUpgradeFunnel() throws Exception {
        User user = createUser("stripe-funnel-upgrade@example.com");
        recordUpgradeFunnelPrelude(user);
        prepareValidSubscriptionCheckout(user, "price_test_pro");
        when(stripeApiClient.retrieveCustomer("cus_test_123")).thenReturn(customer("cus_test_123", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_test_123"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(stripeCheckoutSession("cs_test_123", "cus_test_123", "subscription", "open", "https://checkout.test/upgrade", "sub_test_123"));
        stripeBillingService.createCheckoutSession(user);

        postWebhook(checkoutCompletedPayload(user.getId()));

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin", "N/A", AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
        try {
            FeatureFunnelSummaryResponse summary = featureFunnelService.detail(
                    FeatureFunnelKey.FREE_TO_PRO_UPGRADE, "LAST_30_DAYS", null, null, null, null,
                    false, true, FeatureFunnelCalculationMode.UNIQUE_USERS, null);
            assertThat(summary.completedUsers()).isEqualTo(1);
            assertThat(summary.steps()).allSatisfy(step -> assertThat(step.usersReached()).isEqualTo(1));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void authoritativeCreditPurchaseEventsCompleteTheExistingCreditFunnel() throws Exception {
        User user = createProStripeUser("stripe-funnel-credits@example.com", "cus_credit_funnel");
        usageLimitService.consumeCredits(user, Feature.DAILY_COACH, 100);
        assertThatThrownBy(() -> usageLimitService.enforceAiUsage(user, UsageType.DAILY_COACH))
                .isInstanceOf(AiCreditLimitExceededException.class);

        when(stripeApiClient.retrieveCustomer("cus_credit_funnel")).thenReturn(customer("cus_credit_funnel", false));
        when(stripeApiClient.createCreditPackCheckoutSession(
                argThat(owner -> owner != null && user.getId().equals(owner.getId())),
                eq("cus_credit_funnel"), eq(AiCreditPack.STARTER_25), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_credit_funnel", "https://checkout.test/credit-funnel"));
        stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.STARTER_25);
        postWebhook(creditPackCheckoutCompletedPayload(user.getId(), "evt_credit_funnel", "cs_credit_funnel", AiCreditPack.STARTER_25,
                "cus_credit_funnel", "payment", "paid", "usd", 999));
        usageLimitService.consumeCredits(userRepository.findById(user.getId()).orElseThrow(), Feature.DAILY_COACH, 2);

        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                "admin", "N/A", AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
        try {
            FeatureFunnelSummaryResponse summary = featureFunnelService.detail(
                    FeatureFunnelKey.AI_CREDIT_PURCHASE, "LAST_30_DAYS", null, null, null, null,
                    false, true, FeatureFunnelCalculationMode.UNIQUE_USERS, null);
            assertThat(summary.completedUsers()).isEqualTo(1);
            assertThat(summary.steps()).allSatisfy(step -> assertThat(step.usersReached()).isEqualTo(1));
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void checkoutCompletedWithUnknownProPriceDoesNotGrantPro() throws Exception {
        User user = createUser("stripe-checkout-unknown-price@example.com");
        prepareValidSubscriptionCheckout(user, "price_unrelated");

        postWebhook(checkoutCompletedPayload(user.getId()));

        assertThat(userRepository.findById(user.getId()).orElseThrow().getPlan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void checkoutCompletedWithWrongStripeCustomerDoesNotGrantPro() throws Exception {
        User user = createUser("stripe-checkout-wrong-customer@example.com");
        user.setStripeCustomerId("cus_test_123");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_test_123"))
                .thenReturn(subscriptionWithPrice("sub_test_123", "cus_other_customer", "active", "price_test_pro"));

        postWebhook(checkoutCompletedPayload(user.getId()));

        assertThat(userRepository.findById(user.getId()).orElseThrow().getPlan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void checkoutCompletedWithUnacceptableSubscriptionStatusDoesNotGrantPro() throws Exception {
        User user = createUser("stripe-checkout-incomplete@example.com");
        prepareValidSubscriptionCheckout(user, "price_test_pro", "incomplete");

        postWebhook(checkoutCompletedPayload(user.getId()));

        assertThat(userRepository.findById(user.getId()).orElseThrow().getPlan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void testProfileAllowsLivemodeFalseWebhookEvents() throws Exception {
        User user = createUser("stripe-test-mode-allowed@example.com");
        prepareValidSubscriptionCheckout(user, "price_test_pro");
        String payload = withLivemode(checkoutCompletedPayload(user.getId()), false);

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void manualGrantBlocksAllBillingEvenWithStalePaidPrincipal() {
        clearInvocations(stripeApiClient); // Exclude startup validation of pre-existing customer IDs.
        User admin = createUser("grant-admin@example.com");
        User stale = createProStripeUser("grant-owner@example.com", "cus_before_grant");
        stale.setPurchasedAiCreditsBalance(17);
        userRepository.save(stale);
        LocalDateTime until = LocalDateTime.now(ZoneOffset.UTC).plusDays(3).withNano(0);
        adminUserService.upgradeToPro(admin, stale.getId(), new AdminPlanChangeRequest("Sponsored access", until));

        for (int i = 0; i < 2; i++) {
            assertManualRefusal(() -> stripeBillingService.createCreditPackCheckoutSession(stale, AiCreditPack.ELITE_200));
            assertManualRefusal(() -> stripeBillingService.createPortalSession(stale));
            assertManualRefusal(() -> stripeBillingService.createCheckoutSession(stale, "yearly"));
        }
        verifyNoInteractions(stripeApiClient);
        User current = userRepository.findById(stale.getId()).orElseThrow();
        assertThat(current.getStripeCustomerId()).isNull();
        assertThat(current.getStripeSubscriptionId()).isNull();
        assertThat(current.getProUntil()).isEqualTo(until);
        assertThat(usageLimitService.currentSubscription(stale).checkoutPending()).isFalse();
        assertThat(billingAccess.hasFeature(current, Feature.SESSION_REVIEW)).isTrue();
        assertThat(usageLimitService.currentSubscription(stale).plan()).isEqualTo(PlanType.PRO);
        assertThat(usageLimitService.currentUsage(stale).getTotalAiCreditsAvailable()).isEqualTo(117);
    }

    private void assertManualRefusal(org.assertj.core.api.ThrowableAssert.ThrowingCallable operation) {
        assertThatThrownBy(operation).isInstanceOfSatisfying(PlanLimitExceededException.class, ex -> {
            assertThat(ex.getCode()).isEqualTo("MANUAL_PRO_MANAGED");
            assertThat(ex.isUpgradeRequired()).isFalse();
            assertThat(ex.getMessage()).contains("contact support");
        });
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void grantDuringCustomerCreationBlocksFinalBindingAndPortal() throws Exception {
        clearInvocations(stripeApiClient); // Exclude startup validation of pre-existing customer IDs.
        User admin = createUser("grant-admin-create@example.com");
        User user = createUser("grant-in-flight@example.com");
        when(stripeApiClient.createCustomer(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            adminUserService.upgradeToPro(admin, user.getId(), new AdminPlanChangeRequest("Sponsored access", null));
            return customer("cus_late", false);
        });
        assertManualRefusal(() -> stripeBillingService.createPortalSession(user));
        verify(stripeApiClient).createCustomer(any());
        verifyNoMoreInteractions(stripeApiClient);
        assertThat(userRepository.findById(user.getId()).orElseThrow().getStripeCustomerId()).isNull();
        assertThat(usageLimitService.currentSubscription(user).plan()).isEqualTo(PlanType.PRO);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void grantDuringLookupBlocksPackBeforeProviderSession() throws Exception {
        clearInvocations(stripeApiClient); // Exclude startup validation of pre-existing customer IDs.
        User admin = createUser("grant-admin-lookup@example.com");
        User user = createProStripeUser("grant-during-lookup@example.com", "cus_grant_lookup");
        when(stripeApiClient.retrieveCustomer("cus_grant_lookup")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            adminUserService.upgradeToPro(admin, user.getId(), new AdminPlanChangeRequest("Sponsored access", null));
            return customer("cus_grant_lookup", false);
        });
        assertManualRefusal(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.ELITE_200));
        verify(stripeApiClient).retrieveCustomer("cus_grant_lookup");
        verifyNoMoreInteractions(stripeApiClient);
        assertThat(usageLimitService.currentSubscription(user).managed()).isFalse();
        assertThat(usageLimitService.currentSubscription(user).plan()).isEqualTo(PlanType.PRO);
    }

    @Test
    void expiredManualGrantCanStartAnUpgradeWithoutLosingBillingReads() throws Exception {
        clearInvocations(stripeApiClient); // Exclude startup validation of pre-existing customer IDs.
        User user = createUser("past-grant@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setProUntil(LocalDateTime.now(ZoneOffset.UTC).minusDays(1));
        user.setPurchasedAiCreditsBalance(17);
        userRepository.save(user);
        assertThat(usageLimitService.currentSubscription(user).plan()).isEqualTo(PlanType.FREE);
        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.ELITE_200))
                .isInstanceOf(PlanLimitExceededException.class).hasMessageContaining("Upgrade to Pro");
        verifyNoInteractions(stripeApiClient);
        when(stripeApiClient.createCustomer(any())).thenReturn(customer("cus_past_grant", false));
        when(stripeApiClient.createCheckoutSession(any(), eq("cus_past_grant"), anyString(), anyString(), anyLong()))
                .thenReturn(session("cus_past_grant", "https://checkout.test/grant"));
        assertThat(stripeBillingService.createCheckoutSession(user)).isEqualTo("https://checkout.test/grant");
        var view = usageLimitService.currentSubscription(user);
        assertThat(view.plan()).isEqualTo(PlanType.FREE);
        assertThat(view.managed()).isFalse();
        assertThat(view.checkoutPending()).isTrue();
        assertThat(usageLimitService.currentUsage(user).getTotalAiCreditsAvailable()).isEqualTo(27);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void revokedManualGrantPermitsANewSubscriptionButNoPack() throws Exception {
        clearInvocations(stripeApiClient); // Exclude startup validation of pre-existing customer IDs.
        User admin = createUser("grant-admin-revoke@example.com");
        User user = createUser("grant-revoked@example.com");
        adminUserService.upgradeToPro(admin, user.getId(), new AdminPlanChangeRequest("Temporary grant", null));
        User stale = userRepository.findById(user.getId()).orElseThrow();
        assertThat(billingAccess.isPro(stale)).isTrue();
        adminUserService.downgradeToFree(admin, user.getId(), new AdminPlanChangeRequest("Revoke access", null));
        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(stale, AiCreditPack.ELITE_200))
                .isInstanceOf(PlanLimitExceededException.class).hasMessageContaining("Upgrade to Pro");
        verifyNoInteractions(stripeApiClient);
        when(stripeApiClient.createCustomer(any())).thenReturn(customer("cus_revoked", false));
        when(stripeApiClient.createCheckoutSession(any(), eq("cus_revoked"), eq("price_test_pro_yearly"), anyString(), anyLong()))
                .thenReturn(session("cus_revoked", "https://checkout.test/revoked"));
        assertThat(stripeBillingService.createCheckoutSession(stale, "yearly")).isEqualTo("https://checkout.test/revoked");
        assertThat(usageLimitService.currentSubscription(stale).plan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void ambiguousUpgradeRetainsPendingClaimWithoutReactivatingExpiredGrant() throws Exception {
        User user = createUser("past-grant-rollback@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setProUntil(LocalDateTime.now(ZoneOffset.UTC).minusDays(1).withNano(0));
        userRepository.save(user);
        when(stripeApiClient.createCustomer(any())).thenReturn(customer("cus_failed", false));
        when(stripeApiClient.createCheckoutSession(any(), eq("cus_failed"), anyString(), anyString(), anyLong()))
                .thenThrow(new IllegalStateException("Synthetic failure"));
        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(IllegalStateException.class).hasMessage("Synthetic failure");
        var restored = userRepository.findById(user.getId()).orElseThrow();
        assertThat(restored.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(restored.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.NONE);
        assertThat(restored.getProUntil()).isNull();
        assertThat(restored.getStripeCustomerId()).isEqualTo("cus_failed");
        assertThat(usageLimitService.currentSubscription(restored).checkoutPending()).isTrue();
        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(restored))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient, times(1)).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
        assertThat(billingAccess.isPro(restored)).isFalse();
    }

    @Test
    void unexpectedProviderCustomerCannotRebindPaidOwner() throws Exception {
        User user = createProStripeUser("grant-unexpected@example.com", "cus_expected");
        when(stripeApiClient.retrieveCustomer("cus_expected"))
                .thenReturn(customer("cus_other", false), customer("cus_expected", false));
        assertThatThrownBy(() -> stripeBillingService.createPortalSession(user))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verify(stripeApiClient, never()).createPortalSession(anyString(), anyString());
        when(stripeApiClient.createCreditPackCheckoutSession(any(), eq("cus_expected"), any(), anyString(), anyLong()))
                .thenReturn(session("cus_other", "https://checkout.test/unexpected"));
        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.ELITE_200))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(userRepository.findById(user.getId()).orElseThrow().getStripeCustomerId()).isEqualTo("cus_expected");
        assertThat(usageLimitService.currentSubscription(user).plan()).isEqualTo(PlanType.PRO);
    }


    @Test
    void uncertainSubscriptionCannotAdmitBilling() {
        clearInvocations(stripeApiClient); // Exclude startup validation of pre-existing customer IDs.
        User user = createProStripeUser("unknown-grant@example.com", "cus_uncertain");
        user.setCurrentPeriodEnd(null);
        userRepository.save(user);
        assertThatThrownBy(() -> stripeBillingService.createPortalSession(user))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.ELITE_200))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        verifyNoInteractions(stripeApiClient);
    }


    @Test
    void proUserCanCreateCreditPackCheckoutSession() throws Exception {
        User user = createUser("stripe-credit-pack-pro@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_credit_pack_pro");
        bindPaidPeriod(user, "sub_credit_pack_pro");
        userRepository.save(user);
        when(stripeApiClient.retrieveCustomer("cus_credit_pack_pro")).thenReturn(customer("cus_credit_pack_pro", false));
        when(stripeApiClient.createCreditPackCheckoutSession(
                argThat(owner -> owner != null && user.getId().equals(owner.getId())),
                eq("cus_credit_pack_pro"), eq(AiCreditPack.STARTER_25), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_credit_pack_pro", "https://checkout.test/credits"));

        String checkoutUrl = stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.STARTER_25);

        assertThat(checkoutUrl).isEqualTo("https://checkout.test/credits");
        verify(stripeApiClient).createCreditPackCheckoutSession(
                argThat(owner -> owner != null && user.getId().equals(owner.getId())),
                eq("cus_credit_pack_pro"), eq(AiCreditPack.STARTER_25), eq("http://localhost:5173"), anyLong());
        assertLifecycleEventCount(user, FeatureKey.DAILY_COACH, FeatureUsageAction.BUY_CREDITS_CTA_CLICKED, 1);
        assertLifecycleEventCount(user, FeatureKey.DAILY_COACH, FeatureUsageAction.CREDIT_PACK_SELECTED, 1);
    }

    @Test
    void freeUserCannotCreateCreditPackCheckoutSession() {
        User user = createUser("stripe-credit-pack-free@example.com");

        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.STARTER_25))
                .isInstanceOf(PlanLimitExceededException.class)
                .hasMessageContaining("Upgrade to Pro");
    }

    @Test
    void creditPackWebhookAddsPurchasedCreditsOnlyOnce() throws Exception {
        User user = createUser("stripe-credit-pack-webhook@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_credit_pack_123");
        userRepository.save(user);
        String payload = creditPackCheckoutCompletedPayload(user.getId(), "evt_credit_pack_once", "cs_credit_pack_once");
        String signature = stripeSignature(payload);

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(payload))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(aiCreditPurchaseRepository.findAll())
                .filteredOn(purchase -> purchase.getUserId().equals(user.getId()))
                .hasSize(1);
        assertLifecycleEventCount(user, FeatureKey.DAILY_COACH, FeatureUsageAction.CHECKOUT_COMPLETED, 1);
    }

    @Test
    void duplicateWebhookEventIsIgnored() throws Exception {
        User user = createUser("stripe-duplicate@example.com");
        prepareValidSubscriptionCheckout(user, "price_test_pro");
        String payload = checkoutCompletedPayload(user.getId());
        String signature = stripeSignature(payload);

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(payload))
                .andExpect(status().isOk());

        User manuallyChanged = userRepository.findById(user.getId()).orElseThrow();
        manuallyChanged.setPlan(PlanType.FREE);
        manuallyChanged.setSubscriptionStatus(SubscriptionStatus.NONE);
        userRepository.save(manuallyChanged);

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", signature)
                        .content(payload))
                .andExpect(status().isOk());

        User afterDuplicate = userRepository.findById(user.getId()).orElseThrow();
        assertThat(afterDuplicate.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(afterDuplicate.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.NONE);
    }

    @Test
    void staleSubscriptionDeletedAfterNewerUpdateIsIgnored() throws Exception {
        User user = createUser("stripe-stale-delete@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_stale_delete_123");
        user.setStripeSubscriptionId("sub_stale_delete_123");
        userRepository.save(user);

        String newerUpdate = subscriptionUpdatedPayload(
                "evt_stale_delete_newer_update",
                2_000L,
                "cus_stale_delete_123",
                "sub_stale_delete_123",
                "active"
        );
        String olderDelete = subscriptionDeletedPayload(
                "evt_stale_delete_older_delete",
                1_000L,
                "cus_stale_delete_123",
                "sub_stale_delete_123"
        );

        postWebhook(newerUpdate);
        postWebhook(olderDelete);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void staleSubscriptionUpdatedAfterNewerDeletedIsIgnored() throws Exception {
        User user = createUser("stripe-stale-update@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_stale_update_123");
        user.setStripeSubscriptionId("sub_stale_update_123");
        userRepository.save(user);

        String newerDelete = subscriptionDeletedPayload(
                "evt_stale_update_newer_delete",
                2_000L,
                "cus_stale_update_123",
                "sub_stale_update_123"
        );
        String olderUpdate = subscriptionUpdatedPayload(
                "evt_stale_update_older_update",
                1_000L,
                "cus_stale_update_123",
                "sub_stale_update_123",
                "active"
        );

        postWebhook(newerDelete);
        postWebhook(olderUpdate);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    void sameSecondActiveAndDeletedEventsUseCurrentStripeSubscriptionState() throws Exception {
        User user = createProStripeUser("stripe-same-second-active-delete@example.com", "cus_same_second_active");
        user.setStripeSubscriptionId("sub_same_second_active");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_same_second_active"))
                .thenReturn(subscription("sub_same_second_active", "cus_same_second_active", "active"));

        postWebhook(subscriptionUpdatedPayload("evt_same_second_active_update", 1_000L, "cus_same_second_active", "sub_same_second_active", "active"));
        postWebhook(subscriptionDeletedPayload("evt_same_second_active_delete", 1_000L, "cus_same_second_active", "sub_same_second_active"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void sameSecondSubscriptionUpdatedAndDeletedUseCanceledCurrentState() throws Exception {
        User user = createProStripeUser("stripe-same-second-canceled@example.com", "cus_same_second_canceled");
        user.setStripeSubscriptionId("sub_same_second_canceled");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_same_second_canceled"))
                .thenReturn(subscription("sub_same_second_canceled", "cus_same_second_canceled", "canceled"));

        postWebhook(subscriptionUpdatedPayload("evt_same_second_canceled_update", 1_000L, "cus_same_second_canceled", "sub_same_second_canceled", "active"));
        postWebhook(subscriptionDeletedPayload("evt_same_second_canceled_delete", 1_000L, "cus_same_second_canceled", "sub_same_second_canceled"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    void sameSecondPastDueAndActiveEventsUseCurrentActiveSubscriptionState() throws Exception {
        User user = createProStripeUser("stripe-same-second-pastdue-active@example.com", "cus_same_second_recovered");
        user.setStripeSubscriptionId("sub_same_second_recovered");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_same_second_recovered"))
                .thenReturn(subscription("sub_same_second_recovered", "cus_same_second_recovered", "active"));

        postWebhook(invoicePaymentFailedPayload("evt_same_second_failed", 1_000L, "cus_same_second_recovered", "sub_same_second_recovered"));
        postWebhook(invoicePaymentSucceededPayload("evt_same_second_paid", 1_000L, "cus_same_second_recovered", "sub_same_second_recovered"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void sameSecondDifferentEventIdsDoNotLetDeletedPayloadOverrideActiveStripeState() throws Exception {
        User user = createProStripeUser("stripe-same-second-different-events@example.com", "cus_same_second_different");
        user.setStripeSubscriptionId("sub_same_second_different");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_same_second_different"))
                .thenReturn(subscription("sub_same_second_different", "cus_same_second_different", "active"));

        postWebhook(subscriptionDeletedPayload("evt_same_second_different_delete", 1_000L, "cus_same_second_different", "sub_same_second_different"));
        postWebhook(subscriptionUpdatedPayload("evt_same_second_different_update", 1_000L, "cus_same_second_different", "sub_same_second_different", "past_due"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void staleDeletedEventDoesNotDowngradeWhenStripeSubscriptionIsActive() throws Exception {
        User user = createProStripeUser("stripe-source-active-delete@example.com", "cus_source_active_delete");
        user.setStripeSubscriptionId("sub_source_active_delete");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_active_delete"))
                .thenReturn(subscription("sub_source_active_delete", "cus_source_active_delete", "active"));

        postWebhook(subscriptionDeletedPayload("evt_source_active_delete", 1_000L, "cus_source_active_delete", "sub_source_active_delete"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void staleUpdatedEventDowngradesWhenStripeSubscriptionIsCanceled() throws Exception {
        User user = createProStripeUser("stripe-source-canceled-update@example.com", "cus_source_canceled_update");
        user.setStripeSubscriptionId("sub_source_canceled_update");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_canceled_update"))
                .thenReturn(subscription("sub_source_canceled_update", "cus_source_canceled_update", "canceled"));

        postWebhook(subscriptionUpdatedPayload("evt_source_canceled_update", 1_000L, "cus_source_canceled_update", "sub_source_canceled_update", "active"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    void sameSecondInvoicePaidAndPaymentFailedUseCurrentActiveSubscriptionState() throws Exception {
        User user = createProStripeUser("stripe-same-second-paid-failed@example.com", "cus_same_second_invoice");
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeSubscriptionId("sub_same_second_invoice");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_same_second_invoice"))
                .thenReturn(subscription("sub_same_second_invoice", "cus_same_second_invoice", "active"));

        postWebhook(invoicePaymentSucceededPayload("evt_same_second_invoice_paid", 1_000L, "cus_same_second_invoice", "sub_same_second_invoice"));
        postWebhook(invoicePaymentFailedPayload("evt_same_second_invoice_failed", 1_000L, "cus_same_second_invoice", "sub_same_second_invoice"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void paymentFailedEventKeepsActiveWhenCurrentSubscriptionIsActive() throws Exception {
        User user = createProStripeUser("stripe-source-payment-active@example.com", "cus_source_payment_active");
        user.setStripeSubscriptionId("sub_source_payment_active");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_payment_active"))
                .thenReturn(subscription("sub_source_payment_active", "cus_source_payment_active", "active"));

        postWebhook(invoicePaymentFailedPayload("evt_source_payment_active", 1_000L, "cus_source_payment_active", "sub_source_payment_active"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void invoicePaidAfterRecoveryUsesCurrentActiveSubscription() throws Exception {
        User user = createProStripeUser("stripe-source-recovered@example.com", "cus_source_recovered");
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeSubscriptionId("sub_source_recovered");
        user.setCurrentPeriodStart(null);
        user.setCurrentPeriodEnd(null);
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_recovered"))
                .thenReturn(paidSubscription("sub_source_recovered", "cus_source_recovered", "price_test_pro", 1_780_272_000L, 1_782_864_000L));

        postWebhook(invoicePaymentSucceededPayload("evt_source_recovered_paid", 1_000L, "cus_source_recovered", "sub_source_recovered"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void stripeSubscriptionLookupFailureDoesNotApplyDestructiveDowngrade() throws Exception {
        User user = createProStripeUser("stripe-source-lookup-failure@example.com", "cus_source_lookup_failure");
        user.setStripeSubscriptionId("sub_source_lookup_failure");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_lookup_failure"))
                .thenThrow(noSuchCustomer("sub_source_lookup_failure"));

        String payload = subscriptionDeletedPayload("evt_source_lookup_failure", 1_000L, "cus_source_lookup_failure", "sub_source_lookup_failure");

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().is5xxServerError());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void sourceOfTruthCustomerMismatchDoesNotMutateUser() throws Exception {
        User user = createProStripeUser("stripe-source-customer-mismatch@example.com", "cus_source_expected");
        user.setStripeSubscriptionId("sub_source_customer_mismatch");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_customer_mismatch"))
                .thenReturn(subscription("sub_source_customer_mismatch", "cus_source_other", "canceled"));

        postWebhook(subscriptionDeletedPayload("evt_source_customer_mismatch", 1_000L, "cus_source_expected", "sub_source_customer_mismatch"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void sourceOfTruthSubscriptionMismatchDoesNotMutateUser() throws Exception {
        User user = createProStripeUser("stripe-source-subscription-mismatch@example.com", "cus_source_sub_mismatch");
        user.setStripeSubscriptionId("sub_source_expected");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_source_expected"))
                .thenReturn(subscription("sub_source_other", "cus_source_sub_mismatch", "canceled"));

        postWebhook(subscriptionDeletedPayload("evt_source_sub_mismatch", 1_000L, "cus_source_sub_mismatch", "sub_source_expected"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void subscriptionDeletedDowngradesUserToFree() throws Exception {
        User user = createUser("stripe-deleted@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_delete_123");
        user.setStripeSubscriptionId("sub_delete_123");
        userRepository.save(user);

        String payload = subscriptionDeletedPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void manualAdminUpgradeClearsStripeStateSoStaleStripeDeletionDoesNotDowngradeUser() throws Exception {
        User admin = createUser("stripe-admin-manual-upgrade@example.com");
        User target = createUser("stripe-manual-upgrade-target@example.com");
        target.setPlan(PlanType.FREE);
        target.setSubscriptionStatus(SubscriptionStatus.NONE);
        target.setStripeCustomerId("cus_stale_manual_123");
        target.setStripeSubscriptionId("sub_stale_manual_123");
        userRepository.save(target);

        adminUserService.upgradeToPro(
                admin,
                target.getId(),
                new AdminPlanChangeRequest("Manual comp for production readiness test", dateTime(1_782_864_000L))
        );

        User manuallyUpgraded = userRepository.findById(target.getId()).orElseThrow();
        assertThat(manuallyUpgraded.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(manuallyUpgraded.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(manuallyUpgraded.getStripeCustomerId()).isNull();
        assertThat(manuallyUpgraded.getStripeSubscriptionId()).isNull();

        String payload = subscriptionDeletedPayload(
                "evt_deleted_stale_manual",
                "cus_stale_manual_123",
                "sub_stale_manual_123"
        );
        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User afterStaleWebhook = userRepository.findById(target.getId()).orElseThrow();
        assertThat(afterStaleWebhook.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(afterStaleWebhook.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void subscriptionUpdatedPreservesVerifiedItemCurrentPeriod() throws Exception {
        User user = createUser("stripe-subscription-updated@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.NONE);
        user.setStripeCustomerId("cus_update_123");
        user.setStripeSubscriptionId("sub_update_123");
        user.setPlan(PlanType.PRO);
        user.setCurrentPeriodStart(dateTime(1_751_328_000L));
        user.setCurrentPeriodEnd(dateTime(1_754_006_400L));
        userRepository.save(user);

        String payload = subscriptionUpdatedPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getCurrentPeriodStart()).isEqualTo(dateTime(1_751_328_000L));
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(dateTime(1_754_006_400L));
        assertThat(updated.getStripeCancelAtPeriodEnd()).isFalse();
        assertThat(updated.getStripeCancelAt()).isNull();
        assertThat(updated.getStripeCanceledAt()).isNull();
    }

    @Test
    void subscriptionUpdatedPreservesVerifiedJulyFirstPeriodEnd() throws Exception {
        User user = createUser("stripe-subscription-july-end@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.NONE);
        user.setStripeCustomerId("cus_july_123");
        user.setStripeSubscriptionId("sub_july_123");
        user.setPlan(PlanType.PRO);
        user.setCurrentPeriodStart(dateTime(1_780_272_000L));
        user.setCurrentPeriodEnd(dateTime(1_782_864_000L));
        userRepository.save(user);

        String payload = subscriptionUpdatedJulyFirstPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getCurrentPeriodStart()).isEqualTo(dateTime(1_780_272_000L));
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(dateTime(1_782_864_000L));
    }

    @Test
    void subscriptionUpdatedCancelAtPeriodEndKeepsUserProUntilPeriodEnds() throws Exception {
        User user = createUser("stripe-cancel-at-period-end@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_cancel_period_123");
        user.setStripeSubscriptionId("sub_cancel_period_123");
        user.setPlan(PlanType.PRO);
        user.setCurrentPeriodStart(dateTime(1_751_328_000L));
        user.setCurrentPeriodEnd(dateTime(1_754_006_400L));
        userRepository.save(user);

        String payload = subscriptionCancelAtPeriodEndPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getCurrentPeriodStart()).isEqualTo(dateTime(1_751_328_000L));
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(dateTime(1_754_006_400L));
        assertThat(updated.getStripeCancelAtPeriodEnd()).isTrue();
        assertThat(updated.getStripeCancelAt()).isEqualTo(dateTime(1_754_006_400L));
        assertThat(updated.getStripeCanceledAt()).isEqualTo(dateTime(1_751_760_000L));
    }

    @Test
    void invoicePaymentPaidRenewsActiveSubscription() throws Exception {
        User user = createUser("stripe-invoice-payment-paid@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeCustomerId("cus_invoice_paid_123");
        user.setStripeSubscriptionId("sub_invoice_paid_123");
        userRepository.save(user);

        when(stripeApiClient.retrieveSubscription("sub_invoice_paid_123")).thenReturn(paidSubscription("sub_invoice_paid_123", "cus_invoice_paid_123", "price_test_pro", 1_740_873_600L, 1_743_465_600L));
        String payload = invoicePaymentPaidPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_invoice_paid_123");
        assertThat(updated.getStripeSubscriptionId()).isEqualTo("sub_invoice_paid_123");
        assertThat(updated.getCurrentPeriodStart()).isEqualTo(dateTime(1_740_873_600L));
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(dateTime(1_743_465_600L));
        assertThat(processedStripeEventRepository.existsByEventId("evt_invoice_payment_paid")).isTrue();
    }

    @Test
    void invoicePaymentFailedMarksPastDueButPreservesProEntitlement() throws Exception {
        User user = createUser("stripe-payment-failed@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_payment_failed_123");
        user.setStripeSubscriptionId("sub_payment_failed_123");
        userRepository.save(user);

        postWebhook(invoicePaymentFailedPayload(
                "evt_payment_failed_preserve",
                1_000L,
                "cus_payment_failed_123",
                "sub_payment_failed_123"
        ));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
    }

    @Test
    void stalePaymentFailedAfterNewerPaidRecoveryIsIgnored() throws Exception {
        User user = createUser("stripe-payment-failed-stale@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeCustomerId("cus_payment_recovered_123");
        user.setStripeSubscriptionId("sub_payment_recovered_123");
        userRepository.save(user);

        when(stripeApiClient.retrieveSubscription("sub_payment_recovered_123")).thenReturn(paidSubscription("sub_payment_recovered_123", "cus_payment_recovered_123", "price_test_pro", 1_780_272_000L, 1_782_864_000L));
        postWebhook(invoicePaymentSucceededPayload(
                "evt_payment_recovered_newer",
                2_000L,
                "cus_payment_recovered_123",
                "sub_payment_recovered_123"
        ));
        postWebhook(invoicePaymentFailedPayload(
                "evt_payment_failed_older",
                1_000L,
                "cus_payment_recovered_123",
                "sub_payment_recovered_123"
        ));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
    }

    @Test
    void paymentFailureThenEventualCancellationDowngradesToFree() throws Exception {
        User user = createUser("stripe-payment-cancelled@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_payment_cancelled_123");
        user.setStripeSubscriptionId("sub_payment_cancelled_123");
        userRepository.save(user);

        postWebhook(invoicePaymentFailedPayload(
                "evt_payment_cancelled_failed",
                1_000L,
                "cus_payment_cancelled_123",
                "sub_payment_cancelled_123"
        ));
        postWebhook(subscriptionDeletedPayload(
                "evt_payment_cancelled_deleted",
                2_000L,
                "cus_payment_cancelled_123",
                "sub_payment_cancelled_123"
        ));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    void stalePaymentFailedAfterNewerDeletedIsIgnored() throws Exception {
        User user = createUser("stripe-payment-failed-after-delete@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_failed_after_delete_123");
        user.setStripeSubscriptionId("sub_failed_after_delete_123");
        userRepository.save(user);

        postWebhook(subscriptionDeletedPayload(
                "evt_failed_after_delete_newer",
                2_000L,
                "cus_failed_after_delete_123",
                "sub_failed_after_delete_123"
        ));
        postWebhook(invoicePaymentFailedPayload(
                "evt_failed_after_delete_older",
                1_000L,
                "cus_failed_after_delete_123",
                "sub_failed_after_delete_123"
        ));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.CANCELED);
    }

    @Test
    void invoicePaymentPaidWithTextualInvoiceIdRetrievesInvoiceOutsideWebhookTransaction() throws Exception {
        User user = createUser("stripe-invoice-payment-paid-textual@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeCustomerId("cus_invoice_paid_textual_123");
        user.setStripeSubscriptionId("sub_invoice_paid_textual_123");
        userRepository.save(user);

        when(stripeApiClient.retrieveInvoice("in_textual_123")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return invoice(
                    "in_textual_123",
                    "cus_invoice_paid_textual_123",
                    "sub_invoice_paid_textual_123"
            );
        });
        when(stripeApiClient.retrieveSubscription("sub_invoice_paid_textual_123")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return paidSubscription("sub_invoice_paid_textual_123", "cus_invoice_paid_textual_123", "price_test_pro", 1_780_272_000L, 1_782_864_000L);
        });

        String payload = invoicePaymentPaidTextualInvoicePayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_invoice_paid_textual_123");
        assertThat(updated.getStripeSubscriptionId()).isEqualTo("sub_invoice_paid_textual_123");
        assertThat(updated.getCurrentPeriodStart()).isEqualTo(dateTime(1_780_272_000L));
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(dateTime(1_782_864_000L));
        assertThat(processedStripeEventRepository.existsByEventId("evt_invoice_payment_paid_textual")).isTrue();
    }

    @Test
    void invoicePaymentSucceededWithBadSamePeriodDoesNotOverwriteExistingPeriod() throws Exception {
        User user = createUser("stripe-invoice-bad-period@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId("cus_invoice_bad_123");
        user.setStripeSubscriptionId("sub_invoice_bad_123");
        user.setCurrentPeriodStart(dateTime(1_780_272_000L));
        user.setCurrentPeriodEnd(dateTime(1_782_864_000L));
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_invoice_bad_123")).thenReturn(paidSubscription("sub_invoice_bad_123", "cus_invoice_bad_123", "price_test_pro", 1_780_272_000L, 1_782_864_000L));

        String payload = invoicePaymentSucceededBadSamePeriodPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.PRO);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        assertThat(updated.getCurrentPeriodStart()).isEqualTo(dateTime(1_780_272_000L));
        assertThat(updated.getCurrentPeriodEnd()).isEqualTo(dateTime(1_782_864_000L));
    }

    @Test
    void invoiceWithUnverifiedLinePeriodCannotGrantPro() throws Exception {
        User user = createUser("stripe-invoice-subscription-period@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeCustomerId("cus_invoice_subscription_123");
        user.setStripeSubscriptionId("sub_invoice_subscription_123");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_invoice_subscription_123"))
                .thenReturn(paidSubscription("sub_invoice_subscription_123", "cus_invoice_subscription_123", "price_test_pro", 1_780_272_000L, 1_782_864_000L));

        String payload = invoicePaymentSucceededWithBadInvoicePeriodPayload();

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
        assertThat(updated.getCurrentPeriodStart()).isNull();
        assertThat(updated.getCurrentPeriodEnd()).isNull();
    }

    @Test
    void webhookUpgradeLetsUserBypassFreeAccountLimit() throws Exception {
        User user = createUser("stripe-limit-bypass@example.com");
        prepareValidSubscriptionCheckout(user, "price_test_pro");
        String payload = checkoutCompletedPayload(user.getId());

        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());

        User upgraded = userRepository.findById(user.getId()).orElseThrow();
        TradingAccountResponse first = createAccount(upgraded, "Stripe Pro One");
        TradingAccountResponse second = createAccount(upgraded, "Stripe Pro Two");

        assertThat(first.getId()).isNotNull();
        assertThat(second.getId()).isNotNull();
    }

    @Test
    void checkoutCreatesCustomerWhenUserHasNoStripeCustomerId() throws Exception {
        User user = createUser("stripe-missing-customer@example.com");
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_new_missing", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_new_missing"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_new_missing", "https://checkout.test/missing"));

        String checkoutUrl = stripeBillingService.createCheckoutSession(user);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(checkoutUrl).isEqualTo("https://checkout.test/missing");
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_new_missing");
        verify(stripeApiClient, never()).retrieveCustomer(anyString());
        StripeCheckoutAttempt attempt = stripeCheckoutAttemptRepository.findAll().stream()
                .filter(candidate -> candidate.getUserId().equals(user.getId()))
                .findFirst()
                .orElseThrow();
        assertThat(attempt.getStatus()).isEqualTo(StripeCheckoutAttemptStatus.PENDING);
        assertThat(attempt.getBillingCycle()).isEqualTo("monthly");
    }

    @Test
    void yearlyCheckoutUsesYearlyPriceId() throws Exception {
        User user = createUser("stripe-yearly-checkout@example.com");
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_yearly", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_yearly"), eq("price_test_pro_yearly"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_yearly", "https://checkout.test/yearly"));

        String checkoutUrl = stripeBillingService.createCheckoutSession(user, "yearly");

        assertThat(checkoutUrl).isEqualTo("https://checkout.test/yearly");
        verify(stripeApiClient).createCheckoutSession(any(User.class), eq("cus_yearly"), eq("price_test_pro_yearly"), eq("http://localhost:5173"), anyLong());
        verify(stripeApiClient, never()).createCheckoutSession(any(User.class), eq("cus_yearly"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong());
    }

    @Test
    void checkoutRecreatesDeletedStripeCustomerId() throws Exception {
        User user = createUser("stripe-deleted-customer@example.com");
        user.setStripeCustomerId("cus_deleted_old");
        userRepository.save(user);
        when(stripeApiClient.retrieveCustomer("cus_deleted_old")).thenReturn(customer("cus_deleted_old", true));
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_deleted_new", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_deleted_new"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_deleted_new", "https://checkout.test/deleted"));

        String checkoutUrl = stripeBillingService.createCheckoutSession(user);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(checkoutUrl).isEqualTo("https://checkout.test/deleted");
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_deleted_new");
    }

    @Test
    void checkoutRecreatesCustomerFromAnotherStripeEnvironment() throws Exception {
        User user = createUser("stripe-other-env@example.com");
        user.setStripeCustomerId("cus_other_env");
        userRepository.save(user);
        when(stripeApiClient.retrieveCustomer("cus_other_env")).thenThrow(noSuchCustomer("cus_other_env"));
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_other_env_recovered", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_other_env_recovered"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_other_env_recovered", "https://checkout.test/other-env"));

        String checkoutUrl = stripeBillingService.createCheckoutSession(user);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(checkoutUrl).isEqualTo("https://checkout.test/other-env");
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_other_env_recovered");
    }

    @Test
    void checkoutRetriesOnceWhenStripeRejectsStoredCustomer() throws Exception {
        User user = createUser("stripe-retry@example.com");
        user.setStripeCustomerId("cus_retry_old");
        userRepository.save(user);
        when(stripeApiClient.retrieveCustomer("cus_retry_old")).thenReturn(customer("cus_retry_old", false));
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_retry_new", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_retry_old"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenThrow(noSuchCustomer("cus_retry_old"));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_retry_new"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_retry_new", "https://checkout.test/retry"));

        String checkoutUrl = stripeBillingService.createCheckoutSession(user);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(checkoutUrl).isEqualTo("https://checkout.test/retry");
        assertThat(updated.getStripeCustomerId()).isEqualTo("cus_retry_new");
        verify(stripeApiClient).createCheckoutSession(any(User.class), eq("cus_retry_old"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong());
        verify(stripeApiClient).createCheckoutSession(any(User.class), eq("cus_retry_new"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong());
    }

    @Test
    void existingActiveSubscriptionBlocksNewCheckout() throws Exception {
        User user = createProStripeUser("stripe-checkout-active-block@example.com", "cus_checkout_active");
        user.setStripeSubscriptionId("sub_checkout_active");
        bindPaidPeriod(user, "sub_checkout_active");
        userRepository.save(user);

        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class)
                .hasMessageContaining("already have an active Pro subscription");
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void trialingSubscriptionBlocksNewCheckout() throws Exception {
        User user = createUser("stripe-checkout-trialing-block@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.TRIALING);
        user.setStripeCustomerId("cus_checkout_trialing");
        user.setStripeSubscriptionId("sub_checkout_trialing");
        bindPaidPeriod(user, "sub_checkout_trialing");
        userRepository.save(user);

        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void pastDueSubscriptionBlocksNewCheckout() throws Exception {
        User user = createUser("stripe-checkout-past-due-block@example.com");
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
        user.setStripeCustomerId("cus_checkout_past_due");
        user.setStripeSubscriptionId("sub_checkout_past_due");
        bindPaidPeriod(user, "sub_checkout_past_due");
        userRepository.save(user);

        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void canceledSubscriptionAllowsNewCheckout() throws Exception {
        User user = createUser("stripe-checkout-canceled-allowed@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.CANCELED);
        userRepository.save(user);
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_checkout_canceled_new", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_checkout_canceled_new"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(session("cus_checkout_canceled_new", "https://checkout.test/canceled-allowed"));

        String checkoutUrl = stripeBillingService.createCheckoutSession(user);

        assertThat(checkoutUrl).isEqualTo("https://checkout.test/canceled-allowed");
        verify(stripeApiClient).createCheckoutSession(any(User.class), eq("cus_checkout_canceled_new"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong());
    }

    @Test
    void staleLocalStateButStripeShowsActiveBlocksNewCheckout() throws Exception {
        User user = createUser("stripe-checkout-stale-local-active@example.com");
        user.setPlan(PlanType.FREE);
        user.setSubscriptionStatus(SubscriptionStatus.CANCELED);
        user.setStripeCustomerId("cus_checkout_stale_active");
        user.setStripeSubscriptionId("sub_checkout_stale_active");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_checkout_stale_active"))
                .thenReturn(subscription("sub_checkout_stale_active", "cus_checkout_stale_active", "active"));

        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
        assertThat(updated.getCurrentPeriodEnd()).isNull();
        assertThat(updated.getSubscriptionStatus()).isEqualTo(SubscriptionStatus.ACTIVE);
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void openPendingSubscriptionCheckoutIsReusedInsteadOfReturningForbidden() throws Exception {
        User user = createUser("stripe-checkout-double-click@example.com");
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_checkout_double_click", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_checkout_double_click"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(stripeCheckoutSession("cs_checkout_double_click", "cus_checkout_double_click", "subscription", "open", "https://checkout.test/double-click", null));

        assertThat(stripeBillingService.createCheckoutSession(user)).isEqualTo("https://checkout.test/double-click");
        when(stripeApiClient.retrieveCheckoutSession("cs_checkout_double_click"))
                .thenReturn(verified(user, stripeCheckoutSession("cs_checkout_double_click", "cus_checkout_double_click", "subscription", "open", "https://checkout.test/double-click", null)));

        assertThat(stripeBillingService.createCheckoutSession(user)).isEqualTo("https://checkout.test/double-click");

        verify(stripeApiClient, times(1)).createCheckoutSession(any(User.class), anyString(), eq("price_test_pro"), eq("http://localhost:5173"), anyLong());
    }

    @Test
    void expiredPendingSubscriptionCheckoutCreatesAReplacementSession() throws Exception {
        User user = createUser("stripe-checkout-expired@example.com");
        user.setStripeCustomerId("cus_replacement");
        userRepository.save(user);
        when(stripeApiClient.retrieveCustomer("cus_replacement")).thenReturn(customer("cus_replacement", false));
        StripeCheckoutAttempt attempt = saveCheckoutAttempt(user, "cs_expired", "monthly", LocalDateTime.now().plusMinutes(1));
        when(stripeApiClient.retrieveCheckoutSession("cs_expired"))
                .thenReturn(verified(user, stripeCheckoutSession("cs_expired", "cus_replacement", "subscription", "expired", null, null)));
        when(stripeApiClient.createCustomer(any(User.class))).thenReturn(customer("cus_replacement", false));
        when(stripeApiClient.createCheckoutSession(any(User.class), eq("cus_replacement"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong()))
                .thenReturn(stripeCheckoutSession("cs_replacement", "cus_replacement", "subscription", "open", "https://checkout.test/replacement", null));

        assertThat(stripeBillingService.createCheckoutSession(user)).isEqualTo("https://checkout.test/replacement");

        assertThat(stripeCheckoutAttemptRepository.findById(attempt.getId())).isEmpty();
        assertThat(stripeCheckoutAttemptRepository.findAll()).anyMatch(a -> a.getUserId().equals(user.getId())
                && "cs_replacement".equals(a.getStripeCheckoutSessionId()));
        verify(stripeApiClient).createCheckoutSession(any(User.class), eq("cus_replacement"), eq("price_test_pro"), eq("http://localhost:5173"), anyLong());
    }

    @Test
    void missingPendingSubscriptionCheckoutWithholdsReplacement() throws Exception {
        User user = createUser("stripe-checkout-missing@example.com");
        user.setStripeCustomerId("cus_missing");
        userRepository.save(user);
        var row = saveCheckoutAttempt(user, "cs_missing", "monthly", LocalDateTime.now().plusMinutes(1));
        when(stripeApiClient.retrieveCheckoutSession("cs_missing")).thenThrow(noSuchCheckoutSession("cs_missing"));
        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient).retrieveCheckoutSession("cs_missing");
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
        assertThat(stripeCheckoutAttemptRepository.findById(row.getId()).orElseThrow()
                .getStripeCheckoutSessionId()).isEqualTo("cs_missing");
    }

    @Test
    void completedPendingSubscriptionCheckoutReconcilesAndPreventsDuplicateCheckout() throws Exception {
        User user = createUser("stripe-checkout-complete@example.com");
        user.setStripeCustomerId("cus_complete");
        userRepository.save(user);
        StripeCheckoutAttempt attempt = saveCheckoutAttempt(user, "cs_complete", "monthly", LocalDateTime.now().plusMinutes(1));
        when(stripeApiClient.retrieveCheckoutSession("cs_complete"))
                .thenReturn(verified(user, stripeCheckoutSession("cs_complete", "cus_complete", "subscription", "complete", null, "sub_complete")));
        when(stripeApiClient.retrieveSubscription("sub_complete"))
                .thenReturn(subscription("sub_complete", "cus_complete", "active"));

        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class)
                .hasMessageContaining("checkout is complete");

        assertThat(userRepository.findById(user.getId()).orElseThrow().getPlan()).isEqualTo(PlanType.PRO);
        assertThat(stripeCheckoutAttemptRepository.findById(attempt.getId()).orElseThrow().getStatus()).isEqualTo(StripeCheckoutAttemptStatus.COMPLETED);
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void stalePendingAttemptWithoutSessionIdBlocksEquivalentAndConflictingPurchases() throws Exception {
        User user = createUser("stripe-checkout-no-session@example.com");
        var attempt = saveCheckoutAttempt(user, null, "monthly", LocalDateTime.now().minusMinutes(1));
        for (String cycle : List.of("monthly", "yearly")) {
            assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user, cycle))
                    .isInstanceOf(PlanLimitExceededException.class);
        }
        assertThat(stripeBillingService.checkoutStatus(user, false).state()).isEqualTo("UNKNOWN");
        assertThat(stripeCheckoutAttemptRepository.findById(attempt.getId()).orElseThrow().getStatus())
                .isEqualTo(StripeCheckoutAttemptStatus.PENDING);
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void recentPendingAttemptWithoutSessionIdRemainsProtected() throws Exception {
        User user = createUser("stripe-checkout-creation-lock@example.com");
        StripeCheckoutAttempt attempt = StripeCheckoutAttempt.pending(user.getId(), LocalDateTime.now().plusMinutes(1));
        attempt.setBillingCycle("monthly");
        stripeCheckoutAttemptRepository.saveAndFlush(attempt);

        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class)
                .hasMessageContaining("being prepared");

        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void monthlyPendingCheckoutBlocksYearlyCheckout() throws Exception {
        assertCrossCycleCheckoutReplacement("monthly", "yearly", "price_test_pro_yearly");
    }

    @Test
    void yearlyPendingCheckoutBlocksMonthlyCheckout() throws Exception {
        assertCrossCycleCheckoutReplacement("yearly", "monthly", "price_test_pro");
    }

    @Test
    void duplicateCheckoutAttemptIsRejectedByDatabaseUniqueness() {
        User user = createUser("stripe-checkout-concurrent-unique@example.com");
        stripeCheckoutAttemptRepository.saveAndFlush(StripeCheckoutAttempt.pending(user.getId(), LocalDateTime.now().plusMinutes(30)));

        assertThatThrownBy(() -> stripeCheckoutAttemptRepository.saveAndFlush(
                StripeCheckoutAttempt.pending(user.getId(), LocalDateTime.now().plusMinutes(30))
        )).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void creditPackWrongAmountGrantsZeroCredits() throws Exception {
        assertCreditPackRejected(creditPackCheckoutCompletedPayload(
                0L, "evt_credit_wrong_amount", "cs_credit_wrong_amount", AiCreditPack.ELITE_200, "cus_credit_wrong_amount", "payment", "paid", "usd", 5999
        ), "stripe-credit-wrong-amount@example.com", "cus_credit_wrong_amount");
    }

    @Test
    void creditPackWrongCurrencyGrantsZeroCredits() throws Exception {
        assertCreditPackRejected(creditPackCheckoutCompletedPayload(
                0L, "evt_credit_wrong_currency", "cs_credit_wrong_currency", AiCreditPack.STARTER_25, "cus_credit_wrong_currency", "payment", "paid", "eur", 999
        ), "stripe-credit-wrong-currency@example.com", "cus_credit_wrong_currency");
    }

    @Test
    void creditPackUnpaidSessionGrantsZeroCredits() throws Exception {
        assertCreditPackRejected(creditPackCheckoutCompletedPayload(
                0L, "evt_credit_unpaid", "cs_credit_unpaid", AiCreditPack.STARTER_25, "cus_credit_unpaid", "payment", "unpaid", "usd", 999
        ), "stripe-credit-unpaid@example.com", "cus_credit_unpaid");
    }

    @Test
    void creditPackNoPaymentRequiredSessionGrantsZeroCredits() throws Exception {
        assertCreditPackRejected(creditPackCheckoutCompletedPayload(
                0L, "evt_credit_no_payment_required", "cs_credit_no_payment_required", AiCreditPack.STARTER_25, "cus_credit_no_payment_required", "payment", "no_payment_required", "usd", 999
        ), "stripe-credit-no-payment-required@example.com", "cus_credit_no_payment_required");
    }

    @Test
    void creditPackWrongCheckoutModeGrantsZeroCredits() throws Exception {
        assertCreditPackRejected(creditPackCheckoutCompletedPayload(
                0L, "evt_credit_wrong_mode", "cs_credit_wrong_mode", AiCreditPack.STARTER_25, "cus_credit_wrong_mode", "subscription", "paid", "usd", 999
        ), "stripe-credit-wrong-mode@example.com", "cus_credit_wrong_mode");
    }

    @Test
    void creditPackMissingCustomerGrantsZeroCredits() throws Exception {
        assertCreditPackRejected(creditPackCheckoutCompletedPayload(
                0L, "evt_credit_missing_customer", "cs_credit_missing_customer", AiCreditPack.STARTER_25, "", "payment", "paid", "usd", 999
        ), "stripe-credit-missing-customer@example.com", "cus_credit_missing_customer");
    }

    @Test
    void creditPackWrongCustomerGrantsZeroCredits() throws Exception {
        User user = createProStripeUser("stripe-credit-wrong-customer@example.com", "cus_expected_customer");
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_wrong_customer", "cs_credit_wrong_customer", AiCreditPack.STARTER_25, "cus_other_customer", "payment", "paid", "usd", 999
        );

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_wrong_customer")).isEmpty();
    }

    @Test
    void creditPackUnknownPackIdGrantsZeroCredits() throws Exception {
        User user = createProStripeUser("stripe-credit-unknown-pack@example.com", "cus_credit_unknown_pack");
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_unknown_pack", "cs_credit_unknown_pack", "UNKNOWN_PACK", "cus_credit_unknown_pack", "payment", "paid", "usd", 999
        );

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_unknown_pack")).isEmpty();
    }

    @Test
    void validStarterPowerAndEliteCreditPackPurchasesGrantCatalogCredits() throws Exception {
        assertValidCreditPack("stripe-credit-starter@example.com", "cus_valid_starter", AiCreditPack.STARTER_25, 25);
        assertValidCreditPack("stripe-credit-power@example.com", "cus_valid_power", AiCreditPack.POWER_75, 75);
        assertValidCreditPack("stripe-credit-elite@example.com", "cus_valid_elite", AiCreditPack.ELITE_200, 200);
    }

    @Test
    void creditPackCatalogUsesThePublishedUsdAmounts() {
        assertThat(AiCreditPack.STARTER_25.amountCents()).isEqualTo(999);
        assertThat(AiCreditPack.POWER_75.amountCents()).isEqualTo(2499);
        assertThat(AiCreditPack.ELITE_200.amountCents()).isEqualTo(4999);
        assertThat(AiCreditPack.values()).allSatisfy(pack -> assertThat(pack.currency()).isEqualTo("usd"));
    }

    @Test
    void alreadyProcessedWebhookEventIsTreatedAsDuplicateSuccess() throws Exception {
        User user = createUser("stripe-preprocessed-duplicate@example.com");
        String payload = checkoutCompletedPayload(user.getId());
        processedStripeEventRepository.save(com.tradepilot.billing.ProcessedStripeEvent.of("evt_checkout_" + user.getId(), "checkout.session.completed", dateTime(1_000L)));

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPlan()).isEqualTo(PlanType.FREE);
    }

    @Test
    void duplicateProcessedEventIdIsRejectedByDatabaseUniqueness() {
        processedStripeEventRepository.saveAndFlush(com.tradepilot.billing.ProcessedStripeEvent.of(
                "evt_processed_unique",
                "checkout.session.completed",
                dateTime(1_000L)
        ));

        assertThatThrownBy(() -> processedStripeEventRepository.saveAndFlush(com.tradepilot.billing.ProcessedStripeEvent.of(
                "evt_processed_unique",
                "checkout.session.completed",
                dateTime(1_000L)
        ))).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void starterFullRefundReversesPurchasedCredits() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-starter@example.com", "cus_refund_starter", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_starter", "pi_refund_starter", "ch_refund_starter");

        postWebhook(chargeRefundedPayload("evt_refund_starter", "cus_refund_starter", "pi_refund_starter", "ch_refund_starter", 999));

        assertRefunded(user.getId(), "pi_refund_starter", 0, 25);
    }

    @Test
    void powerFullRefundReversesPurchasedCredits() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-power@example.com", "cus_refund_power", AiCreditPack.POWER_75);
        createCompletedCreditPackPurchase(user, AiCreditPack.POWER_75, "cs_refund_power", "pi_refund_power", "ch_refund_power");

        postWebhook(chargeRefundedPayload("evt_refund_power", "cus_refund_power", "pi_refund_power", "ch_refund_power", 2499));

        assertRefunded(user.getId(), "pi_refund_power", 0, 75);
    }

    @Test
    void eliteFullRefundReversesPurchasedCredits() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-elite@example.com", "cus_refund_elite", AiCreditPack.ELITE_200);
        createCompletedCreditPackPurchase(user, AiCreditPack.ELITE_200, "cs_refund_elite", "pi_refund_elite", "ch_refund_elite");

        postWebhook(chargeRefundedPayload("evt_refund_elite", "cus_refund_elite", "pi_refund_elite", "ch_refund_elite", 4999));

        assertRefunded(user.getId(), "pi_refund_elite", 0, 200);
    }

    @Test
    void duplicateRefundEventDoesNotReverseTwice() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-duplicate@example.com", "cus_refund_duplicate", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_duplicate", "pi_refund_duplicate", "ch_refund_duplicate");

        postWebhook(chargeRefundedPayload("evt_refund_duplicate_1", "cus_refund_duplicate", "pi_refund_duplicate", "ch_refund_duplicate", 999));
        postWebhook(chargeRefundedPayload("evt_refund_duplicate_2", "cus_refund_duplicate", "pi_refund_duplicate", "ch_refund_duplicate", 999));

        assertRefunded(user.getId(), "pi_refund_duplicate", 0, 25);
    }

    @Test
    void fullRefundThenDisputeWonDoesNotRestoreRefundReversal() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-then-dispute-won@example.com", "cus_refund_then_dispute_won", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_then_dispute_won", "pi_refund_then_dispute_won", "ch_refund_then_dispute_won");

        postWebhook(chargeRefundedPayload("evt_refund_then_dispute_won_refund", "cus_refund_then_dispute_won", "pi_refund_then_dispute_won", "ch_refund_then_dispute_won", 999));
        postWebhook(chargeDisputePayload("evt_refund_then_dispute_won_closed", "charge.dispute.closed", "cus_refund_then_dispute_won", "pi_refund_then_dispute_won", "ch_refund_then_dispute_won", "won"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_refund_then_dispute_won").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getRefundReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeRestoredCredits()).isZero();
        assertThat(purchase.getReversedCredits()).isEqualTo(25);
    }

    @Test
    void refundAfterPurchasedCreditsConsumedCanMakePurchasedBalanceNegative() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-consumed@example.com", "cus_refund_consumed", AiCreditPack.STARTER_25);
        user.setPurchasedAiCreditsBalance(10);
        userRepository.save(user);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_consumed", "pi_refund_consumed", "ch_refund_consumed");

        postWebhook(chargeRefundedPayload("evt_refund_consumed", "cus_refund_consumed", "pi_refund_consumed", "ch_refund_consumed", 999));

        assertRefunded(user.getId(), "pi_refund_consumed", -15, 25);
    }

    private String unexpandedDispute(String key, String event, String status) {
        String type = status.equals("needs_response") ? "charge.dispute.created" : "charge.dispute.closed";
        return """
                {"id":"evt_%1$s_%2$s","type":"%3$s","created":1798491487,"livemode":false,
                 "data":{"object":{"id":"dp_%1$s","object":"dispute","charge":"ch_%1$s",
                 "payment_intent":"pi_%1$s","amount":4999,"currency":"usd","status":"%4$s"}}}
                """.formatted(key, event, type, status);
    }

    private Charge paidCharge(String key) {
        Charge charge = new Charge();
        charge.setId("ch_" + key);
        charge.setPaymentIntent("pi_" + key);
        charge.setCustomer("cus_" + key);
        charge.setPaid(true);
        return charge;
    }

    private User disputeFixture(String key) throws Exception {
        User user = createPurchasedCreditUser(key + "@example.invalid", "cus_" + key, AiCreditPack.ELITE_200);
        createCompletedCreditPackPurchase(user, AiCreditPack.ELITE_200, "cs_" + key, "pi_" + key, null);
        when(stripeApiClient.retrieveCharge(eq("ch_" + key), any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return paidCharge(key);
        });
        return user;
    }

    private void assertPackBalance(User user, int expected) {
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isEqualTo(expected);
    }

    @Test
    void disputeWithoutCustomerReversesAndStaysReversedOnLoss() throws Exception {
        User user = disputeFixture("bareloss");
        String open = unexpandedDispute("bareloss", "open", "needs_response");
        postWebhook(open);
        assertPackBalance(user, 0);
        postWebhook(open);
        postWebhook(unexpandedDispute("bareloss", "loss", "lost"));
        postWebhook(unexpandedDispute("bareloss", "late", "needs_response"));
        assertPackBalance(user, 0);
        AiCreditPurchase p = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_bareloss").orElseThrow();
        assertThat(p.getStripeChargeId()).isEqualTo("ch_bareloss");
        assertThat(p.getStatus()).isEqualTo(AiCreditPurchaseStatus.DISPUTE_LOST);
        assertThat(p.getReversedCredits()).isEqualTo(200);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void disputeWinRestoresOnlyUnrefundedCredits(boolean refund) throws Exception {
        String key = refund ? "barefund" : "barewin";
        User user = disputeFixture(key);
        postWebhook(unexpandedDispute(key, "open", "needs_response"));
        assertPackBalance(user, 0);
        if (refund) {
            postWebhook(chargeRefundedPayload("evt_barefund", "cus_barefund", "pi_barefund", "ch_barefund", 4999));
        }
        String won = unexpandedDispute(key, "close", "won");
        postWebhook(won);
        assertPackBalance(user, refund ? 0 : 200);
        postWebhook(won);
        postWebhook(unexpandedDispute(key, "second", "won"));
        postWebhook(unexpandedDispute(key, "late", "needs_response"));
        assertPackBalance(user, refund ? 0 : 200);
        AiCreditPurchase p = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_" + key).orElseThrow();
        assertThat(p.getStatus()).isEqualTo(refund ? AiCreditPurchaseStatus.REFUNDED : AiCreditPurchaseStatus.DISPUTE_WON);
        assertThat(p.getDisputeRestoredCredits()).isEqualTo(200);
    }

    @Test
    void closureBeforeCreationDoesNotDebitAWonDispute() throws Exception {
        User user = disputeFixture("closefirst");
        postWebhook(unexpandedDispute("closefirst", "close", "won"));
        postWebhook(unexpandedDispute("closefirst", "late", "needs_response"));
        assertPackBalance(user, 200);
        assertThat(aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_closefirst").orElseThrow()
                .getDisputeReversalCredits()).isZero();
    }

    @Test
    void unavailableDisputeChargeDoesNotClaimEvent() throws Exception {
        User user = disputeFixture("retrycharge");
        Charge incomplete = paidCharge("retrycharge");
        incomplete.setCustomer(null);
        Charge wrongCharge = paidCharge("retrycharge");
        wrongCharge.setId("ch_other");
        when(stripeApiClient.retrieveCharge(eq("ch_retrycharge"), any()))
                .thenThrow(new com.stripe.exception.ApiConnectionException("test timeout"))
                .thenReturn(incomplete, wrongCharge, paidCharge("retrycharge"));
        String open = unexpandedDispute("retrycharge", "open", "needs_response");
        for (int i = 0; i < 3; i++) {
            postWebhookExpect(open, status().is5xxServerError());
            assertThat(processedStripeEventRepository.existsByEventId("evt_retrycharge_open")).isFalse();
            assertPackBalance(user, 200);
        }
        postWebhook(open);
        assertPackBalance(user, 0);
    }

    @Test
    void disputeRejectsContradictoryChargeIntentAndCustomerEvidence() throws Exception {
        User user = disputeFixture("mismatchpack");
        Charge wrongOwner = paidCharge("mismatchpack");
        wrongOwner.setCustomer("cus_other");
        Charge wrongIntent = paidCharge("mismatchpack");
        wrongIntent.setPaymentIntent("pi_other");
        when(stripeApiClient.retrieveCharge(eq("ch_mismatchpack"), any()))
                .thenReturn(wrongOwner, wrongIntent, paidCharge("mismatchpack"));
        postWebhook(unexpandedDispute("mismatchpack", "owner", "needs_response"));
        postWebhook(unexpandedDispute("mismatchpack", "intent", "needs_response"));
        postWebhook(unexpandedDispute("mismatchpack", "conflict", "needs_response")
                .replace("\"amount\":", "\"customer\":\"cus_other\",\"amount\":"));
        var p = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_mismatchpack").orElseThrow();
        assertThat(p.getStripeChargeId()).isNull();
        p.setStripeChargeId("ch_original");
        aiCreditPurchaseRepository.saveAndFlush(p);
        postWebhook(unexpandedDispute("mismatchpack", "charge", "needs_response"));
        assertPackBalance(user, 200);
        assertThat(aiCreditPurchaseRepository.findById(p.getId()).orElseThrow().getStatus()).isEqualTo(AiCreditPurchaseStatus.COMPLETED);
    }

    @Test
    void concurrentWinAndLateCreationLeaveOnePackAvailable() throws Exception {
        User user = disputeFixture("concurrentpack");
        postWebhook(unexpandedDispute("concurrentpack", "open", "needs_response"));
        assertPackBalance(user, 0);
        runConcurrently(List.of(
                () -> postWebhook(unexpandedDispute("concurrentpack", "close", "won")),
                () -> postWebhook(unexpandedDispute("concurrentpack", "late", "needs_response"))));
        assertPackBalance(user, 200);
        assertThat(aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_concurrentpack").orElseThrow()
                .getStatus()).isEqualTo(AiCreditPurchaseStatus.DISPUTE_WON);
    }

    @Test
    void disputeDuringPendingPackRemainsRetryableUntilFulfilled() throws Exception {
        User user = createProStripeUser("earlypack@example.invalid", "cus_earlypack");
        var attempt = StripeCheckoutAttempt.pending(user.getId(), LocalDateTime.now().plusMinutes(1));
        attempt.setBillingCycle("ELITE_200");
        stripeCheckoutAttemptRepository.saveAndFlush(attempt);
        when(stripeApiClient.retrieveCharge(eq("ch_earlypack"), any())).thenReturn(paidCharge("earlypack"));
        String lost = unexpandedDispute("earlypack", "lost", "lost");
        postWebhookExpect(lost, status().is5xxServerError());
        assertThat(processedStripeEventRepository.existsByEventId("evt_earlypack_lost")).isFalse();
        user.setPurchasedAiCreditsBalance(200);
        userRepository.saveAndFlush(user);
        createCompletedCreditPackPurchase(user, AiCreditPack.ELITE_200, "cs_earlypack", "pi_earlypack", null);
        postWebhook(lost);
        assertPackBalance(user, 0);
    }

    @Test
    void disputeCreatedReversesPurchasedCreditsOnce() throws Exception {
        User user = createPurchasedCreditUser("stripe-dispute-created@example.com", "cus_dispute_created", AiCreditPack.POWER_75);
        createCompletedCreditPackPurchase(user, AiCreditPack.POWER_75, "cs_dispute_created", "pi_dispute_created", "ch_dispute_created");

        postWebhook(chargeDisputePayload("evt_dispute_created", "charge.dispute.created", "cus_dispute_created", "pi_dispute_created", "ch_dispute_created", "needs_response"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_dispute_created").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getStatus()).isEqualTo(AiCreditPurchaseStatus.DISPUTED);
        assertThat(purchase.getReversedCredits()).isEqualTo(75);
    }

    @Test
    void disputeWonRestoresPreviouslyReversedCredits() throws Exception {
        User user = createPurchasedCreditUser("stripe-dispute-won@example.com", "cus_dispute_won", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_dispute_won", "pi_dispute_won", "ch_dispute_won");

        postWebhook(chargeDisputePayload("evt_dispute_won_created", "charge.dispute.created", "cus_dispute_won", "pi_dispute_won", "ch_dispute_won", "needs_response"));
        postWebhook(chargeDisputePayload("evt_dispute_won_closed", "charge.dispute.closed", "cus_dispute_won", "pi_dispute_won", "ch_dispute_won", "won"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_dispute_won").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(purchase.getStatus()).isEqualTo(AiCreditPurchaseStatus.DISPUTE_WON);
        assertThat(purchase.getReversedCredits()).isZero();
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeRestoredCredits()).isEqualTo(25);
    }

    @Test
    void disputeLostDoesNotReverseCreditsTwice() throws Exception {
        User user = createPurchasedCreditUser("stripe-dispute-lost@example.com", "cus_dispute_lost", AiCreditPack.ELITE_200);
        createCompletedCreditPackPurchase(user, AiCreditPack.ELITE_200, "cs_dispute_lost", "pi_dispute_lost", "ch_dispute_lost");

        postWebhook(chargeDisputePayload("evt_dispute_lost_created", "charge.dispute.created", "cus_dispute_lost", "pi_dispute_lost", "ch_dispute_lost", "needs_response"));
        postWebhook(chargeDisputePayload("evt_dispute_lost_closed", "charge.dispute.closed", "cus_dispute_lost", "pi_dispute_lost", "ch_dispute_lost", "lost"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_dispute_lost").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getStatus()).isEqualTo(AiCreditPurchaseStatus.DISPUTE_LOST);
        assertThat(purchase.getReversedCredits()).isEqualTo(200);
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(200);
        assertThat(purchase.getDisputeRestoredCredits()).isZero();
    }

    @Test
    void disputeWonThenFullRefundLeavesCreditsReversed() throws Exception {
        User user = createPurchasedCreditUser("stripe-dispute-won-then-refund@example.com", "cus_dispute_won_then_refund", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_dispute_won_then_refund", "pi_dispute_won_then_refund", "ch_dispute_won_then_refund");

        postWebhook(chargeDisputePayload("evt_dispute_won_then_refund_created", "charge.dispute.created", "cus_dispute_won_then_refund", "pi_dispute_won_then_refund", "ch_dispute_won_then_refund", "needs_response"));
        postWebhook(chargeDisputePayload("evt_dispute_won_then_refund_won", "charge.dispute.closed", "cus_dispute_won_then_refund", "pi_dispute_won_then_refund", "ch_dispute_won_then_refund", "won"));
        postWebhook(chargeRefundedPayload("evt_dispute_won_then_refund_refund", "cus_dispute_won_then_refund", "pi_dispute_won_then_refund", "ch_dispute_won_then_refund", 999));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_dispute_won_then_refund").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getRefundReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeRestoredCredits()).isEqualTo(25);
        assertThat(purchase.getReversedCredits()).isEqualTo(25);
    }

    @Test
    void fullRefundThenDisputeCreatedThenWonLeavesCreditsReversed() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-dispute-won@example.com", "cus_refund_dispute_won", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_dispute_won", "pi_refund_dispute_won", "ch_refund_dispute_won");

        postWebhook(chargeRefundedPayload("evt_refund_dispute_won_refund", "cus_refund_dispute_won", "pi_refund_dispute_won", "ch_refund_dispute_won", 999));
        postWebhook(chargeDisputePayload("evt_refund_dispute_won_created", "charge.dispute.created", "cus_refund_dispute_won", "pi_refund_dispute_won", "ch_refund_dispute_won", "needs_response"));
        postWebhook(chargeDisputePayload("evt_refund_dispute_won_won", "charge.dispute.closed", "cus_refund_dispute_won", "pi_refund_dispute_won", "ch_refund_dispute_won", "won"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_refund_dispute_won").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getRefundReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeRestoredCredits()).isEqualTo(25);
        assertThat(purchase.getReversedCredits()).isEqualTo(25);
    }

    @Test
    void duplicateDisputeCreatedReversesOnce() throws Exception {
        User user = createPurchasedCreditUser("stripe-dispute-created-duplicate@example.com", "cus_dispute_created_duplicate", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_dispute_created_duplicate", "pi_dispute_created_duplicate", "ch_dispute_created_duplicate");

        postWebhook(chargeDisputePayload("evt_dispute_created_duplicate_1", "charge.dispute.created", "cus_dispute_created_duplicate", "pi_dispute_created_duplicate", "ch_dispute_created_duplicate", "needs_response"));
        postWebhook(chargeDisputePayload("evt_dispute_created_duplicate_2", "charge.dispute.created", "cus_dispute_created_duplicate", "pi_dispute_created_duplicate", "ch_dispute_created_duplicate", "needs_response"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_dispute_created_duplicate").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeRestoredCredits()).isZero();
        assertThat(purchase.getReversedCredits()).isEqualTo(25);
    }

    @Test
    void duplicateDisputeWonRestoresOnce() throws Exception {
        User user = createPurchasedCreditUser("stripe-dispute-won-duplicate@example.com", "cus_dispute_won_duplicate", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_dispute_won_duplicate", "pi_dispute_won_duplicate", "ch_dispute_won_duplicate");

        postWebhook(chargeDisputePayload("evt_dispute_won_duplicate_created", "charge.dispute.created", "cus_dispute_won_duplicate", "pi_dispute_won_duplicate", "ch_dispute_won_duplicate", "needs_response"));
        postWebhook(chargeDisputePayload("evt_dispute_won_duplicate_1", "charge.dispute.closed", "cus_dispute_won_duplicate", "pi_dispute_won_duplicate", "ch_dispute_won_duplicate", "won"));
        postWebhook(chargeDisputePayload("evt_dispute_won_duplicate_2", "charge.dispute.closed", "cus_dispute_won_duplicate", "pi_dispute_won_duplicate", "ch_dispute_won_duplicate", "won"));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_dispute_won_duplicate").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeRestoredCredits()).isEqualTo(25);
        assertThat(purchase.getReversedCredits()).isZero();
    }

    @Test
    void refundAndDisputeEventsConcurrentlyProduceOneEconomicReversal() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-dispute-concurrent@example.com", "cus_refund_dispute_concurrent", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_dispute_concurrent", "pi_refund_dispute_concurrent", "ch_refund_dispute_concurrent");
        String refundPayload = chargeRefundedPayload("evt_refund_dispute_concurrent_refund", "cus_refund_dispute_concurrent", "pi_refund_dispute_concurrent", "ch_refund_dispute_concurrent", 999);
        String disputePayload = chargeDisputePayload("evt_refund_dispute_concurrent_dispute", "charge.dispute.created", "cus_refund_dispute_concurrent", "pi_refund_dispute_concurrent", "ch_refund_dispute_concurrent", "needs_response");

        runConcurrently(List.of(() -> postWebhook(refundPayload), () -> postWebhook(disputePayload)));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_refund_dispute_concurrent").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getRefundReversalCredits()).isEqualTo(25);
        assertThat(purchase.getDisputeReversalCredits()).isEqualTo(25);
        assertThat(purchase.getReversedCredits()).isEqualTo(25);
    }

    @Test
    void refundEventForUnknownPurchaseIsNoOp() throws Exception {
        postWebhook(chargeRefundedPayload("evt_refund_unknown", "cus_refund_unknown", "pi_refund_unknown", "ch_refund_unknown", 999));

        assertThat(aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_refund_unknown")).isEmpty();
    }

    @Test
    void refundEventForWrongCustomerIsNoOp() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-wrong-customer@example.com", "cus_refund_expected", AiCreditPack.STARTER_25);
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_refund_wrong_customer", "pi_refund_wrong_customer", "ch_refund_wrong_customer");

        postWebhook(chargeRefundedPayload("evt_refund_wrong_customer", "cus_refund_other", "pi_refund_wrong_customer", "ch_refund_wrong_customer", 999));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_refund_wrong_customer").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(purchase.getStatus()).isEqualTo(AiCreditPurchaseStatus.COMPLETED);
        assertThat(purchase.getReversedCredits()).isZero();
    }

    @Test
    void samePurchaseReferencedByMultipleStripeEventsDoesNotDoubleReverse() throws Exception {
        User user = createPurchasedCreditUser("stripe-refund-dispute-same-purchase@example.com", "cus_refund_dispute_same", AiCreditPack.POWER_75);
        createCompletedCreditPackPurchase(user, AiCreditPack.POWER_75, "cs_refund_dispute_same", "pi_refund_dispute_same", "ch_refund_dispute_same");

        postWebhook(chargeDisputePayload("evt_refund_dispute_same_created", "charge.dispute.created", "cus_refund_dispute_same", "pi_refund_dispute_same", "ch_refund_dispute_same", "needs_response"));
        postWebhook(chargeRefundedPayload("evt_refund_dispute_same_refund", "cus_refund_dispute_same", "pi_refund_dispute_same", "ch_refund_dispute_same", 2499));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId("pi_refund_dispute_same").orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
        assertThat(purchase.getReversedCredits()).isEqualTo(75);
    }

    private User createPurchasedCreditUser(String email, String customerId, AiCreditPack pack) {
        User user = createProStripeUser(email, customerId);
        user.setPurchasedAiCreditsBalance(pack.credits());
        return userRepository.save(user);
    }

    private AiCreditPurchase createCompletedCreditPackPurchase(
            User user,
            AiCreditPack pack,
            String checkoutSessionId,
            String paymentIntentId,
            String chargeId
    ) {
        return aiCreditPurchaseRepository.save(AiCreditPurchase.builder()
                .userId(user.getId())
                .stripeCheckoutSessionId(checkoutSessionId)
                .stripeCustomerId(user.getStripeCustomerId())
                .stripePaymentIntentId(paymentIntentId)
                .stripeChargeId(chargeId)
                .packId(pack.name())
                .creditsPurchased(pack.credits())
                .amountCents(pack.amountCents())
                .refundedAmountCents(0)
                .reversedCredits(0)
                .refundReversalCredits(0)
                .disputeReversalCredits(0)
                .disputeRestoredCredits(0)
                .currency(pack.currency())
                .status(AiCreditPurchaseStatus.COMPLETED)
                .completedAt(LocalDateTime.now())
                .build());
    }

    private void assertRefunded(Long userId, String paymentIntentId, int expectedBalance, int expectedReversedCredits) {
        User updated = userRepository.findById(userId).orElseThrow();
        AiCreditPurchase purchase = aiCreditPurchaseRepository.findByStripePaymentIntentId(paymentIntentId).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(expectedBalance);
        assertThat(purchase.getStatus()).isEqualTo(AiCreditPurchaseStatus.REFUNDED);
        assertThat(purchase.getReversedCredits()).isEqualTo(expectedReversedCredits);
    }

    private User createUser(String email) {
        return userRepository.save(User.builder()
                .name(email)
                .email(email)
                .passwordHash("test-password-hash")
                .emailVerified(true)
                .plan(PlanType.FREE)
                .subscriptionStatus(SubscriptionStatus.NONE)
                .build());
    }

    private List<FeatureUsageEvent> lifecycleEvents(User user, FeatureUsageAction action) {
        return featureUsageRepository.findByUserIdOrderByCreatedAtAscIdAsc(user.getId()).stream()
                .filter(event -> event.getAction() == action)
                .toList();
    }

    private void assertLifecycleEventCount(User user, FeatureKey feature, FeatureUsageAction action, int expected) {
        assertThat(lifecycleEvents(user, action))
                .filteredOn(event -> event.getFeature() == feature)
                .hasSize(expected);
    }

    private void recordUpgradeFunnelPrelude(User user) {
        for (FeatureUsageEvent event : List.of(
                lifecycleEvent(user, FeatureKey.TRADING_DNA, FeatureUsageAction.LOCKED_PREVIEW_VIEWED, FeatureUsageEventType.PAGE_VIEW),
                lifecycleEvent(user, FeatureKey.TRADING_DNA, FeatureUsageAction.UPGRADE_CTA_CLICKED, FeatureUsageEventType.USER_ACTION),
                lifecycleEvent(user, FeatureKey.PLAYBOOK, FeatureUsageAction.BILLING_PAGE_VIEWED, FeatureUsageEventType.PAGE_VIEW)
        )) {
            featureUsageRepository.save(event);
        }
    }

    private FeatureUsageEvent lifecycleEvent(User user, FeatureKey feature, FeatureUsageAction action, FeatureUsageEventType eventType) {
        return FeatureUsageEvent.builder().userId(user.getId()).feature(feature).action(action).eventType(eventType)
                .planAtEvent(user.getPlan().name()).occurredAt(LocalDateTime.now()).createdAt(LocalDateTime.now()).build();
    }

    private User createProStripeUser(String email, String stripeCustomerId) {
        User user = createUser(email);
        user.setPlan(PlanType.PRO);
        user.setSubscriptionStatus(SubscriptionStatus.ACTIVE);
        user.setStripeCustomerId(stripeCustomerId);
        bindPaidPeriod(user, "sub_" + stripeCustomerId);
        return userRepository.save(user);
    }

    private void postWebhook(String payload) throws Exception {
        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(status().isOk());
    }

    private void postWebhookExpect(String payload, ResultMatcher statusMatcher) throws Exception {
        mockMvc.perform(post("/api/stripe/webhook")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Stripe-Signature", stripeSignature(payload))
                        .content(payload))
                .andExpect(statusMatcher);
    }

    private void runConcurrently(List<WebhookTask> tasks) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(tasks.size());
        CountDownLatch ready = new CountDownLatch(tasks.size());
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<? extends Future<?>> futures = tasks.stream()
                    .map(task -> executor.submit(() -> {
                        ready.countDown();
                        if (!start.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("Timed out waiting to start concurrent webhook task");
                        }
                        task.run();
                        return null;
                    }))
                    .toList();
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private void setCreditPackFulfillmentHooks(Runnable afterClaim, Runnable afterIncrement) {
        ReflectionTestUtils.setField(stripeBillingService, "afterCreditPackFulfillmentClaimed", afterClaim);
        ReflectionTestUtils.setField(stripeBillingService, "afterCreditPackCreditsIncremented", afterIncrement);
    }

    private void resetCreditPackFulfillmentHooks() {
        setCreditPackFulfillmentHooks(() -> {
        }, () -> {
        });
    }

    private void assertCreditPackRejected(String payloadWithPlaceholderUserId, String email, String stripeCustomerId) throws Exception {
        User user = createProStripeUser(email, stripeCustomerId);
        String payload = payloadWithPlaceholderUserId.replace("\"userId\": \"0\"", "\"userId\": \"" + user.getId() + "\"");

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isZero();
    }

    @FunctionalInterface
    private interface WebhookTask {
        void run() throws Exception;
    }

    private void assertValidCreditPack(String email, String customerId, AiCreditPack pack, int expectedCredits) throws Exception {
        User user = createProStripeUser(email, customerId);
        String eventId = "evt_" + pack.name().toLowerCase();
        String sessionId = "cs_" + pack.name().toLowerCase();
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), eventId, sessionId, pack, customerId, "payment", "paid", pack.currency(), pack.amountCents()
        );

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(expectedCredits);
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId(sessionId)).isPresent();
    }

    @Test
    void differentStripeEventsForSameCreditPackSessionGrantCreditsOnlyOnce() throws Exception {
        User user = createProStripeUser("stripe-credit-same-session@example.com", "cus_credit_same_session");
        String firstPayload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_same_session_1", "cs_credit_same_session", AiCreditPack.POWER_75, "cus_credit_same_session", "payment", "paid", "usd", 2499
        );
        String secondPayload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_same_session_2", "cs_credit_same_session", AiCreditPack.POWER_75, "cus_credit_same_session", "payment", "paid", "usd", 2499
        );

        postWebhook(firstPayload);
        postWebhook(secondPayload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(75);
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_same_session")).isPresent();
    }

    @Test
    void concurrentDifferentStripeEventsForSameCreditPackSessionGrantCreditsOnlyOnce() throws Exception {
        User user = createProStripeUser("stripe-credit-same-session-concurrent@example.com", "cus_credit_same_session_concurrent");
        String firstPayload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_same_session_concurrent_1", "cs_credit_same_session_concurrent", AiCreditPack.POWER_75, "cus_credit_same_session_concurrent", "payment", "paid", "usd", 2499
        );
        String secondPayload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_same_session_concurrent_2", "cs_credit_same_session_concurrent", AiCreditPack.POWER_75, "cus_credit_same_session_concurrent", "payment", "paid", "usd", 2499
        );

        runConcurrently(List.of(() -> postWebhook(firstPayload), () -> postWebhook(secondPayload)));

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(75);
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_same_session_concurrent")).isPresent();
        assertThat(aiCreditPurchaseRepository.findAll().stream()
                .filter(purchase -> "cs_credit_same_session_concurrent".equals(purchase.getStripeCheckoutSessionId()))
                .count()).isEqualTo(1);
    }

    @Test
    void repeatedSameCreditPackEventGrantsCreditsOnlyOnce() throws Exception {
        User user = createProStripeUser("stripe-credit-same-event@example.com", "cus_credit_same_event");
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_same_event", "cs_credit_same_event", AiCreditPack.STARTER_25, "cus_credit_same_event", "payment", "paid", "usd", 999
        );

        postWebhook(payload);
        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_same_event")).isPresent();
    }

    @Test
    void preexistingCreditPackLedgerClaimCausesZeroAdditionalGrant() throws Exception {
        User user = createProStripeUser("stripe-credit-ledger-claimed@example.com", "cus_credit_ledger_claimed");
        createCompletedCreditPackPurchase(user, AiCreditPack.STARTER_25, "cs_credit_ledger_claimed", "pi_credit_ledger_claimed", null);
        user.setPurchasedAiCreditsBalance(25);
        userRepository.save(user);
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_ledger_claimed_retry", "cs_credit_ledger_claimed", AiCreditPack.STARTER_25, "cus_credit_ledger_claimed", "payment", "paid", "usd", 999
        );

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(aiCreditPurchaseRepository.findAll().stream()
                .filter(purchase -> "cs_credit_ledger_claimed".equals(purchase.getStripeCheckoutSessionId()))
                .count()).isEqualTo(1);
    }

    @Test
    void failureAfterCreditPackFulfillmentClaimRollsBackAndRetryGrantsOnce() throws Exception {
        User user = createProStripeUser("stripe-credit-after-claim-failure@example.com", "cus_credit_after_claim_failure");
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_after_claim_failure", "cs_credit_after_claim_failure", AiCreditPack.STARTER_25, "cus_credit_after_claim_failure", "payment", "paid", "usd", 999
        );
        setCreditPackFulfillmentHooks(() -> {
            throw new IllegalStateException("after claim test failure");
        }, () -> {
        });

        try {
            postWebhookExpect(payload, status().is5xxServerError());
        } finally {
            resetCreditPackFulfillmentHooks();
        }
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isZero();
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_after_claim_failure")).isEmpty();

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(25);
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_after_claim_failure")).isPresent();
    }

    @Test
    void failureAfterCreditPackIncrementRollsBackAndRetryGrantsOnce() throws Exception {
        User user = createProStripeUser("stripe-credit-after-increment-failure@example.com", "cus_credit_after_increment_failure");
        String payload = creditPackCheckoutCompletedPayload(
                user.getId(), "evt_credit_after_increment_failure", "cs_credit_after_increment_failure", AiCreditPack.ELITE_200, "cus_credit_after_increment_failure", "payment", "paid", "usd", 4999
        );
        setCreditPackFulfillmentHooks(() -> {
        }, () -> {
            throw new IllegalStateException("after increment test failure");
        });

        try {
            postWebhookExpect(payload, status().is5xxServerError());
        } finally {
            resetCreditPackFulfillmentHooks();
        }
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isZero();
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_after_increment_failure")).isEmpty();

        postWebhook(payload);

        User updated = userRepository.findById(user.getId()).orElseThrow();
        assertThat(updated.getPurchasedAiCreditsBalance()).isEqualTo(200);
        assertThat(aiCreditPurchaseRepository.findByStripeCheckoutSessionId("cs_credit_after_increment_failure")).isPresent();
    }

    private TradingAccountResponse createAccount(User user, String name) {
        return tradingAccountService.create(
                user,
                new TradingAccountRequest(
                        name,
                        PropFirmType.TOPSTEP,
                        null,
                        null,
                        BigDecimal.valueOf(50_000),
                        null,
                        TradingAccountStatus.ACTIVE
                )
        );
    }

    private String checkoutCompletedPayload(Long userId) {
        return """
                {
                  "id": "evt_checkout_%s",
                  "type": "checkout.session.completed",
                  "created": %s,
                  "data": {
                    "object": {
                      "id": "cs_test_123",
                      "object": "checkout.session",
                      "mode": "subscription",
                      "payment_status": "paid",
                      "customer": "cus_test_123",
                      "subscription": "sub_test_123",
                      "metadata": {
                        "userId": "%s",
                        "userEmail": "stripe@example.com"
                      }
                    }
                  }
                }
                """.formatted(userId, Instant.now().getEpochSecond(), userId);
    }

    private String creditPackCheckoutCompletedPayload(Long userId, String eventId, String sessionId) {
        return creditPackCheckoutCompletedPayload(userId, eventId, sessionId, AiCreditPack.STARTER_25, "cus_credit_pack_123", "payment", "paid", "usd", 999);
    }

    private String creditPackCheckoutCompletedPayload(Long userId, String eventId, String sessionId, AiCreditPack pack, String customerId, String mode, String paymentStatus, String currency, int amountTotal) {
        return creditPackCheckoutCompletedPayload(userId, eventId, sessionId, pack.name(), customerId, mode, paymentStatus, currency, amountTotal);
    }

    private String creditPackCheckoutCompletedPayload(Long userId, String eventId, String sessionId, String packId, String customerId, String mode, String paymentStatus, String currency, int amountTotal) {
        return """
                {
                  "id": "%s",
                  "type": "checkout.session.completed",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "%s",
                      "object": "checkout.session",
                      "mode": "%s",
                      "payment_status": "%s",
                      "customer": "%s",
                      "payment_intent": "pi_%s",
                      "amount_total": %s,
                      "currency": "%s",
                      "metadata": {
                        "type": "AI_CREDIT_PACK",
                        "userId": "%s",
                        "packId": "%s",
                        "credits": "9999"
                      }
                    }
                  }
                }
                """.formatted(eventId, sessionId, mode, paymentStatus, customerId, eventId, amountTotal, currency, userId, packId);
    }

    private String subscriptionDeletedPayload() {
        return subscriptionDeletedPayload("evt_deleted", "cus_delete_123", "sub_delete_123");
    }

    private String subscriptionDeletedPayload(String eventId, String customerId, String subscriptionId) {
        return subscriptionDeletedPayload(eventId, 1_000L, customerId, subscriptionId);
    }

    private String subscriptionDeletedPayload(String eventId, long created, String customerId, String subscriptionId) {
        return """
                {
                  "id": "%s",
                  "type": "customer.subscription.deleted",
                  "created": %s,
                  "data": {
                    "object": {
                      "id": "%s",
                      "object": "subscription",
                      "customer": "%s",
                      "status": "canceled"
                    }
                  }
                }
                """.formatted(eventId, created, subscriptionId, customerId);
    }

    private String subscriptionUpdatedPayload() {
        return subscriptionUpdatedPayload("evt_subscription_updated", 1_000L, "cus_update_123", "sub_update_123", "active");
    }

    private String subscriptionUpdatedPayload(String eventId, long created, String customerId, String subscriptionId, String status) {
        return """
                {
                  "id": "%s",
                  "type": "customer.subscription.updated",
                  "created": %s,
                  "data": {
                    "object": {
                      "id": "%s",
                      "object": "subscription",
                      "customer": "%s",
                      "status": "%s",
                      "cancel_at_period_end": false,
                      "cancel_at": null,
                      "canceled_at": null,
                      "metadata": {
                        "userId": "safe-key-only"
                      },
                      "items": {
                        "object": "list",
                        "data": [
                          {
                            "id": "si_update_123",
                            "object": "subscription_item",
                            "current_period_start": 1751328000,
                            "current_period_end": 1754006400
                          }
                        ]
                      }
                    }
                  }
                }
                """.formatted(eventId, created, subscriptionId, customerId, status);
    }

    private String subscriptionCancelAtPeriodEndPayload() {
        return """
                {
                  "id": "evt_subscription_cancel_at_period_end",
                  "type": "customer.subscription.updated",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "sub_cancel_period_123",
                      "object": "subscription",
                      "customer": "cus_cancel_period_123",
                      "status": "active",
                      "cancel_at_period_end": true,
                      "cancel_at": 1754006400,
                      "canceled_at": 1751760000,
                      "items": {
                        "object": "list",
                        "data": [
                          {
                            "id": "si_cancel_period_123",
                            "object": "subscription_item",
                            "current_period_start": 1751328000,
                            "current_period_end": 1754006400
                          }
                        ]
                      }
                    }
                  }
                }
                """;
    }

    private String subscriptionUpdatedJulyFirstPayload() {
        return """
                {
                  "id": "evt_subscription_july_first",
                  "type": "customer.subscription.updated",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "sub_july_123",
                      "object": "subscription",
                      "customer": "cus_july_123",
                      "status": "active",
                      "cancel_at_period_end": false,
                      "items": {
                        "object": "list",
                        "data": [
                          {
                            "id": "si_july_123",
                            "object": "subscription_item",
                            "current_period_start": 1780272000,
                            "current_period_end": 1782864000
                          }
                        ]
                      }
                    }
                  }
                }
                """;
    }

    private String invoicePaymentPaidPayload() {
        return """
                {
                  "id": "evt_invoice_payment_paid",
                  "type": "invoice_payment.paid",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "inpay_test_123",
                      "object": "invoice_payment",
                      "status": "paid",
                      "invoice": {
                        "id": "in_test_123",
                        "object": "invoice",
                        "status": "paid",
                        "customer": "cus_invoice_paid_123",
                        "subscription": "sub_invoice_paid_123",
                        "lines": {
                          "object": "list",
                          "data": [
                            {
                              "id": "il_test_123",
                              "type": "subscription",
                              "price": {"id": "price_test_pro"},
                              "period": {
                                "start": 1740873600,
                                "end": 1743465600
                              }
                            }
                          ]
                        }
                      }
                    }
                  }
                }
                """;
    }

    private String invoicePaymentPaidTextualInvoicePayload() {
        return """
                {
                  "id": "evt_invoice_payment_paid_textual",
                  "type": "invoice_payment.paid",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "inpay_textual_123",
                      "object": "invoice_payment",
                      "status": "paid",
                      "invoice": "in_textual_123"
                    }
                  }
                }
                """;
    }

    private String invoicePaymentSucceededBadSamePeriodPayload() {
        return """
                {
                  "id": "evt_invoice_bad_same_period",
                  "type": "invoice.payment_succeeded",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "in_bad_same_period",
                      "object": "invoice",
                      "customer": "cus_invoice_bad_123",
                      "subscription": "sub_invoice_bad_123",
                      "period_start": 1780304937,
                      "period_end": 1780304937,
                      "lines": {
                        "object": "list",
                        "data": [
                          {
                            "id": "il_bad_same_period",
                            "period": {
                              "start": 1780304937,
                              "end": 1780304937
                            }
                          }
                        ]
                      }
                    }
                  }
                }
                """;
    }

    private String invoicePaymentSucceededWithBadInvoicePeriodPayload() {
        return """
                {
                  "id": "evt_invoice_subscription_period",
                  "type": "invoice.payment_succeeded",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "in_subscription_period",
                      "object": "invoice",
                      "customer": "cus_invoice_subscription_123",
                      "subscription": "sub_invoice_subscription_123",
                      "period_start": 1780304937,
                      "period_end": 1780304937,
                      "lines": {
                        "object": "list",
                        "data": [
                          {
                            "id": "il_subscription_period",
                            "period": {
                              "start": 1780304937,
                              "end": 1780304937
                            }
                          }
                        ]
                      }
                    }
                  }
                }
                """;
    }

    private String invoicePaymentFailedPayload(String eventId, long created, String customerId, String subscriptionId) {
        return invoicePayload(eventId, "invoice.payment_failed", created, customerId, subscriptionId);
    }

    private String invoicePaymentSucceededPayload(String eventId, long created, String customerId, String subscriptionId) {
        return invoicePayload(eventId, "invoice.payment_succeeded", created, customerId, subscriptionId);
    }

    private String invoicePayload(String eventId, String type, long created, String customerId, String subscriptionId) {
        return """
                {
                  "id": "%s",
                  "type": "%s",
                  "created": %s,
                  "data": {
                    "object": {
                      "id": "in_%s",
                      "object": "invoice",
                      "status": "%s",
                      "customer": "%s",
                      "subscription": "%s",
                      "lines": {
                        "object": "list",
                        "data": [
                          {
                            "id": "il_%s",
                            "type": "subscription",
                            "price": {"id": "price_test_pro"},
                            "period": {
                              "start": 1780272000,
                              "end": 1782864000
                            }
                          }
                        ]
                      }
                    }
                  }
                }
                """.formatted(eventId, type, created, eventId, type.equals("invoice.payment_failed") ? "open" : "paid", customerId, subscriptionId, eventId);
    }

    private String chargeRefundedPayload(String eventId, String customerId, String paymentIntentId, String chargeId, int amountRefunded) {
        return """
                {
                  "id": "%s",
                  "type": "charge.refunded",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "%s",
                      "object": "charge",
                      "customer": "%s",
                      "payment_intent": "%s",
                      "amount_refunded": %s,
                      "refunded": true
                    }
                  }
                }
                """.formatted(eventId, chargeId, customerId, paymentIntentId, amountRefunded);
    }

    private String chargeDisputePayload(String eventId, String type, String customerId, String paymentIntentId, String chargeId, String status) {
        return """
                {
                  "id": "%s",
                  "type": "%s",
                  "created": 1000,
                  "data": {
                    "object": {
                      "id": "dp_%s",
                      "object": "dispute",
                      "status": "%s",
                      "charge": {
                        "id": "%s",
                        "object": "charge",
                        "customer": "%s",
                        "payment_intent": "%s"
                      }
                    }
                  }
                }
                """.formatted(eventId, type, eventId, status, chargeId, customerId, paymentIntentId);
    }

    private String withLivemode(String payload, boolean livemode) {
        return payload.replaceFirst("\\{", "{\n  \"livemode\": " + livemode + ",");
    }

    private String stripeSignature(String payload) throws Exception {
        long timestamp = Instant.now().getEpochSecond();
        String signedPayload = timestamp + "." + payload;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] digest = mac.doFinal(signedPayload.getBytes(StandardCharsets.UTF_8));
        return "t=" + timestamp + ",v1=" + hex(digest);
    }

    private Customer customer(String id, boolean deleted) {
        Customer customer = new Customer();
        customer.setId(id);
        customer.setDeleted(deleted);
        return customer;
    }

    private Session session(String customerId, String url) {
        Session session = new Session();
        session.setCustomer(customerId);
        session.setId("cs_" + customerId.substring(4));
        session.setMode(url.contains("credit") ? "payment" : "subscription");
        session.setStatus("open");
        session.setUrl(url);
        return session;
    }

    private Session stripeCheckoutSession(String id, String customerId, String mode, String status, String url, String subscriptionId) {
        Session session = new Session();
        session.setId(id);
        session.setCustomer(customerId);
        session.setMode(mode);
        session.setStatus(status);
        if ("complete".equals(status)) {
            session.setPaymentStatus("paid");
            session.setInvoice("in_" + subscriptionId);
        }
        session.setUrl(url);
        session.setSubscription(subscriptionId);
        return session;
    }

    private StripeCheckoutAttempt saveCheckoutAttempt(User user, String sessionId, String billingCycle, LocalDateTime expiresAt) {
        StripeCheckoutAttempt attempt = StripeCheckoutAttempt.pending(user.getId(), expiresAt);
        attempt.setStripeCheckoutSessionId(sessionId);
        attempt.setBillingCycle(billingCycle);
        return stripeCheckoutAttemptRepository.saveAndFlush(attempt);
    }

    private void assertCrossCycleCheckoutReplacement(String existingCycle, String requestedCycle, String requestedPriceId) throws Exception {
        User user = createUser("stripe-cross-cycle-" + existingCycle + "-to-" + requestedCycle + "@example.com");
        String existingSessionId = "cs_" + existingCycle + "_pending";
        user.setStripeCustomerId("cus_existing");
        userRepository.save(user);
        var row = saveCheckoutAttempt(user, existingSessionId, existingCycle, LocalDateTime.now().plusMinutes(1));
        var session = verified(user, stripeCheckoutSession(existingSessionId, "cus_existing", "subscription", "open", "https://checkout.test/old", null));
        if ("yearly".equals(existingCycle)) {
            session.setAmountSubtotal(24900L);
            var price = session.getLineItems().getData().get(0).getPrice();
            price.setId("price_test_pro_yearly");
            price.setUnitAmount(24900L);
            price.getRecurring().setInterval("year");
        }
        when(stripeApiClient.retrieveCheckoutSession(existingSessionId)).thenReturn(session);
        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user, requestedCycle))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient, never()).expireCheckoutSession(anyString());
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
        assertThat(stripeCheckoutAttemptRepository.findById(row.getId()).orElseThrow().getBillingCycle()).isEqualTo(existingCycle);
    }

    @Test
    void committedIntentBlocksEquivalentAndConflictingRequestsWhileProviderIsOutstanding() throws Exception {
        var owner = createUser("reservation-race@example.invalid");
        owner.setStripeCustomerId("cus_reservation");
        userRepository.save(owner);
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        when(stripeApiClient.retrieveCustomer("cus_reservation")).thenReturn(customer("cus_reservation", false));
        when(stripeApiClient.createCheckoutSession(any(), eq("cus_reservation"), anyString(), anyString(), anyLong()))
                .thenAnswer(call -> {
                    assertThat(org.springframework.transaction.support.TransactionSynchronizationManager
                            .isActualTransactionActive()).isFalse();
                    started.countDown();
                    assertThat(release.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                    return stripeCheckoutSession("cs_only", "cus_reservation", "subscription", "open",
                            "https://checkout.test/only", null);
                });
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var first = worker.submit(() -> stripeBillingService.createCheckoutSession(owner));
            try {
                assertThat(started.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                assertThat(stripeBillingService.checkoutStatus(owner, false).state()).isEqualTo("UNKNOWN");
                for (String cycle : List.of("monthly", "yearly")) {
                    assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(owner, cycle))
                            .isInstanceOf(PlanLimitExceededException.class);
                }
            } finally {
                release.countDown();
            }
            assertThat(first.get()).isEqualTo("https://checkout.test/only");
            verify(stripeApiClient, times(1)).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
        } finally {
            worker.shutdownNow();
        }
    }

    private Session verified(User owner, Session session) {
        session.setMetadata(java.util.Map.of("userId", owner.getId().toString()));
        session.setCurrency("usd");
        if (session.getPaymentStatus() == null) session.setPaymentStatus("unpaid");
        var price = new com.stripe.model.Price();
        price.setId("price_test_pro");
        price.setCurrency("usd");
        price.setUnitAmount(2999L);
        var recurring = new com.stripe.model.Price.Recurring();
        recurring.setInterval("month");
        recurring.setIntervalCount(1L);
        price.setRecurring(recurring);
        var line = new com.stripe.model.LineItem();
        line.setQuantity(1L);
        line.setPrice(price);
        var lines = new com.stripe.model.LineItemCollection();
        lines.setData(List.of(line));
        lines.setHasMore(false);
        session.setAmountSubtotal(2999L);
        session.setLineItems(lines);
        return session;
    }

    @Test
    void readOnlyCheckoutStatusRejectsInconsistentEvidenceWithoutPurchase() throws Exception {
        var user = createUser("status@example.invalid");
        user.setStripeCustomerId("cus_ownership");
        userRepository.save(user);
        saveCheckoutAttempt(user, "cs_owned", "monthly", LocalDateTime.now().minusDays(4));
        var session = verified(user, stripeCheckoutSession("cs_owned", "cus_ownership", "subscription", "open", "https://checkout.test/existing", null));
        when(stripeApiClient.retrieveCheckoutSession("cs_owned")).thenReturn(session);
        assertThat(stripeBillingService.checkoutStatus(user, false).state()).isEqualTo("OPEN");
        session.setPaymentStatus("paid");
        assertThat(stripeBillingService.checkoutStatus(user, false).checkoutUrl()).isNull();
        session.setPaymentStatus("unpaid");
        session.setCustomer("other");
        assertThat(stripeBillingService.checkoutStatus(user, false).state()).isEqualTo("UNKNOWN");
        session.setCustomer("cus_ownership");
        session.setCurrency("eur");
        assertThat(stripeBillingService.checkoutStatus(user, false).state()).isEqualTo("UNKNOWN");
        session.setCurrency("usd");
        session.setStatus("expired");
        session.setPaymentIntent("pi_processing");
        assertThatThrownBy(() -> stripeBillingService.createCheckoutSession(user))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient, never()).createCheckoutSession(any(), anyString(), anyString(), anyString(), anyLong());
    }

    @Test
    void packResponseLossCannotIssueAnotherPayableSession() throws Exception {
        var user = createProStripeUser("lost-pack@example.invalid", "cus_pack_hold");
        when(stripeApiClient.retrieveCustomer("cus_pack_hold")).thenReturn(customer("cus_pack_hold", false));
        when(stripeApiClient.createCreditPackCheckoutSession(any(), anyString(), any(), anyString(), anyLong()))
                .thenAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    assertThat(usageLimitService.currentSubscription(user).checkoutPending()).isTrue();
                    throw new IllegalStateException("lost reply");
                });
        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.ELITE_200))
                .hasMessage("lost reply");
        assertThatThrownBy(() -> stripeBillingService.createCreditPackCheckoutSession(user, AiCreditPack.ELITE_200))
                .isInstanceOf(PlanLimitExceededException.class);
        verify(stripeApiClient, times(1)).createCreditPackCheckoutSession(any(), anyString(), any(), anyString(), anyLong());
    }

    private Invoice invoice(String id, String customerId, String subscriptionId) {
        Invoice invoice = new Invoice();
        invoice.setId(id);
        invoice.setCustomer(customerId);
        invoice.setSubscription(subscriptionId);
        invoice.setStatus("paid");
        var line = new com.stripe.model.InvoiceLineItem();
        line.setType("subscription");
        line.setSubscription(subscriptionId);
        var price = new Price();
        price.setId("price_test_pro");
        line.setPrice(price);
        var period = new com.stripe.model.InvoiceLineItem.Period();
        period.setStart(1_780_272_000L);
        period.setEnd(1_782_864_000L);
        line.setPeriod(period);
        var lines = new com.stripe.model.InvoiceLineItemCollection();
        lines.setData(List.of(line));
        invoice.setLines(lines);
        return invoice;
    }

    private Subscription subscription(String id, long currentPeriodStart, long currentPeriodEnd) {
        Subscription subscription = new Subscription();
        subscription.setId(id);
        subscription.setStatus("active");
        subscription.setCurrentPeriodStart(currentPeriodStart);
        subscription.setCurrentPeriodEnd(currentPeriodEnd);
        return subscription;
    }

    private Subscription subscription(String id, String customerId, String status) {
        var start = LocalDateTime.now(ZoneOffset.UTC).minusDays(2).withNano(0);
        Subscription subscription = subscription(id, start.toEpochSecond(ZoneOffset.UTC), start.plusMonths(1).toEpochSecond(ZoneOffset.UTC));
        subscription.setCustomer(customerId);
        subscription.setStatus(status);
        subscription.setLatestInvoice("in_" + id);
        attachPrice(subscription, "price_test_pro");
        return subscription;
    }

    private void prepareValidSubscriptionCheckout(User user, String priceId) throws Exception {
        prepareValidSubscriptionCheckout(user, priceId, "active");
    }

    private void prepareValidSubscriptionCheckout(User user, String priceId, String status) throws Exception {
        user.setStripeCustomerId("cus_test_123");
        userRepository.save(user);
        when(stripeApiClient.retrieveSubscription("sub_test_123"))
                .thenReturn(subscriptionWithPrice("sub_test_123", "cus_test_123", status, priceId));
    }

    private Subscription subscriptionWithPrice(String id, String customerId, String status, String priceId) {
        Subscription subscription = subscription(id, customerId, status);
        attachPrice(subscription, priceId);
        return subscription;
    }

    private void attachPrice(Subscription subscription, String priceId) {
        Price price = new Price();
        price.setId(priceId);
        Price.Recurring recurring = new Price.Recurring();
        recurring.setInterval(priceId.endsWith("yearly") ? "year" : "month");
        recurring.setIntervalCount(1L);
        price.setRecurring(recurring);
        SubscriptionItem item = new SubscriptionItem();
        item.setPrice(price);
        SubscriptionItemCollection items = new SubscriptionItemCollection();
        items.setData(List.of(item));
        subscription.setItems(items);
    }

    private Subscription paidSubscription(String id, String customer, String price, long start, long end) {
        var subscription = subscriptionWithPrice(id, customer, "active", price);
        subscription.setCurrentPeriodStart(start);
        subscription.setCurrentPeriodEnd(end);
        return subscription;
    }

    private void bindPaidPeriod(User user, String subscriptionId) {
        var start = LocalDateTime.now(ZoneOffset.UTC).minusDays(1);
        user.setStripeSubscriptionId(subscriptionId);
        user.setCurrentPeriodStart(start);
        user.setCurrentPeriodEnd(start.plusMonths(1));
    }

    private InvalidRequestException noSuchCustomer(String customerId) {
        return new InvalidRequestException("No such customer: " + customerId, null, null, null, 404, null);
    }

    private InvalidRequestException noSuchCheckoutSession(String sessionId) {
        return new InvalidRequestException("No such checkout.session: " + sessionId, null, null, null, 404, null);
    }

    private LocalDateTime dateTime(long epochSeconds) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    }

    private String hex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);
        for (byte value : bytes) {
            builder.append(String.format("%02x", value));
        }
        return builder.toString();
    }
}
