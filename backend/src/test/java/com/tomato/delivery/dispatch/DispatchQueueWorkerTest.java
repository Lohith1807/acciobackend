package com.tomato.delivery.dispatch;

import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.config.AppProperties;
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
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DispatchQueueWorkerTest {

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
        AppProperties props = new AppProperties(
                new AppProperties.Jwt("secret", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
        dispatchService = new DispatchService(
                dispatchJobRepository, deliveryOfferRepository, orderRepository,
                restaurantRepository, riderRepository, riderLocationService, props, eventPublisher,
                new DirectTransactionTemplate()
        );
    }

    @Test
    @DisplayName("Should select nearest online eligible rider and create 30s PENDING offer")
    void selectsNearestRiderAndCreatesOffer() {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID riderNearId = UUID.randomUUID();
        UUID riderFarId = UUID.randomUUID();

        DispatchJobEntity job = new DispatchJobEntity(UUID.randomUUID(), orderId, 5.0);
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), restId, new BigDecimal("30.00"), 12.98, 77.60, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.READY);

        RestaurantEntity rest = new RestaurantEntity(
                restId, new UserEntity(UUID.randomUUID(), "rest@t.com", "h", "Kitchen", Role.RESTAURANT),
                "Kitchen", 12.9716, 77.5946
        );

        RiderEntity nearRider = new RiderEntity(riderNearId, new UserEntity(UUID.randomUUID(), "r1@t.com", "h", "R1", Role.RIDER), 2);
        nearRider.setOnline(true);
        RiderEntity farRider = new RiderEntity(riderFarId, new UserEntity(UUID.randomUUID(), "r2@t.com", "h", "R2", Role.RIDER), 2);
        farRider.setOnline(true);

        when(dispatchJobRepository.claimDueJobs(any(), anyInt())).thenReturn(List.of(job));
        when(dispatchJobRepository.findByOrderId(orderId)).thenReturn(Optional.of(job));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));
        when(deliveryOfferRepository.findAttemptedRiderIdsByOrderId(orderId)).thenReturn(List.of());
        when(riderLocationService.findNearestOnlineRiders(12.9716, 77.5946, 5.0, 40)).thenReturn(List.of(
                new RiderLocationService.GeoCandidate(riderNearId, 12.972, 77.595, 0.2),
                new RiderLocationService.GeoCandidate(riderFarId, 12.990, 77.610, 2.5)
        ));
        when(riderRepository.findAvailableByIds(List.of(riderNearId, riderFarId)))
                .thenReturn(List.of(farRider, nearRider));

        int count = dispatchService.processDueJobs();

        assertThat(count).isEqualTo(1);
        ArgumentCaptor<DeliveryOfferEntity> captor = ArgumentCaptor.forClass(DeliveryOfferEntity.class);
        verify(deliveryOfferRepository).saveAndFlush(captor.capture());
        assertThat(captor.getValue().getRiderId()).isEqualTo(riderNearId);
        assertThat(captor.getValue().getStatus()).isEqualTo(DeliveryOfferEntity.OfferStatus.PENDING);
        assertThat(job.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.OFFERED);
    }

    @Test
    @DisplayName("Should expand search radius when no online riders found")
    void expandsRadiusWhenNoRidersAvailable() {
        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();

        DispatchJobEntity job = new DispatchJobEntity(UUID.randomUUID(), orderId, 5.0);
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), restId, new BigDecimal("30.00"), 12.98, 77.60, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.READY);
        RestaurantEntity rest = new RestaurantEntity(
                restId, new UserEntity(UUID.randomUUID(), "rest@t.com", "h", "Kitchen", Role.RESTAURANT),
                "Kitchen", 12.9716, 77.5946
        );

        when(dispatchJobRepository.claimDueJobs(any(), anyInt())).thenReturn(List.of(job));
        when(dispatchJobRepository.findByOrderId(orderId)).thenReturn(Optional.of(job));
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(restaurantRepository.findById(restId)).thenReturn(Optional.of(rest));
        when(deliveryOfferRepository.findAttemptedRiderIdsByOrderId(orderId)).thenReturn(List.of());
        when(riderLocationService.findNearestOnlineRiders(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of());

        dispatchService.processDueJobs();

        assertThat(job.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.QUEUED);
        assertThat(job.getSearchRadiusKm()).isEqualTo(7.5);
    }
}
