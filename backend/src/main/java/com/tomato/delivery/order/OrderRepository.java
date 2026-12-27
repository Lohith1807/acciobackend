package com.tomato.delivery.order;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<OrderEntity, UUID> {

    @EntityGraph(attributePaths = "items")
    Optional<OrderEntity> findWithItemsById(UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from OrderEntity o where o.id = :id")
    Optional<OrderEntity> findByIdForUpdate(UUID id);

    @Query("select o from OrderEntity o where o.riderId = :riderId and o.status in ('READY', 'PICKED_UP')")
    List<OrderEntity> findActiveOrdersByRiderId(UUID riderId);

    long countByRestaurantIdAndStatusIn(UUID restaurantId, List<OrderStatus> statuses);
}
