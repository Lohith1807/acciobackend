-- Tomato Live: Initial PostgreSQL Schema
-- Enforces concurrency invariants, foreign keys, and high-throughput partial indexes.

CREATE TABLE users (
    id UUID PRIMARY KEY,
    email VARCHAR(255) NOT NULL UNIQUE,
    password_hash VARCHAR(255) NOT NULL,
    full_name VARCHAR(255) NOT NULL,
    role VARCHAR(32) NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE customers (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    default_lat DOUBLE PRECISION NOT NULL,
    default_lng DOUBLE PRECISION NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE restaurants (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    name VARCHAR(255) NOT NULL,
    lat DOUBLE PRECISION NOT NULL,
    lng DOUBLE PRECISION NOT NULL,
    open BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE TABLE riders (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL UNIQUE REFERENCES users(id) ON DELETE CASCADE,
    capacity INTEGER NOT NULL DEFAULT 1 CHECK (capacity >= 1 AND capacity <= 10),
    active_order_count INTEGER NOT NULL DEFAULT 0 CHECK (active_order_count >= 0 AND active_order_count <= capacity),
    online BOOLEAN NOT NULL DEFAULT FALSE,
    last_lat DOUBLE PRECISION,
    last_lng DOUBLE PRECISION,
    last_seen_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_riders_available
    ON riders (online, active_order_count, capacity)
    WHERE online = TRUE;

CREATE TABLE orders (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customers(id),
    restaurant_id UUID NOT NULL REFERENCES restaurants(id),
    rider_id UUID REFERENCES riders(id),
    status VARCHAR(32) NOT NULL CHECK (status IN ('PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED')),
    payment_status VARCHAR(32) NOT NULL CHECK (payment_status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'REFUNDED')),
    total NUMERIC(12, 2) NOT NULL CHECK (total > 0),
    currency VARCHAR(8) NOT NULL DEFAULT 'USD',
    dropoff_lat DOUBLE PRECISION NOT NULL,
    dropoff_lng DOUBLE PRECISION NOT NULL,
    delivery_address VARCHAR(500),
    surge_multiplier NUMERIC(4, 2) NOT NULL DEFAULT 1.00,
    eta_seconds INTEGER,
    placed_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    accepted_at TIMESTAMPTZ,
    ready_at TIMESTAMPTZ,
    assigned_at TIMESTAMPTZ,
    picked_up_at TIMESTAMPTZ,
    delivered_at TIMESTAMPTZ,
    cancelled_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    version BIGINT NOT NULL DEFAULT 0
);

CREATE INDEX idx_orders_customer_placed ON orders (customer_id, placed_at DESC);
CREATE INDEX idx_orders_restaurant_status ON orders (restaurant_id, status);
CREATE INDEX idx_orders_rider_active ON orders (rider_id, status) WHERE rider_id IS NOT NULL;
CREATE INDEX idx_orders_status_placed ON orders (status, placed_at);

CREATE TABLE order_items (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    name VARCHAR(255) NOT NULL,
    quantity INTEGER NOT NULL CHECK (quantity > 0),
    unit_price NUMERIC(12, 2) NOT NULL CHECK (unit_price >= 0)
);

CREATE INDEX idx_order_items_order ON order_items (order_id);

CREATE TABLE idempotency_keys (
    id UUID PRIMARY KEY,
    actor_id UUID NOT NULL,
    endpoint VARCHAR(128) NOT NULL,
    idempotency_key VARCHAR(255) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    response_status INTEGER NOT NULL,
    response_body TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    CONSTRAINT uq_idempotency_actor_endpoint_key UNIQUE (actor_id, endpoint, idempotency_key)
);

CREATE TABLE dispatch_jobs (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL UNIQUE REFERENCES orders(id) ON DELETE CASCADE,
    status VARCHAR(32) NOT NULL CHECK (status IN ('QUEUED', 'OFFERED', 'ASSIGNED', 'EXHAUSTED', 'CANCELLED')),
    attempt_count INTEGER NOT NULL DEFAULT 0,
    search_radius_km DOUBLE PRECISION NOT NULL DEFAULT 5.0,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    locked_until TIMESTAMPTZ,
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_dispatch_jobs_poll
    ON dispatch_jobs (next_attempt_at)
    WHERE status IN ('QUEUED', 'OFFERED');

CREATE TABLE delivery_offers (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES orders(id) ON DELETE CASCADE,
    rider_id UUID NOT NULL REFERENCES riders(id),
    status VARCHAR(32) NOT NULL CHECK (status IN ('PENDING', 'ACCEPTED', 'EXPIRED', 'REJECTED', 'CANCELLED')),
    distance_km DOUBLE PRECISION,
    score DOUBLE PRECISION,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    responded_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0
);

-- Critical DB-enforced concurrency invariants:
CREATE UNIQUE INDEX uq_offer_pending_per_order
    ON delivery_offers (order_id)
    WHERE status = 'PENDING';

CREATE UNIQUE INDEX uq_offer_accepted_per_order
    ON delivery_offers (order_id)
    WHERE status = 'ACCEPTED';

CREATE UNIQUE INDEX uq_offer_order_rider
    ON delivery_offers (order_id, rider_id);

CREATE INDEX idx_offers_rider_pending
    ON delivery_offers (rider_id, expires_at)
    WHERE status = 'PENDING';

CREATE INDEX idx_offers_pending_expires
    ON delivery_offers (expires_at)
    WHERE status = 'PENDING';

CREATE TABLE payment_events (
    id UUID PRIMARY KEY,
    event_id VARCHAR(255) NOT NULL UNIQUE,
    event_type VARCHAR(64) NOT NULL,
    order_id UUID NOT NULL REFERENCES orders(id),
    amount NUMERIC(12, 2) NOT NULL,
    signature_timestamp BIGINT NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX idx_payment_events_order ON payment_events (order_id);
