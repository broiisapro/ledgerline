#!/usr/bin/env bash
# The PRD §12 smoke check. Node is already required by the definition of done, so the wrapper only
# resolves the repository root and hands off to the script; no jq or Python is needed.
#
#   ./scripts/smoke.sh                  # the clean lifecycle
#   ./scripts/smoke.sh --inject-breaks  # the clean lifecycle plus the three-break day
#   ./scripts/smoke.sh --<mode>         # the clean lifecycle plus scripts/smoke/modes/<mode>.mjs
#
# It runs against LEDGERLINE_BASE_URL (default http://localhost:8080) and provisions its own fresh
# merchant through the compose `seed` service, so it is repeatable on a seeded database.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

if ! command -v node >/dev/null 2>&1; then
  echo "[smoke] FAIL node is required (fnm install && fnm use)" >&2
  exit 1
fi

exec node scripts/smoke/smoke.mjs "$@"
