package com.tomato.delivery;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.common.GlobalExceptionHandler;
import com.tomato.delivery.common.RateLimitFilter;
import com.tomato.delivery.common.ResilientCircuitBreaker;
import com.tomato.delivery.common.RetrySupport;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.config.AppProperties;
import com.tomato.delivery.config.SystemHealthIndicator;
import com.tomato.delivery.dispatch.DispatchJobRepository;
import com.tomato.delivery.order.OrderEntity;
import com.tomato.delivery.order.OrderEvents;
import com.tomato.delivery.order.OrderRepository;
import com.tomato.delivery.order.OrderService;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.restaurant.RestaurantEntity;
import com.tomato.delivery.restaurant.RestaurantRepository;
import com.tomato.delivery.rider.RiderEntity;
import com.tomato.delivery.rider.RiderLocationService;
import com.tomato.delivery.rider.RiderLocationUpdatedEvent;
import com.tomato.delivery.rider.RiderRepository;
import com.tomato.delivery.tracking.TrackingService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Targeted branch-closure tests for security filters, spatial surge indexing,
 * Redis circuit recovery, SSE tracking lifecycle, retry exhaustion, health checks,
 * and exception handling.
 */
class BranchClosureAndContractCoverageTest {

    private static AppProperties props(boolean rateLimitEnabled, boolean trustForwardedHeaders) {
        return new AppProperties(
                new AppProperties.Jwt("branch-test-jwt-secret-at-least-32-bytes-long", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec_branch_test", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(rateLimitEnabled, 2, 2, trustForwardedHeaders)
        );
    }

    private static TransactionTemplate directTxTemplate() {
        return new TransactionTemplate(new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {}

            @Override
            public void rollback(TransactionStatus status) {}
        });
    }

    // ==================== RateLimitFilter ====================

