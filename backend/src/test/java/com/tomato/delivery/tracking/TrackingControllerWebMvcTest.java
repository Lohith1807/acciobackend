package com.tomato.delivery.tracking;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.JwtAuthenticationFilter;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.common.GlobalExceptionHandler;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.config.SecurityConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(TrackingController.class)
@Import({SecurityConfig.class, JwtService.class, JwtAuthenticationFilter.class, RateLimitFilter.class, GlobalExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-at-least-32-bytes-long-for-hs256",
        "app.jwt.expiration-seconds=3600",
        "app.rate-limit.enabled=false"
})
class TrackingControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private TrackingService trackingService;

    @Test
    @DisplayName("Should forbid unauthorized tracking subscription with 403")
    void forbidsUnauthorizedTracking() throws Exception {
        UUID orderId = UUID.randomUUID();
        String token = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), "c2@t.com", Role.CUSTOMER);
        when(trackingService.subscribe(eq(orderId), any(AuthenticatedPrincipal.class)))
                .thenThrow(DomainExceptions.forbidden("FORBIDDEN_ORDER_ACCESS", "Denied"));

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden());
    }

    @Test
    @DisplayName("Should open SSE stream for authorized customer via query token")
    void opensSseStreamWithQueryToken() throws Exception {
        UUID orderId = UUID.randomUUID();
        String token = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), "c1@t.com", Role.CUSTOMER);
        SseEmitter emitter = new SseEmitter(1000L);
        emitter.complete();
        when(trackingService.subscribe(eq(orderId), any(AuthenticatedPrincipal.class))).thenReturn(emitter);

        mockMvc.perform(get("/api/orders/" + orderId + "/track")
                        .param("token", token))
                .andExpect(status().isOk());
    }
}
