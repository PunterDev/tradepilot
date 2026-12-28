package com.tradepilot.billing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.stripe.Stripe;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.net.Webhook;
import com.tradepilot.entity.User;
import com.tradepilot.exception.ResourceNotFoundException;
import com.tradepilot.featureusage.FeatureKey;
import com.tradepilot.featureusage.FeatureUsageAction;
import com.tradepilot.featureusage.FeatureUsageEventType;
import com.tradepilot.featureusage.FeatureUsageService;
import com.tradepilot.observability.ObservabilityService;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.seoanalytics.SeoAnalyticsService;
import com.tradepilot.util.LogSanitizer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import org.springframework.web.server.ResponseStatusException;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;

@Service
public class StripeBillingService {
    @java.lang.SuppressWarnings("all")
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(StripeBillingService.class);
    private final StripeProperties stripeProperties;
    private final UserRepository userRepository;
    @PersistenceContext
    private EntityManager entityManager;
    private final ObjectMapper objectMapper;
    private final StripeApiClient stripeApiClient;
    private final Environment environment;
    private final TransactionTemplate transactionTemplate;
    private final ObservabilityService observabilityService;
    private final ProcessedStripeEventRepository processedStripeEventRepository;
    private final StripeSubscriptionStateRepository stripeSubscriptionStateRepository;
    private final StripeCheckoutAttemptRepository stripeCheckoutAttemptRepository;
    private final AiCreditPurchaseRepository aiCreditPurchaseRepository;
    private final UsageLimitService usageLimitService;
    private final FeatureAccessService featureAccessService;
    private final SeoAnalyticsService seoAnalyticsService;
    private final FeatureUsageService featureUsageService;
    private static final Duration SUBSCRIPTION_CHECKOUT_CREATION_LOCK_TTL = Duration.ofMinutes(2);
    private Runnable afterCreditPackFulfillmentClaimed = () -> {
    };
    private Runnable afterCreditPackCreditsIncremented = () -> {
    };
    @Value("${app.frontend-url:http://localhost:5173}")
    private String frontendUrl;

    // The unique owner slot is claimed in a short transaction BEFORE sending any payable
    // request. No observer is allowed to re-send an unbound claim, even after a restart.
    private record Slot(Long id, String product, String session, StripeCheckoutAttemptStatus state) {
        static Slot of(StripeCheckoutAttempt a) {
            return new Slot(a.getId(), a.getBillingCycle(), a.getStripeCheckoutSessionId(), a.getStatus());
        }
        boolean pending() { return state == StripeCheckoutAttemptStatus.PENDING; }
        boolean subscription() { return "monthly".equals(product) || "yearly".equals(product); }
    }

    private record Entitlement(PlanType plan, SubscriptionStatus status, LocalDateTime start, LocalDateTime end,
                               LocalDateTime grant, LocalDateTime cancellation, Boolean cancelAtEnd) {
        static Entitlement of(User u) {
            return new Entitlement(u.getPlan(), u.getSubscriptionStatus(), u.getCurrentPeriodStart(),
                    u.getCurrentPeriodEnd(), u.getProUntil(), u.getStripeCancelAt(), u.getStripeCancelAtPeriodEnd());
        }
    }

    private record Snapshot(User user, String customer, String subscription, Slot slot, Entitlement access) {
        Snapshot(User user, String customer, String subscription, Slot slot) {
            this(user, customer, subscription, slot, Entitlement.of(user));
        }
    }
    private record Evidence(String state, Session session, Subscription subscription) {
        Evidence(String state) { this(state, null, null); }
    }

    private Slot currentSlot(Long id) {
        return stripeCheckoutAttemptRepository.findByUserId(id).map(Slot::of).orElse(null);
    }

