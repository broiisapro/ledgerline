#!/usr/bin/env bash
#
# Runs the definition of done of one phase from the current checkout and prints PASS or FAIL for
# every command and every line it has to print. Exits non-zero when anything failed.
#
#   ./scripts/verify-dod.sh 1             # everything; the million-operation run alone takes most of an hour
#   ./scripts/verify-dod.sh 1 --no-load   # without the load test, whose floors need an idle machine
#   ./scripts/verify-dod.sh 2             # the broker, the read models and the three locking strategies
#   ./scripts/verify-dod.sh 2 --no-load   # with the benchmark's short runs instead of its full hour
#   ./scripts/verify-dod.sh 3             # the bank rail and the ISO 20022 messages; needs xmllint
#   ./scripts/verify-dod.sh 4             # the risk engine
#   ./scripts/verify-dod.sh 5             # the failover drill
#
# It leaves the checkout's own setup alone: the settings are a fresh copy of .env.example in a
# temporary folder (an existing .env is neither read nor changed), and the stack has its own compose
# project and free ports and is removed at the end, also after a failure or Ctrl-C.
#
# Needs Docker, JDK 25, gitleaks, and Node and pnpm in the pinned versions
# (eval "$(fnm env)" && fnm use && corepack enable). The full output of every command is kept in
# build/verify-dod/.
set -uo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.." || exit 2

usage() {
  echo "usage: ./scripts/verify-dod.sh <1|2> [--no-load] | 3 | 4 | 5" >&2
  exit 2
}

phase=""
load=true
for argument in "$@"; do
  case "${argument}" in
    --no-load) load=false ;;
    1 | 2 | 3 | 4 | 5) [[ -z "${phase}" ]] || usage; phase="${argument}" ;;
    *) usage ;;
  esac
done
[[ -n "${phase}" ]] || usage
[[ "${load}" == true || "${phase}" == [12] ]] || usage   # only these two put a load on the machine

tools=(docker java node curl git)
[[ "${phase}" == 5 ]] || tools+=(pnpm)
[[ "${phase}" != 1 ]] || tools+=(gitleaks)
[[ "${phase}" != 3 ]] || tools+=(xmllint)
for tool in "${tools[@]}"; do
  command -v "${tool}" >/dev/null 2>&1 || { echo "verify-dod: ${tool} is required" >&2; exit 2; }
done
if [[ "$(node --version)" != "v$(tr -d 'v[:space:]' < .node-version)" ]]; then
  echo "verify-dod: Node $(node --version) is active, .node-version asks for $(cat .node-version)" >&2
  exit 2
fi

# Settings exported in this shell would win over the fresh copy.
while IFS= read -r name; do
  unset "${name}"
done < <(compgen -e | grep -E '^(LEDGERLINE|COMPOSE|SCHEMATHESIS|WEBHOOK_SINK|PROCESSOR_SIM)_')

logs="build/verify-dod/phase-${phase}"
mkdir -p "${logs}"
settings="$(mktemp -d)"
cp .env.example "${settings}/env"
export COMPOSE_ENV_FILES="${settings}/env"

