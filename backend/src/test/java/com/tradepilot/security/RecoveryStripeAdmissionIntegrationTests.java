package com.tradepilot.security;

import com.tradepilot.billing.ProcessedStripeEventRepository;
import com.tradepilot.billing.StripeApiClient;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"app.recovery.admission=STRIPE_ONLY", "app.stripe.webhook-secret=whsec_recovery_synthetic"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class RecoveryStripeAdmissionIntegrationTests {
    @Autowired MockMvc http;
    @Autowired ProcessedStripeEventRepository receipts;
    @MockitoBean StripeApiClient stripe;

    @Test
    void onlySignedStripePostsProceedToDurableIdempotentProcessing() throws Exception {
        String event = "evt_recovery_admission";
        long now = Instant.now().getEpochSecond();
        String payload = """
                {"id":"%s","object":"event","type":"test.recovery",
                "created":%d,"livemode":false,"data":{"object":{"id":"synthetic"}}}
                """.formatted(event, now);

        http.perform(post("/api/auth/login").header("Host", "tradepilot-l4py.onrender.com"))
                .andExpect(status().isServiceUnavailable());
        http.perform(get("/api/unknown-future-route")).andExpect(status().isServiceUnavailable());
        http.perform(post("/api/v1/stripe/webhook").contentType("application/json").content(payload)
                .header("Stripe-Signature", "invalid")).andExpect(status().isBadRequest());
        assertThat(receipts.existsByEventId(event)).isFalse();

        var mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("whsec_recovery_synthetic".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var signed = now + "." + payload;
        var signature = "t=" + now + ",v1=" + HexFormat.of().formatHex(mac.doFinal(signed.getBytes(StandardCharsets.UTF_8)));
        for (String route : new String[]{"/api/v1/stripe/webhook", "/api/stripe/webhook"}) {
            http.perform(post(route).contentType("application/json").content(payload)
                    .header("Stripe-Signature", signature)).andExpect(status().isOk());
        }
        assertThat(receipts.findAll()).filteredOn(receipt -> event.equals(receipt.getEventId())).hasSize(1);
        verifyNoInteractions(stripe);
    }
}
