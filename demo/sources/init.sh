#!/bin/sh
# Run on first initialization of each source volume.
set -eu
psql -X --set ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" \
  --single-transaction -f /opt/report-sources/catalog.sql -f /opt/report-sources/sync-fields.sql -f "/opt/report-sources/$POSTGRES_DB.sql"
