package com.tomato.delivery.order;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKeyEntity, UUID> {
    Optional<IdempotencyKeyEntity> findByActorIdAndEndpointAndIdempotencyKey(
            UUID actorId,
            String endpoint,
            String idempotencyKey
    );
}
