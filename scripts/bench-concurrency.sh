#!/usr/bin/env bash
# Compares the three ledger concurrency strategies under two kinds of traffic: transfers spread
# evenly over 1,000 accounts (64 users), and every transfer between the same two (16 users).
#
#   ./scripts/bench-concurrency.sh               # three rounds, about an hour
#   ./scripts/bench-concurrency.sh --rounds 1
#   ./scripts/bench-concurrency.sh --short       # 20-second runs that only check the script
#
# Every measurement gets a fresh stack. The database is seeded once and copied, so all of them start
# from the same data, and an unmeasured 20-second run warms the JVM up first. A round measures all
# six combinations, and each round starts with another strategy, so a machine that gets busier does
# not always hurt the same one. The table shows medians; the list below it shows every run with the
# load average.
#
# The benchmark deletes the data of its own compose project, ledgerline-bench, before and after
# every run. LEDGERLINE_COMPOSE_PROJECT picks another project; ports come from .env or the
# environment.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/.."

usage() { echo "usage: $0 [--rounds <n>] [--short]" >&2; exit 2; }
rounds=3
duration=full
while [ $# -gt 0 ]; do
  case "$1" in
    --rounds) [[ "${2:-}" =~ ^[1-9][0-9]*$ ]] || usage; rounds=$2; shift 2 ;;
    --short) duration=short; rounds=1; shift ;;
    *) usage ;;
  esac
done

command -v node >/dev/null 2>&1 || { echo "[bench] FAIL node is required (fnm install && fnm use)" >&2; exit 1; }

project="${LEDGERLINE_COMPOSE_PROJECT:-ledgerline-bench}"
compose=(docker compose --progress quiet -p "${project}")
reports=loadtest/build/reports
results=loadtest/build/bench
strategies=(optimistic serializable pessimistic)

# The load runs with one API key, far above any per-key limit meant for real clients.
export LEDGERLINE_RATELIMIT_PER_SECOND=1000000 LEDGERLINE_RATELIMIT_BURST=1000000
export LEDGERLINE_LOAD_BASE_URL="http://localhost:${LEDGERLINE_API_PORT:-8080}"
export LEDGERLINE_CONCURRENCY=optimistic

data="${project}_postgres-data"
seeded="${project}_seeded"

remove_stack() { "${compose[@]}" down --volumes --remove-orphans >/dev/null 2>&1; }
cleanup() {
  remove_stack || true
  docker volume rm "${seeded}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

copy_volume() {
  docker run --rm --entrypoint sh -v "$1:/from:ro" -v "$2:/to" "${postgres_image}" -c 'cp -a /from/. /to/'
}

load_average() { node -p 'os.loadavg()[0].toFixed(1)'; }

measure() {
  local round=$1 strategy=$2 traffic=$3 simulation summary before after key integrity
  case "${traffic}" in
    even) simulation=TransferSimulation; summary="summary.json" ;;
    hot) simulation=HotAccountSimulation; summary="summary-hot-account.json" ;;
  esac
  echo "[bench] round ${round}: ${strategy}, ${traffic}" >&2

  export LEDGERLINE_CONCURRENCY="${strategy}"
  remove_stack
  "${compose[@]}" create postgres >/dev/null
  copy_volume "${seeded}" "${data}"
  # Without the seed service: the copy is seeded already.
  "${compose[@]}" up -d --wait api webhook-sink >/dev/null
  [ "$("${compose[@]}" exec -T api printenv LEDGERLINE_CONCURRENCY)" = "${strategy}" ]

  ./gradlew :loadtest:gatlingRun --simulation=dev.ledgerline.load.TransferSimulation \
    -Dledgerline.load.duration=short --console=plain > "${results}/warm-up.log" 2>&1

  rm -f "${reports}/${summary}"
  before=$(load_average)
  # A missed latency floor fails the Gradle task, but the numbers are what this script is after.
  ./gradlew :loadtest:gatlingRun "--simulation=dev.ledgerline.load.${simulation}" \
    "-Dledgerline.load.duration=${duration}" --console=plain \
    > "${results}/${round}-${strategy}-${traffic}.log" 2>&1 || true
  after=$(load_average)
  if [ ! -s "${reports}/${summary}" ]; then
    echo "[bench] FAIL no result; see ${results}/${round}-${strategy}-${traffic}.log" >&2
    exit 1
  fi

  # A fast wrong ledger is worth nothing: recompute every balance from the postings.
  key=$(cat loadtest/build/seed/api-key.txt)
  integrity=$(curl -fsS -H "Authorization: Bearer ${key}" "${LEDGERLINE_LOAD_BASE_URL}/v1/ledger/integrity")

  node - "${reports}/${summary}" "${integrity}" "${round}" "${strategy}" "${traffic}" "${before}" "${after}" \
    >> "${results}/results.jsonl" <<'JS'
