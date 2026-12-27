# Deploy the Blinkut demo on Render

The root `render.yaml` defines four Docker web services, PostgreSQL and Key Value in Singapore. All use the free plan. The service key is generated in a shared environment group. The webhook secret is set to the public challenge test value `whsec_aiopen_r2_test` because the evaluator signs test webhooks with that value; do not use it for real payments.

## Launch

1. Make the current project files available in the Git repository and branch connected to Render. Render builds from the remote repository, so local changes must be uploaded first.
2. Open [Render Blueprints](https://dashboard.render.com/blueprints) and select **New Blueprint Instance**.
3. Connect the Blinkut repository and select the branch containing `render.yaml`.
4. Review the resources and confirm every plan is **Free**. Deploy the Blueprint.
5. Wait for PostgreSQL, Key Value and all four services to finish starting. Inventory initializes the database schema.
6. Copy the HTTPS URLs from each service's dashboard. Inventory provides the evaluation and reservation APIs, checkout provides orders, catalog provides products, and notification provides notifications.

## Demo flow

1. Open the inventory URL at `/health`.
2. Call `POST /api/eval/setup` on inventory with the private `X-Eval-Key` header and `{"store_id":"store1","product_id":"milk","stock":5,"users":1}`.
3. Use the returned bearer token with `POST /api/cart/reserve` on inventory.
4. Send the reservation ID to `POST /api/checkout` on checkout with the same token and an `Idempotency-Key` header.
5. Poll `GET /api/orders/{id}` on checkout, then `GET /api/notifications` on notification.

## Free plan limits

Free web services can sleep after 15 minutes without incoming requests. Starting a service can take about a minute. Checkout may need a retry if inventory is asleep. Scheduled workers run only while their service is awake.

Render shares 750 free instance hours per workspace each month. Four services running continuously exceed that allowance. Free PostgreSQL expires after 30 days, and free Key Value loses its data on restart. Blinkut retains its outbox in PostgreSQL, but a lost stream can require republishing events and resetting consumer cursors.

This Blueprint enables evaluation endpoints protected by `X-Eval-Key`. They can reset stock and issue test tokens. The server stores only the SHA-256 hash in `EVAL_ACCESS_KEY_HASH`. Keep the original key private. Disable `EVAL_ENABLED` when the demo no longer needs it. For reliable judging access, use an always running plan and persistent Key Value, reviewing costs before upgrading.

The checkout service calls inventory over its public HTTPS URL because free web services cannot receive private network traffic. The service key protects internal routes.

For manual event recovery, set `INVENTORY_URL` to the deployed inventory URL
and `SERVICE_KEY` to its private service key, then use the root
`scripts/replay-events.sh` commands. Replay runs through the authenticated
inventory service, so the PostgreSQL and Key Value allowlists can remain
private. Do not store the service key in the repository or paste it into
public logs.

See [Render free plan limits](https://render.com/docs/free) and [Blueprint setup](https://render.com/docs/infrastructure-as-code).
