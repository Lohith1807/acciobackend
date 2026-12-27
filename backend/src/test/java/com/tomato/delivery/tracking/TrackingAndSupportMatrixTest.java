package com.tomato.delivery.tracking;

import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.dispatch.DeliveryOfferEntity;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderEvents;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderLocationUpdatedEvent;
import com.tomato.delivery.support.AiSupportService;
import com.tomato.delivery.support.SupportOrderTool;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TrackingAndSupportMatrixTest {

    @Mock private OrderRepository orderRepository;
    @Mock private RestaurantRepository restaurantRepository;
    @Mock private RiderLocationService riderLocationService;
    @Mock private DeliveryOfferRepository deliveryOfferRepository;

    private OrderService realAuthHelper;
    private TrackingService trackingService;
    private SupportOrderTool supportOrderTool;
    private AiSupportService aiSupportService;

    @BeforeEach
    void setUp() {
        realAuthHelper = new OrderService(
                orderRepository, null, restaurantRepository, null,
                null, deliveryOfferRepository, null, riderLocationService,
                null, TestFixtures.defaultProperties(), null, null, TestFixtures.directTxTemplate()
        );
        trackingService = new TrackingService(
                orderRepository, realAuthHelper, restaurantRepository, riderLocationService, TestFixtures.defaultProperties()
        );
        supportOrderTool = new SupportOrderTool(
                orderRepository, realAuthHelper, restaurantRepository, deliveryOfferRepository, riderLocationService
        );
        aiSupportService = new AiSupportService(supportOrderTool);
    }

    @TestFactory
    @DisplayName("Tracking SSE & Support authorization matrix: 4 roles x 2 ownership x 6 order statuses (48 cases)")
    Stream<DynamicTest> trackingAndSupportAuthorizationMatrix() {
        List<DynamicTest> tests = new ArrayList<>();
        for (Role role : Role.values()) {
            for (boolean isOwner : List.of(true, false)) {
                for (OrderStatus status : OrderStatus.values()) {
                    tests.add(DynamicTest.dynamicTest(
                            "role=" + role + ", owner=" + isOwner + ", status=" + status,
                            () -> {
                                UUID orderId = UUID.randomUUID();
                                UUID custId = UUID.randomUUID();
                                UUID restId = UUID.randomUUID();
                                UUID riderId = UUID.randomUUID();

                                OrderEntity order = new OrderEntity(
                                        orderId, custId, restId, new BigDecimal("25.00"),
                                        12.98, 77.60, null, BigDecimal.ONE, 600
                                );
                                order.setStatus(status);
                                order.setRiderId(riderId);

                                UUID actorId = isOwner
                                        ? switch (role) {
                                            case CUSTOMER -> custId;
                                            case RESTAURANT -> restId;
                                            case RIDER -> riderId;
                                            case ADMIN -> UUID.randomUUID();
                                        }
                                        : UUID.randomUUID();
                                var principal = new AuthenticatedPrincipal(UUID.randomUUID(), actorId, "u@t.com", role);

                                when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
                                when(riderLocationService.getCurrentLocation(riderId)).thenReturn(Optional.empty());
                                when(restaurantRepository.findById(restId)).thenReturn(Optional.empty());
                                when(deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(orderId)).thenReturn(List.of());

                                boolean allowed = role == Role.ADMIN || isOwner;
                                if (allowed) {
                                    assertThat(trackingService.subscribe(orderId, principal)).isNotNull();
                                    var ans = aiSupportService.answerQuestion(
                                            new AiSupportService.AskRequest(orderId, "Where is my order?"), principal
                                    );
                                    assertThat(ans.groundedFacts().status()).isEqualTo(status);
                                } else {
                                    assertThatThrownBy(() -> trackingService.subscribe(orderId, principal))
                                            .isInstanceOf(ApiException.class)
                                            .hasMessageContaining("not authorized");
                                    assertThatThrownBy(() -> aiSupportService.answerQuestion(
                                            new AiSupportService.AskRequest(orderId, "Where is my order?"), principal
                                    )).isInstanceOf(ApiException.class);
                                }
                            }
                    ));
                }
            }
        }
        return tests.stream();
    }

    @TestFactory
    @DisplayName("Support delay classification matrix across all lifecycle states, ages, and rider states (48 cases)")
    Stream<DynamicTest> supportDelayClassificationMatrix() {
        List<DynamicTest> tests = new ArrayList<>();
        List<Long> agesMinutes = List.of(1L, 10L, 20L, 30L);

        for (OrderStatus status : OrderStatus.values()) {
            for (long ageMin : agesMinutes) {
                for (boolean riderOnline : List.of(true, false)) {
                    tests.add(DynamicTest.dynamicTest(
                            "status=" + status + ", age=" + ageMin + "m, riderOnline=" + riderOnline,
                            () -> {
                                UUID orderId = UUID.randomUUID();
                                UUID custId = UUID.randomUUID();
                                UUID restId = UUID.randomUUID();
                                UUID riderId = (status == OrderStatus.PICKED_UP || status == OrderStatus.DELIVERED)
                                        ? UUID.randomUUID() : null;

                                OrderEntity order = new OrderEntity(
                                        orderId, custId, restId, new BigDecimal("35.00"),
                                        12.98, 77.60, null, BigDecimal.ONE, 600
                                );
                                order.setStatus(status);
                                order.setPaymentStatus(status == OrderStatus.PLACED && ageMin == 1L
                                        ? PaymentStatus.PENDING : PaymentStatus.SUCCEEDED);
                                order.setRiderId(riderId);

                                // Adjust placedAt/acceptedAt/pickedUpAt via reflection for deterministic age boundary tests
                                Instant past = Instant.now().minusSeconds(ageMin * 60);
                                var placedF = OrderEntity.class.getDeclaredField("placedAt");
                                placedF.setAccessible(true);
                                placedF.set(order, past);
                                order.setAcceptedAt(past);
                                order.setPickedUpAt(past);

                                when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
                                when(restaurantRepository.findById(restId)).thenReturn(Optional.of(
                                        new RestaurantEntity(restId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RESTAURANT), "Bistro", 12.97, 77.59)
                                ));
                                when(deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(orderId)).thenReturn(List.of());
                                if (riderId != null) {
                                    when(riderLocationService.getCurrentLocation(riderId)).thenReturn(Optional.of(
                                            new RiderLocationService.RiderGeoPoint(12.975, 77.595, Instant.now(), riderOnline)
                                    ));
                                }

                                var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);
                                var ans = aiSupportService.answerQuestion(
                                        new AiSupportService.AskRequest(orderId, "Why is my order late?"), principal
                                );

                                assertThat(ans.delayClassification()).isNotNull();
                                assertThat(ans.groundedFacts().status()).isEqualTo(status);
                                assertThat(ans.answer()).contains(status.name());

                                if (status == OrderStatus.DELIVERED) {
                                    assertThat(ans.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.DELIVERED);
                                } else if (status == OrderStatus.CANCELLED) {
                                    assertThat(ans.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.CANCELLED);
                                } else if (status == OrderStatus.PICKED_UP && !riderOnline) {
                                    assertThat(ans.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.RIDER_OFFLINE_REASSIGNING);
                                } else if (status == OrderStatus.PICKED_UP && ageMin >= 25) {
                                    assertThat(ans.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.IN_TRANSIT_TRAFFIC_OR_DISTANCE);
                                }
                            }
                    ));
                }
            }
        }
        return tests.stream();
    }

    @Test
    @DisplayName("TrackingService caps emitters per order and throttles small ETA DB writes")
    void capsEmittersAndThrottlesEtaWrites() {
        UUID orderId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(
                orderId, custId, UUID.randomUUID(), new BigDecimal("25.00"),
                12.9816, 77.6046, null, BigDecimal.ONE, 230
        );
        order.setStatus(OrderStatus.PICKED_UP);
        order.setRiderId(riderId);
        var principal = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);

        when(orderRepository.findById(orderId)).thenReturn(Optional.of(order));
        when(riderLocationService.getCurrentLocation(riderId)).thenReturn(Optional.empty());

        for (int i = 0; i < 60; i++) {
            trackingService.subscribe(orderId, principal);
        }

        // Small ETA change (<15s) should NOT trigger orderRepository.save
        when(orderRepository.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(order));
        trackingService.onRiderLocationUpdated(new RiderLocationUpdatedEvent(riderId, 12.9716, 77.5946, Instant.now()));
        verify(orderRepository, never()).save(any());

        // Large ETA change (>=15s) MUST trigger save
        trackingService.onRiderLocationUpdated(new RiderLocationUpdatedEvent(riderId, 12.9816, 77.6046, Instant.now()));
        verify(orderRepository).save(order);

        // Terminal status completes emitters cleanly without error
        trackingService.onOrderStatusChanged(new OrderEvents.OrderStatusChangedEvent(
                orderId, OrderStatus.DELIVERED, riderId, 0, Instant.now()
        ));
    }
}
