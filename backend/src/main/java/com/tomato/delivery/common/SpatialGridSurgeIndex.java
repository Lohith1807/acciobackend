package com.tomato.delivery.common;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * O(1) spatial-grid sliding-window surge index.
 * Quantizes (lat, lng) into ~1.1 km grid cells (0.01 deg) packed into a 64-bit key,
 * tracking order velocity over a 5-minute sliding window with 1-minute ring buckets.
 */
@Component
public class SpatialGridSurgeIndex {

    private static final double CELL_DEG = 0.01;
    private static final int WINDOW_MINUTES = 5;
    private static final int MAX_CELLS = 4096;

    private final ConcurrentHashMap<Long, SlidingRingCounter> cells = new ConcurrentHashMap<>();

    public BigDecimal recordAndComputeSurge(double lat, double lng, int nearbyOnlineRiders) {
        long cellKey = packCellKey(lat, lng);
        if (cells.size() >= MAX_CELLS && !cells.containsKey(cellKey)) {
            evictOldestCells();
        }
        SlidingRingCounter counter = cells.computeIfAbsent(cellKey, ignored -> new SlidingRingCounter());
        long nowMinute = System.currentTimeMillis() / 60_000L;
        int recentDemand = counter.incrementAndSum(nowMinute);

        if (nearbyOnlineRiders <= 0 && recentDemand >= 5) {
            return new BigDecimal("1.50");
        }
        if (nearbyOnlineRiders > 0) {
            double ratio = (double) recentDemand / nearbyOnlineRiders;
            if (ratio >= 2.5) {
                return new BigDecimal("1.50");
            }
            if (ratio >= 1.2) {
                return new BigDecimal("1.25");
            }
        }
        return BigDecimal.ONE.setScale(2, RoundingMode.HALF_UP);
    }

    public int getRecentDemand(double lat, double lng) {
        SlidingRingCounter counter = cells.get(packCellKey(lat, lng));
        if (counter == null) {
            return 0;
        }
        return counter.sum(System.currentTimeMillis() / 60_000L);
    }

    static long packCellKey(double lat, double lng) {
        int latCell = (int) Math.floor(lat / CELL_DEG);
        int lngCell = (int) Math.floor(lng / CELL_DEG);
        return ((long) latCell << 32) | (lngCell & 0xFFFFFFFFL);
    }

    private void evictOldestCells() {
        long cutoffMinute = (System.currentTimeMillis() / 60_000L) - WINDOW_MINUTES;
        cells.entrySet().removeIf(e -> e.getValue().lastSeenMinute() < cutoffMinute);
        if (cells.size() >= MAX_CELLS) {
            int toRemove = cells.size() / 4;
            var it = cells.keySet().iterator();
            while (it.hasNext() && toRemove-- > 0) {
                it.next();
                it.remove();
            }
        }
    }

    private static final class SlidingRingCounter {
        private final AtomicLongArray minutes = new AtomicLongArray(WINDOW_MINUTES);
        private final AtomicIntegerArray counts = new AtomicIntegerArray(WINDOW_MINUTES);
        private volatile long lastMinute = 0L;

        int incrementAndSum(long currentMinute) {
            int idx = (int) Math.floorMod(currentMinute, WINDOW_MINUTES);
            long storedMinute = minutes.get(idx);
            if (storedMinute != currentMinute) {
                synchronized (this) {
                    if (minutes.get(idx) != currentMinute) {
                        minutes.set(idx, currentMinute);
                        counts.set(idx, 0);
                    }
                }
            }
            counts.incrementAndGet(idx);
            lastMinute = currentMinute;
            return sum(currentMinute);
        }

        int sum(long currentMinute) {
            int total = 0;
            for (int i = 0; i < WINDOW_MINUTES; i++) {
                long m = minutes.get(i);
                if (m > currentMinute - WINDOW_MINUTES && m <= currentMinute) {
                    total += counts.get(i);
                }
            }
            return total;
        }

        long lastSeenMinute() {
            return lastMinute;
        }
    }
}
