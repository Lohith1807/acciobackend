package com.tomato.delivery.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentWebhookSecurityAndMatrixTest {

    @Mock private PaymentEventRepository paymentEventRepository;
    @Mock private OrderRepository orderRepository;

    private PaymentWebhookService service;

    @BeforeEach
    void setUp() {
        service = new PaymentWebhookService(
                paymentEventRepository, orderRepository, TestFixtures.defaultProperties(), new ObjectMapper()
        );
    }

    @ParameterizedTest(name = "Timestamp delta {0}s -> valid={1}")
    @CsvSource({
            "-400, false",
            "-305, false",
            "-290, true",
            "-60, true",
            "0, true",
            "30, true",
            "65, false",
            "120, false"
    })
    void replayWindowBoundaryTests(long deltaSeconds, boolean expectedValid) {
        long ts = Instant.now().getEpochSecond() + deltaSeconds;
        String body = "{\"id\":\"evt_ts\",\"type\":\"payment.succeeded\"}";
        String sig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(
                TestFixtures.TEST_WEBHOOK_SECRET, ts + "." + body
        );
        if (expectedValid) {
            assertThat(service.verifySignatureAndTimestamp(sig, body)).isEqualTo(ts);
        } else {
            assertThatThrownBy(() -> service.verifySignatureAndTimestamp(sig, body))
                    .isInstanceOf(ApiException.class)
                    .hasMessageContaining("replay window");
        }
    }

    @ParameterizedTest(name = "Malformed X-Signature rejected: [{0}]")
    @ValueSource(strings = {
            "", "   ", "t=abc,v1=1234", "t=1700000000", "v1=abcdef", "t=1700000000,v1=",
            "v2=abcdef,t=1700000000", "t=,v1=abc", "invalid-format"
    })
    void rejectsMalformedSignatureHeaders(String header) {
        assertThatThrownBy(() -> service.verifySignatureAndTimestamp(header, "{}"))
                .isInstanceOf(ApiException.class);
    }

    @Test
    @DisplayName("Security Fix: Rejects underpayment webhook where amount < order.total")
    void rejectsUnderpayment() {
        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        String body = "{\"id\":\"evt_under\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":0.01}}";
        long ts = Instant.now().getEpochSecond();
        String sig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(
                TestFixtures.TEST_WEBHOOK_SECRET, ts + "." + body
        );

        when(paymentEventRepository.findByEventId("evt_under")).thenReturn(Optional.empty());
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));

        assertThatThrownBy(() -> service.processWebhook(sig, body))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("less than order total");
        assertThat(order.getPaymentStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @TestFactory
    @DisplayName("Payment event type x order status state consistency matrix")
    Stream<DynamicTest> paymentEventOrderStateMatrix() {
        List<String> eventTypes = List.of("payment.succeeded", "payment.failed", "payment.refunded", "payment.chargeback");
        List<OrderStatus> orderStatuses = List.of(OrderStatus.PLACED, OrderStatus.ACCEPTED, OrderStatus.DELIVERED, OrderStatus.CANCELLED);
        List<DynamicTest> tests = new ArrayList<>();

        for (String evtType : eventTypes) {
            for (OrderStatus status : orderStatuses) {
                tests.add(DynamicTest.dynamicTest(evtType + " on " + status, () -> {
                    UUID orderId = UUID.randomUUID();
                    OrderEntity order = new OrderEntity(
                            orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("50.00"),
                            12.97, 77.59, null, BigDecimal.ONE, 600
                    );
                    order.setStatus(status);
                    if (status == OrderStatus.ACCEPTED || status == OrderStatus.DELIVERED) {
                        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
                    }

                    String evtId = "evt_" + evtType + "_" + status;
                    String body = "{\"id\":\"" + evtId + "\",\"type\":\"" + evtType + "\",\"data\":{\"order_id\":\"" + orderId + "\",\"amount\":50.00}}";
                    long ts = Instant.now().getEpochSecond();
                    String sig = "t=" + ts + ",v1=" + PaymentWebhookService.computeHmacSha256Hex(
                            TestFixtures.TEST_WEBHOOK_SECRET, ts + "." + body
                    );

                    if ("payment.chargeback".equals(evtType)) {
                        assertThatThrownBy(() -> service.processWebhook(sig, body))
                                .isInstanceOf(ApiException.class)
                                .hasMessageContaining("Unsupported");
                    } else {
                        when(paymentEventRepository.findByEventId(evtId)).thenReturn(Optional.empty());
                        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
                        var resp = service.processWebhook(sig, body);
                        if (status == OrderStatus.CANCELLED && !"payment.refunded".equals(evtType)) {
                            // Cancelled order must never transition to SUCCEEDED
                            assertThat(resp.payment_status()).isEqualTo(PaymentStatus.PENDING);
                        } else if ("payment.refunded".equals(evtType)) {
                            assertThat(resp.payment_status()).isEqualTo(PaymentStatus.REFUNDED);
                        }
                    }
                }));
            }
        }
        return tests.stream();
    }
}
