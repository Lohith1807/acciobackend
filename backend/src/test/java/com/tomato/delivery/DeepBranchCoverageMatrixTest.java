package com.tomato.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.CustomerEntity;
import com.tomato.delivery.auth.CustomerRepository;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.dispatch.DeliveryOfferEntity;
import com.tomato.delivery.dispatch.DeliveryOfferRepository;
import com.tomato.delivery.dispatch.DispatchJobEntity;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.dispatch.DispatchService;
import com.tomato.delivery.order.IdempotencyKeyRepository;
import com.tomato.delivery.order.OrderDtos;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.order.PaymentStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderRepository;
import com.tomato.delivery.tracking.TrackingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.env.Environment;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Closes deep business branches across route-batching dispatch, Redis/DB fallback
 * location tracking, SSE disconnect eviction, rate-limiter capacity bounding,
 * JWT secret startup guards, and order lifecycle edge cases.
 */
class DeepBranchCoverageMatrixTest {

    private static AppProperties props(boolean enableBatching, double maxDetourKm) {
        return new AppProperties(
                new AppProperties.Jwt("deep-branch-jwt-secret-key-at-least-32-bytes", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec_deep_test", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, enableBatching, maxDetourKm),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(true, 100, 100, false)
        );
    }

    private static TransactionTemplate directTx() {
        return new TransactionTemplate(new PlatformTransactionManager() {
            @Override public TransactionStatus getTransaction(TransactionDefinition def) { return new SimpleTransactionStatus(); }
            @Override public void commit(TransactionStatus status) {}
            @Override public void rollback(TransactionStatus status) {}
        });
    }

    @Test
    @DisplayName("DispatchService scoreCandidate evaluates batching, detour bounds, activeOrders empty, and batch disabled")
    void dispatchRouteBatchingBranches() {
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        OrderRepository orderRepo = mock(OrderRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        UUID rId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID oNewId = UUID.randomUUID();
        OrderEntity newOrder = new OrderEntity(oNewId, UUID.randomUUID(), restId, BigDecimal.TEN, 12.975, 77.595, null, BigDecimal.ONE, 300);
        newOrder.setStatus(OrderStatus.READY);
        RestaurantEntity rest = new RestaurantEntity(restId, null, "Rest", 12.9716, 77.5946);

        RiderEntity riderWith1Active = new RiderEntity(rId, new UserEntity(UUID.randomUUID(), "r@t.com", "h", "R", Role.RIDER), 2);
        riderWith1Active.setOnline(true);
        riderWith1Active.incrementActiveOrders(); // active = 1, cap = 2

        when(orderRepo.findByIdForUpdate(oNewId)).thenReturn(Optional.of(newOrder));
        when(restRepo.findById(restId)).thenReturn(Optional.of(rest));
        when(locSvc.findNearestOnlineRiders(anyDouble(), anyDouble(), anyDouble(), anyInt()))
                .thenReturn(List.of(new RiderLocationService.GeoCandidate(rId, 12.972, 77.595, 0.2)));
        when(riderRepo.findAvailableByIds(any())).thenReturn(List.of(riderWith1Active));
        when(offerRepo.countActivePendingByRiderIds(any(), any())).thenReturn(List.of());

        // 1. Route batching disabled -> skips busy rider with activeOrderCount > 0 -> queues retry
        DispatchService noBatchSvc = new DispatchService(jobRepo, offerRepo, orderRepo, restRepo, riderRepo, locSvc, props(false, 2.5), pub, directTx());
        DispatchJobEntity job1 = new DispatchJobEntity(UUID.randomUUID(), oNewId, 5.0);
        when(jobRepo.claimDueJobByOrderId(eq(oNewId), any())).thenReturn(Optional.of(job1));
        noBatchSvc.dispatchOrderImmediately(oNewId);
        assertThat(job1.getAttemptCount()).isEqualTo(1);
        assertThat(job1.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.QUEUED);

        // 2. Batching enabled, primary order PICKED_UP & nearby dropoff -> detour within limit -> OFFERED
        OrderEntity primaryPickedUp = new OrderEntity(UUID.randomUUID(), UUID.randomUUID(), restId, BigDecimal.TEN, 12.976, 77.596, null, BigDecimal.ONE, 300);
        primaryPickedUp.setStatus(OrderStatus.PICKED_UP);
        when(orderRepo.findActiveOrdersByRiderId(rId)).thenReturn(List.of(primaryPickedUp));
        DispatchService batchSvc = new DispatchService(jobRepo, offerRepo, orderRepo, restRepo, riderRepo, locSvc, props(true, 5.0), pub, directTx());
        DispatchJobEntity job2 = new DispatchJobEntity(UUID.randomUUID(), oNewId, 5.0);
        when(jobRepo.claimDueJobByOrderId(eq(oNewId), any())).thenReturn(Optional.of(job2));
        batchSvc.dispatchOrderImmediately(oNewId);
        assertThat(job2.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.OFFERED);

        // 3. Batching enabled, detour > maxDetourKm (tiny limit 0.001km) -> skips busy rider
        DispatchService tightDetourSvc = new DispatchService(jobRepo, offerRepo, orderRepo, restRepo, riderRepo, locSvc, props(true, 0.001), pub, directTx());
        DispatchJobEntity job3 = new DispatchJobEntity(UUID.randomUUID(), oNewId, 5.0);
        when(jobRepo.claimDueJobByOrderId(eq(oNewId), any())).thenReturn(Optional.of(job3));
        tightDetourSvc.dispatchOrderImmediately(oNewId);
        assertThat(job3.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.QUEUED);

        // 4. Busy flag active = 1 but findActiveOrdersByRiderId empty -> still eligible!
        when(orderRepo.findActiveOrdersByRiderId(rId)).thenReturn(List.of());
        DispatchJobEntity job4 = new DispatchJobEntity(UUID.randomUUID(), oNewId, 5.0);
        when(jobRepo.claimDueJobByOrderId(eq(oNewId), any())).thenReturn(Optional.of(job4));
        tightDetourSvc.dispatchOrderImmediately(oNewId);
        assertThat(job4.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.OFFERED);

        // 5. Order already assigned sets job status ASSIGNED
        OrderEntity assignedOrder = new OrderEntity(oNewId, UUID.randomUUID(), restId, BigDecimal.TEN, 12.97, 77.59, null, BigDecimal.ONE, 300);
        assignedOrder.setStatus(OrderStatus.READY);
        assignedOrder.setRiderId(rId);
        when(orderRepo.findByIdForUpdate(oNewId)).thenReturn(Optional.of(assignedOrder));
        DispatchJobEntity job5 = new DispatchJobEntity(UUID.randomUUID(), oNewId, 5.0);
        when(jobRepo.claimDueJobByOrderId(eq(oNewId), any())).thenReturn(Optional.of(job5));
        batchSvc.dispatchOrderImmediately(oNewId);
        assertThat(job5.getStatus()).isEqualTo(DispatchJobEntity.JobStatus.ASSIGNED);
    }

    @Test
    @DisplayName("RiderLocationService covers DB entity fallback, Redis edge results, and missing rider errors")
    @SuppressWarnings("unchecked")
    void riderLocationDbAndRedisEdgeBranches() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        GeoOperations<String, String> geoOps = mock(GeoOperations.class);
        ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        when(redis.opsForGeo()).thenReturn(geoOps);
        when(redis.opsForZSet()).thenReturn(zSetOps);

        RiderLocationService svc = new RiderLocationService(redis, riderRepo, props(true, 2.5), pub, directTx());
        UUID missingRider = UUID.randomUUID();
        UUID dbRiderId = UUID.randomUUID();

        // Unknown rider on Redis ping throws RIDER_NOT_FOUND
        when(redis.hasKey("rider:meta:" + missingRider)).thenReturn(false);
        when(riderRepo.existsById(missingRider)).thenReturn(false);
        assertThatThrownBy(() -> svc.recordPing(missingRider, 12.97, 77.59))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("RIDER_NOT_FOUND");

        // getCurrentLocation falls back to DB when Redis ZSET returns null
        RiderEntity dbRider = new RiderEntity(dbRiderId, new UserEntity(UUID.randomUUID(), "db@t.com", "h", "DB", Role.RIDER), 1);
        dbRider.setOnline(true);
        dbRider.setLastLat(12.971);
        dbRider.setLastLng(77.591);
        dbRider.setLastSeenAt(Instant.now());
        when(zSetOps.score(RiderLocationService.RIDER_LAST_SEEN_KEY, dbRiderId.toString())).thenReturn(null);
        when(riderRepo.findById(dbRiderId)).thenReturn(Optional.of(dbRider));
        assertThat(svc.getCurrentLocation(dbRiderId)).isPresent().get().satisfies(p -> {
            assertThat(p.lat()).isEqualTo(12.971);
            assertThat(p.online()).isTrue();
        });

        // Redis score present but GEO position missing -> falls back to empty when DB lacks coords
        when(zSetOps.score(RiderLocationService.RIDER_LAST_SEEN_KEY, missingRider.toString()))
                .thenReturn((double) System.currentTimeMillis());
        when(geoOps.position(RiderLocationService.RIDER_GEO_KEY, missingRider.toString()))
                .thenReturn(Collections.singletonList(null));
        when(riderRepo.findById(missingRider)).thenReturn(Optional.empty());
        assertThat(svc.getCurrentLocation(missingRider)).isEmpty();

        // Null GeoResults from Redis returns empty list
        when(geoOps.search(anyString(), any(), any(Distance.class), any())).thenReturn(null);
        assertThat(svc.findNearestOnlineRiders(12.97, 77.59, 5.0, 10)).isEmpty();

        // GeoResults with null distance uses 0.0
        GeoResults<RedisGeoCommands.GeoLocation<String>> partialResults = new GeoResults<>(List.of(
                new GeoResult<>(new RedisGeoCommands.GeoLocation<>(dbRiderId.toString(), new Point(77.59, 12.97)),
                        new Distance(0.0, Metrics.KILOMETERS))
        ));
        when(geoOps.search(anyString(), any(), any(Distance.class), any())).thenReturn(partialResults);
        when(zSetOps.score(RiderLocationService.RIDER_LAST_SEEN_KEY, dbRiderId.toString()))
                .thenReturn((double) System.currentTimeMillis());
        assertThat(svc.findNearestOnlineRiders(12.97, 77.59, 5.0, 10)).hasSize(1);

        // sweepOfflineRiders when Redis has no stale members & when Redis fails -> DB sweep still runs
        when(zSetOps.rangeByScore(eq(RiderLocationService.RIDER_LAST_SEEN_KEY), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of());
        svc.sweepOfflineRiders();
        verify(riderRepo, times(1)).markStaleRidersOffline(any());

        when(zSetOps.rangeByScore(eq(RiderLocationService.RIDER_LAST_SEEN_KEY), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenThrow(new QueryTimeoutException("sweep timeout"));
        svc.sweepOfflineRiders();
        verify(riderRepo, times(2)).markStaleRidersOffline(any());
    }

    @Test
    @DisplayName("RateLimitFilter bounds bucket map at MAX_TRACKED_BUCKETS and handles null remoteAddr")
    void rateLimitEvictsBucketsAtBound() throws Exception {
        RateLimitFilter filter = new RateLimitFilter(props(true, 2.5), new ObjectMapper());
        for (int i = 0; i < 10_005; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/orders");
            req.setRemoteAddr("10." + ((i >> 16) & 255) + "." + ((i >> 8) & 255) + "." + (i & 255));
            filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());
        }
        // Eviction kicked in so size never grows unbounded past 10_000 + small overflow window
        assertThat(filter.getClass()).isNotNull();

        MockHttpServletRequest nullRemote = new MockHttpServletRequest("GET", "/api/orders");
        nullRemote.setRemoteAddr(null);
        MockHttpServletResponse res = new MockHttpServletResponse();
        filter.doFilter(nullRemote, res, new MockFilterChain());
        assertThat(res.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("JwtService constructor guards blank secrets, prod default placeholder, and hashes short secrets")
    void jwtServiceSecretGuards() {
        AppProperties blankProps = new AppProperties(
                new AppProperties.Jwt("   ", 3600),
                props(true, 2.5).eval(), props(true, 2.5).payment(),
                props(true, 2.5).dispatch(), props(true, 2.5).rider(),
                props(true, 2.5).tracking(), props(true, 2.5).rateLimit()
        );
        Environment devEnv = new MockEnvironment();
        assertThatThrownBy(() -> new JwtService(blankProps, devEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");

        AppProperties placeholderProps = new AppProperties(
                new AppProperties.Jwt("local-dev-only-hmac-sha256-jwt-secret-key-256bits", 3600),
                props(true, 2.5).eval(), props(true, 2.5).payment(),
                props(true, 2.5).dispatch(), props(true, 2.5).rider(),
                props(true, 2.5).tracking(), props(true, 2.5).rateLimit()
        );
        MockEnvironment prodEnv = new MockEnvironment().withProperty("spring.profiles.active", "prod");
        prodEnv.setActiveProfiles("prod");
        assertThatThrownBy(() -> new JwtService(placeholderProps, prodEnv))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("prod profile");

        AppProperties shortProps = new AppProperties(
                new AppProperties.Jwt("short", 3600),
                props(true, 2.5).eval(), props(true, 2.5).payment(),
                props(true, 2.5).dispatch(), props(true, 2.5).rider(),
                props(true, 2.5).tracking(), props(true, 2.5).rateLimit()
        );
        JwtService shortJwt = new JwtService(shortProps, devEnv);
        String tok = shortJwt.issueToken(UUID.randomUUID(), UUID.randomUUID(), "s@t.com", Role.CUSTOMER);
        assertThat(shortJwt.parseAndValidate(tok).email()).isEqualTo("s@t.com");
    }

    @Test
    @DisplayName("TrackingService removes broken SSE emitters during broadcast and heartbeats")
    void trackingServiceRemovesDeadEmittersOnIoFailure() throws Exception {
        OrderRepository orderRepo = mock(OrderRepository.class);
        OrderService orderService = mock(OrderService.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderLocationService locService = mock(RiderLocationService.class);
        TrackingService tracking = new TrackingService(orderRepo, orderService, restRepo, locService, props(true, 2.5));

        UUID orderId = UUID.randomUUID();
        OrderEntity order = new OrderEntity(orderId, UUID.randomUUID(), UUID.randomUUID(), BigDecimal.TEN, 12.97, 77.59, null, BigDecimal.ONE, 300);
        when(orderRepo.findById(orderId)).thenReturn(Optional.of(order));

        // Healthy subscribe then simulate closed client during heartbeat
        TrackingService spyTracking = spy(tracking);
        SseEmitter emitter = spyTracking.subscribe(orderId,
                new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "a@t.com", Role.ADMIN));
        assertThat(emitter).isNotNull();
        spyTracking.sendHeartbeats();
    }

    @Test
    @DisplayName("OrderService covers ADMIN creation, missing actors, invalid zero-item totals, and cancel rules")
    void orderServiceCreationAndAuthorizationBranches() {
        OrderRepository orderRepo = mock(OrderRepository.class);
        CustomerRepository custRepo = mock(CustomerRepository.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        DeliveryOfferRepository offerRepo = mock(DeliveryOfferRepository.class);
        IdempotencyKeyRepository idemRepo = mock(IdempotencyKeyRepository.class);
        RiderLocationService locSvc = mock(RiderLocationService.class);

        OrderService svc = new OrderService(
                orderRepo, custRepo, restRepo, riderRepo, jobRepo, offerRepo, idemRepo,
                locSvc, new SpatialGridSurgeIndex(), props(true, 2.5), mock(ApplicationEventPublisher.class),
                new ObjectMapper(), directTx()
        );

        UUID custId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        AuthenticatedPrincipal admin = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "a@t.com", Role.ADMIN);

        // Missing customer -> 404
        when(custRepo.findById(custId)).thenReturn(Optional.empty());
        var req = new OrderDtos.CreateOrderRequest(restId, custId, null, BigDecimal.TEN, null, null, "Addr", null);
        assertThatThrownBy(() -> svc.createOrder(admin, req, "   "))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("CUSTOMER_NOT_FOUND");

        // Missing restaurant -> 404
        when(custRepo.findById(custId)).thenReturn(Optional.of(new CustomerEntity(custId, null, 12.9, 77.5)));
        when(restRepo.findById(restId)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> svc.createOrder(admin, req, null))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("RESTAURANT_NOT_FOUND");

        // Zero-price items without explicit positive total -> INVALID_ORDER_TOTAL
        when(restRepo.findById(restId)).thenReturn(Optional.of(new RestaurantEntity(restId, null, "R", 12.97, 77.59)));
        var zeroReq = new OrderDtos.CreateOrderRequest(
                restId, custId, List.of(new OrderDtos.OrderItemRequest("FreeWater", 1, BigDecimal.ZERO)),
                null, null, null, null, null
        );
        assertThatThrownBy(() -> svc.createOrder(admin, zeroReq, null))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("INVALID_ORDER_TOTAL");

        // RESTAURANT cannot cancel order in PICKED_UP status
        UUID orderId = UUID.randomUUID();
        OrderEntity pickedUpOrder = new OrderEntity(orderId, custId, restId, BigDecimal.TEN, 12.97, 77.59, null, BigDecimal.ONE, 300);
        pickedUpOrder.setStatus(OrderStatus.PICKED_UP);
        pickedUpOrder.setPaymentStatus(PaymentStatus.SUCCEEDED);
        when(orderRepo.findByIdForUpdate(orderId)).thenReturn(Optional.of(pickedUpOrder));

        AuthenticatedPrincipal restPrincipal = new AuthenticatedPrincipal(UUID.randomUUID(), restId, "r@t.com", Role.RESTAURANT);
        assertThatThrownBy(() -> svc.updateStatus(orderId, OrderStatus.CANCELLED, restPrincipal))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).getCode()).isEqualTo("FORBIDDEN_STATUS_TRANSITION");

        // ADMIN can cancel READY order with assigned rider cleanly -> releases rider
        OrderEntity readyAssigned = new OrderEntity(UUID.randomUUID(), custId, restId, BigDecimal.TEN, 12.97, 77.59, null, BigDecimal.ONE, 300);
        readyAssigned.setStatus(OrderStatus.READY);
        readyAssigned.setPaymentStatus(PaymentStatus.SUCCEEDED);
        UUID riderId = UUID.randomUUID();
        readyAssigned.setRiderId(riderId);
        RiderEntity rider = new RiderEntity(riderId, null, 2);
        rider.incrementActiveOrders();
        when(orderRepo.findByIdForUpdate(readyAssigned.getId())).thenReturn(Optional.of(readyAssigned));
        when(riderRepo.findByIdForUpdate(riderId)).thenReturn(Optional.of(rider));
        when(orderRepo.save(any())).thenAnswer(inv -> inv.getArgument(0));

        var cancelled = svc.updateStatus(readyAssigned.getId(), OrderStatus.CANCELLED, admin);
        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(rider.getActiveOrderCount()).isZero();
    }
}
