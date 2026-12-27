package com.tomato.delivery.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.PaymentStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentWebhookProcessTest {

    private static final String SECRET = "whsec_aiopen_r2_test";

    @Mock private PaymentEventRepository paymentEventRepository;
    @Mock private OrderRepository orderRepository;

    private PaymentWebhookService service;

    @BeforeEach
    void setUp() {
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("secret", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment(SECRET, 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
        service = new PaymentWebhookService(paymentEventRepository, orderRepository, props, new ObjectMapper());
    }

    @Test
    @DisplayName("Should mark order payment SUCCEEDED on valid payment.succeeded webhook")
    void processesPaymentSucceeded() {
        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        String body = "{\"id\":\"evt_ok_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":100}}";
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(SECRET, ts + "." + body);

        when(paymentEventRepository.findByEventId("evt_ok_1")).thenReturn(Optional.empty());
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));

        var resp = service.processWebhook(sig, body);

        assertThat(resp.duplicate()).isFalse();
        assertThat(resp.payment_status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        verify(paymentEventRepository).saveAndFlush(any());
    }

    @Test
    @DisplayName("Should return idempotent response for duplicate event ID without mutating order")
    void deduplicatesDuplicateEvent() {
        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);

        String body = "{\"id\":\"evt_dup_1\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":100}}";
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(SECRET, ts + "." + body);

        when(paymentEventRepository.findByEventId("evt_dup_1"))
                .thenReturn(Optional.of(new PaymentEventEntity(UUID.randomUUID(), "evt_dup_1", "payment.succeeded", orderId, new BigDecimal("100.00"), ts)));
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));

        var resp = service.processWebhook(sig, body);

        assertThat(resp.duplicate()).isTrue();
        assertThat(resp.status()).isEqualTo("already_processed");
        verify(orderRepository, never()).save(any());
    }

    @Test
    @DisplayName("Should reject non-positive payment amount")
    void rejectsZeroAmount() {
        UUID orderId = UUID.randomUUID();
        String body = "{\"id\":\"evt_zero\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":0}}";
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(SECRET, ts + "." + body);

        when(paymentEventRepository.findByEventId("evt_zero")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> service.processWebhook(sig, body))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("positive");
    }
}
