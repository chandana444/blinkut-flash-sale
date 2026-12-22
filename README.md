# Blinkut Flash Sale

Java 17 and Spring Boot backend for the Scale round. Day 1 provides service processes, local infrastructure and transactional reservations.

## Run locally

Install Docker Desktop and start its engine. Run `docker compose up --build -d`.

Check `curl http://localhost:8081/health`. Catalog is on 8082, checkout on 8083 and notification on 8084.

Seed stock with `docker compose exec postgres psql -U blinkut -d blinkut -c "INSERT INTO inventory VALUES ('store1','milk',5) ON CONFLICT (store_id,product_id) DO UPDATE SET available=5;"`.

Reserve with `curl -X POST http://localhost:8081/api/cart/reserve -H 'Content-Type: application/json' -d '{"store_id":"store1","product_id":"milk","qty":1}'`.

## Progress

Reservation uses a conditional SQL update and inserts the hold in one transaction. Checkout and notification are process skeletons. Reservation expiry runs every five seconds and returns held stock once. Internal confirm and release methods are available for the checkout integration. Payment, authentication, event publishing, read model and monitoring remain for later days. The catalog currently reads inventory directly.

## AI usage

AI assisted with initial project scaffolding and explanations. Review the implementation and record subsequent usage here.
