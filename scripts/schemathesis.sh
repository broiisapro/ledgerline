#!/usr/bin/env bash
#
# FR-1.27: fuzz the running composed API with Schemathesis 4.31.1 against the committed
# openapi/ledgerline.yaml. Exits non-zero on any server error and on any response that doesn't match
# the contract, so the nightly job and the DoD command both fail on a regression instead of printing
# a report nobody reads. The one server error it accepts is `501 not_implemented` from an operation
# whose contract lists 501: agreed on, but not built yet (scripts/schemathesis/schemathesis_hooks.py).
#
# Prerequisites: a composed stack with the demo merchant seeded. The fuzz run provisions its own
# throwaway merchant through the compose `seed` service's `provision` mode (the way the smoke check
# does), so it never touches the load-test merchant's accounts or balances. Set
# LEDGERLINE_SCHEMATHESIS_API_KEY to reuse a merchant instead of provisioning one.
#
#   docker compose up -d --build --wait
#   ./scripts/schemathesis.sh
#
# Overrides: LEDGERLINE_SCHEMATHESIS_API_KEY (use this bearer key instead of provisioning),
# LEDGERLINE_SCHEMATHESIS_BASE_URL (default http://host.docker.internal:$LEDGERLINE_API_PORT),
# SCHEMATHESIS_MAX_EXAMPLES (default 25), SCHEMATHESIS_SEED (default 42),
# LEDGERLINE_COMPOSE_PROJECT / COMPOSE_PROJECT_NAME (default ledgerline) for the seed service.

set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${repo_root}"

image="schemathesis/schemathesis:4.31.1@sha256:e6d34d7defc8c8a5c7a684255648a43b169cfe0c1e51b2bae7c68c310f3b0ab7"
base_url="${LEDGERLINE_SCHEMATHESIS_BASE_URL:-http://host.docker.internal:${LEDGERLINE_API_PORT:-8080}}"
max_examples="${SCHEMATHESIS_MAX_EXAMPLES:-25}"
seed="${SCHEMATHESIS_SEED:-42}"
project="${LEDGERLINE_COMPOSE_PROJECT:-${COMPOSE_PROJECT_NAME:-ledgerline}}"

# Provisions a fresh throwaway merchant and echoes its bearer key. The provision mode prints one
# `SEED RESULT: {...}` line; the key is the `sk_test_…` token every result carries.
provision_merchant() {
  local email password output result
  email="fuzz+$(date +%s)-$(openssl rand -hex 4)@ledgerline.test"
  password="fuzz-$(openssl rand -hex 16)"
  if ! output="$(docker compose -p "${project}" run --rm --no-deps -T \
      -e "LEDGERLINE_SEED_MODE=provision" \
      -e "LEDGERLINE_SEED_EMAIL=${email}" \
      -e "LEDGERLINE_SEED_PASSWORD=${password}" \
      seed 2>&1)"; then
    echo "schemathesis: cannot provision a fuzz merchant through the compose seed service" >&2
    echo "${output}" | tail -20 >&2
    echo "schemathesis: is the stack up? (docker compose -p ${project} up -d --build --wait)" >&2
    return 1
  fi
  result="$(printf '%s\n' "${output}" | grep '^SEED RESULT: ' | tail -1 || true)"
  if [[ -z "${result}" ]]; then
    echo "schemathesis: the seed printed no merchant: ${output: -1000}" >&2
    return 1
  fi
  printf '%s\n' "${result}" | grep -Eo 'sk_test_[A-Za-z0-9]+' | head -1
}

if [[ -n "${LEDGERLINE_SCHEMATHESIS_API_KEY:-}" ]]; then
  api_key="${LEDGERLINE_SCHEMATHESIS_API_KEY}"
  echo "schemathesis: using LEDGERLINE_SCHEMATHESIS_API_KEY"
else
  api_key="$(provision_merchant)"
  if [[ -z "${api_key}" ]]; then
    echo "schemathesis: the fuzz merchant's API key was not printed" >&2
    exit 1
  fi
  echo "schemathesis: provisioned a dedicated fuzz merchant in project ${project}"
fi

reports_dir="loadtest/build/reports/schemathesis"
mkdir -p "${reports_dir}"

echo "schemathesis: ${base_url} checks=no_unplanned_server_error,response_schema_conformance"
echo "schemathesis: max_examples=${max_examples} seed=${seed}"

# The image sets SCHEMATHESIS_COVERAGE=true; its tracecov report handler expects CLI params this
# build does not register and crashes before the first request. We do not use coverage reports.
#
# The container runs as the caller: on Linux the image's own user may not write to the mounted report
# folder, which belongs to whoever runs this script.
docker run --rm \
  --user "$(id -u):$(id -g)" \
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
  --checks no_unplanned_server_error,response_schema_conformance \
  --max-examples "${max_examples}" \
  --seed "${seed}" \
  --report json,junit \
  --report-dir /reports
