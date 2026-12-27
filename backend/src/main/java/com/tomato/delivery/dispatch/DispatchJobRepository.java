package com.tomato.delivery.dispatch;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface DispatchJobRepository extends JpaRepository<DispatchJobEntity, UUID> {

    Optional<DispatchJobEntity> findByOrderId(UUID orderId);

    @Query(value = """
            SELECT * FROM dispatch_jobs
            WHERE status IN ('QUEUED', 'OFFERED')
              AND next_attempt_at <= :now
              AND (locked_until IS NULL OR locked_until <= :now)
            ORDER BY next_attempt_at ASC
            LIMIT :limit
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<DispatchJobEntity> claimDueJobs(Instant now, int limit);

    @Query(value = """
            SELECT * FROM dispatch_jobs
            WHERE order_id = :orderId
              AND status IN ('QUEUED', 'OFFERED')
              AND next_attempt_at <= :now
              AND (locked_until IS NULL OR locked_until <= :now)
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    Optional<DispatchJobEntity> claimDueJobByOrderId(UUID orderId, Instant now);

    @Modifying
    @Query("update DispatchJobEntity j set j.status = 'CANCELLED', j.updatedAt = :now where j.orderId = :orderId and j.status in ('QUEUED', 'OFFERED', 'EXHAUSTED')")
    int cancelByOrderId(UUID orderId, Instant now);

    /**
     * Self-healing recovery: re-queues EXHAUSTED or orphaned OFFERED jobs whose orders
     * are still READY and unassigned so dispatch automatically resumes after outages.
     */
    @Modifying
    @Query(value = """
            UPDATE dispatch_jobs j
            SET status = 'QUEUED',
                search_radius_km = :initialRadiusKm,
                next_attempt_at = :now,
                locked_until = NULL,
                updated_at = :now,
                last_error = 'Recovered by self-healing sweep'
            FROM orders o
            WHERE j.order_id = o.id
              AND o.status = 'READY'
              AND o.rider_id IS NULL
              AND (
                  (j.status = 'EXHAUSTED' AND j.updated_at <= :exhaustedCutoff)
                  OR (j.status = 'OFFERED' AND j.next_attempt_at <= :staleOfferCutoff
                      AND NOT EXISTS (
                          SELECT 1 FROM delivery_offers d
                          WHERE d.order_id = j.order_id AND d.status = 'PENDING' AND d.expires_at > :now
                      ))
              )
            """, nativeQuery = true)
    int recoverStuckJobs(Instant now, Instant exhaustedCutoff, Instant staleOfferCutoff, double initialRadiusKm);

    @Query("select count(j) from DispatchJobEntity j where j.status in ('QUEUED', 'OFFERED')")
    long countActiveJobs();
}
