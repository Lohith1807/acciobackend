package com.tomato.delivery.tracking;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.common.GeoUtils;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderEvents;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderLocationUpdatedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.EventListener;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
public class TrackingService {

    private static final Logger log = LoggerFactory.getLogger(TrackingService.class);
    private static final int MAX_EMITTERS_PER_ORDER = 50;

    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> emittersByOrder = new ConcurrentHashMap<>();

    private final OrderRepository orderRepository;
    private final OrderService orderService;
    private final RestaurantRepository restaurantRepository;
    private final RiderLocationService riderLocationService;
    private final AppProperties properties;
    private final TransactionTemplate transactionTemplate;

    public TrackingService(
            OrderRepository orderRepository,
            OrderService orderService,
            RestaurantRepository restaurantRepository,
            RiderLocationService riderLocationService,
            AppProperties properties
    ) {
        this(orderRepository, orderService, restaurantRepository, riderLocationService, properties, null);
    }

    @Autowired
    public TrackingService(
            OrderRepository orderRepository,
            OrderService orderService,
            RestaurantRepository restaurantRepository,
            RiderLocationService riderLocationService,
            AppProperties properties,
            TransactionTemplate transactionTemplate
    ) {
        this.orderRepository = orderRepository;
        this.orderService = orderService;
        this.restaurantRepository = restaurantRepository;
        this.riderLocationService = riderLocationService;
        this.properties = properties;
        this.transactionTemplate = transactionTemplate;
    }

    public record TrackingEventPayload(
            String eventType,
            UUID orderId,
            OrderStatus status,
            UUID riderId,
            Double riderLat,
            Double riderLng,
            Integer etaSeconds,
            Instant timestamp
    ) {}

    public SseEmitter subscribe(UUID orderId, AuthenticatedPrincipal principal) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        orderService.assertOrderViewAuthorized(order, principal);

        SseEmitter emitter = new SseEmitter(300_000L);
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.computeIfAbsent(orderId, k -> new CopyOnWriteArrayList<>());
        if (list.size() >= MAX_EMITTERS_PER_ORDER) {
            SseEmitter oldest = list.removeFirst();
            oldest.complete();
        }
        list.add(emitter);

        Runnable cleanup = () -> removeEmitter(orderId, emitter);
        emitter.onCompletion(cleanup);
        emitter.onTimeout(cleanup);
        emitter.onError(e -> cleanup.run());

        Double lat = null;
        Double lng = null;
        if (order.getRiderId() != null) {
            var pos = riderLocationService.getCurrentLocation(order.getRiderId());
            if (pos.isPresent()) {
                lat = pos.get().lat();
                lng = pos.get().lng();
            }
        }

