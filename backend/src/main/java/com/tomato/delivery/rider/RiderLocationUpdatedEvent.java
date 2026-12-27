package com.tomato.delivery.rider;

import java.time.Instant;
import java.util.UUID;

public record RiderLocationUpdatedEvent(
        UUID riderId,
        double lat,
        double lng,
        Instant recordedAt
) {}
