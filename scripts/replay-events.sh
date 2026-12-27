#!/usr/bin/env bash
set -euo pipefail

case "${1:-}" in
  republish)
    docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 \
      -c "UPDATE outbox SET published_at = NULL;"
    ;;
  reset-cursors)
    docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 \
      -c "DELETE FROM stream_cursors;"
    ;;
  rebuild-catalog)
    docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 <<'SQL'
BEGIN;
DELETE FROM catalog_stock;
DELETE FROM consumed_events WHERE consumer = 'catalog';
DELETE FROM stream_cursors WHERE consumer = 'catalog';
COMMIT;
SQL
    ;;
  dead-letter-list)
    docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 \
      -c "SELECT consumer, stream_id, event_id, error, failed_at FROM dead_letter_events ORDER BY failed_at;"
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
      payload="$(cat "$payload_file")"
    else
      payload="$(docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 -v consumer="$consumer" -v stream_id="$stream_id" -At <<'SQL'
SELECT event_payload FROM dead_letter_events
WHERE consumer = :'consumer' AND stream_id = :'stream_id';
SQL
)"
    fi
    if [[ -z "$payload" ]]; then
      echo "No payload found for $consumer stream entry $stream_id" >&2
      exit 1
    fi
    docker compose exec -T redis redis-cli XADD blinkut:events '*' event "$payload"
    docker compose exec -T postgres psql -U blinkut -d blinkut -v ON_ERROR_STOP=1 \
      -v consumer="$consumer" -v stream_id="$stream_id" <<'SQL'
DELETE FROM dead_letter_events WHERE consumer = :'consumer' AND stream_id = :'stream_id';
SQL
    ;;
  *)
    echo "Usage: bash scripts/replay-events.sh republish|reset-cursors|rebuild-catalog|dead-letter-list|replay-dead-letter" >&2
    exit 1
    ;;
esac