        TrackingEventPayload snapshot = new TrackingEventPayload(
                "tracking_snapshot",
                order.getId(),
                order.getStatus(),
                order.getRiderId(),
                lat,
                lng,
                order.getEtaSeconds(),
                Instant.now()
        );
        sendToEmitter(orderId, emitter, "tracking_snapshot", snapshot);
        if (order.getStatus().isTerminal()) {
            emitter.complete();
        }
        return emitter;
    }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onOrderStatusChanged(OrderEvents.OrderStatusChangedEvent event) {
        Double lat = null;
        Double lng = null;
        if (event.riderId() != null) {
            var pos = riderLocationService.getCurrentLocation(event.riderId());
            if (pos.isPresent()) {
                lat = pos.get().lat();
                lng = pos.get().lng();
            }
        }

        TrackingEventPayload payload = new TrackingEventPayload(
                "status_update",
                event.orderId(),
                event.status(),
                event.riderId(),
                lat,
                lng,
                event.etaSeconds(),
                event.changedAt()
        );
        broadcast(event.orderId(), "status_update", payload);

        if (event.status().isTerminal()) {
            CopyOnWriteArrayList<SseEmitter> emitters = emittersByOrder.remove(event.orderId());
            if (emitters != null) {
                emitters.forEach(SseEmitter::complete);
            }
        }
    }

    @EventListener
    public void onRiderLocationUpdated(RiderLocationUpdatedEvent event) {
        List<OrderEntity> activeOrders = orderRepository.findActiveOrdersByRiderId(event.riderId());
        if (activeOrders.isEmpty()) {
            return;
        }

        for (OrderEntity order : activeOrders) {
            int etaSeconds = computeLiveEta(order, event.lat(), event.lng());
            if (order.getEtaSeconds() == null || Math.abs(order.getEtaSeconds() - etaSeconds) >= 15) {
                try {
                    if (transactionTemplate != null) {
                        transactionTemplate.executeWithoutResult(status -> {
                            orderRepository.findById(order.getId()).ifPresent(fresh -> {
                                if (!fresh.getStatus().isTerminal()) {
                                    fresh.setEtaSeconds(etaSeconds);
                                    fresh.setUpdatedAt(event.recordedAt());
                                    orderRepository.save(fresh);
                                }
                            });
                        });
                    } else {
                        order.setEtaSeconds(etaSeconds);
                        order.setUpdatedAt(event.recordedAt());
                        orderRepository.save(order);
                    }
                } catch (OptimisticLockingFailureException ignored) {
                    log.debug("Skipped ETA update for order {} due to concurrent status transition", order.getId());
                }
            }

            TrackingEventPayload payload = new TrackingEventPayload(
                    "rider_location",
                    order.getId(),
                    order.getStatus(),
                    event.riderId(),
                    event.lat(),
                    event.lng(),
                    etaSeconds,
                    event.recordedAt()
            );
            broadcast(order.getId(), "rider_location", payload);
        }
    }

    @Scheduled(fixedDelayString = "${app.tracking.heartbeat-interval-ms:15000}")
    public void sendHeartbeats() {
        emittersByOrder.forEach((orderId, emitters) -> {
            for (SseEmitter emitter : emitters) {
                try {
                    emitter.send(SseEmitter.event().comment("keepalive"));
                } catch (IOException | IllegalStateException ex) {
                    removeEmitter(orderId, emitter);
                }
            }
        });
    }

    public int computeLiveEta(OrderEntity order, double riderLat, double riderLng) {
        double speed = properties.tracking().averageSpeedKmh();
        if (order.getStatus() == OrderStatus.PICKED_UP) {
            double remainingKm = GeoUtils.haversineKm(riderLat, riderLng, order.getDropoffLat(), order.getDropoffLng());
            return GeoUtils.estimateTravelSeconds(remainingKm, speed);
        }
        RestaurantEntity restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        double leg1Km = restaurant != null
                ? GeoUtils.haversineKm(riderLat, riderLng, restaurant.getLat(), restaurant.getLng())
                : 0.0;
        double leg2Km = restaurant != null
                ? GeoUtils.haversineKm(restaurant.getLat(), restaurant.getLng(), order.getDropoffLat(), order.getDropoffLng())
                : GeoUtils.haversineKm(riderLat, riderLng, order.getDropoffLat(), order.getDropoffLng());
        return GeoUtils.estimateTravelSeconds(leg1Km + leg2Km, speed);
    }

    private void broadcast(UUID orderId, String eventName, TrackingEventPayload payload) {
        CopyOnWriteArrayList<SseEmitter> emitters = emittersByOrder.get(orderId);
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        for (SseEmitter emitter : emitters) {
            sendToEmitter(orderId, emitter, eventName, payload);
        }
    }

    private void sendToEmitter(UUID orderId, SseEmitter emitter, String eventName, TrackingEventPayload payload) {
        try {
            emitter.send(SseEmitter.event()
                    .name(eventName)
                    .data(payload));
        } catch (IOException | IllegalStateException ex) {
            log.debug("Removing closed SSE emitter for order {}", orderId);
            removeEmitter(orderId, emitter);
        }
    }

    private void removeEmitter(UUID orderId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emittersByOrder.get(orderId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emittersByOrder.remove(orderId, list);
            }
        }
    }
}
