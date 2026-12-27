package com.tomato.delivery.dispatch;

import com.tomato.delivery.common.GeoUtils;

/**
 * Precedence-constrained 2-order route optimization (TSP insertion heuristic).
 * Evaluates valid pickup-before-dropoff permutations in O(1) to find minimum marginal detour km.
 */
public final class RouteBatchOptimizer {

    private RouteBatchOptimizer() {}

    public record GeoPoint(double lat, double lng) {}

    /**
     * Computes minimum extra distance (km) added by batching order 2 (r2 -> d2) onto a rider at pos
     * already carrying order 1 (r1 -> d1, or already picked up so only d1 remains).
     */
    public static double computeMinMarginalDetourKm(
            GeoPoint riderPos,
            GeoPoint r1,
            GeoPoint d1,
            boolean order1PickedUp,
            GeoPoint r2,
            GeoPoint d2
    ) {
        if (order1PickedUp) {
            double baseline = dist(riderPos, d1);
            double opt1 = dist(riderPos, d1) + dist(d1, r2) + dist(r2, d2);
            double opt2 = dist(riderPos, r2) + dist(r2, d1) + dist(d1, d2);
            double opt3 = dist(riderPos, r2) + dist(r2, d2) + dist(d2, d1);
            return Math.max(0.0, Math.min(opt1, Math.min(opt2, opt3)) - baseline);
        }

        double baseline = dist(riderPos, r1) + dist(r1, d1);
        double best = Double.MAX_VALUE;
        // Valid precedence permutations: r1 before d1, and r2 before d2
        best = Math.min(best, path(riderPos, r1, d1, r2, d2));
        best = Math.min(best, path(riderPos, r1, r2, d1, d2));
        best = Math.min(best, path(riderPos, r1, r2, d2, d1));
        best = Math.min(best, path(riderPos, r2, r1, d1, d2));
        best = Math.min(best, path(riderPos, r2, r1, d2, d1));
        best = Math.min(best, path(riderPos, r2, d2, r1, d1));
        return Math.max(0.0, best - baseline);
    }

    private static double path(GeoPoint p0, GeoPoint p1, GeoPoint p2, GeoPoint p3, GeoPoint p4) {
        return dist(p0, p1) + dist(p1, p2) + dist(p2, p3) + dist(p3, p4);
    }

    private static double dist(GeoPoint a, GeoPoint b) {
        return GeoUtils.haversineKm(a.lat(), a.lng(), b.lat(), b.lng());
    }
}
