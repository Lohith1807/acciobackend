package com.tomato.delivery.rider;

import com.tomato.delivery.auth.Role;
import com.tomato.delivery.auth.UserEntity;
import com.tomato.delivery.common.ResilientCircuitBreaker;
import com.tomato.delivery.config.AppProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.core.GeoOperations;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RiderLocationServiceResilienceTest {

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
    @DisplayName("Should trip Redis circuit breaker on outage, fall back to PostgreSQL top-K heap, and stay operational")
    void fallsBackToDatabaseDuringRedisOutage() {
        UUID riderNearId = UUID.randomUUID();
        UUID riderFarId = UUID.randomUUID();

        RiderEntity near = new RiderEntity(riderNearId, new UserEntity(UUID.randomUUID(), "n@t.com", "h", "N", Role.RIDER), 2);
        near.setOnline(true);
        near.setLastLat(12.9720);
        near.setLastLng(77.5950);
        near.setLastSeenAt(Instant.now());

        RiderEntity far = new RiderEntity(riderFarId, new UserEntity(UUID.randomUUID(), "f@t.com", "h", "F", Role.RIDER), 2);
        far.setOnline(true);
        far.setLastLat(12.9900);
        far.setLastLng(77.6100);
        far.setLastSeenAt(Instant.now());

        when(redisTemplate.opsForGeo()).thenThrow(new QueryTimeoutException("Redis down"));
        when(riderRepository.findOnlineAvailableSince(any())).thenReturn(List.of(far, near));

        // 3 consecutive Redis failures trip circuit OPEN
        for (int i = 0; i < 3; i++) {
            var candidates = service.findNearestOnlineRiders(12.9716, 77.5946, 10.0, 1);
            assertThat(candidates).hasSize(1);
            assertThat(candidates.getFirst().riderId()).isEqualTo(riderNearId);
        }
        assertThat(service.getRedisCircuitState()).isEqualTo(ResilientCircuitBreaker.State.OPEN);

        // recordPing while circuit is OPEN updates mirror and writes first-seen rider to PostgreSQL
        UUID freshRiderId = UUID.randomUUID();
        when(riderRepository.updatePresence(eq(freshRiderId), anyDouble(), anyDouble(), any())).thenReturn(1);
        service.recordPing(freshRiderId, 12.9721, 77.5951);
        verify(riderRepository, atLeastOnce()).updatePresence(eq(freshRiderId), eq(12.9721), eq(77.5951), any());
    }
}
