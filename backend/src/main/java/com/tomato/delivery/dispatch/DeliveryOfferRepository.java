package com.tomato.delivery.dispatch;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DeliveryOfferRepository extends JpaRepository<DeliveryOfferEntity, UUID> {

    @Query("select o from DeliveryOfferEntity o where o.riderId = :riderId and o.status = 'PENDING' and o.expiresAt > :now order by o.createdAt asc")
    List<DeliveryOfferEntity> findActiveOffersForRider(UUID riderId, Instant now);

    Optional<DeliveryOfferEntity> findByIdAndRiderId(UUID offerId, UUID riderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from DeliveryOfferEntity o where o.id = :offerId and o.riderId = :riderId")
    Optional<DeliveryOfferEntity> findByIdAndRiderIdForUpdate(UUID offerId, UUID riderId);

    @Query("select o.riderId from DeliveryOfferEntity o where o.orderId = :orderId")
    List<UUID> findAttemptedRiderIdsByOrderId(UUID orderId);

    @Query("select o.riderId from DeliveryOfferEntity o where o.orderId = :orderId and o.status in ('PENDING', 'ACCEPTED')")
    List<UUID> findActiveOfferRiderIdsByOrderId(UUID orderId);

    @Query("""
            select (count(o) > 0) from DeliveryOfferEntity o
            where o.orderId = :orderId and o.status = 'PENDING' and o.expiresAt > :now
            """)
    boolean existsActivePendingOfferForOrder(UUID orderId, Instant now);

    @Query("""
            select o.riderId, count(o) from DeliveryOfferEntity o
            where o.status = 'PENDING' and o.expiresAt > :now and o.riderId in :riderIds
            group by o.riderId
            """)
    List<Object[]> countActivePendingByRiderIds(List<UUID> riderIds, Instant now);

    List<DeliveryOfferEntity> findByOrderIdOrderByCreatedAtDesc(UUID orderId);

    @Modifying
    @Query("update DeliveryOfferEntity o set o.status = 'EXPIRED', o.respondedAt = :now where o.orderId = :orderId and o.status = 'PENDING' and o.expiresAt <= :now")
    int expireTimedOutOffersForOrder(UUID orderId, Instant now);

    @Modifying
    @Query("update DeliveryOfferEntity o set o.status = 'CANCELLED', o.respondedAt = :now where o.orderId = :orderId and o.status = 'PENDING' and o.id <> :acceptedOfferId")
    int cancelOtherPendingOffers(UUID orderId, UUID acceptedOfferId, Instant now);

    @Modifying
    @Query("update DeliveryOfferEntity o set o.status = 'CANCELLED', o.respondedAt = :now where o.orderId = :orderId and o.status = 'PENDING'")
    int cancelAllPendingOffersForOrder(UUID orderId, Instant now);

    @Query("select o from DeliveryOfferEntity o where o.status = 'PENDING' and o.expiresAt <= :now")
    List<DeliveryOfferEntity> findExpiredPendingOffers(Instant now);
}
