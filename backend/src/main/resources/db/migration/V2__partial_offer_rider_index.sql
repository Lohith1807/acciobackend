-- Allow re-offering an order to a rider after a previous offer expired or was cancelled,
-- while still guaranteeing at most one PENDING or ACCEPTED offer per (order_id, rider_id).
DROP INDEX IF EXISTS uq_offer_order_rider;

CREATE UNIQUE INDEX uq_offer_order_rider_active
    ON delivery_offers (order_id, rider_id)
    WHERE status IN ('PENDING', 'ACCEPTED');
