package com.tomato.delivery.support;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.common.DomainExceptions;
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
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Grounded backend tool executed by AI Support so responses never hallucinate
 * order status, payment status, rider location, or ETA.
 */
@Component
public class SupportOrderTool {

    public enum DelayClassification {
        AWAITING_PAYMENT,
        RESTAURANT_ACCEPTANCE_DELAY,
        KITCHEN_PREP_DELAY,
        DISPATCH_SEARCHING_RIDER,
        RIDER_OFFER_TIMEOUT_OR_REASSIGNING,
        RIDER_OFFLINE_REASSIGNING,
        IN_TRANSIT_TRAFFIC_OR_DISTANCE,
        ON_TRACK,
        DELIVERED,
        CANCELLED
    }

    public record OrderSnapshot(
            UUID orderId,
            OrderStatus orderStatus,
            PaymentStatus paymentStatus,
            String restaurantName,
            UUID riderId,
            Double riderLat,
            Double riderLng,
            Boolean riderOnline,
            Integer etaSeconds,
            long elapsedMinutesSincePlaced,
            int offerAttempts,
            int expiredOffers,
            DelayClassification delayClassification
    ) {}

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final RestaurantRepository restaurantRepository;
    private final DeliveryOfferRepository deliveryOfferRepository;
    private final RiderLocationService riderLocationService;

    public SupportOrderTool(
            OrderRepository orderRepository,
            OrderService orderService,
            RestaurantRepository restaurantRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            RiderLocationService riderLocationService
    ) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.restaurantRepository = restaurantRepository;
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.riderLocationService = riderLocationService;
    }

    @Transactional(readOnly = true)
    public OrderSnapshot fetchOrderSnapshot(UUID orderId, AuthenticatedPrincipal principal) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        orderService.assertOrderViewAuthorized(order, principal);

        RestaurantEntity restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        List<DeliveryOfferEntity> offers = deliveryOfferRepository.findByOrderIdOrderByCreatedAtDesc(orderId);

        Double riderLat = null;
        Double riderLng = null;
        Boolean riderOnline = null;
        if (order.getRiderId() != null) {
            var pos = riderLocationService.getCurrentLocation(order.getRiderId());
            if (pos.isPresent()) {
                riderLat = pos.get().lat();
                riderLng = pos.get().lng();
                riderOnline = pos.get().online();
            }
        }

        int expiredOffers = (int) offers.stream()
                .filter(o -> o.getStatus() == DeliveryOfferEntity.OfferStatus.EXPIRED)
                .count();

        Instant now = Instant.now();
        long elapsedMinutes = Duration.between(order.getPlacedAt(), now).toMinutes();
        DelayClassification classification = classifyDelay(order, offers.size(), expiredOffers, riderOnline, now);

        return new OrderSnapshot(
                order.getId(),
                order.getStatus(),
                order.getPaymentStatus(),
                restaurant != null ? restaurant.getName() : "Restaurant",
                order.getRiderId(),
                riderLat,
                riderLng,
                riderOnline,
                order.getEtaSeconds(),
                elapsedMinutes,
                offers.size(),
                expiredOffers,
                classification
        );
    }

    private DelayClassification classifyDelay(
            OrderEntity order,
            int totalOffers,
            int expiredOffers,
            Boolean riderOnline,
            Instant now
    ) {
        return switch (order.getStatus()) {
            case DELIVERED -> DelayClassification.DELIVERED;
            case CANCELLED -> DelayClassification.CANCELLED;
            case PLACED -> {
                if (order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
                    yield DelayClassification.AWAITING_PAYMENT;
                }
                yield Duration.between(order.getPlacedAt(), now).toMinutes() >= 5
                        ? DelayClassification.RESTAURANT_ACCEPTANCE_DELAY
                        : DelayClassification.ON_TRACK;
            }
            case ACCEPTED -> {
                Instant base = order.getAcceptedAt() != null ? order.getAcceptedAt() : order.getPlacedAt();
                yield Duration.between(base, now).toMinutes() >= 15
                        ? DelayClassification.KITCHEN_PREP_DELAY
                        : DelayClassification.ON_TRACK;
            }
            case READY -> {
                if (order.getRiderId() == null) {
                    yield expiredOffers > 0
                            ? DelayClassification.RIDER_OFFER_TIMEOUT_OR_REASSIGNING
                            : DelayClassification.DISPATCH_SEARCHING_RIDER;
                }
                if (Boolean.FALSE.equals(riderOnline)) {
                    yield DelayClassification.RIDER_OFFLINE_REASSIGNING;
                }
                yield DelayClassification.ON_TRACK;
            }
            case PICKED_UP -> {
                if (Boolean.FALSE.equals(riderOnline)) {
                    yield DelayClassification.RIDER_OFFLINE_REASSIGNING;
                }
                Instant picked = order.getPickedUpAt() != null ? order.getPickedUpAt() : order.getPlacedAt();
                yield Duration.between(picked, now).toMinutes() >= 25
                        ? DelayClassification.IN_TRANSIT_TRAFFIC_OR_DISTANCE
                        : DelayClassification.ON_TRACK;
            }
        };
    }
}
