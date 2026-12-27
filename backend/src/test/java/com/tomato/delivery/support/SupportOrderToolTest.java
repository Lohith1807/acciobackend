package com.tomato.delivery.support;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.dispatch.DeliveryOfferEntity;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SupportOrderToolTest {

    @Mock private OrderRepository orderRepository;
    @Mock private OrderService orderService;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private DeliveryOfferRepository deliveryOfferRepository;
    @Mock private RiderLocationService riderLocationService;

    private SupportOrderTool tool;

    @BeforeEach
    void setUp() {
        tool = new SupportOrderTool(
                orderRepository, orderService, restaurantRepository, deliveryOfferRepository, riderLocationService
        );
    }

    @Test
    @DisplayName("Should classify AWAITING_PAYMENT when order is PLACED and payment is PENDING")
    void classifiesAwaitingPayment() {
        UUID orderId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(orderId, custId, restId, new BigDecimal("20.00"), 12.97, 77.59, null, BigDecimal.ONE, 600);
        RestaurantEntity rest = new RestaurantEntity(restId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RESTAURANT), "Tandoor", 12.97, 77.59);
        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);

        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));
        when(deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(orderId)).thenReturn(List.of());

        var snap = tool.fetchOrderSnapshot(orderId, principal);
        assertThat(snap.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.AWAITING_PAYMENT);
    }

    @Test
    @DisplayName("Should classify RIDER_OFFER_TIMEOUT_OR_REASSIGNING when READY order has expired offers")
    void classifiesOfferTimeout() {
        UUID orderId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(orderId, custId, restId, new BigDecimal("20.00"), 12.97, 77.59, null, BigDecimal.ONE, 600);
        order.setPaymentStatus(PaymentStatus.SUCCEEDED);
        order.setStatus(OrderStatus.READY);

        DeliveryOfferEntity expired = new DeliveryOfferEntity(UUID.randomUUID(), orderId, UUID.randomUUID(), 0.5, 0.5, Instant.now().minusSeconds(10));
        expired.setStatus(DeliveryOfferEntity.OfferStatus.EXPIRED);

        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);
        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.empty());
        when(deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(orderId)).thenReturn(List.of(expired));

        var snap = tool.fetchOrderSnapshot(orderId, principal);
        assertThat(snap.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.RIDER_OFFER_TIMEOUT_OR_REASSIGNING);
    }
}
