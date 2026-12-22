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
