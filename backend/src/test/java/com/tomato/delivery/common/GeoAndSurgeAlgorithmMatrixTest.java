package com.tomato.delivery.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class GeoAndSurgeAlgorithmMatrixTest {

    @TestFactory
    @DisplayName("GeoUtils Haversine symmetry, identity, and triangle inequality across global coordinates (64 cases)")
    Stream<DynamicTest> geoUtilsCoordinateMatrix() {
        double[][] points = {
                {12.9716, 77.5946},   // Bengaluru
                {13.0358, 77.5970},   // North Bengaluru
                {28.6139, 77.2090},   // New Delhi
                {40.7128, -74.0060},  // New York
                {51.5074, -0.1278},   // London
                {35.6762, 139.6503},  // Tokyo
                {0.0, 0.0},           // Null Island
                {-33.8688, 151.2093}  // Sydney
        };

        List<DynamicTest> tests = new ArrayList<>();
        for (int i = 0; i < points.length; i++) {
            for (int j = 0; j < points.length; j++) {
                double[] a = points[i];
                double[] b = points[j];
                double[] c = points[(i + j) % points.length];
                tests.add(DynamicTest.dynamicTest("Haversine pair (" + i + "," + j + ")", () -> {
                    double dab = GeoUtils.haversineKm(a[0], a[1], b[0], b[1]);
                    double dba = GeoUtils.haversineKm(b[0], b[1], a[0], a[1]);
                    assertThat(dab).isCloseTo(dba, within(1e-9));
                    assertThat(dab).isBetween(0.0, 20050.0);
                    if (a == b) {
                        assertThat(dab).isCloseTo(0.0, within(1e-9));
                    }
                    double dac = GeoUtils.haversineKm(a[0], a[1], c[0], c[1]);
                    double dcb = GeoUtils.haversineKm(c[0], c[1], b[0], b[1]);
                    assertThat(dab).isLessThanOrEqualTo(dac + dcb + 1e-6);
                }));
            }
        }
        return tests.stream();
    }

    @ParameterizedTest(name = "ETA for {0} km at {1} km/h >= 60s")
    @CsvSource({
            "0.0, 25.0, 60",
            "0.1, 25.0, 60",
            "2.5, 25.0, 360",
            "5.0, 30.0, 600",
            "10.0, 20.0, 1800",
            "10.0, 1.0, 7200"
    })
    void etaBoundaryTests(double km, double speedKmh, int expectedSec) {
        assertThat(GeoUtils.estimateTravelSeconds(km, speedKmh)).isEqualTo(expectedSec);
    }

    @TestFactory
    @DisplayName("SpatialGridSurgeIndex demand vs supply ratio matrix (60 cases)")
    Stream<DynamicTest> surgeDemandSupplyMatrix() {
        List<DynamicTest> tests = new ArrayList<>();
        for (int demand = 1; demand <= 10; demand++) {
            for (int riders = 0; riders <= 5; riders++) {
                int d = demand;
                int r = riders;
                tests.add(DynamicTest.dynamicTest("demand=" + d + ", riders=" + r, () -> {
                    SpatialGridSurgeIndex idx = new SpatialGridSurgeIndex();
                    BigDecimal last = BigDecimal.ONE;
                    for (int k = 0; k < d; k++) {
                        last = idx.recordAndComputeSurge(12.97, 77.59, r);
                    }
                    if (r == 0) {
                        assertThat(last).isEqualByComparingTo(d >= 5 ? "1.50" : "1.00");
                    } else {
                        double ratio = (double) d / r;
                        String expected = ratio >= 2.5 ? "1.50" : (ratio >= 1.2 ? "1.25" : "1.00");
                        assertThat(last).isEqualByComparingTo(expected);
                    }
                }));
            }
        }
        return tests.stream();
    }

    @Test
    @DisplayName("SpatialGridSurgeIndex evicts gracefully when exceeding MAX_CELLS")
    void surgeIndexBoundedCellEviction() {
        SpatialGridSurgeIndex idx = new SpatialGridSurgeIndex();
        for (int i = 0; i < 4200; i++) {
            idx.recordAndComputeSurge((i % 180) - 90.0, ((i * 7) % 360) - 180.0, 5);
        }
        assertThat(idx.recordAndComputeSurge(12.97, 77.59, 5)).isEqualByComparingTo("1.00");
    }

    @Test
    @DisplayName("ResilientCircuitBreaker re-opens immediately if HALF_OPEN probe fails")
    void circuitBreakerReopensOnProbeFailure() throws Exception {
        ResilientCircuitBreaker cb = new ResilientCircuitBreaker(2, 500L);
        cb.recordFailure();
        cb.recordFailure();
        assertThat(cb.getState()).isEqualTo(ResilientCircuitBreaker.State.OPEN);

        Thread.sleep(550L);
        assertThat(cb.allowRequest()).isTrue();
        assertThat(cb.getState()).isEqualTo(ResilientCircuitBreaker.State.HALF_OPEN);

        cb.recordFailure();
        assertThat(cb.getState()).isEqualTo(ResilientCircuitBreaker.State.OPEN);
        assertThat(cb.allowRequest()).isFalse();
    }
}
