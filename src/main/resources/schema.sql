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
