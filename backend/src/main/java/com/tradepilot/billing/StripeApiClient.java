package com.tradepilot.billing;

import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.stripe.model.Subscription;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.tradepilot.entity.User;

public interface StripeApiClient {
    Charge retrieveCharge(String chargeId, RequestOptions options) throws StripeException;

    Customer retrieveCustomer(String customerId) throws StripeException;

    Subscription retrieveSubscription(String subscriptionId) throws StripeException;

    Session retrieveCheckoutSession(String sessionId) throws StripeException;

    void expireCheckoutSession(String sessionId) throws StripeException;

    Invoice retrieveInvoice(String invoiceId) throws StripeException;

    Customer createCustomer(User user) throws StripeException;

    Session createCheckoutSession(User user, String customerId, String proPriceId, String frontendUrl, long attemptId) throws StripeException;

    Session createCreditPackCheckoutSession(User user, String customerId, AiCreditPack pack, String frontendUrl, long attemptId) throws StripeException;

    String createPortalSession(String customerId, String frontendUrl) throws StripeException;
}