    private Snapshot snapshot(Long id, BillingAction action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Checkout requires independent transactions");
        }
        return transactionTemplate.execute(status -> {
            User owner = lockBillingOwner(id, action);
            return new Snapshot(owner, owner.getStripeCustomerId(), owner.getStripeSubscriptionId(), currentSlot(id));
        });
    }

    private User revalidate(Snapshot snap, BillingAction action) {
        User owner = lockBillingOwner(snap.user().getId(), action);
        if (!Entitlement.of(owner).equals(snap.access())
                || !Objects.equals(owner.getStripeCustomerId(), snap.customer())
                || !Objects.equals(owner.getStripeSubscriptionId(), snap.subscription())
                || !Objects.equals(currentSlot(owner.getId()), snap.slot())) {
            throw billingChanged();
        }
        if (action == BillingAction.SUBSCRIPTION && featureAccessService.isPro(owner)) throw billingChanged();
        return owner;
    }

    public String createCheckoutSession(User user) throws StripeException {
        return createCheckoutSession(user, "monthly");
    }

    public String createCheckoutSession(User user, String billingCycle) throws StripeException {
        return startCheckout(user, normalizeBillingCycle(billingCycle), null, null);
    }

    public String createCreditPackCheckoutSession(User user, AiCreditPack pack) throws StripeException {
        return createCreditPackCheckoutSession(user, pack, null);
    }

    public String createCreditPackCheckoutSession(User user, AiCreditPack pack, String after) throws StripeException {
        return startCheckout(user, pack.name(), pack, after);
    }

    private String startCheckout(User principal, String product, AiCreditPack pack, String after) throws StripeException {
        BillingAction action = pack == null ? BillingAction.SUBSCRIPTION : BillingAction.PACK;
        Snapshot snap = snapshot(principal.getId(), action);
        requireSecretKey();
        Stripe.apiKey = stripeProperties.getSecretKey();
        String price = pack == null ? checkoutPriceId(product) : null;
        if (pack == null) preventDuplicateSubscriptionCheckout(snap);
        Slot prior = snap.slot();
        if (prior != null && (prior.pending() || (pack == null && prior.subscription()
                && prior.state() == StripeCheckoutAttemptStatus.COMPLETED))) {
            Evidence evidence = checkProvider(snap);
            if ("OPEN".equals(evidence.state()) && product.equals(prior.product()) && prior.pending()) {
                transactionTemplate.executeWithoutResult(status -> revalidate(snap, action));
                return evidence.session().getUrl();
            }
            if ("PAID".equals(evidence.state()) && evidence.subscription() != null) {
                reconcile(snap, evidence);
                throw PlanLimitExceededException.pending("Your Pro checkout is complete. Please refresh your account.");
            }
            if (!"EXPIRED".equals(evidence.state())) {
                throw PlanLimitExceededException.pending("Your checkout is being prepared or confirmed. Check Billing before paying again.");
            }
        }
        // A stale tab must not turn an already fulfilled pack into another purchase.
        if (pack != null && !Objects.equals(after, prior == null ? null : prior.id().toString())) throw billingChanged();
        String customer = ensureStripeCustomer(snap.user(), action);
        Snapshot reserved = transactionTemplate.execute(status -> {
            User owner = revalidate(snap, action);
            if (pack == null && owner.getPlan() == PlanType.PRO && !StringUtils.hasText(owner.getStripeSubscriptionId())
                    && owner.getProUntil() != null && !featureAccessService.now().isBefore(owner.getProUntil())) {
                owner.setPlan(PlanType.FREE);
                owner.setSubscriptionStatus(SubscriptionStatus.NONE);
                owner.setProUntil(null);
            }
            owner.setStripeCustomerId(customer);
            if (prior != null) {
                // Rotate only the resolved coordination slot. Receipts and payments are independent.
                stripeCheckoutAttemptRepository.deleteById(prior.id());
                stripeCheckoutAttemptRepository.flush();
            }
            var attempt = StripeCheckoutAttempt.pending(owner.getId(), LocalDateTime.now().plus(SUBSCRIPTION_CHECKOUT_CREATION_LOCK_TTL));
            attempt.setBillingCycle(product);
            var slot = Slot.of(stripeCheckoutAttemptRepository.saveAndFlush(attempt));
            return new Snapshot(owner, customer, owner.getStripeSubscriptionId(), slot);
        });
        Session created;
        try {
            created = sendCheckout(reserved, pack, price);
        } catch (InvalidRequestException ex) {
            // Only the established definitive missing-customer rejection permits rebinding.
            if (!isNoSuchCustomer(ex)) throw ex;
            Customer replacement = stripeApiClient.createCustomer(reserved.user());
            if (replacement == null || !StringUtils.hasText(replacement.getId())) throw billingChanged();
            Snapshot original = reserved;
            reserved = transactionTemplate.execute(status -> {
                User owner = revalidate(original, action);
                owner.setStripeCustomerId(replacement.getId());
                return new Snapshot(owner, replacement.getId(), original.subscription(), original.slot());
            });
            created = sendCheckout(reserved, pack, price);
        }
        return bindCheckout(reserved, action, created, pack);
    }

    private Session sendCheckout(Snapshot snap, AiCreditPack pack, String price) throws StripeException {
        return pack == null
                ? stripeApiClient.createCheckoutSession(snap.user(), snap.customer(), price, frontendUrl, snap.slot().id())
                : stripeApiClient.createCreditPackCheckoutSession(snap.user(), snap.customer(), pack, frontendUrl, snap.slot().id());
    }

    private String bindCheckout(Snapshot snap, BillingAction action, Session session, AiCreditPack pack) {
        if (session == null || !snap.customer().equals(session.getCustomer()) || !StringUtils.hasText(session.getId())) {
            throw billingChanged();
        }
        transactionTemplate.executeWithoutResult(status -> {
            User owner = revalidate(snap, action);
            var claim = stripeCheckoutAttemptRepository.findByUserId(owner.getId()).orElseThrow();
            claim.setStripeCheckoutSessionId(session.getId());
        });
        if (!"open".equals(session.getStatus()) || !StringUtils.hasText(session.getUrl())
                || !(pack == null ? "subscription" : "payment").equals(session.getMode())) throw billingChanged();
        if (pack == null) trackSubscriptionCheckoutStarted(snap.user(), session.getId(), snap.slot().product());
        else trackCreditPackCheckoutSelected(snap.user(), session.getId(), pack);
        return session.getUrl();
    }

    public CheckoutStatus checkoutStatus(User principal, boolean resolve) throws StripeException {
        Snapshot snap = snapshot(principal.getId(), BillingAction.STATUS);
        Slot slot = snap.slot();
        if (slot == null || !slot.pending()) return new CheckoutStatus("REFRESH", null, null);
        requireSecretKey();
        Stripe.apiKey = stripeProperties.getSecretKey();
        Evidence evidence = checkProvider(snap);
        if (resolve && ("EXPIRED".equals(evidence.state()) || evidence.subscription() != null)) {
            reconcile(snap, evidence);
            return new CheckoutStatus("REFRESH", null, null);
        }
        boolean open = "OPEN".equals(evidence.state());
        if (open && slot.subscription() && StringUtils.hasText(snap.subscription())) {
            var prior = stripeApiClient.retrieveSubscription(snap.subscription());
            if (prior == null || !snap.subscription().equals(prior.getId()) || !snap.customer().equals(prior.getCustomer())
                    || !("canceled".equals(prior.getStatus()) || "incomplete_expired".equals(prior.getStatus()))) {
                return new CheckoutStatus("UNKNOWN", slot.product(), null);
            }
        }
        transactionTemplate.executeWithoutResult(status -> revalidate(snap, !open ? BillingAction.STATUS :
                slot.subscription() ? BillingAction.SUBSCRIPTION : BillingAction.PACK));
        return new CheckoutStatus(evidence.state(), slot.product(), open ? evidence.session().getUrl() : null);
    }

    private void reconcile(Snapshot snap, Evidence evidence) {
        transactionTemplate.executeWithoutResult(status -> {
            User owner = revalidate(snap, BillingAction.STATUS);
            var attempt = stripeCheckoutAttemptRepository.findByUserId(owner.getId()).orElseThrow();
            if ("EXPIRED".equals(evidence.state())) {
                attempt.setStatus(StripeCheckoutAttemptStatus.EXPIRED);
            } else {
                var sub = evidence.subscription();
                if (sub == null || (isDifferentBoundSubscription(owner, sub.getId())
                        && owner.getSubscriptionStatus() != SubscriptionStatus.CANCELED)
                        || !applyPaidSubscription(owner, sub)) throw billingChanged();
                attempt.setStatus(StripeCheckoutAttemptStatus.COMPLETED);
                usageLimitService.invalidateUsageCache(owner.getId());
            }
        });
    }

    private Evidence checkProvider(Snapshot snap) throws StripeException {
        Slot slot = snap.slot();
        Evidence unknown = new Evidence("UNKNOWN");
        if (!StringUtils.hasText(slot.session()) || !StringUtils.hasText(snap.customer())) return unknown;
        Session session;
        try {
            session = stripeApiClient.retrieveCheckoutSession(slot.session());
        } catch (InvalidRequestException ex) {
            return unknown;
        }
        if (!CheckoutEvidence.matches(session, slot.session(), snap.customer(), snap.user().getId(),
                slot.id(), slot.product(), slot.subscription() ? checkoutPriceId(slot.product()) : null)) return unknown;
        boolean unpaid = "unpaid".equals(session.getPaymentStatus());
        if (unpaid && session.getPaymentIntent() == null && session.getSubscription() == null && session.getInvoice() == null) {
            if ("expired".equals(session.getStatus())) return new Evidence("EXPIRED");
            if ("open".equals(session.getStatus()) && StringUtils.hasText(session.getUrl())) {
                return new Evidence("OPEN", session, null);
            }
        }
        if ("complete".equals(session.getStatus())) {
            if (slot.subscription() && StringUtils.hasText(session.getSubscription())) {
                Subscription sub = stripeApiClient.retrieveSubscription(session.getSubscription());
                if (sub == null || !session.getSubscription().equals(sub.getId())
                        || !snap.customer().equals(sub.getCustomer())) return unknown;
                if (("canceled".equals(sub.getStatus()) && "paid".equals(session.getPaymentStatus()))
                        || ("incomplete_expired".equals(sub.getStatus()) && unpaid)) return new Evidence("EXPIRED");
                if (StringUtils.hasText(session.getInvoice()) && session.getInvoice().equals(sub.getLatestInvoice())
                        && eligiblePaidCheckout(session.getPaymentStatus(), session.getAmountTotal(), sub)
                        && configuredProPrice(sub).filter(checkoutPriceId(slot.product())::equals).isPresent()) {
                    return new Evidence("PAID", session, sub);
                }
            }
            if ("paid".equals(session.getPaymentStatus())) return new Evidence("FULFILLING");
        }
        return unpaid ? new Evidence("PROCESSING") : unknown;
    }

    public String createPortalSession(User principal) throws StripeException {
        long start = System.currentTimeMillis();
        User user = transactionTemplate.execute(status -> lockBillingOwner(principal.getId(), BillingAction.PORTAL));
        requireSecretKey();
        Stripe.apiKey = stripeProperties.getSecretKey();
        log.info("Stripe portal session creation started. userId={}", user.getId());
        try {
            String customerId = ensureStripeCustomer(user, BillingAction.PORTAL);
            try {
                String portalUrl = stripeApiClient.createPortalSession(customerId, frontendUrl);
                recheckOwner(user, BillingAction.PORTAL, null);
                observabilityService.recordStripeEvent("billing.portal.create", true, System.currentTimeMillis() - start, null);
                log.info("Stripe portal session creation completed. userId={}, durationMs={}", user.getId(), System.currentTimeMillis() - start);
                return portalUrl;
            } catch (InvalidRequestException ex) {
                if (!isNoSuchCustomer(ex)) {
                    throw ex;
                }
                customerId = createStripeCustomer(user, BillingAction.PORTAL);
                String portalUrl = stripeApiClient.createPortalSession(customerId, frontendUrl);
                recheckOwner(user, BillingAction.PORTAL, null);
                observabilityService.recordStripeEvent("billing.portal.create", true, System.currentTimeMillis() - start, null);
                log.info("Stripe portal session creation completed after customer recovery. userId={}, durationMs={}", user.getId(), System.currentTimeMillis() - start);
                return portalUrl;
            }
        } catch (RuntimeException | StripeException ex) {
            observabilityService.recordStripeEvent("billing.portal.create", false, System.currentTimeMillis() - start, LogSanitizer.summarizeError(ex.getMessage()));
            log.error("Stripe portal session creation failed. userId={}, durationMs={}", user.getId(), System.currentTimeMillis() - start, ex);
            throw ex;
        }
    }

    @Transactional(readOnly = true)
    public boolean isCreditPackFulfilled(User user, String sessionId) {
        return user != null && sessionId.matches("cs_[A-Za-z0-9_]{1,200}")
                && aiCreditPurchaseRepository.findByStripeCheckoutSessionId(sessionId)
                .filter(purchase -> user.getId().equals(purchase.getUserId()))
                .filter(purchase -> purchase.getStatus() == AiCreditPurchaseStatus.COMPLETED)
                .isPresent();
    }

    public void handleWebhook(String payload, String signatureHeader) throws SignatureVerificationException, IOException {
        long start = System.currentTimeMillis();
        if (!StringUtils.hasText(stripeProperties.getWebhookSecret())) {
            observabilityService.recordStripeEvent("webhook.unconfigured", false, System.currentTimeMillis() - start, "Stripe webhook secret missing");
            log.warn("Stripe webhook rejected because webhook secret is not configured.");
            throw new StripeNotConfiguredException();
        }
        try {
            Webhook.constructEvent(payload, signatureHeader, stripeProperties.getWebhookSecret());
            JsonNode root = objectMapper.readTree(payload);
            String type = root.path("type").asText();
            String eventId = root.path("id").asText(null);
            LocalDateTime stripeEventCreated = stripeEventCreated(root);
            if (!StringUtils.hasText(eventId)) {
                log.warn("Stripe webhook rejected because event id is missing. type={}", type);
                throw new IOException("Stripe event id is missing");
            }
            if (!isWebhookLiveModeAllowed(root)) {
                log.warn("Stripe webhook rejected because production received a test-mode event. eventId={}, type={}", eventId, type);
                throw new IOException("Production Stripe webhook events must be live mode");
            }
            log.info("Stripe webhook processing started. eventId={}, type={}", eventId, type);
            if (processedStripeEventRepository.existsByEventId(eventId)) {
                observabilityService.recordStripeEvent(type + ".duplicate", true, System.currentTimeMillis() - start, null);
                log.warn("Duplicate Stripe webhook ignored. eventId={}, type={}", eventId, type);
                return;
            }
            StripeWebhookCommand command = normalizeWebhookCommand(eventId, type, root.path("data").path("object"));
            // Resolve external evidence before claiming the event or holding financial locks.
            DisputeCharge dispute = switch (type) {
                case "charge.dispute.created", "charge.dispute.closed" -> resolveDisputeCharge(command.object());
                default -> null;
            };
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    if (processedStripeEventRepository.existsByEventId(eventId)) {
                        log.warn("Duplicate Stripe webhook ignored inside transaction. eventId={}, type={}", eventId, type);
                        return;
                    }
                    processedStripeEventRepository.saveAndFlush(ProcessedStripeEvent.of(eventId, type, stripeEventCreated));
                    Subscription reconciled = command.currentSubscription();
                    if (reconciled != null && (!java.util.Objects.equals(subscriptionIdForCommand(command), reconciled.getId())
                            || !StringUtils.hasText(reconciled.getCustomer())
                            || !reconciled.getCustomer().equals(expectedCustomerId(command)))) {
                        return;
                    }
                    if (!lockSubscriptionEventOwner(command)) {
                        return;
                    }
                    boolean refreshTiedSnapshot = shouldRefreshTiedSubscriptionSnapshot(command, stripeEventCreated);
                    if (!claimSubscriptionStateEvent(command, stripeEventCreated)) {
                        if (isPaidInvoiceEvent(command.type())) {
                            reconcileDelayedPaidCoverage(command, command.currentSubscription());
                        }
                        return;
                    }
                    Subscription current = refreshTiedSnapshot
                            ? retrieveCurrentSubscriptionForSensitiveEvent(command, true) : command.currentSubscription();
                    switch (command.type()) {
                        case "checkout.session.completed", "checkout.session.async_payment_succeeded" -> handleCheckoutCompleted(command.object(), stripeEventCreated);
                        case "customer.subscription.updated" -> handleSubscriptionUpdated(command.object(), current);
                        case "customer.subscription.deleted" -> handleSubscriptionDeleted(command.object(), current);
                        case "invoice_payment.paid", "invoice.payment_succeeded" -> {
                            if (current != null && "past_due".equals(current.getStatus())) {
                                reconcileDelayedPaidCoverage(command, current);
                            } else {
                                handleInvoicePaymentSucceeded(command.invoice(), current);
                            }
                        }
                        case "invoice_payment.payment_failed", "invoice.payment_failed" -> handleInvoicePaymentFailed(command.invoice(), current);
                        case "charge.refunded" -> handleChargeRefunded(command.object());
                        case "charge.dispute.created", "charge.dispute.closed" -> handleChargeDispute(command.object(), dispute);
                        default -> {
                            // Ignore Stripe events this app does not need yet.
                            log.warn("Unsupported Stripe webhook event ignored. eventId={}, type={}", eventId, type);
                        }
                    }
                });
            } catch (DataIntegrityViolationException ex) {
                if (processedStripeEventRepository.existsByEventId(eventId)) {
                    observabilityService.recordStripeEvent(type + ".duplicate", true, System.currentTimeMillis() - start, null);
                    log.warn("Concurrent duplicate Stripe webhook ignored. eventId={}, type={}", eventId, type);
                    return;
                }
                throw ex;
            }
            observabilityService.recordStripeEvent(type, true, System.currentTimeMillis() - start, null);
            log.info("Stripe webhook processing completed. eventId={}, type={}, durationMs={}", eventId, type, System.currentTimeMillis() - start);
        } catch (SignatureVerificationException ex) {
            observabilityService.recordStripeEvent("webhook", false, System.currentTimeMillis() - start, "Invalid Stripe webhook signature");
            log.warn("Stripe webhook rejected due to invalid signature. durationMs={}", System.currentTimeMillis() - start);
            throw ex;
        } catch (IOException ex) {
            observabilityService.recordStripeEvent("webhook", false, System.currentTimeMillis() - start, LogSanitizer.summarizeError(ex.getMessage()));
            log.warn("Stripe webhook rejected due to invalid payload. durationMs={}, reason={}", System.currentTimeMillis() - start, LogSanitizer.summarizeError(ex.getMessage()));
            throw ex;
        } catch (RuntimeException ex) {
            observabilityService.recordStripeEvent("webhook", false, System.currentTimeMillis() - start, LogSanitizer.summarizeError(ex.getMessage()));
            log.error("Stripe webhook processing failed. durationMs={}", System.currentTimeMillis() - start, ex);
            throw ex;
        }
    }

    private StripeWebhookCommand normalizeWebhookCommand(String eventId, String type, JsonNode object) throws IOException {
        StripeWebhookCommand command = switch (type) {
            case "invoice_payment.paid", "invoice_payment.payment_failed" -> {
                JsonNode invoice = resolveInvoiceFromPaymentEvent(eventId, type, object);
                yield new StripeWebhookCommand(eventId, type, object, invoice, null);
            }
            case "invoice.payment_succeeded", "invoice.payment_failed" -> new StripeWebhookCommand(eventId, type, object, object, null);
            default -> new StripeWebhookCommand(eventId, type, object, object, null);
        };
        return command.withCurrentSubscription(retrieveCurrentSubscriptionForSensitiveEvent(command, false));
    }

    private boolean isWebhookLiveModeAllowed(JsonNode root) {
        if (!environment.acceptsProfiles(Profiles.of("prod", "production"))) {
            return true;
        }
        return root.path("livemode").asBoolean(false);
    }

    private Subscription retrieveCurrentSubscriptionForSensitiveEvent(StripeWebhookCommand command, boolean tiedRefresh) {
        String subscriptionId = subscriptionIdForCommand(command);
        if (!isSensitiveSubscriptionEvent(command.type()) || !StringUtils.hasText(subscriptionId)) {
            return null;
        }
        try {
            Subscription subscription = stripeApiClient.retrieveSubscription(subscriptionId);
            if (subscription == null) {
                if (tiedRefresh || isPaidInvoiceEvent(command.type())) {
                    throw new StripeReconciliationException("Subscription lookup returned no authoritative result", null);
                }
                return null;
            }
            if (StringUtils.hasText(subscription.getId()) && !subscriptionId.equals(subscription.getId())) {
                log.warn("Stripe subscription reconciliation id mismatch. eventId={}, type={}, expectedSubscriptionId={}, actualSubscriptionId={}", command.eventId(), command.type(), subscriptionId, subscription.getId());
                Subscription rejected = new Subscription();
                rejected.setId(subscriptionId);
                rejected.setCustomer("__stripe_reconciliation_mismatch__");
                return rejected;
            }
            String eventCustomerId = expectedCustomerId(command);
            if (StringUtils.hasText(eventCustomerId) && StringUtils.hasText(subscription.getCustomer()) && !eventCustomerId.equals(subscription.getCustomer())) {
                log.warn("Stripe subscription reconciliation customer mismatch. eventId={}, type={}, subscriptionId={}", command.eventId(), command.type(), subscriptionId);
                Subscription rejected = new Subscription();
                rejected.setId(subscriptionId);
                return rejected;
            }
            return subscription;
        } catch (StripeException ex) {
            if (ex instanceof InvalidRequestException invalid && isNoSuchSubscription(invalid)
                    && (!tiedRefresh || "customer.subscription.deleted".equals(command.type()))) {
                return null;
            }
            log.warn("Stripe subscription reconciliation failed. eventId={}, type={}, subscriptionId={}, reason={}", command.eventId(), command.type(), subscriptionId, LogSanitizer.summarizeError(ex.getMessage()));
            throw new StripeReconciliationException("Stripe subscription reconciliation failed", ex);
        }
    }

    private boolean isPaidInvoiceEvent(String type) {
        return "invoice_payment.paid".equals(type) || "invoice.payment_succeeded".equals(type);
    }

    private boolean isSensitiveSubscriptionEvent(String type) {
        return switch (type) {
            case "customer.subscription.updated", "customer.subscription.deleted", "invoice_payment.paid", "invoice.payment_succeeded", "invoice_payment.payment_failed", "invoice.payment_failed" -> true;
            default -> false;
        };
    }

    private String expectedCustomerId(StripeWebhookCommand command) {
        if (command.invoice() != null && !command.invoice().isMissingNode() && !command.invoice().isTextual()) {
            return textField(command.invoice(), "customer");
        }
        return textField(command.object(), "customer");
    }

    private boolean checkoutCompletion(StripeWebhookCommand command) {
        return "checkout.session.completed".equals(command.type())
                || "checkout.session.async_payment_succeeded".equals(command.type());
    }

    private boolean lockSubscriptionEventOwner(StripeWebhookCommand command) {
        String customer = expectedCustomerId(command);
        if (isSensitiveSubscriptionEvent(command.type())) {
            return StringUtils.hasText(customer) && userRepository.findByStripeCustomerIdForUpdate(customer).isPresent();
        }
        if (checkoutCompletion(command) && StringUtils.hasText(subscriptionIdForCommand(command))) {
            long ownerId = command.object().path("metadata").path("userId").asLong(0);
            return ownerId > 0 && StringUtils.hasText(customer) && userRepository.findByIdForUpdate(ownerId)
                    .filter(owner -> customer.equals(owner.getStripeCustomerId())).isPresent();
        }
        return true;
    }

    private boolean shouldRefreshTiedSubscriptionSnapshot(StripeWebhookCommand command, LocalDateTime created) {
        if (created == null || !isSensitiveSubscriptionEvent(command.type())) {
            return false;
        }
        var subscriptionId = subscriptionIdForCommand(command);
        // Stripe event timestamps have one-second resolution. A provider read performed
        // before the customer lock can be older than a peer's already committed snapshot.
        return StringUtils.hasText(subscriptionId) && stripeSubscriptionStateRepository.findBySubscriptionId(subscriptionId)
                .filter(state -> created.equals(state.getLastEventCreated())).isPresent();
    }

    private boolean claimSubscriptionStateEvent(StripeWebhookCommand command, LocalDateTime stripeEventCreated) {
        String subscriptionId = subscriptionIdForCommand(command);
        if (!StringUtils.hasText(subscriptionId)) {
            return true;
        }
        if (stripeEventCreated == null) {
            log.warn("Stripe state event missing created timestamp; applying without stale check. eventId={}, type={}, subscriptionId={}", command.eventId(), command.type(), subscriptionId);
            return true;
        }
        Optional<StripeSubscriptionState> existing = stripeSubscriptionStateRepository.findBySubscriptionId(subscriptionId);
        if (existing.isPresent()) {
            StripeSubscriptionState state = existing.get();
            if (state.getLastEventCreated() != null && stripeEventCreated.isBefore(state.getLastEventCreated())) {
                log.warn("Stale Stripe state event ignored. eventId={}, type={}, subscriptionId={}, eventCreated={}, lastEventId={}, lastEventType={}, lastEventCreated={}", command.eventId(), command.type(), subscriptionId, stripeEventCreated, state.getLastEventId(), state.getLastEventType(), state.getLastEventCreated());
                return false;
            }
            state.setLastEventId(command.eventId());
            state.setLastEventType(command.type());
            state.setLastEventCreated(stripeEventCreated);
            stripeSubscriptionStateRepository.save(state);
            return true;
        }
        try {
            stripeSubscriptionStateRepository.saveAndFlush(StripeSubscriptionState.create(subscriptionId, command.eventId(), command.type(), stripeEventCreated));
            return true;
        } catch (DataIntegrityViolationException ex) {
            Optional<StripeSubscriptionState> recovered = stripeSubscriptionStateRepository.findBySubscriptionId(subscriptionId);
            if (recovered.isPresent() && recovered.get().getLastEventCreated() != null && stripeEventCreated.isBefore(recovered.get().getLastEventCreated())) {
                log.warn("Stale Stripe state event ignored after concurrent state insert. eventId={}, type={}, subscriptionId={}", command.eventId(), command.type(), subscriptionId);
                return false;
            }
            throw ex;
        }
    }

    private String subscriptionIdForCommand(StripeWebhookCommand command) {
        if (checkoutCompletion(command) && !"AI_CREDIT_PACK".equals(command.object().path("metadata").path("type").asText())) {
            return subscriptionIdFromValue(command.object().path("subscription"));
        }
        return switch (command.type()) {
            case "customer.subscription.updated", "customer.subscription.deleted" -> command.object().path("id").asText(null);
            case "invoice_payment.paid", "invoice.payment_succeeded", "invoice_payment.payment_failed", "invoice.payment_failed" -> subscriptionIdFromInvoice(command.invoice());
            default -> null;
        };
    }

    private JsonNode resolveInvoiceFromPaymentEvent(String eventId, String type, JsonNode object) throws IOException {
        JsonNode invoice = invoiceFromPaymentEvent(object);
        if (invoice.isTextual()) {
            String invoiceId = invoice.asText(null);
            if (!StringUtils.hasText(invoiceId)) {
                log.warn("Stripe invoice payment event had a blank invoice id. eventId={}, type={}", eventId, type);
                return invoice;
            }
            try {
                Invoice invoiceModel = stripeApiClient.retrieveInvoice(invoiceId);
                return stripeInvoiceJson(invoiceModel);
            } catch (StripeException ex) {
                log.warn("Stripe invoice lookup failed for payment event. eventId={}, type={}, invoiceId={}, reason={}", eventId, type, invoiceId, LogSanitizer.summarizeError(ex.getMessage()));
                throw new IOException("Stripe invoice lookup failed", ex);
            }
        }
        return invoice;
    }

    private enum BillingAction { SUBSCRIPTION, PORTAL, PACK, STATUS }

    private User lockBillingOwner(Long ownerId, BillingAction action) {
        User owner = userRepository.findByIdForUpdate(ownerId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        // A locking query can return the principal already cached before a concurrent grant.
        entityManager.refresh(owner, LockModeType.PESSIMISTIC_WRITE);
        UsageLimitService.requireKnownSubscription(owner);
        boolean pro = featureAccessService.isPro(owner);
        if (!StringUtils.hasText(owner.getStripeSubscriptionId()) && pro) {
            throw PlanLimitExceededException.manualGrant();
        }
        if (action == BillingAction.PACK && !pro) {
            throw new PlanLimitExceededException("Upgrade to Pro to buy AI credit packs.");
        }
        if (action == BillingAction.PORTAL && owner.getPlan() == PlanType.PRO
                && !StringUtils.hasText(owner.getStripeSubscriptionId())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No managed subscription is available.");
        }
        return owner;
    }

    private String ensureStripeCustomer(User user, BillingAction action) throws StripeException {
        if (StringUtils.hasText(user.getStripeCustomerId())) {
            try {
                Customer customer = stripeApiClient.retrieveCustomer(user.getStripeCustomerId());
                if (customer != null && !Boolean.TRUE.equals(customer.getDeleted())) {
                    if (!user.getStripeCustomerId().equals(customer.getId())) throw billingChanged();
                    recheckOwner(user, action, null);
                    return customer.getId();
                }
            } catch (InvalidRequestException ex) {
                if (!isNoSuchCustomer(ex)) {
                    throw ex;
                }
                log.warn("Stored Stripe customer missing; recreating. userId={}", user.getId());
            }
        }
        return createStripeCustomer(user, action);
    }

    private String createStripeCustomer(User user, BillingAction action) throws StripeException {
        // Replacing a missing customer is a single conditional bind. Never clear the old ID first.
        if (StringUtils.hasText(user.getStripeCustomerId())) recheckOwner(user, action, null);
        Customer customer = stripeApiClient.createCustomer(user);
        if (customer == null || !StringUtils.hasText(customer.getId())) throw billingChanged();
        recheckOwner(user, action, customer.getId());
        if (action == BillingAction.PORTAL) user.setStripeCustomerId(customer.getId());
        return customer.getId();
    }

    private void recheckOwner(User user, BillingAction action, String replacement) {
        // Checkout binds the customer in the same short transaction as its durable claim.
        if (action != BillingAction.PORTAL) return;
        String expectedCustomer = user.getStripeCustomerId();
        String expectedSubscription = user.getStripeSubscriptionId();
        transactionTemplate.executeWithoutResult(status -> {
            User owner = lockBillingOwner(user.getId(), action);
            if (!java.util.Objects.equals(expectedCustomer, owner.getStripeCustomerId())
                    || !java.util.Objects.equals(expectedSubscription, owner.getStripeSubscriptionId())) {
                throw billingChanged();
            }
            if (replacement != null) {
                if (userRepository.hasPendingCheckout(owner.getId())) throw billingChanged();
                owner.setStripeCustomerId(replacement);
            }
        });
    }

    private static ResponseStatusException billingChanged() {
        return new ResponseStatusException(HttpStatus.CONFLICT, "Your billing state changed. Refresh billing before continuing.");
    }

    private boolean isNoSuchCustomer(InvalidRequestException ex) {
        return ex.getMessage() != null && ex.getMessage().contains("No such customer");
    }

    private void preventDuplicateSubscriptionCheckout(Snapshot snap) throws StripeException {
        User user = snap.user();
        if (featureAccessService.isPro(user)) {
            log.warn("Stripe checkout blocked because user already has local subscription entitlement. userId={}, status={}", user.getId(), user.getSubscriptionStatus());
            throw new PlanLimitExceededException("You already have an active Pro subscription.");
        }
        if (StringUtils.hasText(user.getStripeSubscriptionId())) {
            Subscription subscription;
            try {
                subscription = stripeApiClient.retrieveSubscription(user.getStripeSubscriptionId());
            } catch (InvalidRequestException ex) {
                if (!isNoSuchSubscription(ex)) {
                    throw ex;
                }
                throw billingChanged();
            }
            if (subscription == null || !snap.subscription().equals(subscription.getId()) || !Objects.equals(snap.customer(), subscription.getCustomer())) {
                log.warn("Stripe checkout blocked because stored subscription belongs to a different customer. userId={}", user.getId());
                throw new PlanLimitExceededException("Your billing state needs support review before checkout.");
            }
            if (hasStripeEntitlement(mapSubscriptionStatus(subscription.getStatus(), Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())))) {
                transactionTemplate.executeWithoutResult(status -> applySubscriptionStatus(revalidate(snap, BillingAction.SUBSCRIPTION), subscription));
                usageLimitService.invalidateUsageCache(user.getId());
                log.warn("Stripe checkout blocked because Stripe reports an eligible existing subscription. userId={}, subscriptionId={}", user.getId(), subscription.getId());
                throw new PlanLimitExceededException("You already have an active Pro subscription.");
            }
            if (!"canceled".equals(subscription.getStatus()) && !"incomplete_expired".equals(subscription.getStatus())) {
                throw billingChanged();
            }
        }
    }

    private boolean isNoSuchSubscription(InvalidRequestException ex) {
        return ex.getMessage() != null && ex.getMessage().contains("No such subscription");
    }

    private void finishAttempt(Long owner, JsonNode session, String pack) {
        String id = textField(session, "id");
        String marker = textField(session.path("metadata"), "attemptId");
        if (!StringUtils.hasText(id)) return;
        stripeCheckoutAttemptRepository.findByUserId(owner).ifPresent(attempt -> {
            Slot slot = Slot.of(attempt);
            if (!slot.pending() || (pack == null ? !slot.subscription() : !pack.equals(slot.product()))) return;
            if (marker != null && !slot.id().toString().equals(marker)) return;
            if (StringUtils.hasText(slot.session()) ? !id.equals(slot.session()) : marker == null) return;
            attempt.setStripeCheckoutSessionId(id);
            attempt.setStatus(StripeCheckoutAttemptStatus.COMPLETED);
        });
    }

    void handleCheckoutCompleted(JsonNode object, LocalDateTime eventCreated) {
        if ("AI_CREDIT_PACK".equals(object.path("metadata").path("type").asText())) {
            handleCreditPackCheckoutCompleted(object);
            return;
        }
        if (!"subscription".equals(object.path("mode").asText())) {
            log.warn("Stripe checkout completed ignored because it is not a subscription session. sessionId={}, mode={}", textField(object, "id"), object.path("mode").asText(null));
            return;
        }
        Long userId = object.path("metadata").path("userId").asLong(0);
        if (userId == 0) {
            log.warn("Stripe checkout completed without userId metadata.");
            return;
        }
        String subscriptionId = subscriptionIdFromValue(object.path("subscription"));
        if (!StringUtils.hasText(subscriptionId)) {
            log.warn("Stripe subscription checkout completed without a subscription id. sessionId={}, userId={}", textField(object, "id"), userId);
            return;
        }
        Subscription subscription = retrieveSubscriptionForCheckout(subscriptionId, textField(object, "id"));
        if (subscription == null) {
            return;
        }
        userRepository.findByIdForUpdate(userId).ifPresentOrElse(user -> {
            if (!isValidProSubscriptionCheckout(object, subscription, user)
                    || !checkoutEventCoversPeriod(subscription, eventCreated)) {
                return;
            }
            var current = currentSlot(userId);
            String marker = textField(object.path("metadata"), "attemptId");
            boolean linked = current != null && current.subscription()
                    && (StringUtils.hasText(current.session()) ? current.session().equals(textField(object, "id"))
                        : current.id().toString().equals(marker));
            if (marker != null && (!linked || !current.id().toString().equals(marker)
                    || configuredProPrice(subscription).filter(checkoutPriceId(current.product())::equals).isEmpty())) return;
            if (isDifferentBoundSubscription(user, subscriptionId)
                    && (featureAccessService.isPro(user) || !linked)) {
                return;
            }
            if (!applyPaidSubscription(user, subscription)) {
                return;
            }
            userRepository.save(user);
            finishAttempt(user.getId(), object, null);
            usageLimitService.invalidateUsageCache(user.getId());
            seoAnalyticsService.markProConverted(user, LocalDateTime.now());
            trackSubscriptionCompletedAndActivated(user, textField(object, "id"), subscription);
            log.info("Stripe checkout completed upgraded user. userId={}, subscriptionId={}, status={}", user.getId(), subscription.getId(), subscription.getStatus());
        }, () -> log.warn("Stripe subscription checkout completed for unknown user. sessionId={}, userId={}", textField(object, "id"), userId));
    }

    private boolean checkoutEventCoversPeriod(Subscription subscription, LocalDateTime eventCreated) {
        return eventCreated != null && subscriptionPeriod(subscription)
                .filter(period -> !eventCreated.isBefore(epochToLocalDateTime(period.start()))
                        && eventCreated.isBefore(epochToLocalDateTime(period.end())))
                .isPresent();
    }

    private Subscription retrieveSubscriptionForCheckout(String subscriptionId, String sessionId) {
        try {
            Subscription subscription = stripeApiClient.retrieveSubscription(subscriptionId);
            if (subscription == null || !subscriptionId.equals(subscription.getId())) {
                log.warn("Stripe subscription checkout reconciliation failed identity validation. sessionId={}, expectedSubscriptionId={}, actualSubscriptionId={}", sessionId, subscriptionId, subscription == null ? null : subscription.getId());
                return null;
            }
            return subscription;
        } catch (StripeException ex) {
            log.warn("Stripe subscription checkout reconciliation failed. sessionId={}, subscriptionId={}, reason={}", sessionId, subscriptionId, LogSanitizer.summarizeError(ex.getMessage()));
            throw new StripeReconciliationException("Stripe subscription checkout reconciliation failed", ex);
        }
    }

    private boolean isValidProSubscriptionCheckout(JsonNode session, Subscription subscription, User user) {
        String sessionCustomerId = textField(session, "customer");
        if (!StringUtils.hasText(user.getStripeCustomerId())
                || !user.getStripeCustomerId().equals(sessionCustomerId)
                || !user.getStripeCustomerId().equals(subscription.getCustomer())) {
            log.warn("Stripe subscription checkout customer validation failed. sessionId={}, userId={}, subscriptionId={}", textField(session, "id"), user.getId(), subscription.getId());
            return false;
        }
        if (!eligiblePaidCheckout(textField(session, "payment_status"), session.path("amount_total").asLong(-1), subscription)) {
            log.warn("Stripe subscription checkout price validation failed. sessionId={}, userId={}, subscriptionId={}", textField(session, "id"), user.getId(), subscription.getId());
            return false;
        }
        SubscriptionStatus subscriptionStatus = mapSubscriptionStatus(subscription.getStatus(), Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()));
        if (subscriptionStatus != SubscriptionStatus.ACTIVE && subscriptionStatus != SubscriptionStatus.TRIALING) {
            log.warn("Stripe subscription checkout status validation failed. sessionId={}, userId={}, subscriptionId={}, status={}", textField(session, "id"), user.getId(), subscription.getId(), subscription.getStatus());
            return false;
        }
        return true;
    }

    private boolean eligiblePaidCheckout(String paymentStatus, Long amountTotal, Subscription subscription) {
        boolean paid = "paid".equals(paymentStatus)
                || ("no_payment_required".equals(paymentStatus) && amountTotal != null && amountTotal == 0);
        return paid && ("active".equals(subscription.getStatus()) || "trialing".equals(subscription.getStatus()))
                && configuredProPrice(subscription).isPresent();
    }

    private Optional<String> configuredProPrice(Subscription subscription) {
        List<com.stripe.model.SubscriptionItem> items = subscription.getItems() == null ? List.of() : subscription.getItems().getData();
        if (items == null) {
            return Optional.empty();
        }
        List<String> matching = items.stream()
                .map(com.stripe.model.SubscriptionItem::getPrice)
                .filter(java.util.Objects::nonNull)
                .filter(price -> isConfiguredProPriceId(price.getId()) && price.getRecurring() != null
                        && Long.valueOf(1).equals(price.getRecurring().getIntervalCount())
                        && (price.getId().equals(stripeProperties.getProYearlyPriceId()) ? "year" : "month")
                        .equals(price.getRecurring().getInterval()))
                .map(com.stripe.model.Price::getId)
                .toList();
        return matching.size() == 1 ? Optional.of(matching.get(0)) : Optional.empty();
    }

    private boolean isConfiguredProPriceId(String priceId) {
        return StringUtils.hasText(priceId)
                && (priceId.equals(stripeProperties.getProPriceId()) || priceId.equals(stripeProperties.getProYearlyPriceId()));
    }

    void handleCreditPackCheckoutCompleted(JsonNode object) {
        String sessionId = object.path("id").asText(null);
        if (!StringUtils.hasText(sessionId)) {
            log.warn("Stripe AI credit pack checkout completed without session id.");
            return;
        }
        JsonNode metadata = object.path("metadata");
        Long userId = metadata.path("userId").asLong(0);
        String packId = metadata.path("packId").asText(null);
        if (userId == 0 || !StringUtils.hasText(packId)) {
            log.warn("Stripe AI credit pack checkout missing metadata. sessionId={}, userId={}, packId={}", sessionId, userId, packId);
            return;
        }
        AiCreditPack pack;
        try {
            pack = AiCreditPack.valueOf(packId);
        } catch (IllegalArgumentException ex) {
            log.warn("Stripe AI credit pack checkout had unsupported pack id. sessionId={}, packId={}", sessionId, packId);
            return;
        }
        if (!isValidCreditPackCheckout(object, pack)) {
            log.warn("Stripe AI credit pack checkout failed catalog validation. sessionId={}, packId={}", sessionId, pack.name());
            return;
        }
        userRepository.findByIdForUpdate(userId).ifPresentOrElse(user -> {
            if (aiCreditPurchaseRepository.existsByStripeCheckoutSessionId(sessionId)) {
                log.info("Stripe AI credit pack checkout already applied. sessionId={}", sessionId);
                return;
            }
            if (!StringUtils.hasText(user.getStripeCustomerId()) || !user.getStripeCustomerId().equals(textField(object, "customer"))) {
                log.warn("Stripe AI credit pack checkout customer mismatch. sessionId={}, userId={}", sessionId, user.getId());
                return;
            }
            String intent = textField(object, "payment_intent");
            if (StringUtils.hasText(intent) && aiCreditPurchaseRepository.findByStripePaymentIntentId(intent).isPresent()) {
                log.warn("Payment already recorded for another checkout. Holding for review.");
                return;
            }
            String attemptId = textField(metadata, "attemptId");
            if (attemptId != null) {
                var claim = currentSlot(userId);
                if (claim == null || !claim.pending() || !attemptId.equals(claim.id().toString())
                        || !pack.name().equals(claim.product()) || !StringUtils.hasText(intent)
                        || !Integer.toString(pack.credits()).equals(textField(metadata, "credits"))
                        || (StringUtils.hasText(claim.session()) && !claim.session().equals(sessionId))) {
                    throw new StripeReconciliationException("Credit payment needs checkout reconciliation", null);
                }
            }
            AiCreditPurchase purchase = AiCreditPurchase.builder().userId(user.getId()).stripeCheckoutSessionId(sessionId).stripeCustomerId(user.getStripeCustomerId()).stripePaymentIntentId(textField(object, "payment_intent")).packId(pack.name()).creditsPurchased(pack.credits()).amountCents(pack.amountCents()).refundedAmountCents(0).reversedCredits(0).currency(pack.currency()).status(AiCreditPurchaseStatus.COMPLETED).completedAt(LocalDateTime.now()).build();
            try {
                aiCreditPurchaseRepository.saveAndFlush(purchase);
                afterCreditPackFulfillmentClaimed.run();
            } catch (DataIntegrityViolationException ex) {
                if (aiCreditPurchaseRepository.existsByStripeCheckoutSessionId(sessionId)) {
                    log.info("Stripe AI credit pack checkout concurrently applied. sessionId={}", sessionId);
                    return;
                }
                throw ex;
            }
            int currentBalance = user.getPurchasedAiCreditsBalance() == null ? 0 : Math.max(0, user.getPurchasedAiCreditsBalance());
            user.setPurchasedAiCreditsBalance(currentBalance + pack.credits());
            userRepository.save(user);
            finishAttempt(user.getId(), object, pack.name());
            afterCreditPackCreditsIncremented.run();
            usageLimitService.invalidateUsageCache(user.getId());
            trackCreditPackCompleted(user, sessionId, pack, "checkout.session.completed");
            log.info("Stripe AI credit pack applied. userId={}, sessionId={}, packId={}, credits={}, newBalance={}", user.getId(), sessionId, pack.name(), pack.credits(), user.getPurchasedAiCreditsBalance());
        }, () -> log.warn("Stripe AI credit pack checkout could not be mapped to user. sessionId={}, userId={}", sessionId, userId));
    }

    void handleChargeRefunded(JsonNode charge) {
        String paymentIntentId = textField(charge, "payment_intent");
        String chargeId = textField(charge, "id");
        String customerId = textField(charge, "customer");
        Optional<AiCreditPurchase> purchase = findPurchaseForChargeEvent(paymentIntentId, chargeId);
        if (purchase.isEmpty()) {
            log.warn("Stripe refund ignored because no credit-pack purchase matched. chargeId={}, paymentIntentId={}", chargeId, paymentIntentId);
            return;
        }
        AiCreditPurchase creditPurchase = purchase.get();
        if (!purchaseCustomerMatches(creditPurchase, customerId)) {
            log.warn("Stripe refund ignored due to customer mismatch. purchaseId={}, chargeId={}", creditPurchase.getId(), chargeId);
            return;
        }
        attachChargeId(creditPurchase, chargeId);
        int refundedAmount = Math.max(0, (int) charge.path("amount_refunded").asLong(0));
        creditPurchase.setRefundedAmountCents(Math.max(nonNull(creditPurchase.getRefundedAmountCents()), refundedAmount));
        if (creditPurchase.getRefundedAmountCents() >= nonNull(creditPurchase.getAmountCents())) {
            applyReasonAwareReversal(creditPurchase, nonNull(creditPurchase.getCreditsPurchased()), nonNull(creditPurchase.getDisputeReversalCredits()), nonNull(creditPurchase.getDisputeRestoredCredits()), AiCreditPurchaseStatus.REFUNDED, "full_refund");
            creditPurchase.setRefundedAt(LocalDateTime.now());
        } else if (creditPurchase.getRefundedAmountCents() > 0 && creditPurchase.getStatus() == AiCreditPurchaseStatus.COMPLETED) {
            creditPurchase.setStatus(AiCreditPurchaseStatus.PARTIALLY_REFUNDED);
            creditPurchase.setRefundedAt(LocalDateTime.now());
            log.warn("Stripe partial refund recorded for manual credit reconciliation. purchaseId={}, refundedAmountCents={}", creditPurchase.getId(), creditPurchase.getRefundedAmountCents());
        }
        aiCreditPurchaseRepository.save(creditPurchase);
    }

    private record DisputeCharge(String id, String intent, String customer) {}

    private DisputeCharge resolveDisputeCharge(JsonNode dispute) {
        JsonNode charge = dispute.path("charge");
        String id = textField(dispute, "charge");
        String intent = textField(charge, "payment_intent");
        String customer = textField(charge, "customer");
        if (!StringUtils.hasText(id) || !StringUtils.hasText(textField(dispute, "status"))) {
            throw new StripeReconciliationException("Dispute charge or status unavailable", null);
        }
        // A signed expanded charge already supplies the relationship. A bare charge ID does not.
        if (StringUtils.hasText(intent) && StringUtils.hasText(customer) && charge.path("paid").asBoolean(true)) {
            return new DisputeCharge(id, intent, customer);
        }
        requireSecretKey();
        Charge resolved;
        try {
            resolved = stripeApiClient.retrieveCharge(id,
                    RequestOptions.builder().setApiKey(stripeProperties.getSecretKey()).build());
        } catch (StripeException ex) {
            throw new StripeReconciliationException("Dispute charge lookup failed", ex);
        }
        if (resolved == null || !id.equals(resolved.getId()) || !Boolean.TRUE.equals(resolved.getPaid())
                || !StringUtils.hasText(resolved.getPaymentIntent()) || !StringUtils.hasText(resolved.getCustomer())) {
            throw new StripeReconciliationException("Dispute charge ownership unresolved", null);
        }
        return new DisputeCharge(id, resolved.getPaymentIntent(), resolved.getCustomer());
    }

    private boolean conflicts(JsonNode source, String field, String expected) {
        return source.hasNonNull(field) && !expected.equals(textField(source, field));
    }

    private void handleChargeDispute(JsonNode dispute, DisputeCharge charge) {
        JsonNode expanded = dispute.path("charge");
        if (conflicts(dispute, "payment_intent", charge.intent()) || conflicts(dispute, "customer", charge.customer())
                || conflicts(expanded, "payment_intent", charge.intent()) || conflicts(expanded, "customer", charge.customer())) {
            log.warn("Stripe dispute rejected due to conflicting charge evidence.");
            return;
        }
        var purchase = aiCreditPurchaseRepository.findByStripePaymentIntentIdForUpdate(charge.intent());
        if (purchase.isEmpty()) {
            // Stripe may deliver a dispute before the corresponding pack completion.
            userRepository.findByStripeCustomerIdForUpdate(charge.customer()).ifPresent(owner -> {
                Slot slot = currentSlot(owner.getId());
                if ((slot != null && slot.pending() && !slot.subscription())
                        || aiCreditPurchaseRepository.findByStripePaymentIntentId(charge.intent()).isPresent()) {
                    throw new StripeReconciliationException("Awaiting credit purchase reconciliation", null);
                }
            });
            return;
        }
        AiCreditPurchase creditPurchase = purchase.get();
        if (!charge.customer().equals(creditPurchase.getStripeCustomerId())
                || (StringUtils.hasText(creditPurchase.getStripeChargeId())
                    && !charge.id().equals(creditPurchase.getStripeChargeId()))) {
            log.warn("Stripe dispute rejected due to purchase mismatch. purchaseId={}", creditPurchase.getId());
            return;
        }
        String disputeStatus = dispute.path("status").asText("");
        String previous = creditPurchase.getDisputeStatus();
        // Distinct event IDs can describe the same transition, including a late creation after closure.
        if ("won".equals(previous) || "lost".equals(previous) || disputeStatus.equals(previous)) {
            return;
        }
        attachChargeId(creditPurchase, charge.id());
        creditPurchase.setDisputeStatus(disputeStatus);
        creditPurchase.setDisputedAt(LocalDateTime.now());
        if ("won".equals(disputeStatus)) {
            restoreDisputeReversal(creditPurchase);
        } else if ("lost".equals(disputeStatus)) {
            applyReasonAwareReversal(creditPurchase, nonNull(creditPurchase.getRefundReversalCredits()), nonNull(creditPurchase.getCreditsPurchased()), nonNull(creditPurchase.getDisputeRestoredCredits()), AiCreditPurchaseStatus.DISPUTE_LOST, "dispute_lost");
        } else {
            applyReasonAwareReversal(creditPurchase, nonNull(creditPurchase.getRefundReversalCredits()), nonNull(creditPurchase.getCreditsPurchased()), nonNull(creditPurchase.getDisputeRestoredCredits()), AiCreditPurchaseStatus.DISPUTED, "dispute_created");
        }
        aiCreditPurchaseRepository.save(creditPurchase);
    }

    private Optional<AiCreditPurchase> findPurchaseForChargeEvent(String paymentIntentId, String chargeId) {
        if (StringUtils.hasText(paymentIntentId)) {
            Optional<AiCreditPurchase> byPaymentIntent = aiCreditPurchaseRepository.findByStripePaymentIntentIdForUpdate(paymentIntentId);
            if (byPaymentIntent.isPresent()) {
                return byPaymentIntent;
            }
        }
        if (StringUtils.hasText(chargeId)) {
            return aiCreditPurchaseRepository.findByStripeChargeIdForUpdate(chargeId);
        }
        return Optional.empty();
    }

    private boolean purchaseCustomerMatches(AiCreditPurchase purchase, String customerId) {
        return !StringUtils.hasText(purchase.getStripeCustomerId())
                || (StringUtils.hasText(customerId) && customerId.equals(purchase.getStripeCustomerId()));
    }

    private void attachChargeId(AiCreditPurchase purchase, String chargeId) {
        if (StringUtils.hasText(chargeId) && !StringUtils.hasText(purchase.getStripeChargeId())) {
            purchase.setStripeChargeId(chargeId);
        }
    }

    private void applyReasonAwareReversal(AiCreditPurchase purchase, int refundReversalCredits, int disputeReversalCredits, int disputeRestoredCredits, AiCreditPurchaseStatus status, String reason) {
        int previousEconomicReversal = economicReversalCredits(purchase);
        purchase.setRefundReversalCredits(Math.max(0, refundReversalCredits));
        purchase.setDisputeReversalCredits(Math.max(0, disputeReversalCredits));
        purchase.setDisputeRestoredCredits(Math.min(Math.max(0, disputeRestoredCredits), nonNull(purchase.getDisputeReversalCredits())));
        int newEconomicReversal = economicReversalCredits(purchase);
        int delta = newEconomicReversal - previousEconomicReversal;
        purchase.setStatus(status);
        if (delta == 0) {
            purchase.setReversedCredits(newEconomicReversal);
            return;
        }
        userRepository.findByIdForUpdate(purchase.getUserId()).ifPresent(user -> {
            int currentBalance = user.getPurchasedAiCreditsBalance() == null ? 0 : user.getPurchasedAiCreditsBalance();
            user.setPurchasedAiCreditsBalance(currentBalance - delta);
            userRepository.save(user);
            usageLimitService.invalidateUsageCache(user.getId());
        });
        purchase.setReversedCredits(newEconomicReversal);
        purchase.setReversedAt(LocalDateTime.now());
        log.warn("Stripe credit-pack reversal applied. purchaseId={}, credits={}, reason={}", purchase.getId(), delta, reason);
    }

    private void restoreDisputeReversal(AiCreditPurchase purchase) {
        int previousEconomicReversal = economicReversalCredits(purchase);
        purchase.setDisputeRestoredCredits(nonNull(purchase.getDisputeReversalCredits()));
        int newEconomicReversal = economicReversalCredits(purchase);
        int restored = previousEconomicReversal - newEconomicReversal;
        purchase.setStatus(nonNull(purchase.getRefundReversalCredits()) > 0 ? AiCreditPurchaseStatus.REFUNDED : AiCreditPurchaseStatus.DISPUTE_WON);
        purchase.setReversedCredits(newEconomicReversal);
        if (restored <= 0) {
            return;
        }
        userRepository.findByIdForUpdate(purchase.getUserId()).ifPresent(user -> {
            int currentBalance = user.getPurchasedAiCreditsBalance() == null ? 0 : user.getPurchasedAiCreditsBalance();
            user.setPurchasedAiCreditsBalance(currentBalance + restored);
            userRepository.save(user);
            usageLimitService.invalidateUsageCache(user.getId());
        });
        purchase.setReversedAt(LocalDateTime.now());
        log.info("Stripe dispute won; dispute-reversed purchased credits restored. purchaseId={}, credits={}", purchase.getId(), restored);
    }

    private int economicReversalCredits(AiCreditPurchase purchase) {
        return Math.max(nonNull(purchase.getRefundReversalCredits()), activeDisputeReversal(purchase));
    }

    private int activeDisputeReversal(AiCreditPurchase purchase) {
        return Math.max(0, nonNull(purchase.getDisputeReversalCredits()) - nonNull(purchase.getDisputeRestoredCredits()));
    }

    private int nonNull(Integer value) {
        return value == null ? 0 : value;
    }

    private boolean isValidCreditPackCheckout(JsonNode object, AiCreditPack pack) {
        return "payment".equals(object.path("mode").asText(""))
                && "paid".equals(object.path("payment_status").asText(""))
                && pack.currency().equalsIgnoreCase(object.path("currency").asText(""))
                && object.path("amount_total").asLong(-1) == pack.amountCents();
    }

    void handleSubscriptionUpdated(JsonNode object, Subscription currentSubscription) {
        reconcileLifecycle(object, textField(object, "id"), currentSubscription, false);
    }

    void handleSubscriptionDeleted(JsonNode object, Subscription currentSubscription) {
        reconcileLifecycle(object, textField(object, "id"), currentSubscription, true);
    }

    private void reconcileLifecycle(JsonNode object, String subscriptionId, Subscription current, boolean deleted) {
        String customer = textField(object, "customer");
        lockSubscriptionOwner(customer, subscriptionId, current, false).ifPresent(user -> {
            if (current != null) {
                applySubscriptionStatus(user, current);
                if (hasStripeEntitlement(user.getSubscriptionStatus()) && configuredProPrice(current).isEmpty()) {
                    user.setPlan(PlanType.FREE);
                }
            } else {
                var status = deleted ? SubscriptionStatus.CANCELED
                        : mapSubscriptionStatus(textField(object, "status"), false);
                user.setSubscriptionStatus(status);
                if (!hasStripeEntitlement(status)) {
                    user.setPlan(PlanType.FREE);
                }
                applySubscriptionCancellationMetadata(user, object);
            }
            usageLimitService.invalidateUsageCache(user.getId());
        });
    }

    void handleInvoicePaymentSucceeded(JsonNode invoice, Subscription current) {
        String subscriptionId = subscriptionIdFromInvoice(invoice);
        if (current == null || !"active".equals(current.getStatus())
                || !isPaidInvoice(invoice)) {
            return;
        }
        var price = configuredProPrice(current);
        var period = subscriptionPeriod(current);
        if (price.isEmpty() || period.isEmpty()
                || !hasPaidSubscriptionLine(invoice, subscriptionId, price.get(), period.get())) {
            return;
        }
        lockSubscriptionOwner(textField(invoice, "customer"), subscriptionId, current, true).ifPresent(user -> {
            var previousEnd = user.getCurrentPeriodEnd();
            var latestInvoice = current.getLatestInvoice();
            if (previousEnd != null && epochToLocalDateTime(period.get().end()).isBefore(previousEnd)
                    && StringUtils.hasText(latestInvoice) && !latestInvoice.equals(textField(invoice, "id"))) {
                return;
            }
            if (applyPaidSubscription(user, current)) {
                usageLimitService.invalidateUsageCache(user.getId());
            }
        });
    }

    void handleInvoicePaymentFailed(JsonNode invoice, Subscription current) {
        String subscriptionId = subscriptionIdFromInvoice(invoice);
        lockSubscriptionOwner(textField(invoice, "customer"), subscriptionId, current, false).ifPresent(user -> {
            if (current == null) {
                user.setSubscriptionStatus(SubscriptionStatus.PAST_DUE);
            } else {
                applySubscriptionStatus(user, current);
            }
            // A failed payment can preserve only the previously verified paid access window.
            usageLimitService.invalidateUsageCache(user.getId());
        });
    }

    private void reconcileDelayedPaidCoverage(StripeWebhookCommand command, Subscription captured) {
        var paid = command.invoice();
        var subscriptionId = subscriptionIdFromInvoice(paid);
        var customer = textField(paid, "customer");
        var paidInvoiceId = textField(paid, "id");
        if (!StringUtils.hasText(paidInvoiceId) || !isPaidInvoice(paid)) {
            return;
        }
        lockSubscriptionOwner(customer, subscriptionId, captured, false).ifPresent(user -> {
            if (user.getCurrentPeriodEnd() == null || !hasStripeEntitlement(user.getSubscriptionStatus())) {
                return;
            }
            // Recheck under the owner lock, independently of the event watermark.
            var current = retrieveCurrentSubscriptionForSensitiveEvent(command, true);
            if (current == null || !subscriptionId.equals(current.getId()) || !customer.equals(current.getCustomer())
                    || !("active".equals(current.getStatus()) || "past_due".equals(current.getStatus()))) {
                return;
            }
            var price = configuredProPrice(current);
            var currentPeriod = subscriptionPeriod(current);
            var renewalId = current.getLatestInvoice();
            if (price.isEmpty() || currentPeriod.isEmpty() || !StringUtils.hasText(renewalId)) {
                return;
            }
            var paidPeriod = uniqueInvoicePeriod(paid, subscriptionId, price.get());
            if (paidPeriod.isEmpty()) {
                return;
            }
            var paidThrough = epochToLocalDateTime(paidPeriod.get().end());
            if (!paidThrough.isBefore(user.getCurrentPeriodEnd())) {
                return;
            }

            boolean verified = "active".equals(current.getStatus())
                    ? renewalId.equals(paidInvoiceId) && currentPeriod.get().equals(paidPeriod.get())
                    : !renewalId.equals(paidInvoiceId) && isAdjacentToUnpaidRenewal(
                            renewalId, customer, subscriptionId, price.get(), paidPeriod.get(), currentPeriod.get());
            if (!verified) {
                return;
            }
            // Only the paid invoice establishes the boundary. Do not change the
            // allowance anchor, plan, cancellation metadata, or lifecycle watermark.
            user.setCurrentPeriodEnd(paidThrough);
            usageLimitService.invalidateUsageCache(user.getId());
        });
    }

    private boolean isAdjacentToUnpaidRenewal(String renewalId, String customer, String subscriptionId,
                                               String price, Period paidPeriod, Period currentPeriod) {
        JsonNode renewal;
        try {
            var invoice = stripeApiClient.retrieveInvoice(renewalId);
            if (invoice == null) {
                throw new StripeReconciliationException("Stripe renewal invoice lookup returned no result", null);
            }
            renewal = stripeInvoiceJson(invoice);
        } catch (StripeException | IOException ex) {
            throw new StripeReconciliationException("Stripe renewal invoice lookup failed", ex);
        }
        if (!renewalId.equals(textField(renewal, "id")) || !customer.equals(textField(renewal, "customer"))
                || !subscriptionId.equals(subscriptionIdFromInvoice(renewal))
                || !"open".equals(textField(renewal, "status")) || renewal.path("paid").asBoolean(false)
                || !"subscription_cycle".equals(textField(renewal, "billing_reason"))) {
            return false;
        }

        // The authoritative unpaid renewal authenticates adjacency, never paid time.
        return uniqueInvoicePeriod(renewal, subscriptionId, price)
                .filter(unpaid -> paidPeriod.end() == unpaid.start())
                .filter(unpaid -> currentPeriod.equals(unpaid) || currentPeriod.equals(paidPeriod))
                .isPresent();
    }

    private JsonNode stripeInvoiceJson(Invoice invoice) throws IOException {
        // The SDK model also contains transport metadata. Preserve Stripe's field names
        // and fields from newer invoice shapes by reading its wire JSON when available.
        var raw = invoice.getRawJsonObject();
        return objectMapper.readTree(raw == null ? invoice.toJson() : raw.toString());
    }

    private boolean isPaidInvoice(JsonNode invoice) {
        return "paid".equals(textField(invoice, "status")) || invoice.path("paid").asBoolean(false);
    }

    private boolean hasPaidSubscriptionLine(JsonNode invoice, String subscriptionId, String price, Period period) {
        return StringUtils.hasText(subscriptionId)
                && matchingInvoicePeriods(invoice, subscriptionId, price).contains(period);
    }

    private Optional<Period> uniqueInvoicePeriod(JsonNode invoice, String subscriptionId, String price) {
        if (invoice.path("lines").path("has_more").asBoolean(false)) {
            return Optional.empty();
        }
        var periods = matchingInvoicePeriods(invoice, subscriptionId, price);
        return periods.size() == 1 ? Optional.of(periods.iterator().next()) : Optional.empty();
    }

    private java.util.Set<Period> matchingInvoicePeriods(JsonNode invoice, String subscriptionId, String price) {
        var periods = new java.util.HashSet<Period>();
        for (JsonNode line : invoice.path("lines").path("data")) {
            JsonNode details = line.path("parent").path("subscription_item_details");
            if ((!details.isObject() && !"subscription".equals(line.path("type").asText()))
                    || line.path("proration").asBoolean(false) || details.path("proration").asBoolean(false)) {
                continue;
            }
            String lineSubscription = textField(line, "subscription");
            if (lineSubscription == null) {
                lineSubscription = textField(details, "subscription");
            }
            String linePrice = textField(line, "price");
            if (linePrice == null) {
                linePrice = textField(line.path("pricing").path("price_details"), "price");
            }
            long start = line.path("period").path("start").asLong();
            long end = line.path("period").path("end").asLong();
            if ((lineSubscription == null || subscriptionId.equals(lineSubscription)) && price.equals(linePrice)
                    && isValidPeriod(start, end)) {
                periods.add(new Period(start, end));
            }
        }
        return periods;
    }

    private Optional<User> lockSubscriptionOwner(String customer, String subscriptionId, Subscription current, boolean allowUnbound) {
        if (!StringUtils.hasText(customer) || !StringUtils.hasText(subscriptionId)
                || (current != null && (!subscriptionId.equals(current.getId()) || !customer.equals(current.getCustomer())))) {
            return Optional.empty();
        }
        return userRepository.findByStripeCustomerIdForUpdate(customer)
                .filter(user -> customer.equals(user.getStripeCustomerId()))
                .filter(user -> subscriptionId.equals(user.getStripeSubscriptionId())
                        || (allowUnbound && !StringUtils.hasText(user.getStripeSubscriptionId()) && !featureAccessService.isPro(user)));
    }

    private boolean isDifferentBoundSubscription(User user, String subscriptionId) {
        return StringUtils.hasText(user.getStripeSubscriptionId()) && !user.getStripeSubscriptionId().equals(subscriptionId);
    }

    private Optional<Period> subscriptionPeriod(Subscription subscription) {
        // Stripe SDK 28 supplies the period on the subscription. Also accept item-level periods
        // when returned by the provider, using the configured Pro item rather than an arbitrary add-on.
        long start = firstPositiveNullable(subscription.getCurrentPeriodStart(), 0);
        long end = firstPositiveNullable(subscription.getCurrentPeriodEnd(), 0);
        if (!isValidPeriod(start, end) && subscription.getRawJsonObject() != null) {
            JsonNode raw;
            try {
                raw = objectMapper.readTree(subscription.getRawJsonObject().toString());
            } catch (IOException ex) {
                throw new StripeReconciliationException("Unable to parse Stripe subscription period", ex);
            }
            String price = configuredProPrice(subscription).orElse(null);
            for (JsonNode item : raw.path("items").path("data")) {
                if (price != null && price.equals(textField(item, "price"))) {
                    start = item.path("current_period_start").asLong();
                    end = item.path("current_period_end").asLong();
                    break;
                }
            }
        }
        return isValidPeriod(start, end) ? Optional.of(new Period(start, end)) : Optional.empty();
    }

    private boolean applyPaidSubscription(User user, Subscription subscription) {
        var period = subscriptionPeriod(subscription);
        if (period.isEmpty()) {
            return false;
        }
        var providerStart = epochToLocalDateTime(period.get().start());
        var verifiedPaidEnd = epochToLocalDateTime(period.get().end());
        var existingAnchor = user.getCurrentPeriodStart();
        var previousPaidEnd = user.getCurrentPeriodEnd();
        var previousCutoff = user.getStripeCancelAt();
        if (previousCutoff != null && previousPaidEnd != null && previousCutoff.isBefore(previousPaidEnd)) {
            previousPaidEnd = previousCutoff;
        }
        // Keep the first verified start as the allowance anchor while coverage remains continuous.
        // A provider correction can change the paid-through date without moving that anchor.
        boolean continuous = existingAnchor != null && previousPaidEnd != null && previousPaidEnd.isAfter(existingAnchor)
                && !providerStart.isAfter(previousPaidEnd) && verifiedPaidEnd.isAfter(existingAnchor);
        user.setCurrentPeriodStart(continuous ? existingAnchor : providerStart);
        user.setCurrentPeriodEnd(verifiedPaidEnd);
        user.setStripeSubscriptionId(subscription.getId());
        user.setPlan(PlanType.PRO);
        applySubscriptionStatus(user, subscription);
        return true;
    }

    private void applySubscriptionStatus(User user, Subscription subscription) {
        var status = mapSubscriptionStatus(subscription.getStatus(), Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()));
        user.setSubscriptionStatus(status);
        if (!hasStripeEntitlement(status)) {
            user.setPlan(PlanType.FREE);
        }
        user.setStripeCancelAtPeriodEnd(Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()));
        user.setStripeCancelAt(epochToLocalDateTime(subscription.getCancelAt() == null ? 0 : subscription.getCancelAt()));
        user.setStripeCanceledAt(epochToLocalDateTime(subscription.getCanceledAt() == null ? 0 : subscription.getCanceledAt()));
    }

    private void applySubscriptionCancellationMetadata(User user, JsonNode subscription) {
        user.setStripeCancelAtPeriodEnd(subscription.path("cancel_at_period_end").asBoolean(false));
        user.setStripeCancelAt(epochToLocalDateTime(subscription.path("cancel_at").asLong(0)));
        user.setStripeCanceledAt(epochToLocalDateTime(subscription.path("canceled_at").asLong(0)));
    }

    private JsonNode invoiceFromPaymentEvent(JsonNode object) {
        JsonNode invoice = object.path("invoice");
        if (!invoice.isMissingNode() && !invoice.isNull()) {
            return invoice;
        }
        return object;
    }

    private String subscriptionIdFromInvoice(JsonNode invoice) {
        String subscription = textField(invoice, "subscription");
        if (StringUtils.hasText(subscription)) {
            return subscription;
        }
        return textField(invoice.path("parent").path("subscription_details"), "subscription");
    }

    private String subscriptionIdFromValue(JsonNode subscription) {
        if (subscription.isObject()) {
            return textField(subscription, "id");
        }
        return subscription.asText(null);
    }

    private String textField(JsonNode object, String fieldName) {
        JsonNode value = object.path(fieldName);
        if (value.isTextual()) {
            return value.asText(null);
        }
        if (value.isObject()) {
            return value.path("id").asText(null);
        }
        return null;
    }

    private long firstPositive(long... values) {
        for (long value : values) {
            if (value > 0) {
                return value;
            }
        }
        return 0;
    }

    private long firstPositiveNullable(Long value, long fallback) {
        return value != null && value > 0 ? value : fallback;
    }

    private boolean isValidPeriod(long start, long end) {
        return start > 0 && end > start;
    }

    private LocalDateTime epochToLocalDateTime(long epochSeconds) {
        return epochSeconds > 0 ? LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC) : null;
    }

    private LocalDateTime stripeEventCreated(JsonNode root) {
        return epochToLocalDateTime(root.path("created").asLong(0));
    }

    private SubscriptionStatus mapSubscriptionStatus(String stripeStatus, boolean cancelAtPeriodEnd) {
        String normalizedStatus = stripeStatus == null ? "" : stripeStatus;
        if (cancelAtPeriodEnd && ("active".equals(normalizedStatus) || "trialing".equals(normalizedStatus))) {
            return "trialing".equals(normalizedStatus) ? SubscriptionStatus.TRIALING : SubscriptionStatus.ACTIVE;
        }
        return switch (normalizedStatus) {
            case "active" -> SubscriptionStatus.ACTIVE;
            case "trialing" -> SubscriptionStatus.TRIALING;
            case "past_due" -> SubscriptionStatus.PAST_DUE;
            case "canceled", "unpaid", "incomplete_expired" -> SubscriptionStatus.CANCELED;
            default -> SubscriptionStatus.NONE;
        };
    }

    private boolean hasStripeEntitlement(SubscriptionStatus status) {
        return status == SubscriptionStatus.ACTIVE || status == SubscriptionStatus.TRIALING || status == SubscriptionStatus.PAST_DUE;
    }

    private String metadataKeys(JsonNode metadata) {
        if (metadata == null || !metadata.isObject()) {
            return "[]";
        }
        StringBuilder keys = new StringBuilder("[");
        metadata.fieldNames().forEachRemaining(field -> {
            if (keys.length() > 1) {
                keys.append(", ");
            }
            keys.append(field);
        });
        keys.append("]");
        return keys.toString();
    }


    private record Period(long start, long end) {
    }


    private record StripeWebhookCommand(String eventId, String type, JsonNode object, JsonNode invoice, Subscription currentSubscription) {
        private StripeWebhookCommand withCurrentSubscription(Subscription subscription) {
            return new StripeWebhookCommand(eventId, type, object, invoice, subscription);
        }
    }

    private void requireCheckoutConfig() {
        requireSecretKey();
        if (!StringUtils.hasText(stripeProperties.getProPriceId())) {
            throw new StripeNotConfiguredException();
        }
    }

    private String checkoutPriceId(String billingCycle) {
        requireSecretKey();
        String normalized = normalizeBillingCycle(billingCycle);
        String priceId = "yearly".equals(normalized) ? stripeProperties.getProYearlyPriceId() : stripeProperties.getProPriceId();
        if (!StringUtils.hasText(priceId)) {
            throw new StripeNotConfiguredException();
        }
        return priceId;
    }

    private String normalizeBillingCycle(String billingCycle) {
        return "yearly".equalsIgnoreCase(billingCycle) ? "yearly" : "monthly";
    }

    private void requireSecretKey() {
        if (!StringUtils.hasText(stripeProperties.getSecretKey())) {
            throw new StripeNotConfiguredException();
        }
    }

    @java.lang.SuppressWarnings("all")
    private static class StripeReconciliationException extends RuntimeException {
        StripeReconciliationException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @java.lang.SuppressWarnings("all")
    private void trackSubscriptionCheckoutStarted(User user, String sessionId, String billingCycle) {
        String metadata = lifecycleMetadata(Map.of("billingCycle", billingCycle, "source", "STRIPE", "checkoutType", "SUBSCRIPTION"));
        featureUsageService.trackAuthoritative(user, FeatureKey.TRADING_DNA, FeatureUsageAction.UPGRADE_CTA_CLICKED,
                FeatureUsageEventType.USER_ACTION, "STRIPE_CHECKOUT_SESSION", sessionId, "stripe", metadata);
        featureUsageService.trackAuthoritative(user, FeatureKey.PLAYBOOK, FeatureUsageAction.CHECKOUT_STARTED,
                FeatureUsageEventType.USER_ACTION, "STRIPE_CHECKOUT_SESSION", sessionId, "stripe", metadata);
    }

    private void trackSubscriptionCompletedAndActivated(User user, String sessionId, Subscription subscription) {
        Map<String, String> metadata = Map.of("billingCycle", billingCycleForSubscription(subscription), "source", "STRIPE", "stripeEventType", "checkout.session.completed");
        featureUsageService.trackAuthoritative(user, FeatureKey.PLAYBOOK, FeatureUsageAction.CHECKOUT_COMPLETED,
                FeatureUsageEventType.USER_ACTION, "STRIPE_CHECKOUT_SESSION", sessionId, "stripe", lifecycleMetadata(metadata));
        featureUsageService.trackAuthoritative(user, FeatureKey.PLAYBOOK, FeatureUsageAction.SUBSCRIPTION_ACTIVATED,
                FeatureUsageEventType.USER_ACTION, "STRIPE_SUBSCRIPTION", subscription.getId(), "stripe", lifecycleMetadata(metadata));
    }

    private void trackCreditPackCheckoutSelected(User user, String sessionId, AiCreditPack pack) {
        String metadata = lifecycleMetadata(Map.of("credits", pack.credits(), "source", "STRIPE", "checkoutType", "AI_CREDIT_PACK"));
        featureUsageService.trackAuthoritative(user, FeatureKey.DAILY_COACH, FeatureUsageAction.BUY_CREDITS_CTA_CLICKED,
                FeatureUsageEventType.USER_ACTION, "STRIPE_CHECKOUT_SESSION", sessionId, "stripe", metadata);
        featureUsageService.trackAuthoritative(user, FeatureKey.DAILY_COACH, FeatureUsageAction.CREDIT_PACK_SELECTED,
                FeatureUsageEventType.CREDIT_PURCHASE, "STRIPE_CHECKOUT_SESSION", sessionId, "stripe", metadata);
    }

    private void trackCreditPackCompleted(User user, String sessionId, AiCreditPack pack, String stripeEventType) {
        featureUsageService.trackAuthoritative(user, FeatureKey.DAILY_COACH, FeatureUsageAction.CHECKOUT_COMPLETED,
                FeatureUsageEventType.CREDIT_PURCHASE, "STRIPE_CHECKOUT_SESSION", sessionId, "stripe",
                lifecycleMetadata(Map.of("credits", pack.credits(), "source", "STRIPE", "stripeEventType", stripeEventType)));
    }

    private String billingCycleForSubscription(Subscription subscription) {
        return hasPrice(subscription, stripeProperties.getProYearlyPriceId()) ? "YEARLY" : "MONTHLY";
    }

    private boolean hasPrice(Subscription subscription, String priceId) {
        return StringUtils.hasText(priceId) && subscription.getItems() != null && subscription.getItems().getData() != null
                && subscription.getItems().getData().stream().map(com.stripe.model.SubscriptionItem::getPrice)
                .filter(java.util.Objects::nonNull).anyMatch(price -> priceId.equals(price.getId()));
    }

    private String lifecycleMetadata(Map<String, ?> metadata) {
        try {
            return objectMapper.writeValueAsString(metadata);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException("Unable to serialize Stripe lifecycle telemetry", ex);
        }
    }

    public StripeBillingService(final StripeProperties stripeProperties, final UserRepository userRepository, final ObjectMapper objectMapper, final StripeApiClient stripeApiClient, final Environment environment, final TransactionTemplate transactionTemplate, final ObservabilityService observabilityService, final ProcessedStripeEventRepository processedStripeEventRepository, final StripeSubscriptionStateRepository stripeSubscriptionStateRepository, final StripeCheckoutAttemptRepository stripeCheckoutAttemptRepository, final AiCreditPurchaseRepository aiCreditPurchaseRepository, final UsageLimitService usageLimitService, final SeoAnalyticsService seoAnalyticsService, final FeatureUsageService featureUsageService, final FeatureAccessService featureAccessService) {
        this.stripeProperties = stripeProperties;
        this.userRepository = userRepository;
        this.objectMapper = objectMapper;
        this.stripeApiClient = stripeApiClient;
        this.environment = environment;
        this.transactionTemplate = transactionTemplate;
        this.observabilityService = observabilityService;
        this.processedStripeEventRepository = processedStripeEventRepository;
        this.stripeSubscriptionStateRepository = stripeSubscriptionStateRepository;
        this.stripeCheckoutAttemptRepository = stripeCheckoutAttemptRepository;
        this.aiCreditPurchaseRepository = aiCreditPurchaseRepository;
        this.usageLimitService = usageLimitService;
        this.featureAccessService = featureAccessService;
        this.seoAnalyticsService = seoAnalyticsService;
        this.featureUsageService = featureUsageService;
    }
}
