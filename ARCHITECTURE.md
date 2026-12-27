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

## Data model

- `inventory` stores available units by `(store_id, product_id)` and the current
  inventory version.
- `reservations` records quantity, owner, status, expiry and an optional
  idempotency key. Each customer can hold or confirm at most five units per
  store and product while they are held; completed purchases do not permanently
  consume the active-hold cap. A hold expires after one minute unless checkout
  extends it, then it is confirmed after payment succeeds or released after failure or timeout.
- `purchase_orders` stores one order per reservation, the user's idempotency
  key, payment state, deadline and correlation ID. Webhook event IDs are
  deduplicated in `payment_webhook_events`.
- `outbox` stores event payloads and per-aggregate sequence numbers in the same
  transaction as inventory and order changes.
- `catalog_stock` is the catalog read projection. `stream_cursors` and
  `consumed_events` track ordered, idempotent consumer progress. `notifications`
  is unique by event ID. `dead_letter_events` retains malformed or unsupported
  stream messages with the affected consumer and Redis stream ID.

## Trade-offs

PostgreSQL is the source of truth for stock. Conditional row updates prevent
oversell, but many requests for the same store and product contend on one row.
The per-process database admission limit protects the small database from a
burst, at the cost of rejecting some requests. The deployed load run measured
database admission as the main source of 429 responses, so the limit remains
conservative.

Redis Streams keeps the local stack simple and supports replay from the durable
PostgreSQL outbox. Render's free Key Value can lose its stream on restart, so
the outbox and replay scripts are needed to rebuild consumer state. Consumers
deduplicate event IDs because a publisher can crash after sending an event and
before marking it published.

The mock payment worker makes checkout outcomes repeatable without a payment
provider. Payment and inventory transitions are persisted and reconciled, but
the deployment is a demonstration and does not provide real payment processing.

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
pending events to Redis and marking them published. It orders pending events by
creation time while retaining per-aggregate sequence order. A crash after
sending can cause duplicate delivery. Redis trims entries only before the
slowest durable consumer cursor, preserving events that any consumer still
needs.

Each consumer locks its cursor row and commits its cursor, event IDs and
projection changes together. Catalog updates accept only newer versions.
Notification rows are unique by event ID. Retained outbox records and the
replay script support recovery. Redis uses an append-only volume locally.

Malformed or unsupported event messages are stored in `dead_letter_events` in
the same transaction that advances the consumer cursor. A database error rolls
back both operations so the event remains eligible for retry. Operators can
inspect the dead-letter rows and replay an event after correcting its payload
or deploying a consumer fix. The integration test simulates a process crash
after projection work but before the transaction commits, then verifies that
the event is applied after retry. The local
`scripts/chaos-notification-recovery.sh` test also SIGKILLs the notification
service while an event is queued, restarts it and verifies delivery. This is a
local recovery check and does not restart a deployed container.

## Traffic and observability

Redis scripts enforce per-user request limits and an admission queue for each
store and product. Requests within the remaining per-second capacity can enter
without waiting for abandoned users; silent entries expire after two seconds.
Each process uses a semaphore to bound in-flight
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
