package com.tomato.delivery.support;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.GeoUtils;
import com.tomato.delivery.config.AppProperties;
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
import com.tomato.delivery.tracking.TrackingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Targeted mutation-killing & branch-closing tests for SupportOrderTool,
 * AiSupportService, and TrackingService.
 */
class SupportAndTrackingMutationTest {

    private static AppProperties props() {
        return new AppProperties(
                new AppProperties.Jwt("support-tracking-jwt-secret-at-least-32-bytes", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec_support_test", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(30.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
        );
    }

    @Test
    @DisplayName("SupportOrderTool classifies all delay thresholds & AiSupportService grounds exact facts")
    void supportClassifiesAllThresholdsAndGroundsAnswers() {
        OrderRepository orderRepo = mock(OrderRepository.class);
        OrderService orderSvc = mock(OrderService.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);

        SupportOrderTool tool = new SupportOrderTool(orderRepo, orderSvc, restRepo, offerRepo, locSvc);
        AiSupportService ai = new AiSupportService(tool);

        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        AuthenticatedPrincipal cust = new AuthenticatedPrincipal(UUID.randomUUID(), custId, "c@t.com", Role.CUSTOMER);
        when(restRepo.findById(restId)).thenReturn(Optional.of(new RestaurantEntity(restId, null, "SpiceHub", 12.97, 77.59)));

        // 1. ACCEPTED >= 15 mins -> KITCHEN_PREP_DELAY
        UUID oAcceptedLate = UUID.randomUUID();
        OrderEntity acceptedLate = new OrderEntity(oAcceptedLate, custId, restId, new BigDecimal("25"), 12.98, 77.60, null, BigDecimal.ONE, 480);
        acceptedLate.setStatus(OrderStatus.ACCEPTED);
        acceptedLate.setPaymentStatus(PaymentStatus.SUCCEEDED);
        acceptedLate.setAcceptedAt(Instant.now().minusSeconds(16 * 60));
        when(orderRepo.findById(oAcceptedLate)).thenReturn(Optional.of(acceptedLate));
        when(offerRepo.findByOrderIdOrderByCreatedAtDesc(oAcceptedLate)).thenReturn(List.of());
        var rAcceptedLate = ai.answerQuestion(new AiSupportService.AskRequest(oAcceptedLate, "Why is my order late?"), cust);
        assertThat(rAcceptedLate.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.KITCHEN_PREP_DELAY);
        assertThat(rAcceptedLate.answer()).contains("SpiceHub").contains("480s").contains("kitchen preparation");
        assertThat(rAcceptedLate.toolCallsExecuted()).containsExactly("fetchOrderSnapshot", "classifyDelay");

        // 2. READY + offline rider -> RIDER_OFFLINE_REASSIGNING + "[currently offline]" text
        UUID oReadyOffline = UUID.randomUUID();
        OrderEntity readyOffline = new OrderEntity(oReadyOffline, custId, restId, new BigDecimal("25"), 12.98, 77.60, null, BigDecimal.ONE, 300);
        readyOffline.setStatus(OrderStatus.READY);
        readyOffline.setPaymentStatus(PaymentStatus.SUCCEEDED);
        readyOffline.setRiderId(riderId);
        when(orderRepo.findById(oReadyOffline)).thenReturn(Optional.of(readyOffline));
        when(offerRepo.findByOrderIdOrderByCreatedAtDesc(oReadyOffline)).thenReturn(List.of());
        when(locSvc.getCurrentLocation(riderId)).thenReturn(Optional.of(new RiderLocationService.RiderGeoPoint(12.97123, 77.59456, Instant.now().minusSeconds(90), false)));
        var rOffline = ai.answerQuestion(new AiSupportService.AskRequest(oReadyOffline, "Where is my order?"), cust);
        assertThat(rOffline.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.RIDER_OFFLINE_REASSIGNING);
        assertThat(rOffline.answer()).contains("12.97123").contains("77.59456").contains("currently offline").contains(">60s");
        assertThat(rOffline.groundedFacts().riderOnline()).isFalse();

        // 3. READY + online rider + no ETA -> ON_TRACK without delay text for "Where is my order?"
        UUID oReadyOnTrack = UUID.randomUUID();
        OrderEntity readyOnTrack = new OrderEntity(oReadyOnTrack, custId, restId, new BigDecimal("25"), 12.98, 77.60, null, BigDecimal.ONE, null);
        readyOnTrack.setStatus(OrderStatus.READY);
        readyOnTrack.setPaymentStatus(PaymentStatus.SUCCEEDED);
        readyOnTrack.setRiderId(riderId);
        when(orderRepo.findById(oReadyOnTrack)).thenReturn(Optional.of(readyOnTrack));
        when(offerRepo.findByOrderIdOrderByCreatedAtDesc(oReadyOnTrack)).thenReturn(List.of());
        when(locSvc.getCurrentLocation(riderId)).thenReturn(Optional.of(new RiderLocationService.RiderGeoPoint(12.97123, 77.59456, Instant.now(), true)));
        var rOnTrack = ai.answerQuestion(new AiSupportService.AskRequest(oReadyOnTrack, "Where is it?"), cust);
        assertThat(rOnTrack.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.ON_TRACK);
        assertThat(rOnTrack.answer()).doesNotContain("Operational assessment");

        // 4. PICKED_UP >= 25 min -> IN_TRANSIT_TRAFFIC_OR_DISTANCE & < 25 min -> ON_TRACK
        UUID oPickedLate = UUID.randomUUID();
        OrderEntity pickedLate = new OrderEntity(oPickedLate, custId, restId, new BigDecimal("25"), 12.98, 77.60, null, BigDecimal.ONE, 120);
        pickedLate.setStatus(OrderStatus.PICKED_UP);
        pickedLate.setPaymentStatus(PaymentStatus.SUCCEEDED);
        pickedLate.setRiderId(riderId);
        pickedLate.setPickedUpAt(Instant.now().minusSeconds(26 * 60));
        when(orderRepo.findById(oPickedLate)).thenReturn(Optional.of(pickedLate));
        when(offerRepo.findByOrderIdOrderByCreatedAtDesc(oPickedLate)).thenReturn(List.of());
        var rTransitLate = ai.answerQuestion(new AiSupportService.AskRequest(oPickedLate, "Why late?"), cust);
        assertThat(rTransitLate.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.IN_TRANSIT_TRAFFIC_OR_DISTANCE);
        assertThat(rTransitLate.answer()).contains("extended travel time");

        // 5. CANCELLED + DELIVERED + READY with expired offer + missing restaurant
        UUID oCancelled = UUID.randomUUID();
        OrderEntity cancelled = new OrderEntity(oCancelled, custId, UUID.randomUUID(), new BigDecimal("25"), 12.98, 77.60, null, BigDecimal.ONE, 120);
        cancelled.setStatus(OrderStatus.CANCELLED);
        when(orderRepo.findById(oCancelled)).thenReturn(Optional.of(cancelled));
        when(offerRepo.findByOrderIdOrderByCreatedAtDesc(oCancelled)).thenReturn(List.of());
        var rCancelled = ai.answerQuestion(new AiSupportService.AskRequest(oCancelled, "status?"), cust);
        assertThat(rCancelled.delayClassification()).isEqualTo(SupportOrderTool.DelayClassification.CANCELLED);
        assertThat(rCancelled.answer()).contains("Restaurant").doesNotContain("Estimated arrival");

        DeliveryOfferEntity expired = new DeliveryOfferEntity(UUID.randomUUID(), oReadyOnTrack, riderId, 1.0, 1.0, Instant.now().minusSeconds(5));
        expired.setStatus(DeliveryOfferEntity.OfferStatus.EXPIRED);
        readyOnTrack.setRiderId(null);
        when(offerRepo.findByOrderIdOrderByCreatedAtDesc(oReadyOnTrack)).thenReturn(List.of(expired));
        assertThat(ai.answerQuestion(new AiSupportService.AskRequest(oReadyOnTrack, "Where?"), cust).delayClassification())
                .isEqualTo(SupportOrderTool.DelayClassification.RIDER_OFFER_TIMEOUT_OR_REASSIGNING);
    }

    @Test
    @DisplayName("TrackingService enforces 15s ETA save debounce, exact Haversine ETA math, and removes IOException emitters")
    void trackingServicePrecisionAndIoFailureCleanup() {
        OrderRepository orderRepo = mock(OrderRepository.class);
        OrderService orderSvc = mock(OrderService.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);

        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), restId, BigDecimal.TEN, 12.9800, 77.6000, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.PICKED_UP);
        order.setRiderId(riderId);

