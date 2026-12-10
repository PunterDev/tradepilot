package com.tradepilot.security;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

import java.util.EnumSet;

@Configuration(proxyBeanMethods = false)
class RecoveryAdmission {
    enum Phase { NORMAL, HOLD, STRIPE_ONLY }

    @Bean
    FilterRegistrationBean<Filter> recoveryAdmissionFilter(
            @Value("${app.recovery.admission:NORMAL}") Phase phase) {
        var registration = new FilterRegistrationBean<Filter>((request, response, chain) -> {
            var http = (HttpServletRequest) request;
            var result = (HttpServletResponse) response;
            if (phase == Phase.NORMAL) {
                chain.doFilter(request, response);
                return;
            }
            // Includes retain the original URI and cannot reliably change the outer response.
            // Only the initial request is eligible for an allowlisted route. A forwarded or
            // async target must not inherit the admission of its originating request.
            // Includes are stopped before the target executes; servlet include responses
            // cannot reliably change the outer response status.
            if (http.getDispatcherType() == DispatcherType.INCLUDE
                    || http.getDispatcherType() == DispatcherType.FORWARD
                    || http.getDispatcherType() == DispatcherType.ASYNC) {
                result.setHeader("Cache-Control", "no-store");
                result.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            // End error dispatch here. sendError would dispatch again, and an error target
            // may be configurable. Preserve an existing client/server failure (notably an
            // invalid Stripe signature); never turn an error dispatch into a success.
            if (http.getDispatcherType() == DispatcherType.ERROR) {
                if (!result.isCommitted()) {
                    Object status = http.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
                    int code = status instanceof Integer n && n >= 400 && n <= 599 ? n : result.getStatus();
                    result.resetBuffer();
                    result.setStatus(code >= 400 && code <= 599 ? code : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                    result.setHeader("Cache-Control", "no-store");
                }
                return;
            }
            if (http.getDispatcherType() != DispatcherType.REQUEST) {
                result.setHeader("Cache-Control", "no-store");
                result.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                return;
            }
            // Admission applies to the effective URI of the initial request only. A dispatch
            // target is never allowlisted during a recovery hold.
            String uri = http.getRequestURI();
            String context = http.getContextPath();
            String path = uri.startsWith(context + "/") ? uri.substring(context.length()) : "";
            boolean health = "GET".equals(http.getMethod()) && "/actuator/health".equals(path);
            boolean stripe = phase == Phase.STRIPE_ONLY && "POST".equals(http.getMethod())
                    && ("/api/stripe/webhook".equals(path) || "/api/v1/stripe/webhook".equals(path));
            if (health || stripe) {
                chain.doFilter(request, response);
                return;
            }
            result.setHeader("Cache-Control", "no-store");
            result.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        });
        registration.setEnabled(phase != Phase.NORMAL);
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        registration.setAsyncSupported(true);
        registration.setDispatcherTypes(EnumSet.allOf(DispatcherType.class));
        registration.addUrlPatterns("/*");
        return registration;
    }
}
