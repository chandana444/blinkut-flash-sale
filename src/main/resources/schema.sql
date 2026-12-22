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
