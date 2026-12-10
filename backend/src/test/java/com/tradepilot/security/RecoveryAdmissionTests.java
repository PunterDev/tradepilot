package com.tradepilot.security;

import org.junit.jupiter.api.Test;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.RequestDispatcher;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static com.tradepilot.security.RecoveryAdmission.Phase.*;
import static org.assertj.core.api.Assertions.assertThat;

class RecoveryAdmissionTests {
    private final RecoveryAdmission admission = new RecoveryAdmission();

    @Test
    void holdDeniesBusinessEvenWithAuthenticationAndAllowsOnlyExactHealth() throws Exception {
        for (String path : new String[]{"/api/v1/admin/users", "/api/auth/login", "/api/brand-new",
                "/api/stripe/webhook", "/api/v1/stripe/webhook", "/actuator/health/details",
                "/actuator/health/", "/api/../actuator/health"}) {
            assertRoute(HOLD, "POST", path, false);
            assertRoute(HOLD, "GET", path, false);
        }
        assertRoute(HOLD, "GET", "/actuator/health", true);
        assertRoute(HOLD, "POST", "/actuator/health", false);
    }

    @Test
    void stripePhasePassesOnlyExactWebhookPostsToExistingVerification() throws Exception {
        assertRoute(STRIPE_ONLY, "POST", "/api/stripe/webhook", true);
        assertRoute(STRIPE_ONLY, "POST", "/api/v1/stripe/webhook", true);
        assertRoute(STRIPE_ONLY, "GET", "/api/stripe/webhook", false);
        assertRoute(STRIPE_ONLY, "POST", "/api/stripe/webhook/", false);
        assertRoute(STRIPE_ONLY, "POST", "/api/payments/new", false);
        assertThat(admission.recoveryAdmissionFilter(NORMAL).isEnabled()).isFalse();
    }

    @Test
    void holdDoesNotLetAnAllowlistedOriginAuthorizeAForwardIncludeOrAsyncTarget() throws Exception {
        for (var dispatch : new DispatcherType[]{DispatcherType.FORWARD, DispatcherType.INCLUDE, DispatcherType.ASYNC}) {
            var request = new MockHttpServletRequest("GET", "/actuator/health");
            request.setDispatcherType(dispatch);
            request.setServerName("tradepilot-l4py.onrender.com");
            request.setAttribute(RequestDispatcher.FORWARD_REQUEST_URI, "/api/v1/admin/users");
            request.setAttribute(RequestDispatcher.INCLUDE_REQUEST_URI, "/api/v1/admin/users");
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            admission.recoveryAdmissionFilter(HOLD).getFilter().doFilter(request, response, chain);
            assertThat(chain.getRequest()).as("dispatch %s must not invoke its target", dispatch).isNull();
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        }
    }

    @Test
    void errorDispatchPreservesWebhookFailureAndNeverCompletesAsSuccess() throws Exception {
        var failure = new MockHttpServletRequest("POST", "/api/v1/stripe/webhook");
        failure.setDispatcherType(DispatcherType.ERROR);
        failure.setAttribute(RequestDispatcher.ERROR_STATUS_CODE, 400);
        var failureResponse = new MockHttpServletResponse();
        var failureChain = new MockFilterChain();
        admission.recoveryAdmissionFilter(STRIPE_ONLY).getFilter().doFilter(failure, failureResponse, failureChain);
        assertThat(failureChain.getRequest()).isNull();
        assertThat(failureResponse.getStatus()).isEqualTo(400);

        var unknown = new MockHttpServletRequest("GET", "/actuator/health");
        unknown.setDispatcherType(DispatcherType.ERROR);
        var unknownResponse = new MockHttpServletResponse();
        var unknownChain = new MockFilterChain();
        admission.recoveryAdmissionFilter(HOLD).getFilter().doFilter(unknown, unknownResponse, unknownChain);
        assertThat(unknownChain.getRequest()).isNull();
        assertThat(unknownResponse.getStatus()).isEqualTo(503);
    }

    @Test
    void normalModeLeavesAllDispatcherTypesToTheApplication() throws Exception {
        for (var dispatch : DispatcherType.values()) {
            var request = new MockHttpServletRequest("GET", "/api/v1/admin/users");
            request.setDispatcherType(dispatch);
            var response = new MockHttpServletResponse();
            var chain = new MockFilterChain();
            admission.recoveryAdmissionFilter(NORMAL).getFilter().doFilter(request, response, chain);
            assertThat(chain.getRequest()).as("normal mode dispatch %s", dispatch).isNotNull();
        }
    }

    private void assertRoute(RecoveryAdmission.Phase phase, String method, String path, boolean passes)
            throws Exception {
        var request = new MockHttpServletRequest(method, path);
        request.setServerName("tradepilot-l4py.onrender.com");
        request.setUserPrincipal(() -> "synthetic-admin");
        request.addUserRole("ADMIN");
        var response = new MockHttpServletResponse();
        var chain = new MockFilterChain();
        admission.recoveryAdmissionFilter(phase).getFilter().doFilter(request, response, chain);
        assertThat(chain.getRequest() != null).isEqualTo(passes);
        if (!passes) {
            assertThat(response.getStatus()).isEqualTo(503);
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        }
    }
}
