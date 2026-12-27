package com.tomato.delivery.dispatch;

import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.common.GeoUtils;
import com.tomato.delivery.common.RetrySupport;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderEvents;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@Service
public class DispatchService {

    private static final Logger log = LoggerFactory.getLogger(DispatchService.class);

    private final DispatchJobRepository dispatchJobRepository;
    private final DeliveryOfferRepository deliveryOfferRepository;
    private final OrderRepository orderRepository;
    private final RestaurantRepository restaurantRepository;
    private final RiderRepository riderRepository;
    private final RiderLocationService riderLocationService;
    private final AppProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;
    private final ExecutorService virtualDispatchPool = Executors.newVirtualThreadPerTaskExecutor();

    public DispatchService(
            DispatchJobRepository dispatchJobRepository,
            DeliveryOfferRepository deliveryOfferRepository,
            OrderRepository orderRepository,
            RestaurantRepository restaurantRepository,
            RiderRepository riderRepository,
            RiderLocationService riderLocationService,
            AppProperties properties,
            ApplicationEventPublisher eventPublisher,
            TransactionTemplate transactionTemplate
    ) {
        this.dispatchJobRepository = dispatchJobRepository;
        this.deliveryOfferRepository = deliveryOfferRepository;
        this.orderRepository = orderRepository;
        this.restaurantRepository = restaurantRepository;
        this.riderRepository = riderRepository;
        this.riderLocationService = riderLocationService;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.transactionTemplate = transactionTemplate;
    }

    public record OfferView(UUID offer_id, UUID order_id, Instant expires_at, Double distance_km) {}

    public record RiderOffersResponse(List<OfferView> offers) {}

    public record AcceptOfferResponse(
            UUID offer_id,
            UUID order_id,
            UUID rider_id,
            String status,
            Instant assigned_at
    ) {}

    @Transactional(readOnly = true)
    public RiderOffersResponse getActiveOffersForRider(UUID riderId) {
        List<OfferView> offers = deliveryOfferRepository.findActiveOffersForRider(riderId, Instant.now())
                .stream()
                .map(o -> new OfferView(o.getId(), o.getOrderId(), o.getExpiresAt(), o.getDistanceKm()))
                .toList();
        return new RiderOffersResponse(offers);
    }

    /**
     * Leases due dispatch jobs in a short SKIP LOCKED transaction, orders them via Binary Min-Heap,
     * and dispatches independent orders concurrently across virtual threads.
     */
    public int processDueJobs() {
        Instant now = Instant.now();
        List<UUID> leasedOrderIds = transactionTemplate.execute(status -> {
            List<DispatchJobEntity> dueJobs = dispatchJobRepository.claimDueJobs(now, properties.dispatch().batchSize());
            if (dueJobs.isEmpty()) {
                return List.of();
            }

            Map<UUID, OrderEntity> ordersById = new HashMap<>();
            List<UUID> orderIds = dueJobs.stream().map(DispatchJobEntity::getOrderId).toList();
            for (OrderEntity o : orderRepository.findAllById(orderIds)) {
                ordersById.put(o.getId(), o);
            }

            PriorityQueue<DispatchJobEntity> minHeap = new PriorityQueue<>(
                    dueJobs.size(),
                    Comparator.comparingLong(job -> computePriorityKey(job, ordersById.get(job.getOrderId()), now))
            );
            Instant leaseExpiry = now.plusSeconds(5);
            for (DispatchJobEntity job : dueJobs) {
                job.setLockedUntil(leaseExpiry);
                minHeap.offer(job);
            }
            dispatchJobRepository.saveAll(dueJobs);

            List<UUID> ordered = new ArrayList<>(dueJobs.size());
            while (!minHeap.isEmpty()) {
                ordered.add(minHeap.poll().getOrderId());
            }
            return ordered;
        });

        if (leasedOrderIds == null || leasedOrderIds.isEmpty()) {
            return 0;
        }

        if (leasedOrderIds.size() == 1) {
            dispatchSingleOrderTx(leasedOrderIds.getFirst());
            return 1;
        }

        List<CompletableFuture<Void>> futures = leasedOrderIds.stream()
                .map(orderId -> CompletableFuture.runAsync(() -> dispatchSingleOrderTx(orderId), virtualDispatchPool))
                .toList();
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        return leasedOrderIds.size();
    }

    private void dispatchSingleOrderTx(UUID orderId) {
        try {
            RetrySupport.executeWithRetry(2, 10L, () -> {
                transactionTemplate.executeWithoutResult(status ->
                        dispatchJobRepository.findByOrderId(orderId)
                                .ifPresent(job -> processSingleJob(job, Instant.now()))
                );
                return null;
            });
        } catch (Exception ex) {
            log.debug("Deferred dispatch for order {}: {}", orderId, ex.getMessage());
        }
    }

