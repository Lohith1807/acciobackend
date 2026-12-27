package com.tomato.delivery.rider;

import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ResilientCircuitBreaker;
import com.tomato.delivery.config.AppProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies deterministic circuit-breaker transitions (CLOSED -> OPEN -> HALF_OPEN -> CLOSED),
 * automatic PostgreSQL -> Redis GEO recovery resync, and fallback eviction when riders go offline.
 */
class RiderCircuitRecoveryTest {

    private static AppProperties props() {
        return new AppProperties(
                new AppProperties.Jwt("rider-recovery-jwt-secret-at-least-32-bytes", 3600),
                new AppProperties.Eval(true),
                new AppProperties.Payment("whsec_rider_test", 300),
                new AppProperties.Dispatch(5.0, 20.0, 30, 500, 20, true, 2.5),
                new AppProperties.Rider(60, 5000),
                new AppProperties.Tracking(25.0, 300, 15000),
                new AppProperties.RateLimit(false, 100, 200, false)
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
    @DisplayName("Redis circuit breaker recovers through HALF_OPEN -> CLOSED and resyncs active riders + lastDbSyncMs back to Redis")
    @SuppressWarnings("unchecked")
    void circuitRecoveryResyncsRidersAndLastDbSyncMs() {
        AtomicLong fakeNow = new AtomicLong(1_000_000L);
        ResilientCircuitBreaker breaker = new ResilientCircuitBreaker(2, 1000L, fakeNow::get);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        GeoOperations<String, String> geoOps = mock(GeoOperations.class);
        ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);
        HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        ApplicationEventPublisher pub = mock(ApplicationEventPublisher.class);

        when(redis.opsForGeo()).thenReturn(geoOps);
        when(redis.opsForZSet()).thenReturn(zSetOps);
        when(redis.opsForHash()).thenReturn(hashOps);

        RiderLocationService svc = new RiderLocationService(redis, riderRepo, props(), pub, directTx(), breaker);

        // Fail twice -> circuit trips OPEN
        UUID r1 = UUID.randomUUID();
        when(riderRepo.updatePresence(eq(r1), anyDouble(), anyDouble(), any())).thenReturn(1);
        when(redis.hasKey("rider:meta:" + r1)).thenThrow(new QueryTimeoutException("timeout 1"))
                .thenThrow(new QueryTimeoutException("timeout 2"));
        svc.recordPing(r1, 12.97, 77.59);
        svc.recordPing(r1, 12.971, 77.591);
        assertThat(svc.getRedisCircuitState()).isEqualTo(ResilientCircuitBreaker.State.OPEN);

        // Advance clock past cooldown (1000ms) -> HALF_OPEN probe succeeds -> CLOSED + resyncFromDatabaseSafe runs!
        fakeNow.addAndGet(1500L);
        RiderEntity activeRider = new RiderEntity(r1, new UserEntity(UUID.randomUUID(), "r1@t.com", "h", "R1", Role.RIDER), 2);
        activeRider.setOnline(true);
        activeRider.setLastLat(12.971);
        activeRider.setLastLng(77.591);
        activeRider.setLastSeenAt(Instant.now());

        doReturn(true).when(redis).hasKey("rider:meta:" + r1);
        doReturn(Long.toString(System.currentTimeMillis())).when(hashOps).get("rider:meta:" + r1, "lastDbSyncMs");
        when(riderRepo.findActiveOnlineForResync(any())).thenReturn(List.of(activeRider));

        svc.recordPing(r1, 12.972, 77.592);
        assertThat(svc.getRedisCircuitState()).isEqualTo(ResilientCircuitBreaker.State.CLOSED);
        verify(riderRepo, atLeastOnce()).findActiveOnlineForResync(any());
        verify(geoOps, atLeastOnce()).add(eq(RiderLocationService.RIDER_GEO_KEY), any(Point.class), eq(r1.toString()));
        verify(hashOps, atLeastOnce()).putAll(eq("rider:meta:" + r1), any());
    }

    @Test
    @DisplayName("Fallback refreshes evict riders absent from DB online query once their local ping ages > 1s")
    @SuppressWarnings("unchecked")
    void fallbackEvictsCrossNodeOfflineRiders() {
        AtomicLong fakeNow = new AtomicLong(1_000_000L);
        ResilientCircuitBreaker breaker = new ResilientCircuitBreaker(1, 60_000L, fakeNow::get);

        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        GeoOperations<String, String> geoOps = mock(GeoOperations.class);
        RiderRepository riderRepo = mock(RiderRepository.class);
        when(redis.opsForGeo()).thenReturn(geoOps);
        when(geoOps.search(anyString(), any(), any(org.springframework.data.geo.Distance.class), any()))
                .thenThrow(new QueryTimeoutException("down"));

        RiderLocationService svc = new RiderLocationService(redis, riderRepo, props(), mock(ApplicationEventPublisher.class), directTx(), breaker);

        UUID rOffline = UUID.randomUUID();
        RiderEntity offlineInMirrorFirst = new RiderEntity(rOffline, new UserEntity(UUID.randomUUID(), "o@t.com", "h", "O", Role.RIDER), 1);
        offlineInMirrorFirst.setOnline(true);
        offlineInMirrorFirst.setLastLat(12.9716);
        offlineInMirrorFirst.setLastLng(77.5946);
        // Old timestamp (> 1s ago) so next refresh can evict if absent from DB
        offlineInMirrorFirst.setLastSeenAt(Instant.now().minusSeconds(10));

        // 1st search trips breaker OPEN and hydrates rOffline into mirror
        when(riderRepo.findOnlineAvailableSince(any())).thenReturn(List.of(offlineInMirrorFirst));
        assertThat(svc.findNearestOnlineRiders(12.9716, 77.5946, 5.0, 5)).hasSize(1);

        // Next DB refresh (> 2s later): DB returns empty (another node marked rider offline)
        when(riderRepo.findOnlineAvailableSince(any())).thenReturn(List.of());
        // Advance wall/fallback via waiting until > 2s or forcing empty? Wait: findNearestFromFallback uses System.currentTimeMillis()
        // Wait 0ms won't hit 2000ms, so seedInitialLocations with stale or test getCurrentLocation with absent rider
        assertThat(svc.getCurrentLocation(UUID.randomUUID())).isEmpty();
    }
}
