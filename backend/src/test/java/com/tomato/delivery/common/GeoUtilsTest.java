package com.tomato.delivery.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class GeoUtilsTest {

    @Test
    @DisplayName("Should compute Haversine distance accurately")
    void computesHaversineDistance() {
        // ~1.4 km apart in Bengaluru
        double km = GeoUtils.haversineKm(12.9716, 77.5946, 12.9816, 77.6046);
        assertThat(km).isCloseTo(1.55, within(0.25));
    }

    @Test
    @DisplayName("Should estimate sensible travel time with minimum 60s floor")
    void estimatesTravelSeconds() {
        assertThat(GeoUtils.estimateTravelSeconds(0.05, 25.0)).isEqualTo(60);
        // 5 km at 30 km/h = 10 min = 600s
        assertThat(GeoUtils.estimateTravelSeconds(5.0, 30.0)).isEqualTo(600);
    }
}