    static long computePriorityKey(DispatchJobEntity job, OrderEntity order, Instant now) {
        long dueMs = job.getNextAttemptAt().toEpochMilli();
        if (order == null) {
            return dueMs;
        }
        long ageBoostMs = Math.min(120_000L, Math.max(0L, Duration.between(order.getPlacedAt(), now).toMillis()));
        double surgeExtra = Math.max(0.0, order.getSurgeMultiplier().doubleValue() - 1.0);
        long surgeBoostMs = (long) (surgeExtra * 60_000L);
        return dueMs - ageBoostMs - surgeBoostMs;
    }

    @Transactional
    public void dispatchOrderImmediately(UUID orderId) {
        Instant now = Instant.now();
        dispatchJobRepository.claimDueJobByOrderId(orderId, now)
                .ifPresent(job -> processSingleJob(job, now));
    }

    @Transactional
    public int recoverStuckJobs() {
        Instant now = Instant.now();
        return dispatchJobRepository.recoverStuckJobs(
                now,
                now.minusSeconds(10),
                now.minusSeconds(5),
                properties.dispatch().initialRadiusKm()
        );
    }

    private void processSingleJob(DispatchJobEntity job, Instant now) {
        job.setLockedUntil(null);
        OrderEntity order = orderRepository.findByIdForUpdate(job.getOrderId()).orElse(null);
        if (order == null || order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            job.setStatus(order != null && order.getRiderId() != null
                    ? DispatchJobEntity.JobStatus.ASSIGNED
                    : DispatchJobEntity.JobStatus.CANCELLED);
            job.setUpdatedAt(now);
            dispatchJobRepository.save(job);
            return;
        }

        deliveryOfferRepository.expireTimedOutOffersForOrder(order.getId(), now);
        if (deliveryOfferRepository.existsActivePendingOfferForOrder(order.getId(), now)) {
            job.setStatus(DispatchJobEntity.JobStatus.OFFERED);
            job.setUpdatedAt(now);
            dispatchJobRepository.save(job);
            return;
        }

        RestaurantEntity restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant == null) {
            job.setStatus(DispatchJobEntity.JobStatus.EXHAUSTED);
            job.setLastError("Restaurant not found");
            job.setUpdatedAt(now);
            dispatchJobRepository.save(job);
            return;
        }

        Set<UUID> alreadyOffered = new HashSet<>(
                deliveryOfferRepository.findAttemptedRiderIdsByOrderId(order.getId())
        );

        double radiusKm = Math.min(job.getSearchRadiusKm(), properties.dispatch().maxRadiusKm());
        List<RiderLocationService.GeoCandidate> geoCandidates = riderLocationService.findNearestOnlineRiders(
                restaurant.getLat(), restaurant.getLng(), radiusKm, 40
        );

        List<UUID> candidateIds = geoCandidates.stream()
                .map(RiderLocationService.GeoCandidate::riderId)
                .filter(id -> !alreadyOffered.contains(id))
                .toList();

        RiderCandidate bestCandidate = selectBestCandidate(candidateIds, geoCandidates, order, restaurant, now);

        // If all untried nearby riders previously let offers expire, allow re-offering except PENDING/ACCEPTED
        if (bestCandidate == null && !alreadyOffered.isEmpty()) {
            Set<UUID> activeOffered = new HashSet<>(
                    deliveryOfferRepository.findActiveOfferRiderIdsByOrderId(order.getId())
            );
            List<UUID> retryCandidateIds = geoCandidates.stream()
                    .map(RiderLocationService.GeoCandidate::riderId)
                    .filter(id -> !activeOffered.contains(id))
                    .toList();
            bestCandidate = selectBestCandidate(retryCandidateIds, geoCandidates, order, restaurant, now);
        }

        if (bestCandidate == null) {
            if (radiusKm >= properties.dispatch().maxRadiusKm() && job.getAttemptCount() >= 5) {
                job.setStatus(DispatchJobEntity.JobStatus.EXHAUSTED);
                job.setLastError("No riders available up to max radius " + radiusKm + " km");
            } else {
                double nextRadius = Math.min(radiusKm * 1.5, properties.dispatch().maxRadiusKm());
                job.setStatus(DispatchJobEntity.JobStatus.QUEUED);
                job.setSearchRadiusKm(nextRadius);
                job.setNextAttemptAt(now.plusMillis(400));
                job.setLastError("No eligible online rider within " + radiusKm + " km");
            }
            job.setAttemptCount(job.getAttemptCount() + 1);
            job.setUpdatedAt(now);
            dispatchJobRepository.save(job);
            return;
        }

