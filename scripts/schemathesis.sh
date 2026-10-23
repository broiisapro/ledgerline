#!/usr/bin/env bash
#
# FR-1.27: fuzz the running composed API with Schemathesis 4.31.1 against the committed
# openapi/ledgerline.yaml. Exits non-zero on any `not_a_server_error` or
# `response_schema_conformance` failure, so the nightly job and the DoD command both fail on a
# regression instead of printing a report nobody reads.
#
# Prerequisites (Wave 3 seed, agent-b's #126): a composed stack with the demo merchant seeded.
# The bearer key is read from LEDGERLINE_SCHEMATHESIS_API_KEY, then the seed's key file
# (loadtest/build/seed/api-key.txt), then the seed service log.
#
#   docker compose up -d --build --wait
#   ./scripts/schemathesis.sh
#
# Overrides: LEDGERLINE_SCHEMATHESIS_BASE_URL (default http://host.docker.internal:$LEDGERLINE_API_PORT),
# SCHEMATHESIS_MAX_EXAMPLES (default 25), SCHEMATHESIS_SEED (default 42),
# COMPOSE_PROJECT_NAME (default ledgerline) for the log fallback.

set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

image="schemathesis/schemathesis:4.31.1@sha256:e6d34d7defc8c8a5c7a684255648a43b169cfe0c1e51b2bae7c68c310f3b0ab7"
base_url="${LEDGERLINE_SCHEMATHESIS_BASE_URL:-http://host.docker.internal:${LEDGERLINE_API_PORT:-8080}}"
max_examples="${SCHEMATHESIS_MAX_EXAMPLES:-25}"
seed="${SCHEMATHESIS_SEED:-42}"

api_key="${LEDGERLINE_SCHEMATHESIS_API_KEY:-${LEDGERLINE_LOAD_API_KEY:-}}"
if [[ -z "${api_key}" && -s loadtest/build/seed/api-key.txt ]]; then
  api_key="$(grep -Eo 'sk_test_[A-Za-z0-9]+' loadtest/build/seed/api-key.txt | head -1 || true)"
fi
if [[ -z "${api_key}" ]]; then
  project="${COMPOSE_PROJECT_NAME:-ledgerline}"
  api_key="$(docker compose -p "${project}" logs --no-log-prefix seed 2>/dev/null \
    | grep -Eo 'sk_test_[A-Za-z0-9]+' | tail -1 || true)"
fi
if [[ -z "${api_key}" ]]; then
  echo "schemathesis: no seed API key (set LEDGERLINE_SCHEMATHESIS_API_KEY or run the seed)" >&2
  exit 1
fi

reports_dir="loadtest/build/reports/schemathesis"
mkdir -p "${reports_dir}"

echo "schemathesis: ${base_url} checks=not_a_server_error,response_schema_conformance"
echo "schemathesis: max_examples=${max_examples} seed=${seed}"

# The image sets SCHEMATHESIS_COVERAGE=true; its tracecov report handler expects CLI params this
# build does not register and crashes before the first request. We do not use coverage reports.
docker run --rm \
  --add-host=host.docker.internal:host-gateway \
  -e "SCHEMATHESIS_COVERAGE=false" \
  -e "LEDGERLINE_SCHEMATHESIS_BASE_URL=${base_url}" \
  -e "LEDGERLINE_SCHEMATHESIS_API_KEY=${api_key}" \
  -e "PYTHONPATH=/schemathesis" \
  -v "${repo_root}/openapi:/spec:ro" \
  -v "${repo_root}/scripts/schemathesis:/schemathesis:ro" \
  -v "${repo_root}/${reports_dir}:/reports" \
  -w /schemathesis \
  "${image}" \
  --config-file /schemathesis/schemathesis.toml \
  run /spec/ledgerline.yaml \
  --checks not_a_server_error,response_schema_conformance \
  --max-examples "${max_examples}" \
  --seed "${seed}" \
  --report json,junit \
  --report-dir /reports
