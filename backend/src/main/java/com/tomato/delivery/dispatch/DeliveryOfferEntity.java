package com.tomato.delivery.dispatch;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "delivery_offers")
public class DeliveryOfferEntity {

    public enum OfferStatus {
        PENDING,
        ACCEPTED,
        EXPIRED,
        REJECTED,
        CANCELLED
    }

    @Id
    private UUID id;

    @Column(name = "order_id", nullable = false)
    private UUID orderId;

    @Column(name = "rider_id", nullable = false)
    private UUID riderId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 32)
    private OfferStatus status = OfferStatus.PENDING;

    @Column(name = "distance_km")
    private Double distanceKm;

    @Column
    private Double score;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "responded_at")
    private Instant respondedAt;

    @Version
    @Column(nullable = false)
    private long version = 0L;

    protected DeliveryOfferEntity() {}

    public DeliveryOfferEntity(
            UUID id,
            UUID orderId,
            UUID riderId,
            Double distanceKm,
            Double score,
            Instant expiresAt
    ) {
        this.id = id;
        this.orderId = orderId;
        this.riderId = riderId;
        this.distanceKm = distanceKm;
        this.score = score;
        this.expiresAt = expiresAt;
        this.status = OfferStatus.PENDING;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UUID getOrderId() { return orderId; }
    public UUID getRiderId() { return riderId; }
    public OfferStatus getStatus() { return status; }
    public Double getDistanceKm() { return distanceKm; }
    public Double getScore() { return score; }
    public Instant getExpiresAt() { return expiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getRespondedAt() { return respondedAt; }

    public void setStatus(OfferStatus status) { this.status = status; }
    public void setRespondedAt(Instant respondedAt) { this.respondedAt = respondedAt; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof DeliveryOfferEntity that)) return false;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
