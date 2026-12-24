#!/bin/sh
# Prepares a freshly initialised primary for one synchronous standby. The postgres image runs this
# once, as an init script, after 01-roles.sql has created the application's roles.
set -eu

: "${LEDGERLINE_DB_REPLICATION_PASSWORD:?is required}"

psql -v ON_ERROR_STOP=1 -v password="${LEDGERLINE_DB_REPLICATION_PASSWORD}" \
  --username "${POSTGRES_USER}" --dbname postgres <<'SQL'
CREATE ROLE ledgerline_replicator LOGIN REPLICATION PASSWORD :'password';
SELECT pg_create_physical_replication_slot('pg_standby');
-- Read by the real server start that follows this script, not by the temporary server running it.
-- Setting it as a server argument instead would make the commits above wait for a standby that
-- cannot exist yet.
ALTER SYSTEM SET synchronous_standby_names = 'pg_standby';
SQL

echo 'host replication ledgerline_replicator all scram-sha-256' >> "${PGDATA}/pg_hba.conf"
