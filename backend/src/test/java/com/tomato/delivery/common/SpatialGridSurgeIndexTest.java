package com.tomato.delivery.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class SpatialGridSurgeIndexTest {

    @Test
    @DisplayName("Should compute O(1) surge tiers from sliding-window cell demand vs nearby riders")
    void computesSurgeTiers() {
        SpatialGridSurgeIndex index = new SpatialGridSurgeIndex();
        double lat = 12.9716;
        double lng = 77.5946;

        // First 2 orders with 2 nearby riders -> 1.00x
        assertThat(index.recordAndComputeSurge(lat, lng, 2)).isEqualByComparingTo(new BigDecimal("1.00"));
        assertThat(index.recordAndComputeSurge(lat, lng, 2)).isEqualByComparingTo(new BigDecimal("1.00"));

        // 3rd order -> ratio 3/2 = 1.5 >= 1.2 -> 1.25x
        assertThat(index.recordAndComputeSurge(lat, lng, 2)).isEqualByComparingTo(new BigDecimal("1.25"));

        // 5th order -> ratio 5/2 = 2.5 >= 2.5 -> 1.50x
        index.recordAndComputeSurge(lat, lng, 2);
        assertThat(index.recordAndComputeSurge(lat, lng, 2)).isEqualByComparingTo(new BigDecimal("1.50"));
        assertThat(index.getRecentDemand(lat, lng)).isEqualTo(5);
    }

    @Test
    @DisplayName("Should isolate demand across distinct ~1.1km spatial grid cells")
    void isolatesCells() {
        SpatialGridSurgeIndex index = new SpatialGridSurgeIndex();
        index.recordAndComputeSurge(12.9716, 77.5946, 1);
        index.recordAndComputeSurge(12.9716, 77.5946, 1);
        assertThat(index.getRecentDemand(13.0500, 77.7000)).isZero();
    }
}
