# Architecture

Each role runs as a separate Spring Boot process from one build artifact.

```mermaid
flowchart LR
  Client --> Inventory
  Client --> Catalog
  Client --> Checkout
  Inventory --> PostgreSQL
  Catalog --> PostgreSQL
  Checkout --> PostgreSQL
  Inventory -. planned outbox .-> RedisStreams
  RedisStreams -. planned events .-> Notification
```

Inventory owns the inventory and reservations tables. The composite primary key identifies a product at a store. PostgreSQL serializes updates to the same row and rechecks the stock condition under Read Committed.

A reservation and stock decrement commit together. The current catalog reads the database directly until the event-driven read model is implemented. Redis Streams is provisioned for the outbox and consumers.

## Authentication and evaluation

The inventory service issues random bearer tokens through `POST /api/eval/setup` when `EVAL_ENABLED=true`. PostgreSQL stores token hashes and user IDs. The reservation endpoint checks the bearer token and saves the user ID on the reservation.

Internal confirmation and release routes require `X-Service-Key`, checked against `SERVICE_KEY`. Compose supplies a local development value. Set a private key for a deployed environment. Checkout verifies reservation ownership through the internal inventory API and filters order reads by user ID.

## Local verification

Run `EVAL_ENABLED=true docker compose up --build -d` from the project directory. Run `python3 scripts/check-reservations.py` to seed an isolated store and send 20 simultaneous requests for 5 units. The expected result is 5 successful reservations and 15 sold-out responses.

The current services share a PostgreSQL instance for local development. Notification runs as a process skeleton. Redis is running and the outbox and stream consumers remain to be implemented.

## Checkout saga

Checkout stores one order per reservation and one idempotency key per user.
A scheduled mock payment worker sends signed webhooks to checkout. Payment
results and webhook IDs are persisted in PostgreSQL. The worker reconciles
pending orders by calling the inventory service to confirm or release stock.

Inventory transitions accept repeated requests for the same completed state.
If payment arrives after the deadline or confirmation becomes impossible,
the order is cancelled and the mock payment is marked refunded when applicable.
