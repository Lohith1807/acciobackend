package com.tomato.delivery.dispatch;

import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DispatchServiceTest {

    @Mock private DispatchJobRepository dispatchJobRepository;
    @Mock private DeliveryOfferRepository deliveryOfferRepository;
    @Mock private OrderRepository orderRepository;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderRepository riderRepository;
    @Mock private RiderLocationService riderLocationService;
    @Mock private ApplicationEventPublisher eventPublisher;

    private DispatchService dispatchService;

    @BeforeEach
    void setUp() {
        dispatchService = new DispatchService(
                dispatchJobRepository, deliveryOfferRepository, orderRepository,
                restaurantRepository, riderRepository, riderLocationService, TestFixtures.defaultProperties(), eventPublisher,
                new DirectTransactionTemplate()
        );
    }

    @Test
    @DisplayName("Should reject offer acceptance when 30s window expired")
    void rejectsExpiredOffer() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOfferEntity expired = new DeliveryOfferEntity(
                offerId, orderId, riderId, 0.4, 0.4, Instant.now().minusSeconds(1)
        );
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        order.setStatus(OrderStatus.READY);
        when(deliveryOfferRepository.findByIdAndRiderId(offerId, riderId)).thenReturn(Optional.of(expired));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(deliveryOfferRepository.findByIdAndRiderIdForUpdate(offerId, riderId)).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> dispatchService.acceptOffer(riderId, offerId))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("expired");
    }

    @Test
    @DisplayName("Should reject offer acceptance when rider capacity is full")
    void rejectsOverCapacityRider() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOfferEntity offer = new DeliveryOfferEntity(
                offerId, orderId, riderId, 0.4, 0.4, Instant.now().plusSeconds(25)
        );
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        order.setStatus(OrderStatus.READY);

        RiderEntity fullRider = new RiderEntity(
                riderId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "Rider", Role.RIDER), 2
        );
        fullRider.setActiveOrderCount(2);

        when(deliveryOfferRepository.findByIdAndRiderId(offerId, riderId)).thenReturn(Optional.of(offer));
        when(deliveryOfferRepository.findByIdAndRiderIdForUpdate(offerId, riderId)).thenReturn(Optional.of(offer));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(fullRider));

        assertThatThrownBy(() -> dispatchService.acceptOffer(riderId, offerId))
                .isInstanceOf(ApiException.class)
                .hasMessageContaining("maximum concurrent order capacity");
    }

    @Test
    @DisplayName("Should atomically assign order and increment rider active count")
    void acceptsValidOffer() {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOfferEntity offer = new DeliveryOfferEntity(
                offerId, orderId, riderId, 0.4, 0.4, Instant.now().plusSeconds(25)
        );
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25.00"),
                12.97, 77.59, null, BigDecimal.ONE, 600
        );
        order.setStatus(OrderStatus.READY);

        RiderEntity rider = new RiderEntity(
                riderId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "Rider", Role.RIDER), 2
        );

        when(deliveryOfferRepository.findByIdAndRiderId(offerId, riderId)).thenReturn(Optional.of(offer));
        when(deliveryOfferRepository.findByIdAndRiderIdForUpdate(offerId, riderId)).thenReturn(Optional.of(offer));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(riderRepository.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));
        when(restaurantRepository.findById(any())).thenReturn(Optional.empty());
        when(dispatchJobRepository.findByOrderId(orderId)).thenReturn(Optional.empty());

        var resp = dispatchService.acceptOffer(riderId, offerId);
        assertThat(resp.status()).isEqualTo("ACCEPTED");
        assertThat(order.getRiderId()).isEqualTo(riderId);
        assertThat(rider.getActiveOrderCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should skip creating a second pending offer when an active pending offer already exists")
    void skipsDuplicateOfferWhenActivePendingOfferExists() {
        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("25.00"),
                12.9716, 77.5946, null, BigDecimal.ONE, 300
        );
        order.setStatus(OrderStatus.READY);
        DispatchJobEntity job = new DispatchJobEntity(UUID.randomUUID(), orderId, 5.0);

        when(dispatchJobRepository.claimDueJobByOrderId(eq(orderId), any())).thenReturn(Optional.of(job));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(deliveryOfferRepository.existsActivePendingOfferForOrder(eq(orderId), any())).thenReturn(true);

        dispatchService.dispatchOrderImmediately(orderId);

        assertThat(job.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.OFFERED);
        verify(deliveryOfferRepository, never()).saveAndFlush(any());
        verify(dispatchJobRepository).save(job);
    }
}
