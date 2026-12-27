package com.tomato.delivery.rider;

import com.tomato.delivery.auth.UserEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "riders")
public class RiderEntity {

    @Id
    private UUID id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false, unique = true)
    private UserEntity user;

    @Column(nullable = false)
    private int capacity = 1;

    @Column(name = "active_order_count", nullable = false)
    private int activeOrderCount = 0;

    @Column(nullable = false)
    private boolean online = false;

    @Column(name = "last_lat")
    private Double lastLat;

    @Column(name = "last_lng")
    private Double lastLng;

    @Column(name = "last_seen_at")
    private Instant lastSeenAt;

    @Version
    @Column(nullable = false)
    private long version = 0L;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt = Instant.now();

    protected RiderEntity() {}

    public RiderEntity(UUID id, UserEntity user, int capacity) {
        this.id = id;
        this.user = user;
        this.capacity = capacity;
        this.activeOrderCount = 0;
        this.online = false;
        this.createdAt = Instant.now();
    }

    public UUID getId() { return id; }
    public UserEntity getUser() { return user; }
    public int getCapacity() { return capacity; }
    public int getActiveOrderCount() { return activeOrderCount; }
    public boolean isOnline() { return online; }
    public Double getLastLat() { return lastLat; }
    public Double getLastLng() { return lastLng; }
    public Instant getLastSeenAt() { return lastSeenAt; }

    public void setOnline(boolean online) { this.online = online; }
    public void setLastLat(Double lastLat) { this.lastLat = lastLat; }
    public void setLastLng(Double lastLng) { this.lastLng = lastLng; }
    public void setLastSeenAt(Instant lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public void setActiveOrderCount(int activeOrderCount) { this.activeOrderCount = activeOrderCount; }

    public boolean hasCapacity() {
        return activeOrderCount < capacity;
    }

    public void incrementActiveOrders() {
        if (activeOrderCount >= capacity) {
            throw new IllegalStateException("Rider capacity exceeded");
        }
        activeOrderCount++;
    }

    public void decrementActiveOrders() {
        if (activeOrderCount > 0) {
            activeOrderCount--;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RiderEntity that)) return false;
        return Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return Objects.hashCode(id);
    }
}
