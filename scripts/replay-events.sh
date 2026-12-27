#!/usr/bin/env bash
set -euo pipefail

db_exec() {
  docker compose exec -T postgres psql -U blinkut -d blinkut "$@"
}

redis_exec() {
  docker compose exec -T redis redis-cli "$@"
}

remote_post() {
  if [[ -z "${SERVICE_KEY:-}" ]]; then
    echo "SERVICE_KEY is required when INVENTORY_URL is set" >&2
    exit 1
  fi
  curl --fail --silent --show-error \
    -H "X-Service-Key: $SERVICE_KEY" -H 'Content-Type: application/json' \
    -X POST "${INVENTORY_URL%/}/internal/events/replay" --data "$1"
}

remote_get_dead_letters() {
  if [[ -z "${SERVICE_KEY:-}" ]]; then
    echo "SERVICE_KEY is required when INVENTORY_URL is set" >&2
    exit 1
  fi
  curl --fail --silent --show-error \
    -H "X-Service-Key: $SERVICE_KEY" \
    "${INVENTORY_URL%/}/internal/events/dead-letters"
}

case "${1:-}" in
  republish)
    if [[ -n "${INVENTORY_URL:-}" ]]; then
      remote_post '{"action":"republish"}'
    else
      db_exec -v ON_ERROR_STOP=1 -c "UPDATE outbox SET published_at = NULL;"
    fi
    ;;
  reset-cursors)
    if [[ -n "${INVENTORY_URL:-}" ]]; then
      remote_post '{"action":"reset-cursors"}'
    else
      db_exec -v ON_ERROR_STOP=1 -c "DELETE FROM stream_cursors;"
    fi
    ;;
  rebuild-catalog)
    if [[ -n "${INVENTORY_URL:-}" ]]; then
      remote_post '{"action":"rebuild-catalog"}'
    else
      db_exec -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
DELETE FROM catalog_stock;
DELETE FROM consumed_events WHERE consumer = 'catalog';
DELETE FROM stream_cursors WHERE consumer = 'catalog';
UPDATE outbox SET published_at = NULL;
COMMIT;
SQL
    fi
    ;;
  dead-letter-list)
    if [[ -n "${INVENTORY_URL:-}" ]]; then
      remote_get_dead_letters
    else
      db_exec -v ON_ERROR_STOP=1 \
        -c "SELECT consumer, stream_id, event_id, error, failed_at FROM dead_letter_events ORDER BY failed_at;"
    fi
    ;;
  replay-dead-letter)
    consumer="${2:-}"
    stream_id="${3:-}"
    payload_file="${4:-}"
    if [[ ! "$consumer" =~ ^(catalog|notification)$ || ! "$stream_id" =~ ^[0-9]+-[0-9]+$ ]]; then
      echo "Usage: bash scripts/replay-events.sh replay-dead-letter <catalog|notification> <stream-id> [corrected-event.json]" >&2
      exit 1
    fi
    if [[ -n "$payload_file" ]]; then
      if [[ ! -f "$payload_file" ]]; then
        echo "Corrected event file not found: $payload_file" >&2
        exit 1
      fi
      if [[ -n "${INVENTORY_URL:-}" ]]; then
        payload_base64="$(base64 < "$payload_file" | tr -d '\n')"
      else
        payload="$(cat "$payload_file")"
      fi
    elif [[ -z "${INVENTORY_URL:-}" ]]; then
      payload="$(db_exec -v ON_ERROR_STOP=1 -v consumer="$consumer" -v stream_id="$stream_id" -At <<'SQL'
SELECT event_payload FROM dead_letter_events
WHERE consumer = :'consumer' AND stream_id = :'stream_id';
SQL
)"
    fi
    if [[ -n "${INVENTORY_URL:-}" ]]; then
      body="{\"action\":\"replay-dead-letter\",\"consumer\":\"$consumer\",\"stream_id\":\"$stream_id\""
      if [[ -n "${payload_base64:-}" ]]; then
        body+=" ,\"payload_base64\":\"$payload_base64\""
      fi
      body+="}"
      remote_post "$body"
    else
      if [[ -z "$payload" ]]; then
        echo "No payload found for $consumer stream entry $stream_id" >&2
        exit 1
      fi
      redis_exec XADD blinkut:events '*' event "$payload"
      db_exec -v ON_ERROR_STOP=1 -v consumer="$consumer" -v stream_id="$stream_id" <<'SQL'
DELETE FROM dead_letter_events WHERE consumer = :'consumer' AND stream_id = :'stream_id';
SQL
    fi
    ;;
  *)
    echo "Usage: bash scripts/replay-events.sh republish|reset-cursors|rebuild-catalog|dead-letter-list|replay-dead-letter" >&2
    exit 1
    ;;
esac
