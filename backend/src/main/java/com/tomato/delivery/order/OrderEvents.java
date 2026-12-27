package com.tomato.delivery.order;

import java.time.Instant;
import java.util.UUID;

public final class OrderEvents {

    private OrderEvents() {}

    public record OrderReadyEvent(UUID orderId, Instant readyAt) {}

    public record OrderStatusChangedEvent(
            UUID orderId,
            OrderStatus status,
            UUID riderId,
            Integer etaSeconds,
            Instant changedAt
    ) {}
}
