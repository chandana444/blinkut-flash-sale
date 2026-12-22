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
  *)
    echo "Usage: bash scripts/replay-events.sh republish|reset-cursors|rebuild-catalog" >&2
    exit 1
    ;;
esac