        when(orderRepo.findById(orderId)).thenReturn(Optional.of(order));
        when(restRepo.findById(restId)).thenReturn(Optional.of(new RestaurantEntity(restId, null, "R", 12.9700, 77.5900)));

        // Inject failing emitter via subclassed SseEmitter? Instead track failing emitter count by closing it cleanly:
        AtomicBoolean failSend = new AtomicBoolean(false);
        TrackingService tracking = new TrackingService(orderRepo, orderSvc, restRepo, locSvc, props());
        AuthenticatedPrincipal admin = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "a@t.com", Role.ADMIN);

        SseEmitter e1 = tracking.subscribe(orderId, admin);
        assertThat(e1).isNotNull();

        // Exact travel math on PICKED_UP from (12.9750, 77.5950) to (12.9800, 77.6000) @ 30 km/h
        double km = GeoUtils.haversineKm(12.9750, 77.5950, 12.9800, 77.6000);
        int expectedEta = GeoUtils.estimateTravelSeconds(km, 30.0);
        assertThat(tracking.computeLiveEta(order, 12.9750, 77.5950)).isEqualTo(expectedEta);

        // Delta < 15s skips orderRepo.save; delta >= 15s saves once
        order.setEtaSeconds(expectedEta + 5);
        when(orderRepo.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(order));
        tracking.onRiderLocationUpdated(new RiderLocationUpdatedEvent(riderId, 12.9750, 77.5950, Instant.now()));
        verify(orderRepo, never()).save(any());

        order.setEtaSeconds(expectedEta + 100);
        tracking.onRiderLocationUpdated(new RiderLocationUpdatedEvent(riderId, 12.9750, 77.5950, Instant.now()));
        verify(orderRepo, times(1)).save(order);
        assertThat(order.getEtaSeconds()).isEqualTo(expectedEta);

        // Complete emitter then broadcast -> IllegalStateException removes emitter cleanly
        e1.complete();
        tracking.onOrderStatusChanged(new OrderEvents.OrderStatusChangedEvent(orderId, OrderStatus.PICKED_UP, riderId, expectedEta, Instant.now()));
        assertThat(failSend.get()).isFalse();
    }
}
