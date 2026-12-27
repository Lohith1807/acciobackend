package com.tomato.delivery.dispatch;

import com.tomato.delivery.TestFixtures;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DispatchAndRouteOptimizerMatrixTest {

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
                restaurantRepository, riderRepository, riderLocationService,
                TestFixtures.defaultProperties(), eventPublisher, TestFixtures.directTxTemplate()
        );
    }

    @Test
    @DisplayName("Pending-offer load spreading skips saturated nearest rider and offers to next free rider")
    void spreadsLoadAwayFromRiderWithMaxPendingOffers() {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID busyNearestId = UUID.randomUUID();
        UUID freeNextId = UUID.randomUUID();

        DispatchJobEntity job = new DispatchJobEntity(UUID.randomUUID(), orderId, 5.0);
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), restId, new BigDecimal("25.00"), 12.98, 77.60, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.READY);
        RestaurantEntity rest = new RestaurantEntity(
                restId, new UserEntity(UUID.randomUUID(), "rest@t.com", "h", "K", Role.RESTAURANT), "K", 12.9716, 77.5946
        );

        RiderEntity busyNearest = new RiderEntity(busyNearestId, new UserEntity(UUID.randomUUID(), "r1@t.com", "h", "R1", Role.RIDER), 2);
        busyNearest.setOnline(true);
        RiderEntity freeNext = new RiderEntity(freeNextId, new UserEntity(UUID.randomUUID(), "r2@t.com", "h", "R2", Role.RIDER), 2);
        freeNext.setOnline(true);

        when(dispatchJobRepository.claimDueJobs(any(), anyInt())).thenReturn(List.of(job));
        when(dispatchJobRepository.findByOrderId(orderId)).thenReturn(Optional.of(job));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));
        when(deliveryOfferRepository.findAttemptedRiderIdsByOrderId(orderId)).thenReturn(List.of());
        when(riderLocationService.findNearestOnlineRiders(12.9716, 77.5946, 5.0, 40)).thenReturn(List.of(
                new RiderLocationService.GeoCandidate(busyNearestId, 12.9716, 77.5946, 0.1),
                new RiderLocationService.GeoCandidate(freeNextId, 12.9750, 77.5980, 0.6)
        ));
        when(riderRepository.findAvailableByIds(List.of(busyNearestId, freeNextId))).thenReturn(List.of(busyNearest, freeNext));
        // busyNearest already has 2 pending offers == capacity 2 -> must be skipped!
        when(deliveryOfferRepository.countActivePendingByRiderIds(any(), any()))
                .thenReturn(List.<Object[]>of(new Object[]{busyNearestId, 2L}));

        dispatchService.processDueJobs();

        ArgumentCaptor<DeliveryOfferEntity> captor = ArgumentCaptor.forClass(DeliveryOfferEntity.class);
        verify(deliveryOfferRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getRiderId()).isEqualTo(freeNextId);
    }

    @Test
    @DisplayName("Min-Heap priority key favors older and higher-surge orders to prevent starvation")
    void priorityHeapFavorsSurgeAndAge() {
        Instant now = Instant.now();
        OrderEntity freshLow = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                BigDecimal.TEN, 12.97, 77.59, null, new BigDecimal("1.00"), 600);
        OrderEntity surged = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(),
                BigDecimal.TEN, 12.97, 77.59, null, new BigDecimal("1.50"), 600);

        DispatchJobEntity jobFresh = new DispatchJobEntity(UUID.randomUUID(), freshLow.getId(), 5.0);
        DispatchJobEntity jobSurged = new DispatchJobEntity(UUID.randomUUID(), surged.getId(), 5.0);
        jobFresh.setNextAttemptAt(now);
        jobSurged.setNextAttemptAt(now);

        assertThat(DispatchService.computePriorityKey(jobSurged, surged, now))
                .isLessThan(DispatchService.computePriorityKey(jobFresh, freshLow, now));
    }

    @ParameterizedTest(name = "Accept offer rejected when offerStatus={0}, orderStatus={1}, assigned={2}")
    @CsvSource({
            "EXPIRED, READY, false",
            "CANCELLED, READY, false",
            "ACCEPTED, READY, false",
            "PENDING, CANCELLED, false",
            "PENDING, PICKED_UP, true",
            "PENDING, READY, true"
    })
    void acceptOfferInvalidStateMatrix(
            DeliveryOfferEntity.OfferStatus offerStatus,
            OrderStatus orderStatus,
            boolean alreadyAssigned
    ) {
        UUID riderId = UUID.randomUUID();
        UUID offerId = UUID.randomUUID();
        UUID orderId = UUID.randomUUID();
        DeliveryOfferEntity offer = new DeliveryOfferEntity(
                offerId, orderId, riderId, 0.5, 0.5, Instant.now().plusSeconds(20)
        );
        offer.setStatus(offerStatus);

        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("20.00"), 12.97, 77.59, null, BigDecimal.ONE, 600);
        order.setStatus(orderStatus);
        if (alreadyAssigned) {
            order.setRiderId(UUID.randomUUID());
        }

        when(deliveryOfferRepository.findByIdAndRiderId(offerId, riderId)).thenReturn(Optional.of(offer));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(deliveryOfferRepository.findByIdAndRiderIdForUpdate(offerId, riderId)).thenReturn(Optional.of(offer));

        assertThatThrownBy(() -> dispatchService.acceptOffer(riderId, offerId))
                .isInstanceOf(ApiException.class);
    }

    @ParameterizedTest(name = "RouteBatchOptimizer detour for pickedUp={0}, r2=({1},{2}) is finite and non-negative")
    @CsvSource({
            "false, 12.975, 77.595",
            "false, 12.990, 77.610",
            "false, 12.920, 77.520",
            "true, 12.975, 77.595",
            "true, 12.990, 77.610",
            "true, 12.920, 77.520"
    })
    void routeBatchOptimizerNonNegative(boolean pickedUp, double r2Lat, double r2Lng) {
        double detour = RouteBatchOptimizer.computeMinMarginalDetourKm(
                new RouteBatchOptimizer.GeoPoint(12.970, 77.590),
                new RouteBatchOptimizer.GeoPoint(12.974, 77.594),
                new RouteBatchOptimizer.GeoPoint(12.985, 77.605),
                pickedUp,
                new RouteBatchOptimizer.GeoPoint(r2Lat, r2Lng),
                new RouteBatchOptimizer.GeoPoint(r2Lat + 0.005, r2Lng + 0.005)
        );
        assertThat(detour).isGreaterThanOrEqualTo(0.0).isFinite();
    }
}