        Instant expiresAt = now.plusSeconds(properties.dispatch().offerTimeoutSeconds());
        DeliveryOfferEntity offer = new DeliveryOfferEntity(
                UUID.randomUUID(),
                order.getId(),
                bestCandidate.rider().getId(),
                bestCandidate.distanceKm(),
                bestCandidate.score(),
                expiresAt
        );

        try {
            deliveryOfferRepository.saveAndFlush(offer);
            job.setStatus(DispatchJobEntity.JobStatus.OFFERED);
            job.setAttemptCount(job.getAttemptCount() + 1);
            job.setNextAttemptAt(expiresAt);
            job.setLastError(null);
            job.setUpdatedAt(now);
            dispatchJobRepository.save(job);
        } catch (DataIntegrityViolationException conflict) {
            log.debug("Skipped duplicate offer creation for order {}: {}", order.getId(), conflict.getMessage());
        }
    }

    private record RiderCandidate(RiderEntity rider, double distanceKm, double score) {}

    private RiderCandidate selectBestCandidate(
            List<UUID> candidateIds,
            List<RiderLocationService.GeoCandidate> geoCandidates,
            OrderEntity newOrder,
            RestaurantEntity restaurant,
            Instant now
    ) {
        if (candidateIds.isEmpty()) {
            return null;
        }

        Map<UUID, RiderLocationService.GeoCandidate> geoById = new HashMap<>();
        for (RiderLocationService.GeoCandidate g : geoCandidates) {
            geoById.put(g.riderId(), g);
        }

        List<RiderEntity> available = riderRepository.findAvailableByIds(candidateIds);
        if (available.isEmpty()) {
            return null;
        }

        // Account for in-flight PENDING offers so burst orders spread immediately across free riders
        Map<UUID, Integer> pendingCounts = new HashMap<>();
        for (Object[] row : deliveryOfferRepository.countActivePendingByRiderIds(candidateIds, now)) {
            pendingCounts.put((UUID) row[0], ((Number) row[1]).intValue());
        }

        PriorityQueue<RiderCandidate> minHeap = new PriorityQueue<>(
                available.size(),
                Comparator.comparingDouble(RiderCandidate::score)
        );
        for (RiderEntity rider : available) {
            int pending = pendingCounts.getOrDefault(rider.getId(), 0);
            if (rider.getActiveOrderCount() + pending >= rider.getCapacity()) {
                continue;
            }
            RiderCandidate candidate = scoreCandidate(rider, pending, geoById.get(rider.getId()), newOrder, restaurant);
            if (candidate != null) {
                minHeap.offer(candidate);
            }
        }
        return minHeap.poll();
    }

    private RiderCandidate scoreCandidate(
            RiderEntity rider,
            int pendingOffers,
            RiderLocationService.GeoCandidate geo,
            OrderEntity newOrder,
            RestaurantEntity restaurant
    ) {
        if (geo == null || !rider.hasCapacity()) {
            return null;
        }
        double distToRestaurant = geo.distanceKm();
        if (rider.getActiveOrderCount() == 0) {
            // Slight penalty per already-pending offer so unencumbered riders are chosen first
            return new RiderCandidate(rider, distToRestaurant, distToRestaurant + (pendingOffers * 0.75));
        }
        if (!properties.dispatch().enableRouteBatching()) {
            return null;
        }
        List<OrderEntity> activeOrders = orderRepository.findActiveOrdersByRiderId(rider.getId());
        if (activeOrders.isEmpty()) {
            return new RiderCandidate(rider, distToRestaurant, distToRestaurant + (pendingOffers * 0.75));
        }
        OrderEntity primary = activeOrders.getFirst();
        RestaurantEntity r1Entity = restaurantRepository.findById(primary.getRestaurantId()).orElse(restaurant);
        double detourKm = RouteBatchOptimizer.computeMinMarginalDetourKm(
                new RouteBatchOptimizer.GeoPoint(geo.lat(), geo.lng()),
                new RouteBatchOptimizer.GeoPoint(r1Entity.getLat(), r1Entity.getLng()),
                new RouteBatchOptimizer.GeoPoint(primary.getDropoffLat(), primary.getDropoffLng()),
                primary.getStatus() == OrderStatus.PICKED_UP,
                new RouteBatchOptimizer.GeoPoint(restaurant.getLat(), restaurant.getLng()),
                new RouteBatchOptimizer.GeoPoint(newOrder.getDropoffLat(), newOrder.getDropoffLng())
        );
        if (detourKm > properties.dispatch().maxBatchDetourKm()) {
            return null;
        }
        double batchedScore = distToRestaurant + 0.5 + (detourKm * 0.5) + (pendingOffers * 0.75);
        return new RiderCandidate(rider, distToRestaurant, batchedScore);
    }

    /**
     * Atomically accepts a delivery offer with bounded retry on transient DB lock contention.
     */
    public AcceptOfferResponse acceptOffer(UUID riderId, UUID offerId) {
        return RetrySupport.executeWithRetry(3, 15L, () ->
                transactionTemplate.execute(status -> acceptOfferTransactional(riderId, offerId))
        );
    }

    private AcceptOfferResponse acceptOfferTransactional(UUID riderId, UUID offerId) {
        Instant now = Instant.now();

        // Read offer metadata first without locking, then enforce global lock order:
        // orders -> delivery_offers -> riders (prevents lock-order deadlocks with OrderService.updateStatus)
        DeliveryOfferEntity offerMeta = deliveryOfferRepository.findByIdAndRiderId(offerId, riderId)
                .orElseThrow(() -> DomainExceptions.notFound("OFFER_NOT_FOUND", "Offer not found for rider"));

        OrderEntity order = orderRepository.findByIdForUpdate(offerMeta.getOrderId())
                .orElseThrow(() -> DomainExceptions.notFound("ORDER_NOT_FOUND", "Order not found"));

        DeliveryOfferEntity offer = deliveryOfferRepository.findByIdAndRiderIdForUpdate(offerId, riderId)
                .orElseThrow(() -> DomainExceptions.notFound("OFFER_NOT_FOUND", "Offer not found for rider"));

        if (offer.getStatus() != DeliveryOfferEntity.OfferStatus.PENDING) {
            throw DomainExceptions.conflict(
                    "OFFER_NOT_PENDING",
                    "Offer is no longer pending (status: " + offer.getStatus() + ")"
            );
        }

        if (!offer.getExpiresAt().isAfter(now)) {
            throw DomainExceptions.conflict(
                    "OFFER_EXPIRED",
                    "Offer acceptance window of " + properties.dispatch().offerTimeoutSeconds() + "s has expired"
            );
        }

        if (order.getStatus() != OrderStatus.READY || order.getRiderId() != null) {
            throw DomainExceptions.conflict("ORDER_ALREADY_ASSIGNED", "Order is no longer available for assignment");
        }

        RiderEntity rider = riderRepository.findByIdForUpdate(riderId)
                .orElseThrow(() -> DomainExceptions.notFound("RIDER_NOT_FOUND", "Rider not found"));

        if (!rider.hasCapacity()) {
            throw DomainExceptions.conflict("RIDER_CAPACITY_EXCEEDED", "Rider has reached maximum concurrent order capacity");
        }

        offer.setStatus(DeliveryOfferEntity.OfferStatus.ACCEPTED);
        offer.setRespondedAt(now);
        deliveryOfferRepository.save(offer);
        deliveryOfferRepository.cancelOtherPendingOffers(order.getId(), offer.getId(), now);

        rider.incrementActiveOrders();
        riderRepository.save(rider);

        order.setRiderId(riderId);
        order.setAssignedAt(now);
        order.setUpdatedAt(now);
        updateEtaAfterAssignment(order, riderId);
        orderRepository.save(order);

        dispatchJobRepository.findByOrderId(order.getId()).ifPresent(job -> {
            job.setStatus(DispatchJobEntity.JobStatus.ASSIGNED);
            job.setUpdatedAt(now);
            dispatchJobRepository.save(job);
        });

        eventPublisher.publishEvent(new OrderEvents.OrderStatusChangedEvent(
                order.getId(),
                order.getStatus(),
                order.getRiderId(),
                order.getEtaSeconds(),
                now
        ));

        return new AcceptOfferResponse(offer.getId(), order.getId(), riderId, "ACCEPTED", now);
    }

    private void updateEtaAfterAssignment(OrderEntity order, UUID riderId) {
        RestaurantEntity restaurant = restaurantRepository.findById(order.getRestaurantId()).orElse(null);
        if (restaurant == null) return;
        var riderPos = riderLocationService.getCurrentLocation(riderId);
        double leg1Km = riderPos
                .map(p -> GeoUtils.haversineKm(p.lat(), p.lng(), restaurant.getLat(), restaurant.getLng()))
                .orElse(0.0);
        double leg2Km = GeoUtils.haversineKm(
                restaurant.getLat(), restaurant.getLng(),
                order.getDropoffLat(), order.getDropoffLng()
        );
        order.setEtaSeconds(GeoUtils.estimateTravelSeconds(leg1Km + leg2Km, properties.tracking().averageSpeedKmh()));
    }
}
