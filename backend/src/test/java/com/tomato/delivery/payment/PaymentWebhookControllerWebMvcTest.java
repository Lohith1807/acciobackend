package com.tomato.delivery.payment;

import com.tomato.delivery.auth.JwtAuthenticationFilter;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.common.GlobalExceptionHandler;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.config.SecurityConfig;
import com.tomato.delivery.order.PaymentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(PaymentWebhookController.class)
@Import({SecurityConfig.class, JwtService.class, JwtAuthenticationFilter.class, RateLimitFilter.class, GlobalExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-at-least-32-bytes-long-for-hs256",
        "app.jwt.expiration-seconds=3600",
        "app.rate-limit.enabled=false"
})
class PaymentWebhookControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private PaymentWebhookService paymentWebhookService;

    @Test
    @DisplayName("Should pass exact raw body string and X-Signature header to PaymentWebhookService")
    void passesExactRawBody() throws Exception {
        UUID orderId = UUID.randomUUID();
        String rawJson = "{\"id\":\"evt_raw\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":100}}";
        String sigHeader = "t=1700000000,v1=abcdef";

        when(paymentWebhookService.processWebhook(eq(sigHeader), eq(rawJson)))
                .thenReturn(new PaymentWebhookService.WebhookResponse(
                        "processed", false, "evt_raw", orderId, PaymentStatus.SUCCEEDED
                ));

        mockMvc.perform(post("/api/payments/webhook")
                        .header("X-Signature", sigHeader)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(rawJson))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("processed"))
                .andExpect(jsonPath("$.duplicate").value(false));
    }
}
