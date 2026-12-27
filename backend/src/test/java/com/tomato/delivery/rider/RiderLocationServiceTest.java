package com.tomato.delivery.rider;

import com.tomato.delivery.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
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

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RiderLocationServiceTest {

    @Mock private StringRedisTemplate redisTemplate;
    @Mock private GeoOperations<String, String> geoOps;
    @Mock private ZSetOperations<String, String> zSetOps;
    @Mock private HashOperations<String, Object, Object> hashOps;
    @Mock private RiderRepository riderRepository;
    @Mock private ApplicationEventPublisher eventPublisher;

    private RiderLocationService service;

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
        service = new RiderLocationService(
                redisTemplate, riderRepository, props, eventPublisher, new DirectRiderTransactionTemplate()
        );
    }

    @Test
    @DisplayName("Should skip PostgreSQL write when rider meta key already exists in Redis")
    void avoidsDbWriteOnHighFrequencyPing() {
        UUID riderId = UUID.randomUUID();
        when(redisTemplate.hasKey("rider:meta:" + riderId)).thenReturn(true);
        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.get("rider:meta:" + riderId, "lastDbSyncMs"))
                .thenReturn(Long.toString(System.currentTimeMillis()));

        service.recordPing(riderId, 12.9716, 77.5946);

        verify(riderRepository, never()).updatePresence(any(), anyDouble(), anyDouble(), any());
        verify(geoOps).add(eq(RiderLocationService.RIDER_GEO_KEY), any(Point.class), eq(riderId.toString()));
        verify(eventPublisher).publishEvent(any(RiderLocationUpdatedEvent.class));
    }

    @Test
    @DisplayName("Should filter out riders whose last ping exceeded 60s offline threshold")
    void filtersStaleRidersInGeoQuery() {
        UUID freshRider = UUID.randomUUID();
        UUID staleRider = UUID.randomUUID();

        var freshLoc = new RedisGeoCommands.GeoLocation<>(freshRider.toString(), new Point(77.59, 12.97));
        var staleLoc = new RedisGeoCommands.GeoLocation<>(staleRider.toString(), new Point(77.60, 12.98));
        var results = new GeoResults<>(List.of(
                new GeoResult<>(freshLoc, new Distance(0.5, Metrics.KILOMETERS)),
                new GeoResult<>(staleLoc, new Distance(0.8, Metrics.KILOMETERS))
        ));

        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(geoOps.search(eq(RiderLocationService.RIDER_GEO_KEY), any(), any(Distance.class), any()))
                .thenReturn(results);
        when(zSetOps.score(
                RiderLocationService.RIDER_LAST_SEEN_KEY,
                freshRider.toString(),
                staleRider.toString()
        )).thenReturn(List.of(
                (double) Instant.now().toEpochMilli(),
                (double) Instant.now().minusSeconds(120).toEpochMilli()
        ));

        var candidates = service.findNearestOnlineRiders(12.97, 77.59, 5.0, 10);

        assertThat(candidates).hasSize(1);
        assertThat(candidates.getFirst().riderId()).isEqualTo(freshRider);
    }

    @Test
    @DisplayName("Should evict silent riders from Redis GEO and mark offline in DB on sweep")
    void sweepsSilentRiders() {
        UUID silentRider = UUID.randomUUID();
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        when(zSetOps.rangeByScore(eq(RiderLocationService.RIDER_LAST_SEEN_KEY), anyDouble(), anyDouble(), anyLong(), anyLong()))
                .thenReturn(Set.of(silentRider.toString()));

        service.sweepOfflineRiders();

        verify(geoOps).remove(RiderLocationService.RIDER_GEO_KEY, silentRider.toString());
        verify(riderRepository).markOfflineByIds(List.of(silentRider));
    }

    @Test
    @DisplayName("Should batch ZMSCORE and batch multi-rider seeding into single Redis commands")
    void batchesGeoQueriesAndMultiRiderSeeding() {
        UUID r1 = UUID.randomUUID();
        UUID r2 = UUID.randomUUID();
        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);

        service.seedInitialLocations(
                Map.of(r1, new Point(77.59, 12.97), r2, new Point(77.60, 12.98)),
                Instant.now()
        );
        verify(geoOps).add(eq(RiderLocationService.RIDER_GEO_KEY), anyMap());
        verify(zSetOps).add(eq(RiderLocationService.RIDER_LAST_SEEN_KEY), anySet());

        var loc1 = new RedisGeoCommands.GeoLocation<>(r1.toString(), new Point(77.59, 12.97));
        var loc2 = new RedisGeoCommands.GeoLocation<>(r2.toString(), new Point(77.60, 12.98));
        when(geoOps.search(eq(RiderLocationService.RIDER_GEO_KEY), any(), any(Distance.class), any()))
                .thenReturn(new GeoResults<>(List.of(
                        new GeoResult<>(loc1, new Distance(0.3, Metrics.KILOMETERS)),
                        new GeoResult<>(loc2, new Distance(0.9, Metrics.KILOMETERS))
                )));
        double nowMs = Instant.now().toEpochMilli();
        when(zSetOps.score(eq(RiderLocationService.RIDER_LAST_SEEN_KEY), any(Object[].class)))
                .thenReturn(List.of(nowMs, nowMs - 120_000.0));

        var candidates = service.findNearestOnlineRiders(12.97, 77.59, 5.0, 10);
        assertThat(candidates).hasSize(1);
        assertThat(candidates.getFirst().riderId()).isEqualTo(r1);
    }

    @Test
    @DisplayName("Should publish RiderLocationUpdatedEvent outside Redis try/catch so listener failures do not trip Redis circuit breaker")
    void listenerFailureDoesNotTripRedisCircuitBreaker() {
        UUID riderId = UUID.randomUUID();
        when(redisTemplate.hasKey("rider:meta:" + riderId)).thenReturn(true);
        when(redisTemplate.opsForGeo()).thenReturn(geoOps);
        when(redisTemplate.opsForZSet()).thenReturn(zSetOps);
        when(redisTemplate.opsForHash()).thenReturn(hashOps);
        when(hashOps.get("rider:meta:" + riderId, "lastDbSyncMs"))
                .thenReturn(Long.toString(System.currentTimeMillis()));
        doThrow(new RuntimeException("listener boom"))
                .when(eventPublisher).publishEvent(any(RiderLocationUpdatedEvent.class));

        for (int i = 0; i < 4; i++) {
            assertThatThrownBy(() -> service.recordPing(riderId, 12.9716, 77.5946))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessage("listener boom");
        }
        // Redis path still executed on the 4th call (circuit threshold is 3, proving circuit remained CLOSED)
        verify(geoOps, times(4)).add(eq(RiderLocationService.RIDER_GEO_KEY), any(Point.class), eq(riderId.toString()));
    }
}
