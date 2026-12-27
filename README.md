# Blinkut Flash Sale

Java 17 and Spring Boot backend for the Scale round. Day 1 provides service processes, local infrastructure and transactional reservations.

## Live demo

The Render services are available at these health endpoints:

- [Inventory](https://blinkut-demo-inventory.onrender.com/health)
- [Catalog](https://blinkut-demo-catalog.onrender.com/health)
- [Checkout](https://blinkut-demo-checkout.onrender.com/health)
- [Notification](https://blinkut-demo-notification.onrender.com/health)

These `/health` links check process liveness. `/ready` reports dependency
readiness; catalog readiness does not require Redis because it can fall back to
PostgreSQL.

Free Render services can sleep after inactivity. The first request may take
about a minute while a service starts. For a complete reservation, checkout
and notification walkthrough, see [Deploy the Blinkut demo on Render](deploy/RENDER.md).

## API reference

The [OpenAPI 3.0 specification](openapi.yaml) documents the service endpoints,
authentication headers and response formats. To browse it interactively, import
the YAML file into [Swagger Editor](https://editor.swagger.io/). Swagger Editor
is useful for viewing the contract, but browser CORS rules may block its
requests to the Render services. Import the same YAML into Postman to send live
requests.

## Run locally

Install Docker Desktop and start its engine. The [`.env.example` file](.env.example) lists the local Compose settings you can override. Copy it to `.env` before changing any values. Evaluation is disabled by default. To enable the local evaluation endpoint, run `EVAL_ENABLED=true docker compose up --build -d`. Local evaluation requests require `X-Eval-Key: local-development-eval-key` with the default Compose configuration. The endpoint creates temporary test users and returns bearer tokens. There is no shared username or password.

Check `curl http://localhost:8081/health`. Catalog is on 8082, checkout on 8083 and notification on 8084.

Seed stock and create a test user with `curl -X POST http://localhost:8081/api/eval/setup -H 'Content-Type: application/json' -H 'X-Eval-Key: local-development-eval-key' -d '{"store_id":"store1","product_id":"milk","stock":5,"users":1}'`.

Copy the returned token and reserve with `curl -X POST http://localhost:8081/api/cart/reserve -H "Authorization: Bearer YOUR_TOKEN" -H 'Content-Type: application/json' -d '{"store_id":"store1","product_id":"milk","qty":1}'`.

Run `python3 scripts/check-reservations.py` with evaluation enabled to repeat the concurrency check using test users.

## Java tests

With Docker running and Java 17 installed, run `mvn test`. Testcontainers starts a separate PostgreSQL container for the tests and removes it afterward.

The tests cover transactional reservations, HTTP authentication and admission
limits, token revocation and cache invalidation, checkout failure and timeout
paths, refunds, webhook signatures, event delivery, notification delivery and
MCP authorization. Event-pipeline tests simulate a consumer crash before commit
and verify that the event is processed after recovery. They also verify that a
malformed event is dead-lettered without blocking later events. Database
integration tests use real PostgreSQL transactions. Run the separate local
consumer-kill check with `bash scripts/chaos-notification-recovery.sh`.

## Authentication

Customer requests use opaque bearer tokens. Only SHA-256 hashes are stored. Reservations record the authenticated user ID for checkout ownership checks.

Valid token lookups are cached per process for up to 3 seconds and 10,000
entries. Configure `TOKEN_CACHE_TTL_MS` and `TOKEN_CACHE_MAX_SIZE` to change
these limits. Invalid tokens are never cached. Use `TokenService.revokeToken`
for revocation. It deletes the token, clears the local cache after commit and
publishes an invalidation through Redis. If delivery fails, other instances
may retain the token until its cache entry expires. Direct database deletions
have the same TTL delay. No public revocation endpoint is exposed.

Internal inventory routes require the `X-Service-Key` header matching `SERVICE_KEY`. Compose supplies a local development default. Configure a strong, private key in deployment. Disable evaluation setup outside the test deployment. Setup sets available stock for the specified store and product, so use isolated test data.

## Progress

Reservation uses a conditional SQL update and inserts the hold in one transaction. Checkout processes orders with a simulated payment worker. The notification worker consumes order events and stores messages. Reservation expiry runs every five seconds and returns held stock once. Internal confirm and release methods are available for the checkout integration. The outbox publishes inventory and order events to Redis Streams. Catalog reads a PostgreSQL projection updated by the event consumer. Traffic protection and monitoring are available through Compose.

## Feature status against the brief

- **M1–M5:** Service boundaries, OpenAPI contracts, event schemas, reservations,
  checkout saga, outbox, idempotent consumers, replay scripts and traffic
  protection are implemented. See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the
  data model and trade-offs, and [`events/`](events/) for event schemas.
- **M6–M7:** Deployed k6 reports, structured correlation logs, Prometheus/Grafana
  metrics and the checkout operations MCP endpoint are included.
- **Good to have:** A durable dead-letter queue and replay command are included.
  Run `bash scripts/chaos-notification-recovery.sh` with the local Compose stack
  running to SIGKILL the notification consumer while an event is queued, restart
  it and verify delivery. The integration suite also simulates a crash before
  transaction commit and verifies recovery.
- **Bonus:** Nearest-store fulfilment, restock suggestions and Kubernetes
  manifests are included. The Kubernetes manifests have not been deployed to a
  cluster.

## AI usage

AI assistance was used for initial scaffolding, design explanations, debugging,
feature implementation, test writing, OpenAPI and README updates, and load-test
analysis. Validation included the 50-test Maven suite, live authenticated
reservation-to-notification flow, and deployed 3,000-request load tests. The
load-test reports are in `load-tests/` and document the measured limits and
remaining performance constraints.

## Checkout and mock payments

Send `POST http://localhost:8083/api/checkout` with the customer bearer token, an
`Idempotency-Key` header and `{"reservation_id":"<uuid>"}`. Poll
`GET /api/orders/<uuid>` on port 8083 with the same token.

The mock worker sends a signed webhook after a short delay. Set
`MOCK_PAYMENT_MODE` to `success`, `failure`, `timeout` or `mixed` when
starting Compose. Orders time out after 30 seconds. The worker retries inventory
transitions from persisted order state after restarts. Checkout extends its
active reservation to 60 seconds before creating the order, so the asynchronous
payment step has time to confirm or compensate the hold.

Compose and the Render Blueprint use the challenge webhook test secret
`whsec_aiopen_r2_test`. This is public test configuration, not a production
payment secret. Payment refunds are simulated through the recorded payment
state.

## Event pipeline

Inventory changes and final order transitions write an outbox event in the
same database transaction. Publishers deliver events to the `blinkut:events`
Redis stream. Consumers store their cursor and processed event IDs with their
database changes. Inventory versions prevent older events from replacing newer
catalog stock.

Read notifications with `GET http://localhost:8084/api/notifications` using
the customer bearer token. Catalog and notifications may take a few seconds to
reflect a change.

### Replay

Run these commands from the project directory during local maintenance.

- `bash scripts/replay-events.sh republish` republishes retained outbox events.
- `bash scripts/replay-events.sh reset-cursors` makes consumers reread the stream while retaining duplicate protection.
- `bash scripts/replay-events.sh rebuild-catalog` clears the catalog projection and its deduplication records, then restarts catalog consumption from the beginning of the stream.

The same script can target the deployed Render resources without opening the
database or Redis to external connections. Set `INVENTORY_URL` to the deployed
inventory service URL and `SERVICE_KEY` to its private service key, then run
the same commands. Keep the key private and out of the repository. Without
`INVENTORY_URL`, the script uses the local Compose containers.

If Redis data was lost, republish the retained outbox and reset cursors. Rebuild
the catalog if its projection also needs reconstruction. A rebuild temporarily
leaves catalog results incomplete. Event schemas live in `events/`.

Malformed or unsupported events are retained in PostgreSQL's
`dead_letter_events` table for each consumer. Database failures still roll back
the consumer transaction so the event can be retried. List dead letters with
`bash scripts/replay-events.sh dead-letter-list`. After fixing the event or
deploying a consumer fix, replay it with
`bash scripts/replay-events.sh replay-dead-letter <catalog|notification> <stream-id> [corrected-event.json]`.
The replay command appends the event to Redis Streams and removes its original
dead-letter row only after Redis accepts it.

## Traffic protection and monitoring

Reservation and checkout requests use a Redis per-user rate limit. Flash
reservations also enter a per-product ordered waiting room. A limited request
returns HTTP 429 with `Retry-After: 1`. Retry with the same user token. Each
service also limits concurrent work and sheds excess requests.

Configure `ADMISSIONS_PER_SECOND`, `REQUESTS_PER_USER_SECOND`,
`MAX_INFLIGHT`, and `CATALOG_CACHE_SECONDS` through the Compose environment.
Customer requests also share a per-process limit of eight concurrent requests
through `CUSTOMER_DB_MAX_INFLIGHT`. The limit applies before the token lookup
and remains held through the request. Requests wait up to `CUSTOMER_DB_WAIT_MS`
(200 ms by default) for a slot, then receive HTTP 429 with `Retry-After: 1`.
Tune these limits alongside the database pool size and available CPU.
Prometheus exposes `blinkut_traffic_rejections_total` with `service` and
`reason` labels. Reasons are `database_admission`, `inflight`, `user_rate`
and `waiting_room`. HTTP 429 responses also include the reason. The waiting
room admits requests ranked within the remaining per-second capacity, and
silent queue entries expire after 2 seconds. Reservation retries can include
the same `Idempotency-Key`. Each customer can have at most 5 active held items
per store and product; confirmed purchases do not count against that cap. Holds
expire after one minute unless checkout extends them before the payment step.
Traffic protection fails closed when Redis is unavailable. Catalog reads fall
back to the PostgreSQL projection when Redis is unavailable.

Start the stack with `EVAL_ENABLED=true docker compose up --build -d`.
Grafana is at http://localhost:3000 and Prometheus is at
http://localhost:9090. Local Grafana login is `admin` with password
`localdev` unless `GRAFANA_ADMIN_PASSWORD` is set. The Blinkut RED metrics
dashboard shows request rate, server errors, p95 latency and limited requests.

### Operations MCP

The checkout service exposes a stateless JSON response MCP endpoint at
`POST http://localhost:8083/internal/ops/mcp`. Supply `X-Service-Key`
matching `SERVICE_KEY`. The local Compose default is
`local-development-service-key`. Browser origins are rejected.

Initialize the MCP client, then call `tools/list` and
`tools/call` with the tool `analyze_checkout_errors`. Its arguments are
`start` and `end` as ISO 8601 UTC timestamps, up to 24 hours apart. The
tool returns recorded request counts, p95, error details, correlation IDs and
recent order states. Compare with an earlier window to investigate a spike.

Request observations are buffered and may be dropped under pressure or during
a crash. Prometheus metrics remain available independently. Structured JSON
logs include correlation IDs. Send `X-Correlation-ID` to choose one.

## Load testing

Run against your own test deployment with evaluation enabled. The script seeds
an isolated store and audits stock after the run. Use Docker Desktop on macOS
with the following command from the project directory.

```bash
EVAL_ENABLED=true docker compose up --build -d
docker run --rm -e INVENTORY_URL=http://host.docker.internal:8081 \
  -e VUS=100 -e ITERATIONS=3000 -e STOCK=1000 \
  -v "$PWD/load-tests:/scripts:ro" -v "$PWD/load-results:/results" \
  grafana/k6:0.57.0 run /scripts/flash-sale.js
```

Set `INVENTORY_URL` to the inventory base URL when testing another deployment and supply its private `EVAL_ACCESS_KEY` to k6 with `-e EVAL_ACCESS_KEY`.
Set `RETRY_429=true` to retry limited requests using `Retry-After` and
backoff. `MAX_ATTEMPTS` defaults to 3. The report counts attempts, rejection
reasons, exhausted retries and completed reservations per second. Retries
are limited to 429 responses because a timed out reservation may have succeeded.
The report includes RPS, p95, unexpected error rate and oversell units.
HTTP 409 and 429 are expected business responses and are counted separately.

The recorded local runs in `load-tests/results-local.json` and
`load-tests/results-protected-local.json` used 100 virtual users, 3,000
iterations and 1,000 units. The first run used `TRAFFIC_ENABLED=false` on
inventory to exercise database concurrency. The second used default protection.
These short runs measure the local Docker environment.

The Render runs are recorded in `load-tests/results-render-initial.json` and
`load-tests/results-render.json`. The initial run hit the two minute limit.
The second completed 3,000 iterations with 100 virtual users and zero oversell
units. One reservation response failed the strict response check, so the
100% check threshold failed. See the reports for latency and error rates.
A subsequent run after requesting a 2 second Redis timeout is recorded in
`load-tests/results-render-retry.json`. It completed 3,000 iterations with
zero oversell, seven HTTP 503 responses and 28 client timeouts. Both response
thresholds failed. The Render setting was pushed in the Blueprint; its live
value was not independently verified during the run.
Use `MAX_DURATION=5m` for a longer run. Render free plan results reflect that
deployment and the network conditions during the run.

Database admission results are in `load-tests/results-render-admission.json`
and `load-tests/results-render-admission-wait.json`. The latter used eight
database slots and a 200 ms admission wait. All 3,000 checks passed with zero
oversell. It accepted 99 reservations and limited 2,901 requests, so capacity
remains a constraint.

The cache and rejection-metrics retest is recorded in
`load-tests/results-render-token-cache.json`. With the same 3,000 iterations,
100 virtual users and 1,000 units, it created 119 reservations and rejected
2,881 at database admission. The prior run created 99. The cache recorded
one hit and 118 misses, so this run provides little evidence of a caching
benefit. Latency and throughput also varied between runs.

The retry-enabled run in `load-tests/results-render-retries.json` used up to
three attempts with backoff and jitter. It created 1,000 reservations at
8.50 per second, with 210 sold out and 1,790 still limited after retries.
It made 7,730 reservation attempts. Both runs had zero unexpected errors
and zero oversell units. The rate counts successful reservation holds, not
checkout confirmations. All 429s were attributed to database admission.
The database limit remains eight slots with a 200 ms wait.

## Bonus features

Register store coordinates with `POST /api/eval/stores` while evaluation is
enabled. Send `POST /api/cart/reserve/nearest` with a bearer token and
`product_id`, `qty`, `latitude` and `longitude`. The response includes
the selected store, distance and reservation ID.

Call `GET /internal/restock/suggestions?windowMinutes=60&horizonMinutes=120`
with `X-Service-Key` for replenishment suggestions. The estimate uses confirmed
units per minute, the target horizon and a 20% safety margin. Historical
confirmations made before the sales timestamp migration are excluded.

## Kubernetes

Manifests in `deploy/kubernetes` require a Kubernetes cluster, an NGINX ingress
controller, a reachable PostgreSQL database and Redis. Build and publish the
application image to a registry accessible by the cluster, then replace the
image in the four deployment manifests. Set Redis and database addresses for
your environment. Kubernetes uses dependency-free `/health` for liveness and
`/ready` for readiness. Catalog readiness checks PostgreSQL but intentionally
does not require Redis because catalog reads can fall back to PostgreSQL.

Create a private `blinkut-secrets` Secret containing `DB_URL`, `DB_USER`,
`DB_PASSWORD`, `SERVICE_KEY` and `WEBHOOK_SECRET`. The challenge requires
`whsec_aiopen_r2_test` as the test webhook secret on the evaluation deployment.
Set `EVAL_ENABLED=true` in the ConfigMap and `EVAL_ACCESS_KEY_HASH` in the private Secret for that deployment. Configure ingress
DNS and TLS before sharing the public link.

```bash
kubectl create secret generic blinkut-secrets --from-env-file=deploy/kubernetes/secrets.env
kubectl apply -k deploy/kubernetes
kubectl rollout status deployment/inventory
kubectl get ingress blinkut
```

Keep `secrets.env` private. The manifests were rendered locally with
`kubectl kustomize`. Cluster deployment and public URL verification require an
available cluster and registry.
