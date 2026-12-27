package com.tomato.delivery.order;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.JwtAuthenticationFilter;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.auth.Role;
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
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(OrderController.class)
@Import({SecurityConfig.class, JwtService.class, JwtAuthenticationFilter.class, RateLimitFilter.class, GlobalExceptionHandler.class})
@EnableConfigurationProperties(AppProperties.class)
@TestPropertySource(properties = {
        "app.jwt.secret=test-secret-at-least-32-bytes-long-for-hs256",
        "app.jwt.expiration-seconds=3600",
        "app.rate-limit.enabled=false"
})
class OrderControllerWebMvcTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JwtService jwtService;

    @MockitoBean
    private OrderService orderService;

    @Test
    @DisplayName("Should return 401 ProblemDetail when unauthenticated")
    void requiresAuth() throws Exception {
        mockMvc.perform(get("/api/orders/" + UUID.randomUUID()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    @DisplayName("Should return 400 ProblemDetail on invalid create order payload")
    void validatesOrderPayload() throws Exception {
        String token = jwtService.issueToken(UUID.randomUUID(), UUID.randomUUID(), "c@t.com", Role.CUSTOMER);
        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"total\": -5}"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    @DisplayName("Should create order returning id, status, and total with Idempotency-Key")
    void createsOrderContract() throws Exception {
        UUID customerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        UUID restaurantId = UUID.randomUUID();
        String token = jwtService.issueToken(UUID.randomUUID(), customerId, "c@t.com", Role.CUSTOMER);

        var response = new OrderDtos.OrderResponse(
                orderId, customerId, restaurantId, null, OrderStatus.PLACED, PaymentStatus.PENDING,
                new BigDecimal("25.00"), "USD", 12.97, 77.59, null, BigDecimal.ONE, 600,
                Instant.now(), null, null, null, null, null, null, List.of()
        );
        when(orderService.createOrder(any(AuthenticatedPrincipal.class), any(), eq("idem-123")))
                .thenReturn(new OrderService.CreateOrderResult(response, 201));

        mockMvc.perform(post("/api/orders")
                        .header("Authorization", "Bearer " + token)
                        .header("Idempotency-Key", "idem-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"restaurantId\":\"" + restaurantId + "\",\"total\":25.00}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(orderId.toString()))
                .andExpect(jsonPath("$.status").value("PLACED"))
                .andExpect(jsonPath("$.total").value(25.00));
    }
}
