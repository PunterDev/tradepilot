package com.tradepilot.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tradepilot.entity.User;
import java.time.Clock;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DnaThrottleTests {
    private static final String DNA = "/api/ai/trading-dna";
    private static final String GENERATE = DNA + "/generate";
    private final Clock clock = mock(Clock.class);
    private final RateLimitInterceptor interceptor = new RateLimitInterceptor(
            new InMemoryRateLimiter(clock), new SecurityErrorResponseWriter(new ObjectMapper().findAndRegisterModules()));

    DnaThrottleTests() {
        ReflectionTestUtils.setField(interceptor, "aiGenerationMax", 12);
        ReflectionTestUtils.setField(interceptor, "aiGenerationWindowSeconds", 300L);
    }

    private boolean allowed(long owner, String path, int account) throws Exception {
        var request = new MockHttpServletRequest(path.equals(DNA) ? "GET" : "POST", path);
        request.setParameter("accountId", Integer.toString(account));
        var response = new MockHttpServletResponse();
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(new UsernamePasswordAuthenticationToken(User.builder().id(owner).build(), null));
        SecurityContextHolder.setContext(context);
        try {
            boolean admitted = interceptor.preHandle(request, response, this);
            if (!admitted) {
                assertThat(response.getStatus()).isEqualTo(429);
                assertThat(response.getHeader("Retry-After")).isNotBlank();
                assertThat(response.getContentAsString()).contains("RATE_LIMIT_EXCEEDED");
            }
            return admitted;
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Test
    void normalizedGenerationHasItsOwnCustomerWindow() throws Exception {
        for (int i = 0; i < 12; i++) assertThat(allowed(1, GENERATE, i)).isTrue();
        assertThat(allowed(1, "/api/v1/ai/trading-dna/generate", 13)).isFalse();
        assertThat(allowed(2, GENERATE, 1)).isTrue();
        assertThat(allowed(1, "/api/coach/daily/generate", 1)).isTrue();
        for (int i = 0; i < 12; i++) assertThat(allowed(1, DNA, i)).isTrue();
        assertThat(allowed(1, DNA, 1)).isFalse();
        when(clock.millis()).thenReturn(299999L);
        assertThat(allowed(1, GENERATE, 1)).isFalse();
        when(clock.millis()).thenReturn(300000L);
        assertThat(allowed(1, GENERATE, 1)).isTrue();
        when(clock.millis()).thenReturn(300001L);
        assertThat(allowed(1, GENERATE, 1)).isTrue();
    }

    @Test
    void concurrentRequestsShareTheLastConfiguredSlot() throws Exception {
        ReflectionTestUtils.setField(interceptor, "aiGenerationMax", 3);
        assertThat(allowed(1, GENERATE, 1)).isTrue();
        assertThat(allowed(1, GENERATE, 2)).isTrue();
        var barrier = new CyclicBarrier(5);
        var pool = Executors.newFixedThreadPool(5);
        try {
            var results = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 5; i++) results.add(pool.submit(() -> {
                barrier.await();
                return allowed(1, GENERATE, 1);
            }));
            int count = 0;
            for (var result : results) if (result.get()) count++;
            assertThat(count).isOne();
        } finally {
            pool.shutdownNow();
        }
    }
}
