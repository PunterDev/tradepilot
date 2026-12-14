package com.tradepilot;

import com.tradepilot.billing.PlanType;
import com.tradepilot.billing.SubscriptionStatus;
import com.tradepilot.entity.User;
import com.tradepilot.repository.UserRepository;
import com.tradepilot.security.JwtService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "app.dev-tools-enabled=false",
        "app.dev-auth.enabled=false"
})
class DevToolsDisabledTests {
    @Autowired MockMvc mockMvc;
    @Autowired UserRepository userRepository;
    @Autowired JwtService jwtService;
    @Autowired JdbcTemplate jdbcTemplate;

    @Test
    void devEndpointDisabledOutsideDevWhenPropertyFalse() throws Exception {
        User user = userRepository.save(User.builder()
                .name("disabled")
                .email("dev-disabled@example.com")
                .passwordHash("test-password-hash")
                .emailVerified(true)
                .plan(PlanType.FREE)
                .subscriptionStatus(SubscriptionStatus.NONE)
                .build());

        Map<String, List<Map<String, Object>>> before = persistedState();
        String token = jwtService.generateToken(user);

        for (String prefix : List.of("/api", "/api/v1")) {
            for (String path : List.of(
                    "/dev/seed-demo-data",
                    "/dev/clear-demo-data",
                    "/dev/demo-data/reseed",
                    "/dev/e2e/prepare?billingFixture=true",
                    "/dev/e2e/account-survival/prepare",
                    "/dev/mock-upgrade-pro",
                    "/dev/mock-downgrade-free",
                    "/dev/feature-usage/backfill"
            )) {
                MockHttpServletRequestBuilder request = post(prefix + path);
                mockMvc.perform(request.header("Authorization", "Bearer " + token))
                        .andExpect(status().isForbidden());
            }
            mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                            .delete(prefix + "/dev/trades/123/replay")
                            .header("Authorization", "Bearer " + token))
                    .andExpect(status().isForbidden());
        }

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/dev/token"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get("/api/v1/dev/token"))
                .andExpect(status().isUnauthorized());

        assertThat(persistedState()).isEqualTo(before);
        assertThat(userRepository.findById(user.getId())).isPresent();
        assertThat(userRepository.findById(user.getId()).orElseThrow().getPurchasedAiCreditsBalance()).isZero();
    }

    private Map<String, List<Map<String, Object>>> persistedState() {
        Map<String, List<Map<String, Object>>> state = new LinkedHashMap<>();
        for (String table : List.of("users", "auth_tokens", "ai_credit_usage", "ai_usage_events",
                "feature_usage_events", "stripe_subscription_states", "async_ai_credit_settlement")) {
            state.put(table, rowsIfPresent(table));
        }
        return state;
    }

    private List<Map<String, Object>> rowsIfPresent(String table) {
        Boolean exists = jdbcTemplate.queryForObject(
                "select exists (select 1 from information_schema.tables where lower(table_schema) = lower(current_schema()) and lower(table_name) = lower(?))",
                Boolean.class,
                table
        );
        return Boolean.TRUE.equals(exists)
                ? jdbcTemplate.queryForList("select * from " + table + " order by 1")
                : List.of();
    }

    @Test
    void requestIdHeaderIsEchoedOnApiResponses() throws Exception {
        mockMvc.perform(post("/api/auth/register")
                        .header("X-Request-Id", "test-request-id-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "name": "Request Id",
                                  "email": "request-id@example.com",
                                  "password": "password123"
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Request-Id", "test-request-id-123"));
    }
}