project="ll-verify-$$"
export COMPOSE_PROJECT_NAME="${project}" LEDGERLINE_COMPOSE_PROJECT="${project}"
export LEDGERLINE_E2E_COMPOSE_PROJECT="${project}"
# All sockets are open at the same time, so the ports differ.
read -r api_port db_port sim_port sink_port standby_port kafka_port < <(node -e '
  const net = require("node:net");
  const servers = Array.from({ length: 6 }, () => net.createServer().listen(0));
  Promise.all(servers.map((server) => new Promise((done) => server.once("listening", done)))).then(() => {
    console.log(servers.map((server) => server.address().port).join(" "));
    servers.forEach((server) => server.close());
  });')
export LEDGERLINE_API_PORT="${api_port}" LEDGERLINE_DB_PORT="${db_port}"
export LEDGERLINE_SIM_PORT="${sim_port}" LEDGERLINE_WEBHOOK_SINK_PORT="${sink_port}"
export LEDGERLINE_DB_STANDBY_PORT="${standby_port}" LEDGERLINE_KAFKA_PORT="${kafka_port}"
base_url="http://localhost:${api_port}"
export LEDGERLINE_BASE_URL="${base_url}" LEDGERLINE_E2E_BASE_URL="${base_url}"
export LEDGERLINE_LOAD_BASE_URL="${base_url}"
export LEDGERLINE_E2E_SINK_URL="http://localhost:${sink_port}"

# shellcheck disable=SC2329  # called by the trap
clean_up() {
  if [[ "${phase}" == 5 ]]; then
    docker compose -f compose.failover.yaml --profile tools down -v --remove-orphans >/dev/null 2>&1
  fi
  docker compose --profile streaming down -v --remove-orphans >/dev/null 2>&1
  rm -f "${settings}/env"
  rmdir "${settings}"
}
trap clean_up EXIT
trap 'exit 130' INT TERM

passed=0
failed=0
log=""

report() {
  if [[ "$1" == PASS ]]; then passed=$((passed + 1)); else failed=$((failed + 1)); fi
  printf '%s  %s\n' "$1" "$2"
}

# step <name> <command>: runs the command, keeps its output for the checks below, and reports its
# exit code.
step() {
  local name="$1" command="$2" started=${SECONDS} code
  log="${logs}/${name}.log"
  touch "${log}.started"
  bash -c "set -o pipefail; ${command}" > "${log}" 2>&1
  code=$?
  # colour codes would split the text the checks look for
  LC_ALL=C sed $'s/\033\\[[0-9;]*m//g' "${log}" > "${log}.plain" && mv "${log}.plain" "${log}"
  if [[ ${code} == 0 ]]; then
    report PASS "${command} ($((SECONDS - started)) s)"
  else
    report FAIL "${command} (exit ${code}, see ${log})"
  fi
}

# prints <regular expression> [description]: the last step's output has a matching line.
prints() {
  if grep -qE -- "$1" "${log}"; then
    report PASS "  prints ${2:-$1}"
  else
    report FAIL "  prints ${2:-$1} (not in ${log})"
  fi
}

# property_run <Gradle task> <operations>: that task printed a run of at least that many operations,
# and none of its runs had a violation. Only the ledger's runs count operations and violations; the
# payment aggregate's line has no violation count, because a violation there fails the build.
property_run() {
  if awk -v task="$1" -v floor="$2" '
      /^> Task / { current = $3 }
      /PROPERTY RUN: [0-9]+ operations/ && current == task {
        for (i = 1; i <= NF; i++) if ($i == "RUN:" && $(i + 1) + 0 >= floor) enough = 1
        if ($0 !~ /violations=0([^0-9]|$)/) broken = 1
      }
      END { exit !(enough && !broken) }' "${log}"; then
    report PASS "  prints PROPERTY RUN with at least $2 operations and violations=0 in $1"
  else
    report FAIL "  prints PROPERTY RUN with at least $2 operations and violations=0 in $1 (see ${log})"
  fi
}

# ran <Gradle task> <class>: that test class ran in the last step, nothing in it was skipped, and
# nothing failed. A filter that matches no class of that name would otherwise go unnoticed.
ran() {
  local module="${1#:}" result
  result="${module%%:*}/build/test-results/${module##*:}"
  result="$(find "${result}" -name "TEST-*.$2.xml" -newer "${log}.started" 2>/dev/null | head -1)"
  if [[ -n "${result}" ]] && grep -m1 '<testsuite ' "${result}" \
      | grep -qE ' tests="[1-9][0-9]*" skipped="0" failures="0" errors="0"'; then
    report PASS "  ran $2, $(grep -m1 -oE ' tests="[0-9]+"' "${result}" | tr -dc '0-9') tests, none skipped"
  else
    report FAIL "  ran $2 (no complete result from $1)"
  fi
}

# fuzz_result: the fuzzer generated test cases and every one of them passed.
fuzz_result() {
  local result
  result="$(grep -E '^ *[0-9]+ generated, ' "${log}" | tail -1 | sed 's/^ *//')"
  if awk '/^[0-9]+ generated, [0-9]+ passed$/ { ok = ($1 > 0 && $1 == $3) } END { exit !ok }' \
      <<< "${result}"; then
    report PASS "  prints ${result}"
  else
    report FAIL "  ${result:-no test case count} (every generated case must pass; see ${log})"
  fi
}

# load_floors: at least 300 transfers/s, p99 below 250 ms and errors below 0.5 %.
load_floors() {
  local result
  result="$(grep -oE 'LOAD RESULT: transfers/s=[0-9.]+ p99_ms=[0-9.]+ errors=[0-9.]+%' "${log}" | tail -1)"
  if awk -F'[= %]' '/LOAD RESULT/ { ok = ($4 >= 300 && $6 < 250 && $8 < 0.5) } END { exit !ok }' \
      <<< "${result}"; then
    report PASS "  ${result} (floors: 300, 250, 0.5%)"
  else
    report FAIL "  ${result:-no LOAD RESULT line} (floors: 300, 250, 0.5%; see ${log})"
  fi
}

id='[0-9a-hjkmnp-tv-z]{26}'
date='[0-9]{4}-[0-9]{2}-[0-9]{2}'

# start_stack [options]: options of docker compose itself, such as a profile.
start_stack() {
  step compose-up "docker compose ${1:+$1 }up -d --build --wait"
  step health "curl -fsS ${base_url}/actuator/health"
  prints '"status":"UP"'
}

phase_1() {
  step gradle-version "./gradlew --version"
  prints '^Gradle 9\.8\.1$' "Gradle 9.8.1"
  prints '^Launcher JVM: +25\.' "Launcher JVM 25"

  # Without --rerun-tasks a checkout that was already tested would answer UP-TO-DATE and run nothing.
  step gradle-check "./gradlew check --rerun-tasks --no-build-cache --console=plain"
  prints '^BUILD SUCCESSFUL' "BUILD SUCCESSFUL"
  property_run :ledger-core:propertyTest 100000
  property_run :api:propertyTest 10000

  step pnpm-install "pnpm install --frozen-lockfile"
  step pnpm-checks "pnpm -r lint && pnpm -r typecheck && pnpm -r test"
  step openapi-lint "pnpm openapi:lint"
  prints 'Your API description is valid' "Your API description is valid"
  step openapi-types "pnpm openapi:types && git diff --exit-code dashboard/src/api/schema.d.ts"

  start_stack

  step smoke "./scripts/smoke.sh"
  prints '^\[smoke\] api healthy$' "[smoke] api healthy"
  prints "^\[smoke\] payment pi_${id} succeeded gross=10000 CAD fee=320\$" \
    "[smoke] payment pi_<id> succeeded gross=10000 CAD fee=320"
  prints '^\[smoke\] idempotent replay identical=true replayed_header=true$' \
    "[smoke] idempotent replay identical=true replayed_header=true"
  prints '^\[smoke\] key reuse with different body -> 422 idempotency_key_reused$' \
    "[smoke] key reuse with different body -> 422 idempotency_key_reused"
  prints '^\[smoke\] webhook payment_intent\.succeeded delivered; signature verified by standardwebhooks$' \
    "[smoke] webhook payment_intent.succeeded delivered; signature verified by standardwebhooks"
  prints "^\[smoke\] refund re_${id} amount=2500 CAD -> partially_refunded\$" \
    "[smoke] refund re_<id> amount=2500 CAD -> partially_refunded"
  prints "^\[smoke\] reconciliation ${date} matched=2 breaks=0\$" \
    "[smoke] reconciliation <date> matched=2 breaks=0"
  prints "^\[smoke\] payout po_${id} paid\$" "[smoke] payout po_<id> paid"
  prints '^\[smoke\] trial balance zero: CAD USD EUR x POSTED PENDING ENCUMBERED$' \
    "[smoke] trial balance zero: CAD USD EUR x POSTED PENDING ENCUMBERED"
  prints '^SMOKE OK$' "SMOKE OK"

  step smoke-breaks "./scripts/smoke.sh --inject-breaks"
  prints "^\[smoke\] reconciliation ${date} breaks=3 MISSING_IN_LEDGER=1 DUPLICATE=1 AMOUNT_MISMATCH=1\$" \
    "[smoke] reconciliation <date> breaks=3 MISSING_IN_LEDGER=1 DUPLICATE=1 AMOUNT_MISMATCH=1"
  prints '^SMOKE OK$' "SMOKE OK"

  step schemathesis "./scripts/schemathesis.sh"
  fuzz_result

  step property-nightly "./gradlew :api:propertyTestNightly -Pledgerline.prop.ops=1000000 --console=plain --rerun-tasks --no-build-cache"
  property_run :ledger-core:propertyTestNightly 1000000
  property_run :api:propertyTestNightly 1000000

  if [[ "${load}" == true ]]; then
    rm -f loadtest/build/reports/summary.json
    step load "./gradlew :loadtest:gatlingRun --simulation=dev.ledgerline.load.TransferSimulation --console=plain"
    load_floors
    step load-summary "test -s loadtest/build/reports/summary.json"
  else
    echo "SKIP  the load test (--no-load)"
  fi

  step playwright "pnpm -C dashboard exec playwright install chromium && pnpm -C dashboard test:e2e"
  prints '^ *[0-9]+ passed' "<n> passed"

  step compose-down "docker compose down -v"
  step gitleaks "gitleaks detect --source . --log-opts=--all"
  prints 'no leaks found' "no leaks found"
}

phase_2() {
  step gradle-check "./gradlew check -Pledgerline.streaming=true --rerun-tasks --no-build-cache --console=plain"
  prints '^BUILD SUCCESSFUL' "BUILD SUCCESSFUL"
  ran :api:integrationTest BrokerKillMidBatchIT
  ran :api:integrationTest ReadModelRebuildIT
  ran :api:integrationTest WebhookRotationTest
  # the run above used optimistic, the default
  local strategy
  for strategy in serializable pessimistic; do
    step "strategy-${strategy}" "./gradlew :api:integrationTest --rerun :api:propertyTest --rerun -Pledgerline.concurrency=${strategy} --continue --no-build-cache --console=plain"
    prints '^BUILD SUCCESSFUL' "BUILD SUCCESSFUL"
    ran :api:integrationTest TransferRaceIT
    ran :api:integrationTest IdempotencyRaceIT
    property_run :api:propertyTest 10000
  done

  # The benchmark deletes the stack of its compose project, so it runs before this one's own.
  if [[ "${load}" == true ]]; then
    step bench "./scripts/bench-concurrency.sh"
  else
    step bench "./scripts/bench-concurrency.sh --short"
  fi
  for strategy in optimistic serializable pessimistic; do
    prints "^\| ${strategy} \| [0-9][^|]*\| [0-9][^|]*\|\$" "| ${strategy} | <even traffic> | <hot traffic> |"
  done

  step pnpm-install "pnpm install --frozen-lockfile"
  export LEDGERLINE_OUTBOX_MODE=both LEDGERLINE_READ_MODELS=on
  start_stack "--profile streaming"
  step smoke-streaming "./scripts/smoke.sh --streaming"
  prints '^\[smoke\] daily summary payments=[1-9][0-9]* gross=[0-9]+ net=[0-9]+$' \
    "[smoke] daily summary payments=<n> gross=<n> net=<n>"
  prints '^\[smoke\] read model lag_ms=1?[0-9]{1,3} \(< 2000\)$' "[smoke] read model lag_ms=<n> (< 2000)"
  prints '^SMOKE OK$' "SMOKE OK"
  step compose-down "docker compose --profile streaming down -v"
}

phase_3() {
  step iso20022-schemas "./scripts/fetch-iso20022-xsd.sh"
  prints 'pain\.001\.001\.13.* checksum ok$' "pain.001.001.13 checksum ok"
  prints 'pacs\.008\.001\.14.* checksum ok$' "pacs.008.001.14 checksum ok"
  step rails-tests "./gradlew :api:test --tests '*Iso20022*' --tests '*MoneyRequest*' --tests '*Pain001*' --tests '*Pacs008*' --rerun --no-build-cache --console=plain"
  prints '^BUILD SUCCESSFUL' "BUILD SUCCESSFUL"
  ran :api:test Iso20022AmountFormatTest
  ran :api:test MoneyRequestStateMachineTest
  ran :api:test Pain001SchemaTest
  ran :api:test Pacs008Test

  step pnpm-install "pnpm install --frozen-lockfile"
  start_stack
  step smoke-rails "./scripts/smoke.sh --rails"
  prints "^\[smoke\] money request mr_${id} accepted; pain\.001 valid against XSD\$" \
    "[smoke] money request mr_<id> accepted; pain.001 valid against XSD"
  prints "^\[smoke\] rail reconciliation ${date} matched=[1-9][0-9]* breaks=0; pacs\.008 valid against XSD\$" \
    "[smoke] rail reconciliation <date> matched=<n> breaks=0; pacs.008 valid against XSD"
  prints '^SMOKE OK$' "SMOKE OK"
  step compose-down "docker compose down -v"
}

phase_4() {
  step risk-tests "./gradlew :api:test --tests '*Risk*' --tests '*VelocityWindowBoundaryTest' --rerun --no-build-cache --console=plain"
  prints '^BUILD SUCCESSFUL' "BUILD SUCCESSFUL"
  ran :api:test RiskEvaluatorTest
  ran :api:test VelocityWindowBoundaryTest
  step backtest-writes-nothing "./gradlew :api:integrationTest --tests '*RiskBacktestSideEffectFreeIT' --rerun --no-build-cache --console=plain"
  ran :api:integrationTest RiskBacktestSideEffectFreeIT

  step pnpm-install "pnpm install --frozen-lockfile"
  start_stack
  step smoke-risk "./scripts/smoke.sh --risk"
  prints '^\[smoke\] risk BLOCK reasons=\[velocity_card_fingerprint\]$' \
    "[smoke] risk BLOCK reasons=[velocity_card_fingerprint]"
  prints '^\[smoke\] backtest changed=[1-9][0-9]* precision=[01](\.[0-9]+)? recall=[01](\.[0-9]+)?$' \
    "[smoke] backtest changed=<n> precision=<p> recall=<r>"
  prints '^SMOKE OK$' "SMOKE OK"
  step compose-down "docker compose down -v"
}

phase_5() {
  step failover-up "docker compose -f compose.failover.yaml up -d --build --wait"
  step failover-drill "./scripts/failover-drill.sh"
  prints '^RPO_acknowledged_writes_lost=0$' "RPO_acknowledged_writes_lost=0"
  prints '^RTO_seconds=[12]?[0-9](\.[0-9]+)?$' "RTO_seconds=<n>, below 30"
  prints '^trial_balance_zero=true$' "trial_balance_zero=true"
  step failover-down "docker compose -f compose.failover.yaml down -v"

  step acknowledged-writes "./gradlew :api:integrationTest -Pledgerline.failover=true --tests '*AcknowledgedWriteSurvivesFailoverIT' --rerun --no-build-cache --console=plain"
  ran :api:integrationTest AcknowledgedWriteSurvivesFailoverIT
}

echo "phase ${phase}: compose project ${project}, api on ${base_url}, logs in ${logs}"
"phase_${phase}"

echo
echo "phase ${phase}: ${passed} passed, ${failed} failed"
if [[ ${failed} != 0 ]]; then
  echo "VERIFY FAILED"
  exit 1
fi
echo "VERIFY OK"
