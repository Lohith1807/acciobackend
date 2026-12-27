package com.tomato.delivery.support;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AiSupportServiceTest {

    @Mock
    private SupportOrderTool supportOrderTool;

    @Test
    @DisplayName("Should return strictly grounded answer and delay classification from tool data")
    void returnsGroundedAnswer() {
        AiSupportService service = new AiSupportService(supportOrderTool);
        UUID orderId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        AuthenticatedPrincipal customer = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "c@t.com", Role.CUSTOMER);

        when(supportOrderTool.fetchOrderSnapshot(orderId, customer)).thenReturn(new SupportOrderTool.OrderSnapshot(
                orderId,
                OrderStatus.READY,
                PaymentStatus.SUCCEEDED,
                "Spice Garden",
                null,
                null,
                null,
                null,
                720,
                14,
                2,
                2,
                SupportOrderTool.DelayClassification.RIDER_OFFER_TIMEOUT_OR_REASSIGNING
        ));

        var response = service.answerQuestion(new AiSupportService.AskRequest(orderId, "Why is my order late?"), customer);

        assertThat(response.orderId()).isEqualTo(orderId);
        assertThat(response.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.RIDER_OFFER_TIMEOUT_OR_REASSIGNING);
        assertThat(response.groundedFacts().status()).isEqualTo(OrderStatus.READY);
        assertThat(response.groundedFacts().paymentStatus()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(response.groundedFacts().riderId()).isNull();
        assertThat(response.answer()).contains("READY").contains("SUCCEEDED").contains("timed out");
        assertThat(response.toolCallsExecuted()).contains("fetchOrderSnapshot", "classifyDelay");
    }

    @Test
    @DisplayName("Should propagate not found when order is missing instead of inventing status")
    void propagatesMissingOrder() {
        AiSupportService service = new AiSupportService(supportOrderTool);
        UUID missingId = UUID.randomUUID();
        AuthenticatedPrincipal customer = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "c@t.com", Role.CUSTOMER);

        when(supportOrderTool.fetchOrderSnapshot(missingId, customer))
                .thenThrow(DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found"));

        assertThatThrownBy(() -> service.answerQuestion(
                new AiSupportService.AskRequest(missingId, "Where is my order?"), customer
        )).hasMessageContaining("Order not found");
    }
}
