CREATE TABLE IF NOT EXISTS inventory (
    store_id TEXT NOT NULL,
    product_id TEXT NOT NULL,
    available INTEGER NOT NULL CHECK (available >= 0),
    PRIMARY KEY (store_id, product_id)
);
CREATE TABLE IF NOT EXISTS reservations (
    id UUID PRIMARY KEY,
    store_id TEXT NOT NULL,
    product_id TEXT NOT NULL,
    qty INTEGER NOT NULL CHECK (qty > 0),
    status TEXT NOT NULL CHECK (status IN ('HELD', 'CONFIRMED', 'RELEASED')),
    expires_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (store_id, product_id) REFERENCES inventory(store_id, product_id)
);

CREATE TABLE IF NOT EXISTS auth_tokens (
    token_hash CHAR(64) PRIMARY KEY,
    user_id TEXT NOT NULL UNIQUE
);

ALTER TABLE reservations ADD COLUMN IF NOT EXISTS user_id TEXT;
ALTER TABLE reservations ADD COLUMN IF NOT EXISTS idempotency_key TEXT;
CREATE UNIQUE INDEX IF NOT EXISTS reservations_user_idempotency_idx
    ON reservations (user_id, idempotency_key) WHERE idempotency_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS reservations_held_expiry_idx
    ON reservations (expires_at, id) WHERE status = 'HELD';
CREATE INDEX IF NOT EXISTS reservations_customer_held_idx
    ON reservations (user_id, store_id, product_id, expires_at) WHERE status = 'HELD';

CREATE TABLE IF NOT EXISTS purchase_orders (
    id UUID PRIMARY KEY,
    user_id TEXT NOT NULL,
    reservation_id UUID NOT NULL UNIQUE,
    idempotency_key TEXT NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('PENDING', 'CONFIRMED', 'CANCELLED')),
    payment_state TEXT NOT NULL CHECK (payment_state IN ('WAITING', 'SUCCEEDED', 'FAILED', 'REFUNDED')),
    mock_result TEXT NOT NULL CHECK (mock_result IN ('SUCCEEDED', 'FAILED', 'TIMEOUT')),
    payment_due_at TIMESTAMPTZ NOT NULL,
    deadline TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    UNIQUE (user_id, idempotency_key)
);
CREATE TABLE IF NOT EXISTS payment_webhook_events (
    event_id UUID PRIMARY KEY,
    order_id UUID NOT NULL REFERENCES purchase_orders(id),
    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
CREATE INDEX IF NOT EXISTS orders_pending_idx ON purchase_orders (status, payment_state, deadline);

ALTER TABLE inventory ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
CREATE TABLE IF NOT EXISTS outbox (
    event_id UUID PRIMARY KEY,
    aggregate_id TEXT NOT NULL,
    sequence BIGINT NOT NULL,
    event JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ,
    UNIQUE (aggregate_id, sequence)
);
CREATE INDEX IF NOT EXISTS outbox_pending_idx ON outbox (created_at) WHERE published_at IS NULL;
CREATE INDEX IF NOT EXISTS outbox_pending_aggregate_idx
    ON outbox (aggregate_id, sequence) WHERE published_at IS NULL;
CREATE TABLE IF NOT EXISTS catalog_stock (
    store_id TEXT NOT NULL,
    product_id TEXT NOT NULL,
    available INTEGER NOT NULL,
    version BIGINT NOT NULL,
    PRIMARY KEY (store_id, product_id)
);
CREATE TABLE IF NOT EXISTS stream_cursors (
    consumer TEXT PRIMARY KEY,
    stream_id TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS consumed_events (
    consumer TEXT NOT NULL,
    event_id UUID NOT NULL,
    PRIMARY KEY (consumer, event_id)
);
CREATE TABLE IF NOT EXISTS dead_letter_events (
    consumer TEXT NOT NULL,
    stream_id TEXT NOT NULL,
    event_id UUID,
    event_payload TEXT NOT NULL,
    error TEXT NOT NULL,
    failed_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY (consumer, stream_id)
);
CREATE TABLE IF NOT EXISTS notifications (
    event_id UUID PRIMARY KEY,
    user_id TEXT NOT NULL,
    order_id UUID NOT NULL,
    message TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE IF NOT EXISTS request_observations (
    id BIGSERIAL PRIMARY KEY,
    observed_at TIMESTAMPTZ NOT NULL,
    service TEXT NOT NULL,
    route TEXT NOT NULL,
    status INTEGER NOT NULL,
    duration_ms DOUBLE PRECISION NOT NULL,
    correlation_id TEXT NOT NULL,
    detail TEXT
);
CREATE INDEX IF NOT EXISTS observations_time_idx ON request_observations (observed_at, service, route);

ALTER TABLE purchase_orders ADD COLUMN IF NOT EXISTS correlation_id TEXT;

CREATE TABLE IF NOT EXISTS store_locations (
    store_id TEXT PRIMARY KEY,
    latitude DOUBLE PRECISION NOT NULL CHECK (latitude BETWEEN -90 AND 90),
    longitude DOUBLE PRECISION NOT NULL CHECK (longitude BETWEEN -180 AND 180)
);
ALTER TABLE reservations ADD COLUMN IF NOT EXISTS confirmed_at TIMESTAMPTZ;
CREATE INDEX IF NOT EXISTS reservations_sales_idx ON reservations (store_id, product_id, confirmed_at)
    WHERE status = 'CONFIRMED';
