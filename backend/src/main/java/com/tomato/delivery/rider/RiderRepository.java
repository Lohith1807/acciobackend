package com.tomato.delivery.rider;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface RiderRepository extends JpaRepository<RiderEntity, UUID> {

    Optional<RiderEntity> findByUserId(UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from RiderEntity r where r.id = :id")
    Optional<RiderEntity> findByIdForUpdate(UUID id);

    @Query("select r from RiderEntity r where r.id in :ids and r.online = true and r.activeOrderCount < r.capacity")
    List<RiderEntity> findAvailableByIds(List<UUID> ids);

    @Query("""
            select r from RiderEntity r
            where r.online = true
              and r.activeOrderCount < r.capacity
              and r.lastLat is not null
              and r.lastLng is not null
              and r.lastSeenAt >= :cutoff
            """)
    List<RiderEntity> findOnlineAvailableSince(Instant cutoff);

    @Query("""
            select r from RiderEntity r
            where r.online = true
              and r.lastLat is not null
              and r.lastLng is not null
              and r.lastSeenAt >= :cutoff
            """)
    List<RiderEntity> findActiveOnlineForResync(Instant cutoff);

    @Modifying
    @Query("update RiderEntity r set r.online = true, r.lastLat = :lat, r.lastLng = :lng, r.lastSeenAt = :seenAt where r.id = :id")
    int updatePresence(UUID id, double lat, double lng, Instant seenAt);

    @Modifying
    @Query("update RiderEntity r set r.online = false where r.id in :ids and r.online = true")
    int markOfflineByIds(List<UUID> ids);

    @Modifying
    @Query("update RiderEntity r set r.online = false where r.online = true and (r.lastSeenAt is null or r.lastSeenAt < :cutoff)")
    int markStaleRidersOffline(Instant cutoff);
}
