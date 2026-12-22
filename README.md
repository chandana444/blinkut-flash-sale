# Blinkut Flash Sale

Java 17 and Spring Boot backend for the Scale round. Day 1 provides service processes, local infrastructure and transactional reservations.

## Run locally

Install Docker Desktop and start its engine. Run `EVAL_ENABLED=true docker compose up --build -d` for the local evaluation endpoint. The flag defaults to false.

Check `curl http://localhost:8081/health`. Catalog is on 8082, checkout on 8083 and notification on 8084.

Seed stock and create a test user with `curl -X POST http://localhost:8081/api/eval/setup -H 'Content-Type: application/json' -d '{"store_id":"store1","product_id":"milk","stock":5,"users":1}'`.

Copy the returned token and reserve with `curl -X POST http://localhost:8081/api/cart/reserve -H "Authorization: Bearer YOUR_TOKEN" -H 'Content-Type: application/json' -d '{"store_id":"store1","product_id":"milk","qty":1}'`.

Run `python3 scripts/check-reservations.py` with evaluation enabled to repeat the concurrency check using test users.

## Java tests

With Docker running and Java 17 installed, run `mvn test`. Testcontainers starts a separate PostgreSQL container for the tests and removes it afterward.

The tests cover concurrent reservations, invalid quantities, confirmation, repeated release and expiry. They use real PostgreSQL transactions.

## Authentication

Customer requests use opaque bearer tokens. Only SHA-256 hashes are stored. Reservations record the authenticated user ID for checkout ownership checks.

Internal inventory routes require the `X-Service-Key` header matching `SERVICE_KEY`. Compose supplies a local development default. Configure a strong, private key in deployment. Disable evaluation setup outside the test deployment. Setup sets available stock for the specified store and product, so use isolated test data.

## Progress

Reservation uses a conditional SQL update and inserts the hold in one transaction. Checkout processes orders with a simulated payment worker. Notification remains a process skeleton. Reservation expiry runs every five seconds and returns held stock once. Internal confirm and release methods are available for the checkout integration. Event publishing, the catalog read model and monitoring remain for later days. The catalog currently reads inventory directly.

## AI usage

AI assisted with initial project scaffolding and explanations. Review the implementation and record subsequent usage here.

## Checkout and mock payments

Send `POST http://localhost:8083/api/checkout` with the customer bearer token, an
`Idempotency-Key` header and `{"reservation_id":"<uuid>"}`. Poll
`GET /api/orders/<uuid>` on port 8083 with the same token.

The mock worker sends a signed webhook after a short delay. Set
`MOCK_PAYMENT_MODE` to `success`, `failure`, `timeout` or `mixed` when
starting Compose. Orders time out after 30 seconds. The worker retries inventory
transitions from persisted order state after restarts.

Compose defaults to the challenge webhook test secret for local testing.
Set `WEBHOOK_SECRET` privately for deployment. Payment refunds are simulated
through the recorded payment state.
