#!/usr/bin/env bash
# The failover drill: starts a fresh failover stack, sends transfers to both API instances, kills the
# primary database, promotes the standby and checks that nothing the API confirmed is missing.
#
#   ./scripts/failover-drill.sh           # removes the stack afterwards
#   ./scripts/failover-drill.sh --keep    # leaves it running, with the promoted standby as primary
#
# It prints RPO_acknowledged_writes_lost, RTO_seconds and trial_balance_zero, and exits 0 only when
# no confirmed write was lost, service was back within 30 seconds and the books balance.
#
# The drill deletes the data of its own compose project, ledgerline-failover, before and after the
# run. LEDGERLINE_COMPOSE_PROJECT picks another project; ports come from .env or the environment.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

keep=false
case "${1:-}" in
  "") ;;
  --keep) keep=true ;;
  *) echo "usage: $0 [--keep]" >&2; exit 2 ;;
esac

if ! command -v node >/dev/null 2>&1; then
  echo "[drill] FAIL node is required (fnm install && fnm use)" >&2
  exit 1
fi

export LEDGERLINE_COMPOSE_PROJECT="${LEDGERLINE_COMPOSE_PROJECT:-ledgerline-failover}"
compose=(docker compose --progress quiet -p "${LEDGERLINE_COMPOSE_PROJECT}" -f compose.failover.yaml)

cleanup() {
  if [ "${keep}" = false ]; then
    "${compose[@]}" --profile tools down --volumes --remove-orphans >/dev/null 2>&1 || true
  fi
}
trap cleanup EXIT

echo "[drill] starting a fresh stack"
"${compose[@]}" --profile tools down --volumes --remove-orphans >/dev/null
"${compose[@]}" up -d --build --wait >/dev/null

node docker/failover/drill.mjs
