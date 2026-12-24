#!/bin/sh
# Starts the standby. The first start clones the primary through the delayed cross-region link; a
# later start finds the data directory and carries on from it.
set -eu

: "${LEDGERLINE_DB_REPLICATION_PASSWORD:?is required}"
delay_ms="${FAILOVER_REPLICATION_DELAY_MS:-10}"
toxics=http://toxiproxy:8474/proxies/replication/toxics

# One toxic per direction, so a commit waits for twice the delay: once for the WAL to arrive and
# once for the standby's confirmation to come back.
for stream in upstream downstream; do
  name="delay_${stream}"
  if ! wget -qO /dev/null "${toxics}/${name}" 2>/dev/null; then
    wget -qO /dev/null --header 'Content-Type: application/json' --post-data \
      "{\"name\":\"${name}\",\"type\":\"latency\",\"stream\":\"${stream}\",\"attributes\":{\"latency\":${delay_ms}}}" \
      "${toxics}"
  fi
done

if [ ! -s "${PGDATA}/PG_VERSION" ]; then
  mkdir -p "${PGDATA}"
  # What a clone that was interrupted left behind: pg_basebackup needs an empty directory.
  find "${PGDATA}" -mindepth 1 -delete
  chown postgres:postgres "${PGDATA}"
  chmod 700 "${PGDATA}"
  # -R writes standby.signal and primary_conninfo; application_name is the name the primary's
  # synchronous_standby_names waits for.
  gosu postgres pg_basebackup --pgdata="${PGDATA}" --wal-method=stream --slot=pg_standby \
    --checkpoint=fast --write-recovery-conf \
    --dbname="host=toxiproxy port=5432 user=ledgerline_replicator password=${LEDGERLINE_DB_REPLICATION_PASSWORD} application_name=pg_standby"
fi

# The clone carries the primary's synchronous_standby_names. A server argument overrides it, so the
# standby does not wait for a standby of its own after it has been promoted.
exec docker-entrypoint.sh postgres -c synchronous_standby_names=
