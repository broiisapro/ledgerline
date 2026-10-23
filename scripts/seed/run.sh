#!/usr/bin/env bash
# Runs the demo seed against the local compose stack in a one-shot container.
#
#   scripts/seed/run.sh                       # seed the demo merchant (a no-op once seeded)
#   scripts/seed/run.sh --ledgerline.seed.mode=provision \
#       --ledgerline.seed.email=smoke@ledgerline.test
#
# The service definition lives in compose.yaml and uses the API image, so the database and the
# merchant provisioner are the same ones the API uses. Set LEDGERLINE_COMPOSE_PROJECT when the
# stack runs under a non-default project name (CI always does).
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.."
project="${LEDGERLINE_COMPOSE_PROJECT:-ledgerline}"
exec docker compose -p "${project}" run --rm --no-deps seed "$@"
