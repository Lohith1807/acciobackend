package com.tomato.delivery.dispatch;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class RouteBatchOptimizerTest {

    @Test
    @DisplayName("Should produce near-zero marginal detour when second order lies directly along primary route")
    void computesLowDetourForCollinearRoute() {
        var rider = new RouteBatchOptimizer.GeoPoint(12.9700, 77.5900);
        var r1 = new RouteBatchOptimizer.GeoPoint(12.9750, 77.5950);
        var r2 = new RouteBatchOptimizer.GeoPoint(12.9800, 77.6000);
        var d2 = new RouteBatchOptimizer.GeoPoint(12.9850, 77.6050);
        var d1 = new RouteBatchOptimizer.GeoPoint(12.9900, 77.6100);

        double detourKm = RouteBatchOptimizer.computeMinMarginalDetourKm(rider, r1, d1, false, r2, d2);
        assertThat(detourKm).isLessThan(0.2);
    }

    @Test
    @DisplayName("Should compute higher detour when second order is in the opposite direction")
    void computesHighDetourForOppositeDirection() {
        var rider = new RouteBatchOptimizer.GeoPoint(12.9700, 77.5900);
        var r1 = new RouteBatchOptimizer.GeoPoint(12.9800, 77.6000);
        var d1 = new RouteBatchOptimizer.GeoPoint(13.0200, 77.6400);
        var r2 = new RouteBatchOptimizer.GeoPoint(12.9300, 77.5500);
        var d2 = new RouteBatchOptimizer.GeoPoint(12.9100, 77.5300);

        double detourKm = RouteBatchOptimizer.computeMinMarginalDetourKm(rider, r1, d1, true, r2, d2);
        assertThat(detourKm).isGreaterThan(5.0);
    }
}
