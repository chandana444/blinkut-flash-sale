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
  Inventory --> Outbox
  Checkout --> Outbox
  Outbox --> RedisStreams
  RedisStreams --> Catalog
  RedisStreams --> Notification
```

Inventory owns the inventory and reservations tables. The composite primary key identifies a product at a store. PostgreSQL serializes updates to the same row and rechecks the stock condition under Read Committed.

A reservation and stock decrement commit together. The catalog reads the catalog_stock projection. Redis Streams delivers outbox events to the catalog and notification consumers.

## Authentication and evaluation

The inventory service issues random bearer tokens through `POST /api/eval/setup` when `EVAL_ENABLED=true`. PostgreSQL stores token hashes and user IDs. The reservation endpoint checks the bearer token and saves the user ID on the reservation.

Internal confirmation and release routes require `X-Service-Key`, checked against `SERVICE_KEY`. Compose supplies a local development value. Set a private key for a deployed environment. Checkout verifies reservation ownership through the internal inventory API and filters order reads by user ID.

## Local verification

Run `EVAL_ENABLED=true docker compose up --build -d` from the project directory. Run `python3 scripts/check-reservations.py` to seed an isolated store and send 20 simultaneous requests for 5 units. The expected result is 5 successful reservations and 15 sold-out responses.

The current services share a PostgreSQL instance for local development. Notification consumes order completion events and stores customer messages.

## Checkout saga

Checkout stores one order per reservation and one idempotency key per user.
A scheduled mock payment worker sends signed webhooks to checkout. Payment
results and webhook IDs are persisted in PostgreSQL. The worker reconciles
pending orders by calling the inventory service to confirm or release stock.

Inventory transitions accept repeated requests for the same completed state.
If payment arrives after the deadline or confirmation becomes impossible,
the order is cancelled and the mock payment is marked refunded when applicable.

## Outbox and replay

Stock updates increment a per-store/product version and append an
InventoryChanged event in the same transaction. Final order transitions append
OrderCompleted. The publisher holds a PostgreSQL advisory lock while sending
pending events to Redis and marking them published. A crash after sending can
cause duplicate delivery.

Each consumer locks its cursor row and commits its cursor, event IDs and
projection changes together. Catalog updates accept only newer versions.
Notification rows are unique by event ID. Retained outbox records and the
replay script support recovery. Redis uses an append-only volume locally.

## Traffic and observability

Redis scripts enforce per-user request limits and a FIFO admission queue for
each store and product. Each process uses a semaphore to bound in-flight
checkout and reservation work. The catalog caches projection results by store
and generation. Projection updates advance the generation after commit, with
a short TTL as a fallback if Redis invalidation fails.

Spring Actuator exposes Prometheus request metrics. Grafana provisions the RED
dashboard from `monitoring/`. Request logs use JSON and correlation IDs.
Checkout persists its correlation ID for asynchronous payment and inventory
calls.

The operations MCP endpoint queries bounded request observations and order
state from PostgreSQL. Observation writes use a bounded asynchronous buffer.
Dropped observations are counted in Prometheus. The tool provides evidence
for an AI client to interpret.
