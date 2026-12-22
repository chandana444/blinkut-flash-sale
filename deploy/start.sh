#!/bin/sh
set -eu

if [ -n "${RENDER_DATABASE_URL:-}" ]; then
    # Render's internal connection string includes credentials. JDBC receives
    # them through DB_USER and DB_PASSWORD instead.
    database_address=${RENDER_DATABASE_URL#*@}
    export DB_URL="jdbc:postgresql://${database_address}"
fi

if [ -n "${INVENTORY_HOST:-}" ]; then
    export INVENTORY_URL="https://${INVENTORY_HOST}"
fi

exec java -jar /app/app.jar
