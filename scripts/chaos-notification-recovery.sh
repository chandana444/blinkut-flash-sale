#!/usr/bin/env bash
set -euo pipefail

event_id="$(python3 -c 'import uuid; print(uuid.uuid4())')"
order_id="$(python3 -c 'import uuid; print(uuid.uuid4())')"
correlation_id="$(python3 -c 'import uuid; print(uuid.uuid4())')"
user_id="chaos-test-${event_id}"
stream_id=""

cleanup() {
  docker compose start notification >/dev/null 2>&1 || true
  if [[ -n "$stream_id" ]]; then
    docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 \
      -c "DELETE FROM notifications WHERE event_id = '${event_id}'; DELETE FROM consumed_events WHERE consumer = 'notification' AND event_id = '${event_id}';" \
      >/dev/null 2>&1 || true
    docker compose exec -T redis redis-cli XDEL blinkut:events "$stream_id" >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

payload="$(python3 - "$event_id" "$order_id" "$correlation_id" "$user_id" <<'PY'
import datetime
import json
import sys

event_id, order_id, correlation_id, user_id = sys.argv[1:]
event = {
    "event_id": event_id,
    "event_type": "OrderCompleted",
    "aggregate_id": "order:" + order_id,
    "sequence": 1,
    "occurred_at": datetime.datetime.now(datetime.timezone.utc).isoformat(),
    "correlation_id": correlation_id,
    "data": {"order_id": order_id, "user_id": user_id, "status": "CONFIRMED"},
}
print(json.dumps(event, separators=(",", ":")))
PY
)"

docker compose kill -s SIGKILL notification
stream_id="$(docker compose exec -T redis redis-cli XADD blinkut:events '*' event "$payload")"
docker compose start notification

for attempt in $(seq 1 30); do
  delivered="$(docker compose exec -T postgres psql -U blinkut -d blinkut -At \
    -c "SELECT count(*) FROM notifications WHERE event_id = '${event_id}';")"
  if [[ "$delivered" == "1" ]]; then
    echo "PASS: notification consumer restarted and delivered the queued event."
    exit 0
  fi
  sleep 1
done

echo "FAIL: notification was not delivered after the consumer restarted." >&2
exit 1
