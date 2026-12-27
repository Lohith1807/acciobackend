package com.tomato.delivery.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.CustomerEntity;
import com.tomato.delivery.auth.CustomerRepository;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.common.GeoUtils;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchJobEntity;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.hibernate.Hibernate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);
    private static final String CREATE_ORDER_ENDPOINT = "POST:/api/orders";

    private final OrderRepository orderRepository;
    private final CustomerRepository customerRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final DispatchJobRepository dispatchJobRepository;
    private final DeliveryOfferRepository deliveryOfferRepository;
    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final RiderLocationService riderLocationService;
    private final SpatialGridSurgeIndex surgeIndex;
    private final AppProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;

    public OrderService(
            OrderRepository orderRepository,
            CustomerRepository customerRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            DispatchJobRepository dispatchJobRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            IdempotencyKeyRepository idempotencyKeyRepository,
            RiderLocationService riderLocationService,
            SpatialGridSurgeIndex surgeIndex,
            AppProperties properties,
            ApplicationEventPublisher eventPublisher,
            ObjectMapper objectMapper,
            TransactionTemplate transactionTemplate
    ) {
        this.orderRepository = orderRepository;
        this.customerRepository = customerRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.dispatchJobRepository = dispatchJobRepository;
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.idempotencyKeyRepository = idempotencyKeyRepository;
        this.riderLocationService = riderLocationService;
        this.surgeIndex = surgeIndex;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
    }

    public record CreateOrderResult(OrderDtos.OrderResponse response, int httpStatus) {}

    public CreateOrderResult createOrder(
            AuthenticatedPrincipal principal,
            OrderDtos.CreateOrderRequest req,
            String idempotencyKey
    ) {
        if (principal.role() != Role.CUSTOMER && principal.role() != Role.ADMIN) {
            throw DomainExceptions.forbidden("FORBIDDEN_ROLE", "Only customers or admins can place orders");
        }

        UUID customerId = principal.role() == Role.ADMIN
                ? (req.customerId() != null ? req.customerId() : principal.actorId())
                : principal.actorId();

        String normalizedKey = idempotencyKey != null && !idempotencyKey.isBlank() ? idempotencyKey.trim() : null;
        String requestHash = normalizedKey != null ? computeRequestHash(customerId, req) : null;

        try {
            return transactionTemplate.execute(status ->
                    createOrderTransactional(customerId, req, normalizedKey, requestHash)
            );
        } catch (DataIntegrityViolationException race) {
            if (normalizedKey == null) {
                throw race;
            }
            // Inner transaction rolled back cleanly; query committed winner in a fresh transaction
            var existing = transactionTemplate.execute(status ->
                    idempotencyKeyRepository.findByActorIdAndEndpointAndIdempotencyKey(
                            customerId, CREATE_ORDER_ENDPOINT, normalizedKey
                    )
            );
            if (existing != null && existing.isPresent()) {
                return replayIdempotentResponse(existing.get(), requestHash);
            }
            throw race;
        }
    }

    private CreateOrderResult createOrderTransactional(
            UUID customerId,
            OrderDtos.CreateOrderRequest req,
            String normalizedKey,
            String requestHash
    ) {
        if (normalizedKey != null) {
            var existing = idempotencyKeyRepository.findByActorIdAndEndpointAndIdempotencyKey(
                    customerId, CREATE_ORDER_ENDPOINT, normalizedKey
            );
            if (existing.isPresent()) {
                return replayIdempotentResponse(existing.get(), requestHash);
            }
        }

        if ((req.dropoffLat() != null) != (req.dropoffLng() != null)) {
            throw DomainExceptions.badRequest(
                    "INVALID_DROPOFF_COORDINATES",
                    "Both dropoffLat and dropoffLng must be provided together"
            );
        }

        CustomerEntity customer = customerRepository.findById(customerId)
                .orElseThrow(() -> DomainExceptions.notFound("CUSTOMER_NOT_FOUND", "Customer not found"));
        RestaurantEntity restaurant = restaurantRepository.findById(req.restaurantId())
                .orElseThrow(() -> DomainExceptions.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));

        double dropoffLat = resolveDropoffLat(req, customer);
        double dropoffLng = resolveDropoffLng(req, customer);

        BigDecimal computedTotal = resolveTotal(req);
        BigDecimal surgeMultiplier = computeSurgeMultiplier(restaurant);

        double distanceKm = GeoUtils.haversineKm(restaurant.getLat(), restaurant.getLng(), dropoffLat, dropoffLng);
        int initialEta = properties.tracking().prepBufferSeconds()
                + GeoUtils.estimateTravelSeconds(distanceKm, properties.tracking().averageSpeedKmh());

        OrderEntity order = new OrderEntity(
                UUID.randomUUID(),
                customerId,
                restaurant.getId(),
                computedTotal,
                dropoffLat,
                dropoffLng,
                req.deliveryAddress(),
                surgeMultiplier,
                initialEta
        );

        if (req.items() != null && !req.items().isEmpty()) {
            for (OrderDtos.OrderItemRequest item : req.items()) {
                order.addItem(new OrderItemEntity(
                        UUID.randomUUID(),
                        item.name().trim(),
                        item.quantity(),
                        item.unitPrice().setScale(2, RoundingMode.HALF_UP)
                ));
            }
        } else {
            order.addItem(new OrderItemEntity(UUID.randomUUID(), "Food Order", 1, computedTotal));
        }

        OrderEntity saved = orderRepository.save(order);
        OrderDtos.OrderResponse responseDto = OrderDtos.OrderResponse.from(saved);

        if (normalizedKey != null) {
            try {
                String json = objectMapper.writeValueAsString(responseDto);
                idempotencyKeyRepository.saveAndFlush(new IdempotencyKeyEntity(
                        UUID.randomUUID(),
                        customerId,
                        CREATE_ORDER_ENDPOINT,
                        normalizedKey,
                        requestHash,
                        HttpStatus.CREATED.value(),
                        json
                ));
            } catch (JsonProcessingException e) {
                throw new IllegalStateException("Failed to serialize idempotency payload", e);
            }
        }

        return new CreateOrderResult(responseDto, HttpStatus.CREATED.value());
    }

    @Transactional(readOnly = true)
    public OrderDtos.OrderResponse getOrder(UUID orderId, AuthenticatedPrincipal principal) {
        OrderEntity order = orderRepository.findWithItemsById(orderId)
                .orElseThrow(() -> DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));
        assertOrderViewAuthorized(order, principal);
        return OrderDtos.OrderResponse.from(order);
    }

    public void assertOrderViewAuthorized(OrderEntity order, AuthenticatedPrincipal principal) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (principal.role()) {
            case CUSTOMER -> order.getCustomerId().equals(principal.actorId());
            case RESTAURANT -> order.getRestaurantId().equals(principal.actorId());
            case RIDER -> principal.actorId().equals(order.getRiderId());
            case ADMIN -> true;
        };
        if (!allowed) {
            throw DomainExceptions.forbidden("FORBIDDEN_ORDER_ACCESS", "You are not authorized to access this order");
        }
    }

    @Transactional
    public OrderDtos.OrderResponse updateStatus(
            UUID orderId,
            OrderStatus targetStatus,
            AuthenticatedPrincipal principal
    ) {
        OrderEntity order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found: " + orderId));

        assertTransitionAuthorized(order, targetStatus, principal);

        OrderStatus current = order.getStatus();
        if (!current.canTransitionTo(targetStatus)) {
            throw DomainExceptions.conflict(
                    "ILLEGAL_STATE_TRANSITION",
                    "Cannot transition order from " + current + " to " + targetStatus
            );
        }

        if (targetStatus == OrderStatus.ACCEPTED && order.getPaymentStatus() != PaymentStatus.SUCCEEDED) {
            throw DomainExceptions.conflict(
                    "PAYMENT_REQUIRED",
                    "Order cannot be accepted before payment succeeds"
            );
        }

        if (targetStatus == OrderStatus.PICKED_UP && order.getRiderId() == null) {
            throw DomainExceptions.conflict(
                    "RIDER_NOT_ASSIGNED",
                    "Order cannot be marked PICKED_UP before a rider is assigned"
            );
        }

        Instant now = Instant.now();
        order.setStatus(targetStatus);
        order.setUpdatedAt(now);

        switch (targetStatus) {
            case ACCEPTED -> order.setAcceptedAt(now);
            case READY -> {
                order.setReadyAt(now);
                enqueueDispatchJob(order.getId());
                eventPublisher.publishEvent(new OrderEvents.OrderReadyEvent(order.getId(), now));
            }
            case PICKED_UP -> {
                order.setPickedUpAt(now);
                recalculateEtaForPickedUp(order);
            }
            case DELIVERED -> {
                order.setDeliveredAt(now);
                order.setEtaSeconds(0);
                releaseRiderIfAssigned(order);
            }
            case CANCELLED -> {
                order.setCancelledAt(now);
                order.setEtaSeconds(null);
                if (order.getPaymentStatus() == PaymentStatus.SUCCEEDED) {
                    order.setPaymentStatus(PaymentStatus.REFUND_PENDING);
                }
                dispatchJobRepository.cancelByOrderId(order.getId(), now);
                deliveryOfferRepository.cancelAllPendingOffersForOrder(order.getId(), now);
                releaseRiderIfAssigned(order);
            }
            case PLACED -> { /* unreachable due to state machine */ }
        }

        OrderEntity saved = orderRepository.save(order);
        Hibernate.initialize(saved.getItems());

        eventPublisher.publishEvent(new OrderEvents.OrderStatusChangedEvent(
                saved.getId(),
                saved.getStatus(),
                saved.getRiderId(),
                saved.getEtaSeconds(),
                now
        ));
        return OrderDtos.OrderResponse.from(saved);
    }

    private void enqueueDispatchJob(UUID orderId) {
        if (dispatchJobRepository.findByOrderId(orderId).isEmpty()) {
            dispatchJobRepository.save(new DispatchJobEntity(
                    UUID.randomUUID(),
                    orderId,
                    properties.dispatch().initialRadiusKm()
            ));
        }
    }

    private void releaseRiderIfAssigned(OrderEntity order) {
        if (order.getRiderId() != null) {
            riderRepository.findByIdForUpdate(order.getRiderId())
                    .ifPresent(rider -> rider.decrementActiveOrders());
        }
    }

    private void recalculateEtaForPickedUp(OrderEntity order) {
        RestaurantEntity restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant != null) {
            double km = GeoUtils.haversineKm(
                    restaurant.getLat(), restaurant.getLng(),
                    order.getDropoffLat(), order.getDropoffLng()
            );
            order.setEtaSeconds(GeoUtils.estimateTravelSeconds(km, properties.tracking().averageSpeedKmh()));
        }
    }

    private void assertTransitionAuthorized(
            OrderEntity order,
            OrderStatus targetStatus,
            AuthenticatedPrincipal principal
    ) {
        if (principal.role() == Role.ADMIN) {
            return;
        }
        boolean allowed = switch (targetStatus) {
            case ACCEPTED, READY ->
                    principal.role() == Role.RESTAURANT && order.getRestaurantId().equals(principal.actorId());
            case PICKED_UP, DELIVERED ->
                    principal.role() == Role.RIDER && principal.actorId().equals(order.getRiderId());
            case CANCELLED ->
                    (principal.role() == Role.CUSTOMER && order.getCustomerId().equals(principal.actorId())
                            && (order.getStatus() == OrderStatus.PLACED || order.getStatus() == OrderStatus.ACCEPTED))
                    || (principal.role() == Role.RESTAURANT && order.getRestaurantId().equals(principal.actorId())
                            && order.getStatus() != OrderStatus.PICKED_UP);
            case PLACED -> false;
        };
        if (!allowed) {
            throw DomainExceptions.forbidden(
                    "FORBIDDEN_STATUS_TRANSITION",
                    "Role " + principal.role() + " is not allowed to set status to " + targetStatus
            );
        }
    }

    private BigDecimal resolveTotal(OrderDtos.CreateOrderRequest req) {
        if (req.items() != null && !req.items().isEmpty()) {
            BigDecimal sum = req.items().stream()
                    .map(i -> i.unitPrice().multiply(BigDecimal.valueOf(i.quantity())))
                    .reduce(BigDecimal.ZERO, BigDecimal::add)
                    .setScale(2, RoundingMode.HALF_UP);
            if (req.total() != null && sum.compareTo(req.total().setScale(2, RoundingMode.HALF_UP)) != 0) {
                throw DomainExceptions.badRequest(
                        "ORDER_TOTAL_MISMATCH",
                        "Provided total does not match sum of order items"
                );
            }
            if (sum.compareTo(BigDecimal.ZERO) > 0) {
                return sum;
            }
        }
        if (req.total() != null && req.total().compareTo(BigDecimal.ZERO) > 0) {
            return req.total().setScale(2, RoundingMode.HALF_UP);
        }
        throw DomainExceptions.badRequest("INVALID_ORDER_TOTAL", "Order must include items or a positive total");
    }

    private double resolveDropoffLat(OrderDtos.CreateOrderRequest req, CustomerEntity customer) {
        if (req.dropoffLat() != null) return req.dropoffLat();
        if (req.dropoff() != null) return req.dropoff().lat();
        return customer.getDefaultLat();
    }

    private double resolveDropoffLng(OrderDtos.CreateOrderRequest req, CustomerEntity customer) {
        if (req.dropoffLng() != null) return req.dropoffLng();
        if (req.dropoff() != null) return req.dropoff().lng();
        return customer.getDefaultLng();
    }

    private BigDecimal computeSurgeMultiplier(RestaurantEntity restaurant) {
        int nearbyRiders = 0;
        try {
            nearbyRiders = riderLocationService
                    .findNearestOnlineRiders(restaurant.getLat(), restaurant.getLng(), properties.dispatch().initialRadiusKm(), 20)
                    .size();
        } catch (RuntimeException ex) {
            // Keep O(1) surge grid working even if spatial lookup degrades
            log.debug("Spatial rider lookup degraded during surge calculation: {}", ex.getMessage());
        }
        return surgeIndex.recordAndComputeSurge(restaurant.getLat(), restaurant.getLng(), nearbyRiders);
    }

    private CreateOrderResult replayIdempotentResponse(IdempotencyKeyEntity existing, String requestHash) {
        if (!MessageDigest.isEqual(
                existing.getRequestHash().getBytes(StandardCharsets.UTF_8),
                requestHash.getBytes(StandardCharsets.UTF_8))) {
            throw DomainExceptions.conflict(
                    "IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency-Key was already used with a different request payload"
            );
        }
        try {
            OrderDtos.OrderResponse dto = objectMapper.readValue(
                    existing.getResponseBody(),
                    OrderDtos.OrderResponse.class
            );
            return new CreateOrderResult(dto, existing.getResponseStatus());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to deserialize stored idempotency response", e);
        }
    }

    private String computeRequestHash(UUID customerId, OrderDtos.CreateOrderRequest req) {
        try {
            String canonical = customerId + "|" + objectMapper.writeValueAsString(req);
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JsonProcessingException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Unable to compute idempotency hash", e);
        }
    }
}