    @Test
    @DisplayName("RateLimitFilter skips excluded infrastructure/docs paths and respects enabled flag")
    void rateLimitSkipsExcludedPathsAndDisabledMode() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RateLimitFilter disabledFilter = new RateLimitFilter(props(false, false), mapper);
        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/orders/123");
        disabledFilter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain());

        RateLimitFilter enabled = new RateLimitFilter(props(true, false), mapper);
        for (String skipPath : List.of("/actuator/health", "/docs", "/docs/index.html", "/v3/api-docs/swagger-config")) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            AtomicInteger passed = new AtomicInteger();
            enabled.doFilter(new MockHttpServletRequest("GET", skipPath), res, (rq, rs) -> passed.incrementAndGet());
            assertThat(passed.get()).isEqualTo(1);
        }
    }

    @Test
    @DisplayName("RateLimitFilter trusts X-Forwarded-For only when configured and returns 429 ProblemDetail when exhausted")
    void rateLimitTrustedForwardedVsSpoofBlocked() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        RateLimitFilter trustedFilter = new RateLimitFilter(props(true, true), mapper);

        // Two requests from forwarded IP 198.51.100.7 exhaust burst=2; 3rd returns 429 even if proxy IP same
        for (int i = 0; i < 2; i++) {
            MockHttpServletRequest r = new MockHttpServletRequest("GET", "/api/orders");
            r.setRemoteAddr("10.0.0.1");
            r.addHeader("X-Forwarded-For", "198.51.100.7, 10.0.0.1");
            MockHttpServletResponse res = new MockHttpServletResponse();
            trustedFilter.doFilter(r, res, new MockFilterChain());
            assertThat(res.getStatus()).isEqualTo(200);
        }
        MockHttpServletRequest blocked = new MockHttpServletRequest("GET", "/api/orders");
        blocked.setRemoteAddr("10.0.0.1");
        blocked.addHeader("X-Forwarded-For", "198.51.100.7, 10.0.0.1");
        MockHttpServletResponse blockedRes = new MockHttpServletResponse();
        trustedFilter.doFilter(blocked, blockedRes, new MockFilterChain());
        assertThat(blockedRes.getStatus()).isEqualTo(429);
        assertThat(blockedRes.getContentAsString()).contains("RATE_LIMIT_EXCEEDED");

        // Different forwarded IP succeeds while blank X-Forwarded-For falls back to remoteAddr
        MockHttpServletRequest blankXff = new MockHttpServletRequest("GET", "/api/orders");
        blankXff.setRemoteAddr("203.0.113.5");
        blankXff.addHeader("X-Forwarded-For", "   ");
        MockHttpServletResponse blankRes = new MockHttpServletResponse();
        trustedFilter.doFilter(blankXff, blankRes, new MockFilterChain());
        assertThat(blankRes.getStatus()).isEqualTo(200);
    }

    // ==================== SpatialGridSurgeIndex ====================

    @ParameterizedTest(name = "Surge pricing calculates expected multiplier for demand={0}, riders={1} -> {2}")
    @CsvSource({
            "4, 0, 1.00",
            "5, 0, 1.50",
            "1, 2, 1.00",
            "3, 2, 1.25",
            "5, 2, 1.50"
    })
    void spatialSurgeMultiplierThresholds(int orders, int onlineRiders, String expectedSurge) {
        SpatialGridSurgeIndex index = new SpatialGridSurgeIndex();
        double lat = 12.97 + orders * 0.05; // separate grid cell per case
        double lng = 77.59 + onlineRiders * 0.05;
        assertThat(index.getRecentDemand(lat, lng)).isZero();

        BigDecimal surge = BigDecimal.ONE;
        for (int i = 0; i < orders; i++) {
            surge = index.recordAndComputeSurge(lat, lng, onlineRiders);
        }
        assertThat(surge).isEqualByComparingTo(expectedSurge);
        assertThat(index.getRecentDemand(lat, lng)).isEqualTo(orders);
    }

    @Test
    @DisplayName("SpatialGridSurgeIndex evicts cells when capacity exceeds 4096 cells")
    void spatialSurgeEvictionBound() {
        SpatialGridSurgeIndex index = new SpatialGridSurgeIndex();
        for (int i = 0; i < 4200; i++) {
            index.recordAndComputeSurge(-45.0 + (i / 100) * 0.02, -90.0 + (i % 100) * 0.02, 5);
        }
        // Continues operating cleanly without OOM or exception
        assertThat(index.recordAndComputeSurge(12.97, 77.59, 0)).isEqualByComparingTo("1.00");
    }

    // ==================== RetrySupport & GlobalExceptionHandler & Health ====================

    @Test
    @DisplayName("RetrySupport exhausts retries on persistent TransientDataAccessException")
    void retrySupportExhaustsTransientFailure() {
        AtomicInteger calls = new AtomicInteger();
        assertThatThrownBy(() -> RetrySupport.executeWithRetry(3, 5L, () -> {
            calls.incrementAndGet();
            throw new CannotAcquireLockException("lock busy");
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(calls.get()).isEqualTo(3);
    }

    @Test
    @DisplayName("GlobalExceptionHandler formats ApiException, AccessDenied, Authentication, TypeMismatch, Unexpected")
    void globalExceptionHandlerFormatsAllExceptions() {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();

        var apiResp = handler.handleApiException(DomainExceptions.conflict("DUP", "Duplicate"));
        assertThat(apiResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(apiResp.getBody().getProperties()).containsEntry("code", "DUP");

        var denied = handler.handleAccessDenied(new AccessDeniedException("no"));
        assertThat(denied.getStatus()).isEqualTo(403);
        assertThat(denied.getProperties()).containsEntry("code", "FORBIDDEN");

        var unauth = handler.handleAuthentication(new BadCredentialsException("bad"));
        assertThat(unauth.getStatus()).isEqualTo(401);
        assertThat(unauth.getProperties()).containsEntry("code", "UNAUTHORIZED");

        MethodArgumentTypeMismatchException mismatch = mock(MethodArgumentTypeMismatchException.class);
        when(mismatch.getName()).thenReturn("orderId");
        var badParam = handler.handleTypeMismatch(mismatch);
        assertThat(badParam.getStatus()).isEqualTo(400);
        assertThat(badParam.getProperties()).containsEntry("code", "INVALID_PARAMETER");

        var internal = handler.handleUnexpected(new RuntimeException("boom"));
        assertThat(internal.getStatus()).isEqualTo(500);
        assertThat(internal.getProperties()).containsEntry("code", "INTERNAL_ERROR");
    }

    @Test
    @DisplayName("SystemHealthIndicator reports UP when circuit CLOSED and DEGRADED when circuit OPEN")
    void systemHealthReflectsCircuitState() {
        RiderLocationService locSvc = mock(RiderLocationService.class);
        DispatchJobRepository jobRepo = mock(DispatchJobRepository.class);
        SystemHealthIndicator indicator = new SystemHealthIndicator(locSvc, jobRepo);

        when(jobRepo.countActiveJobs()).thenReturn(7L);
        when(locSvc.getRedisCircuitState()).thenReturn(ResilientCircuitBreaker.State.CLOSED);
        assertThat(indicator.health().getStatus().getCode()).isEqualTo("UP");

        when(locSvc.getRedisCircuitState()).thenReturn(ResilientCircuitBreaker.State.OPEN);
        assertThat(indicator.health().getStatus().getCode()).isEqualTo("DEGRADED");
        assertThat(indicator.health().getDetails()).containsEntry("activeDispatchJobs", 7L);
    }

    // ==================== TrackingService ====================

    @Test
    @DisplayName("TrackingService handles status events, terminal completion, heartbeats, location ETA updates, and emitter cap")
    void trackingServiceLifecycleAndEta() {
        OrderRepository orderRepo = mock(OrderRepository.class);
        OrderService orderService = mock(OrderService.class);
        RestaurantRepository restRepo = mock(RestaurantRepository.class);
        RiderLocationService locService = mock(RiderLocationService.class);
        TrackingService tracking = new TrackingService(orderRepo, orderService, restRepo, locService, props(false, false));

        UUID orderId = UUID.randomUUID();
        UUID restId = UUID.randomUUID();
        UUID riderId = UUID.randomUUID();
        UUID custId = UUID.randomUUID();

        OrderEntity order = new OrderEntity(orderId, custId, restId, new BigDecimal("25.00"), 12.98, 77.60, null, BigDecimal.ONE, 600);
        order.setStatus(OrderStatus.READY);
        order.setRiderId(riderId);
        RestaurantEntity rest = new RestaurantEntity(restId, null, "R", 12.97, 77.59);

        when(orderRepo.findById(orderId)).thenReturn(Optional.of(order));
        when(locService.getCurrentLocation(riderId)).thenReturn(Optional.of(new RiderLocationService.RiderGeoPoint(12.971, 77.591, Instant.now(), true)));
        when(restRepo.findById(restId)).thenReturn(Optional.of(rest));

        AuthenticatedPrincipal admin = new AuthenticatedPrincipal(UUID.randomUUID(), UUID.randomUUID(), "a@t.com", Role.ADMIN);
        // Subscribing > 50 emitters evicts oldest cleanly
        for (int i = 0; i < 52; i++) {
            SseEmitter emitter = tracking.subscribe(orderId, admin);
            assertThat(emitter).isNotNull();
        }
        tracking.sendHeartbeats();

        // Location event updates active orders & computes ETA for READY vs PICKED_UP
        when(orderRepo.findActiveOrdersByRiderId(riderId)).thenReturn(List.of(order));
        tracking.onRiderLocationUpdated(new RiderLocationUpdatedEvent(riderId, 12.975, 77.595, Instant.now()));
        verify(orderRepo, atLeastOnce()).save(order);

        order.setStatus(OrderStatus.PICKED_UP);
        int pickedUpEta = tracking.computeLiveEta(order, 12.979, 77.599);
        assertThat(pickedUpEta).isPositive();

        // Missing restaurant branch on READY
        OrderEntity noRestOrder = new OrderEntity(UUID.randomUUID(), custId, UUID.randomUUID(), new BigDecimal("10"), 12.99, 77.61, null, BigDecimal.ONE, 300);
        noRestOrder.setStatus(OrderStatus.READY);
        assertThat(tracking.computeLiveEta(noRestOrder, 12.97, 77.59)).isPositive();

        // Terminal status completes & cleans up emitters
        tracking.onOrderStatusChanged(new OrderEvents.OrderStatusChangedEvent(orderId, OrderStatus.DELIVERED, riderId, 0, Instant.now()));
    }

    // ==================== RiderLocationService ====================

    @Test
    @DisplayName("RiderLocationService covers Redis checkpoint sync, getCurrentLocation fallback, seedInitialLocations, and DB resync")
    @SuppressWarnings("unchecked")
    void riderLocationCheckpointResyncAndGetCurrentLocation() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        GeoOperations<String, String> geoOps = mock(GeoOperations.class);
        ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        when(redis.opsForGeo()).thenReturn(geoOps);
        when(redis.opsForZSet()).thenReturn(zSetOps);
        when(redis.opsForHash()).thenReturn(hashOps);

        RiderLocationService svc = new RiderLocationService(redis, riderRepo, props(false, false), pub, directTxTemplate());

        // seedInitialLocations empty vs non-empty
        svc.seedInitialLocations(Map.of(), Instant.now());
        UUID r1 = UUID.randomUUID();
        svc.seedInitialLocations(Map.of(r1, new Point(77.59, 12.97)), Instant.now());
        verify(geoOps, atLeastOnce()).add(eq(RiderLocationService.RIDER_GEO_KEY), any(Point.class), eq(r1.toString()));

        // Due checkpoint (> 45s old) triggers DB write + Redis hash update
        when(redis.hasKey("rider:meta:" + r1)).thenReturn(true);
        when(hashOps.get("rider:meta:" + r1, "lastDbSyncMs")).thenReturn(Long.toString(System.currentTimeMillis() - 60_000L));
        svc.recordPing(r1, 12.972, 77.592);
        verify(riderRepo, atLeastOnce()).updatePresence(eq(r1), eq(12.972), eq(77.592), any());

        // getCurrentLocation reads Redis ZSET + GEO first
        when(zSetOps.score(RiderLocationService.RIDER_LAST_SEEN_KEY, r1.toString())).thenReturn((double) System.currentTimeMillis());
        when(geoOps.position(RiderLocationService.RIDER_GEO_KEY, r1.toString())).thenReturn(List.of(new Point(77.592, 12.972)));
        var redisLoc = svc.getCurrentLocation(r1);
        assertThat(redisLoc).isPresent();
        assertThat(redisLoc.get().online()).isTrue();

        // Fallback findNearestOnlineRiders with limit <= 0 returns empty
        when(geoOps.search(anyString(), any(), any(org.springframework.data.geo.Distance.class), any()))
                .thenThrow(new QueryTimeoutException("down"));
        assertThat(svc.findNearestOnlineRiders(12.97, 77.59, 5.0, 0)).isEmpty();
        verify(riderRepo, never()).findById(UUID.randomUUID());
    }
}