const [file, integrity, round, strategy, traffic, before, after] = process.argv.slice(2);
if (JSON.parse(integrity).ok !== true) {
  console.error(`[bench] FAIL the books do not balance: ${integrity}`);
  process.exit(1);
}
const summary = JSON.parse(require('node:fs').readFileSync(file, 'utf8'));
console.log(JSON.stringify({ round, strategy, traffic, before, after, ...summary }));
JS
}

rm -rf "${results}"
mkdir -p "${results}"
cleanup
"${compose[@]}" build >/dev/null
echo "[bench] seeding the database once" >&2
"${compose[@]}" up -d --wait >/dev/null
postgres_image=$(docker inspect --format '{{.Config.Image}}' "$("${compose[@]}" ps -q postgres)")
"${compose[@]}" stop >/dev/null
copy_volume "${data}" "${seeded}"
for ((round = 1; round <= rounds; round++)); do
  for traffic in even hot; do
    for ((i = 0; i < ${#strategies[@]}; i++)); do
      measure "${round}" "${strategies[$(((i + round - 1) % ${#strategies[@]}))]}" "${traffic}"
    done
  done
done

node - "${results}/results.jsonl" <<'JS'
const runs = require('node:fs').readFileSync(process.argv[2], 'utf8').trim().split('\n').map((l) => JSON.parse(l));
const strategies = ['optimistic', 'serializable', 'pessimistic'];
const median = (values) => {
  const sorted = [...values].sort((a, b) => a - b);
  const middle = Math.floor(sorted.length / 2);
  return sorted.length % 2 ? sorted[middle] : (sorted[middle - 1] + sorted[middle]) / 2;
};
const cell = (strategy, traffic) => {
  const mine = runs.filter((run) => run.strategy === strategy && run.traffic === traffic);
  const of = (field) => median(mine.map((run) => run[field]));
  return `${of('transfers_per_sec').toFixed(0)}/s, p99 ${of('p99_ms').toFixed(0)} ms, `
    + `${of('conflict_retries_per_sec').toFixed(1)} retries/s, ${of('error_rate').toFixed(2)} % errors`;
};
console.log(`\nMedian of ${new Set(runs.map((run) => run.round)).size} round(s)\n`);
console.log('| Strategy | Even traffic, 1,000 accounts | Hot traffic, 2 accounts |\n|---|---|---|');
for (const s of strategies) console.log(`| ${s} | ${cell(s, 'even')} | ${cell(s, 'hot')} |`);
console.log('\n| Round | Strategy | Traffic | Transfers/s | p50 ms | p99 ms | Errors % | Retries/s | Load average before → after |');
console.log('|---|---|---|---|---|---|---|---|---|');
for (const r of runs) {
  console.log(`| ${r.round} | ${r.strategy} | ${r.traffic} | ${r.transfers_per_sec.toFixed(0)} | ${r.p50_ms} | ${r.p99_ms} | `
    + `${r.error_rate.toFixed(2)} | ${r.conflict_retries_per_sec.toFixed(1)} | ${r.before} → ${r.after} |`);
}
console.log(`\n${runs[0].cpu}, ${runs[0].jvm}, commit ${runs[0].git_sha}`);
JS
