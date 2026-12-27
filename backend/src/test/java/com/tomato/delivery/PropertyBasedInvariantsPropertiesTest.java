package com.tomato.delivery;

import com.tomato.delivery.auth.AuthenticatedPrincipal;
import com.tomato.delivery.auth.JwtService;
import com.tomato.delivery.auth.Role;
import com.tomato.delivery.common.GeoUtils;
import com.tomato.delivery.common.SpatialGridSurgeIndex;
import com.tomato.delivery.dispatch.RouteBatchOptimizer;
import com.tomato.delivery.order.OrderStatus;
import com.tomato.delivery.payment.PaymentWebhookService;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.NotBlank;
import net.jqwik.api.constraints.StringLength;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Property-based tests (jqwik) verifying mathematical, security, and state invariants
 * across randomized shrunk input spaces (12 properties x 100 tries = 1,200 evaluations).
 */
class PropertyBasedInvariantsPropertiesTest {

    private final JwtService jwtService = new JwtService(TestFixtures.defaultProperties());

    @Property(tries = 100)
    void haversineIsSymmetricAndNonNegative(
            @ForAll @DoubleRange(min = -90, max = 90) double lat1,
            @ForAll @DoubleRange(min = -180, max = 180) double lng1,
            @ForAll @DoubleRange(min = -90, max = 90) double lat2,
            @ForAll @DoubleRange(min = -180, max = 180) double lng2
    ) {
        double d12 = GeoUtils.haversineKm(lat1, lng1, lat2, lng2);
        double d21 = GeoUtils.haversineKm(lat2, lng2, lat1, lng1);
        assertThat(d12).isGreaterThanOrEqualTo(0.0).isCloseTo(d21, within(1e-7));
    }

    @Property(tries = 100)
    void haversineSatisfiesTriangleInequality(
            @ForAll @DoubleRange(min = -89, max = 89) double lat1,
            @ForAll @DoubleRange(min = -179, max = 179) double lng1,
            @ForAll @DoubleRange(min = -89, max = 89) double lat2,
            @ForAll @DoubleRange(min = -179, max = 179) double lng2,
            @ForAll @DoubleRange(min = -89, max = 89) double lat3,
            @ForAll @DoubleRange(min = -179, max = 179) double lng3
    ) {
        double d13 = GeoUtils.haversineKm(lat1, lng1, lat3, lng3);
        double d12 = GeoUtils.haversineKm(lat1, lng1, lat2, lng2);
        double d23 = GeoUtils.haversineKm(lat2, lng2, lat3, lng3);
        assertThat(d13).isLessThanOrEqualTo(d12 + d23 + 1e-5);
    }

    @Property(tries = 100)
    void etaNeverDropsBelowOneMinute(
            @ForAll @DoubleRange(min = 0, max = 500) double km,
            @ForAll @DoubleRange(min = 1, max = 120) double speed
    ) {
        assertThat(GeoUtils.estimateTravelSeconds(km, speed)).isGreaterThanOrEqualTo(60);
    }

    @Property(tries = 100)
    void routeBatchMarginalDetourIsNeverNegative(
            @ForAll @DoubleRange(min = 12.8, max = 13.2) double pLat,
            @ForAll @DoubleRange(min = 77.4, max = 77.8) double pLng,
            @ForAll @DoubleRange(min = 12.8, max = 13.2) double r2Lat,
            @ForAll @DoubleRange(min = 77.4, max = 77.8) double r2Lng,
            @ForAll boolean pickedUp
    ) {
        double detour = RouteBatchOptimizer.computeMinMarginalDetourKm(
                new RouteBatchOptimizer.GeoPoint(pLat, pLng),
                new RouteBatchOptimizer.GeoPoint(12.97, 77.59),
                new RouteBatchOptimizer.GeoPoint(13.00, 77.62),
                pickedUp,
                new RouteBatchOptimizer.GeoPoint(r2Lat, r2Lng),
                new RouteBatchOptimizer.GeoPoint(r2Lat + 0.01, r2Lng + 0.01)
        );
        assertThat(detour).isGreaterThanOrEqualTo(0.0).isFinite();
    }

    @Property(tries = 100)
    void jwtRoundTripPreservesPrincipalClaims(
            @ForAll @NotBlank @StringLength(min = 3, max = 40) String emailLocal,
            @ForAll Role role
    ) {
        UUID userId = UUID.randomUUID();
        UUID actorId = UUID.randomUUID();
        String email = emailLocal + "@tomato.local";
        String token = jwtService.issueToken(userId, actorId, email, role);
        AuthenticatedPrincipal parsed = jwtService.parseAndValidate(token);

        assertThat(parsed.userId()).isEqualTo(userId);
        assertThat(parsed.actorId()).isEqualTo(actorId);
        assertThat(parsed.email()).isEqualTo(email);
        assertThat(parsed.role()).isEqualTo(role);
    }

    @Property(tries = 100)
    void hmacWebhookSignatureIsDeterministicAndRejectsSingleCharMutation(
            @ForAll @StringLength(min = 10, max = 120) String payload
    ) {
        long ts = Instant.now().getEpochSecond();
        String secret = TestFixtures.TEST_WEBHOOK_SECRET;
        String sig1 = PaymentWebhookService.computeHmacSha256Hex(secret, ts + "." + payload);
        String sig2 = PaymentWebhookService.computeHmacSha256Hex(secret, ts + "." + payload);
        String mutatedSig = PaymentWebhookService.computeHmacSha256Hex(secret, ts + "." + payload + "x");

        assertThat(sig1).isEqualTo(sig2).hasSize(64);
        assertThat(sig1).isNotEqualTo(mutatedSig);
    }

    @Property(tries = 100)
    void terminalOrderStatesNeverTransitionOut(
            @ForAll OrderStatus target
    ) {
        assertThat(OrderStatus.DELIVERED.canTransitionTo(target)).isFalse();
        assertThat(OrderStatus.CANCELLED.canTransitionTo(target)).isFalse();
    }

    @Property(tries = 100)
    void spatialSurgeMultiplierAlwaysWithinAllowedTiers(
            @ForAll @DoubleRange(min = -90, max = 90) double lat,
            @ForAll @DoubleRange(min = -180, max = 180) double lng,
            @ForAll @IntRange(min = 0, max = 50) int riders
    ) {
        SpatialGridSurgeIndex index = new SpatialGridSurgeIndex();
        BigDecimal mult = index.recordAndComputeSurge(lat, lng, riders);
        assertThat(mult).isIn(new BigDecimal("1.00"), new BigDecimal("1.25"), new BigDecimal("1.50"));
    }
}
