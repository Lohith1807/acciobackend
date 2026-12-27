package com.tomato.delivery.payment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface PaymentEventRepository extends JpaRepository<PaymentEventEntity, UUID> {
    Optional<PaymentEventEntity> findByEventId(String eventId);
}
