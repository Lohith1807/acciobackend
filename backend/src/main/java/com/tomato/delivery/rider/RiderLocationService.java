package com.tomato.delivery.rider;

import com.tomato.delivery.common.ApiException;
import com.tomato.delivery.common.DomainExceptions;
import com.tomato.delivery.common.GeoUtils;
import com.tomato.delivery.common.ResilientCircuitBreaker;
import com.tomato.delivery.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class RiderLocationService {

    private static final Logger log = LoggerFactory.getLogger(RiderLocationService.class);

    public static final String RIDER_GEO_KEY = "riders:geo";
    public static final String RIDER_LAST_SEEN_KEY = "riders:last_seen";
    private static final String RIDER_META_PREFIX = "rider:meta:";
    private static final long DB_CHECKPOINT_INTERVAL_MS = 45_000L;
    private static final long FALLBACK_DB_CHECKPOINT_INTERVAL_MS = 10_000L;
    private static final long FALLBACK_DB_REFRESH_INTERVAL_MS = 2_000L;
    private static final int OFFLINE_SWEEP_BATCH = 500;

    private final StringRedisTemplate redisTemplate;
    private final RiderRepository riderRepository;
    private final AppProperties properties;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactionTemplate;
    private final ResilientCircuitBreaker redisBreaker;
    private final ConcurrentHashMap<UUID, CachedRiderPos> localMirror = new ConcurrentHashMap<>();
    private final AtomicLong lastFallbackRefreshMs = new AtomicLong(0L);

    @Autowired
    public RiderLocationService(
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            AppProperties properties,
            ApplicationEventPublisher eventPublisher,
            TransactionTemplate transactionTemplate
    ) {
        this(redisTemplate, riderRepository, properties, eventPublisher, transactionTemplate,
                new ResilientCircuitBreaker(3, 10_000L));
    }

    RiderLocationService(
            StringRedisTemplate redisTemplate,
            RiderRepository riderRepository,
            AppProperties properties,
            ApplicationEventPublisher eventPublisher,
            TransactionTemplate transactionTemplate,
            ResilientCircuitBreaker redisBreaker
    ) {
        this.redisTemplate = redisTemplate;
        this.riderRepository = riderRepository;
        this.properties = properties;
        this.eventPublisher = eventPublisher;
        this.transactionTemplate = transactionTemplate;
        this.redisBreaker = redisBreaker;
    }

    public record GeoCandidate(UUID riderId, double lat, double lng, double distanceKm) {}

    public record RiderGeoPoint(double lat, double lng, Instant lastSeenAt, boolean online) {}

    private record CachedRiderPos(double lat, double lng, long lastSeenMs, long lastDbSyncMs) {}

    public ResilientCircuitBreaker.State getRedisCircuitState() {
        return redisBreaker.getState();
    }

    /**
     * Records a high-frequency GPS ping in Redis GEO + ZSET without per-ping DB writes.
     * Maintains an O(1) in-memory mirror and falls back to throttled PostgreSQL updates if Redis is down.
     */
    public Instant recordPing(UUID riderId, double lat, double lng) {
        Instant now = Instant.now();
        long nowMs = now.toEpochMilli();
        String riderKey = riderId.toString();
        String metaKey = RIDER_META_PREFIX + riderKey;

        boolean updatedViaRedis = false;
        if (redisBreaker.allowRequest()) {
            try {
                boolean knownOnline = Boolean.TRUE.equals(redisTemplate.hasKey(metaKey));
                if (!knownOnline) {
                    if (!riderRepository.existsById(riderId)) {
                        throw DomainExceptions.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId);
                    }
                    markOnlineInDb(riderId, lat, lng, now);
                } else {
                    syncDbCheckpointIfDue(riderId, metaKey, lat, lng, now);
                }

                writeRedisLocation(riderKey, lat, lng, now, !knownOnline ? nowMs : null);
                localMirror.put(riderId, new CachedRiderPos(lat, lng, nowMs, nowMs));
                if (redisBreaker.recordSuccess()) {
                    resyncFromDatabaseSafe();
                }
                updatedViaRedis = true;
            } catch (ApiException ex) {
                throw ex;
            } catch (RuntimeException redisEx) {
                redisBreaker.recordFailure();
                log.warn("Redis unavailable during recordPing; using in-memory mirror + throttled PostgreSQL: {}", redisEx.getMessage());
            }
        }

        if (!updatedViaRedis) {
            // Resilient fallback when Redis circuit is OPEN: update in-memory mirror in O(1),
            // throttle PostgreSQL writes to once every 10s per rider.
            CachedRiderPos prev = localMirror.get(riderId);
            long lastDbSync = prev != null ? prev.lastDbSyncMs() : 0L;
            if (prev == null || (nowMs - lastDbSync >= FALLBACK_DB_CHECKPOINT_INTERVAL_MS)) {
                int updated = markOnlineInDb(riderId, lat, lng, now);
                if (updated == 0 && !riderRepository.existsById(riderId)) {
                    throw DomainExceptions.notFound("RIDER_NOT_FOUND", "Rider not found: " + riderId);
                }
                lastDbSync = nowMs;
            }
            localMirror.put(riderId, new CachedRiderPos(lat, lng, nowMs, lastDbSync));
        }

        eventPublisher.publishEvent(new RiderLocationUpdatedEvent(riderId, lat, lng, now));
        return now;
    }

    public void seedInitialLocations(Map<UUID, Point> riderPoints, Instant timestamp) {
        if (riderPoints.isEmpty()) {
            return;
        }
        long tsMs = timestamp.toEpochMilli();
        for (Map.Entry<UUID, Point> entry : riderPoints.entrySet()) {
            Point p = entry.getValue();
            localMirror.put(entry.getKey(), new CachedRiderPos(p.getY(), p.getX(), tsMs, tsMs));
        }
        if (!redisBreaker.allowRequest()) {
            return;
        }
        if (riderPoints.size() == 1) {
            for (Map.Entry<UUID, Point> entry : riderPoints.entrySet()) {
                Point p = entry.getValue();
                writeRedisLocation(entry.getKey().toString(), p.getY(), p.getX(), timestamp, tsMs);
            }
            return;
        }
        Map<String, Point> geoPoints = new HashMap<>(riderPoints.size() * 2);
        Set<ZSetOperations.TypedTuple<String>> seenTuples = new HashSet<>(riderPoints.size() * 2);
        for (Map.Entry<UUID, Point> entry : riderPoints.entrySet()) {
            String key = entry.getKey().toString();
            geoPoints.put(key, entry.getValue());
            seenTuples.add(new DefaultTypedTuple<>(key, (double) tsMs));
        }
        redisTemplate.opsForGeo().add(RIDER_GEO_KEY, geoPoints);
        redisTemplate.opsForZSet().add(RIDER_LAST_SEEN_KEY, seenTuples);
    }

    private void syncDbCheckpointIfDue(UUID riderId, String metaKey, double lat, double lng, Instant now) {
        Object lastSyncObj = redisTemplate.opsForHash().get(metaKey, "lastDbSyncMs");
        long nowMs = now.toEpochMilli();
        long lastSyncMs = lastSyncObj != null ? parseLongSafe(lastSyncObj.toString(), 0L) : 0L;
        if (nowMs - lastSyncMs >= DB_CHECKPOINT_INTERVAL_MS) {
            markOnlineInDb(riderId, lat, lng, now);
            redisTemplate.opsForHash().put(metaKey, "lastDbSyncMs", Long.toString(nowMs));
        }
    }

    private void writeRedisLocation(String riderKey, double lat, double lng, Instant now, Long dbSyncMs) {
        long nowMs = now.toEpochMilli();
        String metaKey = RIDER_META_PREFIX + riderKey;
        long ttlSeconds = Math.max(120L, properties.rider().offlineThresholdSeconds() * 2);

        redisTemplate.opsForGeo().add(RIDER_GEO_KEY, new Point(lng, lat), riderKey);
        redisTemplate.opsForZSet().add(RIDER_LAST_SEEN_KEY, riderKey, nowMs);
        if (dbSyncMs != null) {
            redisTemplate.opsForHash().putAll(metaKey, Map.of(
                    "lat", Double.toString(lat),
                    "lng", Double.toString(lng),
                    "lastSeenMs", Long.toString(nowMs),
                    "lastDbSyncMs", Long.toString(dbSyncMs),
                    "online", "true"
            ));
        } else {
            redisTemplate.opsForHash().putAll(metaKey, Map.of(
                    "lat", Double.toString(lat),
                    "lng", Double.toString(lng),
                    "lastSeenMs", Long.toString(nowMs),
                    "online", "true"
            ));
        }
        redisTemplate.expire(metaKey, Duration.ofSeconds(ttlSeconds));
    }

    protected int markOnlineInDb(UUID riderId, double lat, double lng, Instant seenAt) {
        Integer updated = transactionTemplate.execute(status ->
                riderRepository.updatePresence(riderId, lat, lng, seenAt)
        );
        return updated != null ? updated : 0;
    }

    /**
     * Queries Redis GEO for nearest riders within radiusKm (O(N + log M)).
     * Falls back to in-memory spatial mirror / PostgreSQL + Top-K Max-Heap selection (O(N log K)).
     */
    public List<GeoCandidate> findNearestOnlineRiders(double lat, double lng, double radiusKm, int limit) {
        if (redisBreaker.allowRequest()) {
            try {
                GeoResults<RedisGeoCommands.GeoLocation<String>> results = redisTemplate.opsForGeo().search(
                        RIDER_GEO_KEY,
                        GeoReference.fromCoordinate(lng, lat),
                        new Distance(radiusKm, Metrics.KILOMETERS),
                        RedisGeoCommands.GeoSearchCommandArgs.newGeoSearchArgs()
                                .includeDistance()
                                .includeCoordinates()
                                .sortAscending()
                                .limit(limit)
                );
                if (redisBreaker.recordSuccess()) {
                    resyncFromDatabaseSafe();
                }
                if (results == null) {
                    return List.of();
                }

                long cutoffMs = Instant.now().minusSeconds(properties.rider().offlineThresholdSeconds()).toEpochMilli();
                List<String> members = new ArrayList<>();
                List<GeoResult<RedisGeoCommands.GeoLocation<String>>> validResults = new ArrayList<>();
                for (GeoResult<RedisGeoCommands.GeoLocation<String>> r : results) {
                    RedisGeoCommands.GeoLocation<String> content = r.getContent();
                    if (content != null && content.getName() != null) {
                        members.add(content.getName());
                        validResults.add(r);
                    }
                }
                List<Double> batchScores = members.isEmpty()
                        ? List.of()
                        : redisTemplate.opsForZSet().score(RIDER_LAST_SEEN_KEY, members.toArray());
                boolean useBatch = batchScores != null && batchScores.size() == members.size();

                List<GeoCandidate> candidates = new ArrayList<>();
                for (int i = 0; i < validResults.size(); i++) {
                    GeoResult<RedisGeoCommands.GeoLocation<String>> r = validResults.get(i);
                    RedisGeoCommands.GeoLocation<String> content = r.getContent();
                    String member = members.get(i);
                    Double lastSeenScore = useBatch
                            ? batchScores.get(i)
                            : redisTemplate.opsForZSet().score(RIDER_LAST_SEEN_KEY, member);
                    if (lastSeenScore == null || lastSeenScore < cutoffMs) {
                        continue;
                    }
                    Point p = content.getPoint();
                    double candidateLat = p != null ? p.getY() : lat;
                    double candidateLng = p != null ? p.getX() : lng;
                    double distKm = r.getDistance() != null ? r.getDistance().getValue() : 0.0;
                    candidates.add(new GeoCandidate(UUID.fromString(member), candidateLat, candidateLng, distKm));
                }
                return candidates;
            } catch (RuntimeException redisEx) {
                redisBreaker.recordFailure();
                log.warn("Redis GEO search failed; using sub-ms Top-K Max-Heap fallback: {}", redisEx.getMessage());
            }
        }

        return findNearestFromFallback(lat, lng, radiusKm, limit);
    }

    /**
     * Sub-millisecond Top-K Max-Heap selection over live in-memory rider mirror (hydrated from DB if empty).
     * Complexity: O(N log K) time, O(K) space.
     */
    private List<GeoCandidate> findNearestFromFallback(double lat, double lng, double radiusKm, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        Instant cutoff = Instant.now().minusSeconds(properties.rider().offlineThresholdSeconds());
        long cutoffMs = cutoff.toEpochMilli();
        long nowMs = System.currentTimeMillis();
        long lastRefresh = lastFallbackRefreshMs.get();

        if (localMirror.isEmpty()
                || (nowMs - lastRefresh >= FALLBACK_DB_REFRESH_INTERVAL_MS
                && lastFallbackRefreshMs.compareAndSet(lastRefresh, nowMs))) {
            lastFallbackRefreshMs.set(nowMs);
            List<RiderEntity> active = riderRepository.findOnlineAvailableSince(cutoff);
            Set<UUID> activeIds = new HashSet<>(active.size());
            for (RiderEntity r : active) {
                activeIds.add(r.getId());
                long seenMs = r.getLastSeenAt() != null ? r.getLastSeenAt().toEpochMilli() : cutoffMs;
                localMirror.compute(r.getId(), (id, existing) ->
                        existing != null && existing.lastSeenMs() > seenMs
                                ? existing
                                : new CachedRiderPos(r.getLastLat(), r.getLastLng(), seenMs, seenMs)
                );
            }
            // Evict entries that predated this refresh if DB no longer considers them online/available
            localMirror.entrySet().removeIf(e ->
                    !activeIds.contains(e.getKey()) && e.getValue().lastSeenMs() < nowMs - 1_000L
            );
        }

        PriorityQueue<GeoCandidate> maxHeap = new PriorityQueue<>(
                limit + 1,
                Comparator.comparingDouble(GeoCandidate::distanceKm).reversed()
        );
        for (Map.Entry<UUID, CachedRiderPos> entry : localMirror.entrySet()) {
            CachedRiderPos pos = entry.getValue();
            if (pos.lastSeenMs() < cutoffMs) {
                continue;
            }
            double distKm = GeoUtils.haversineKm(lat, lng, pos.lat(), pos.lng());
            if (distKm <= radiusKm) {
                maxHeap.offer(new GeoCandidate(entry.getKey(), pos.lat(), pos.lng(), distKm));
                if (maxHeap.size() > limit) {
                    maxHeap.poll();
                }
            }
        }
        List<GeoCandidate> sorted = new ArrayList<>(maxHeap);
        sorted.sort(Comparator.comparingDouble(GeoCandidate::distanceKm));
        return sorted;
    }

    public Optional<RiderGeoPoint> getCurrentLocation(UUID riderId) {
        // Always query shared Redis GEO first when healthy for multi-instance consistency
        if (redisBreaker.allowRequest()) {
            try {
                String riderKey = riderId.toString();
                Double score = redisTemplate.opsForZSet().score(RIDER_LAST_SEEN_KEY, riderKey);
                if (score != null) {
                    long cutoffMs = Instant.now().minusSeconds(properties.rider().offlineThresholdSeconds()).toEpochMilli();
                    boolean online = score >= cutoffMs;
                    List<Point> positions = redisTemplate.opsForGeo().position(RIDER_GEO_KEY, riderKey);
                    if (positions != null && !positions.isEmpty() && positions.getFirst() != null) {
                        Point p = positions.getFirst();
                        redisBreaker.recordSuccess();
                        return Optional.of(new RiderGeoPoint(p.getY(), p.getX(), Instant.ofEpochMilli(score.longValue()), online));
                    }
                }
            } catch (RuntimeException redisEx) {
                redisBreaker.recordFailure();
            }
        }

        CachedRiderPos cached = localMirror.get(riderId);
        if (cached != null) {
            long cutoffMs = Instant.now().minusSeconds(properties.rider().offlineThresholdSeconds()).toEpochMilli();
            return Optional.of(new RiderGeoPoint(
                    cached.lat(), cached.lng(), Instant.ofEpochMilli(cached.lastSeenMs()), cached.lastSeenMs() >= cutoffMs
            ));
        }

        return riderRepository.findById(riderId)
                .filter(r -> r.getLastLat() != null && r.getLastLng() != null)
                .map(r -> new RiderGeoPoint(r.getLastLat(), r.getLastLng(), r.getLastSeenAt(), r.isOnline()));
    }

    /**
     * Periodically detects riders silent for > offlineThresholdSeconds (default 60s),
     * evicts them in bounded batches from Redis GEO + local mirror, and marks them offline in PostgreSQL.
     * Deliberately avoids wrapping Redis network calls inside a JDBC transaction.
     */
    @Scheduled(fixedDelayString = "${app.rider.offline-sweep-interval-ms:5000}")
    public void sweepOfflineRiders() {
        Instant cutoff = Instant.now().minusSeconds(properties.rider().offlineThresholdSeconds());
        long cutoffMs = cutoff.toEpochMilli();

        localMirror.entrySet().removeIf(e -> e.getValue().lastSeenMs() < cutoffMs);

        List<UUID> evictedFromRedis = List.of();
        if (redisBreaker.allowRequest()) {
            try {
                Set<String> staleMembers = redisTemplate.opsForZSet()
                        .rangeByScore(RIDER_LAST_SEEN_KEY, Double.NEGATIVE_INFINITY, (double) cutoffMs, 0, OFFLINE_SWEEP_BATCH);

                if (staleMembers != null && !staleMembers.isEmpty()) {
                    String[] membersArray = staleMembers.toArray(String[]::new);
                    redisTemplate.opsForGeo().remove(RIDER_GEO_KEY, membersArray);
                    redisTemplate.opsForZSet().remove(RIDER_LAST_SEEN_KEY, (Object[]) membersArray);
                    List<String> metaKeys = staleMembers.stream().map(id -> RIDER_META_PREFIX + id).toList();
                    redisTemplate.delete(metaKeys);

                    evictedFromRedis = staleMembers.stream().map(UUID::fromString).toList();
                }
                if (redisBreaker.recordSuccess()) {
                    resyncFromDatabaseSafe();
                }
            } catch (RuntimeException redisEx) {
                redisBreaker.recordFailure();
                log.warn("Redis unavailable during offline sweep; continuing with DB sweep: {}", redisEx.getMessage());
            }
        }

        final List<UUID> staleIds = evictedFromRedis;
        transactionTemplate.executeWithoutResult(status -> {
            if (!staleIds.isEmpty()) {
                int updated = riderRepository.markOfflineByIds(staleIds);
                log.debug("Marked {} silent riders offline from Redis sweep", updated);
            }
            riderRepository.markStaleRidersOffline(cutoff);
        });
    }

    private void resyncFromDatabaseSafe() {
        try {
            Instant now = Instant.now();
            Instant cutoff = now.minusSeconds(properties.rider().offlineThresholdSeconds());
            List<RiderEntity> active = riderRepository.findActiveOnlineForResync(cutoff);
            long syncMs = now.toEpochMilli();
            for (RiderEntity r : active) {
                writeRedisLocation(
                        r.getId().toString(),
                        r.getLastLat(),
                        r.getLastLng(),
                        r.getLastSeenAt() != null ? r.getLastSeenAt() : now,
                        syncMs
                );
            }
            if (!active.isEmpty()) {
                log.info("Resynced {} active online riders back into Redis GEO after recovery", active.size());
            }
        } catch (Exception ex) {
            log.warn("Deferred Redis GEO resync after recovery: {}", ex.getMessage());
        }
    }

    private static long parseLongSafe(String raw, long fallback) {
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
