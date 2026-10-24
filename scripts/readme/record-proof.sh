#!/usr/bin/env bash
# The README's proof clip (decision K51, PRD section 14).
#
#   ./scripts/readme/record-proof.sh
#
# Records the real one-million-operation property tier and the TransferRaceIT integration test
# with asciinema, then renders the cast with agg to assets/readme/ledgerline-proof.gif.
#
# The session runs with a temporary HOME and a temporary Gradle home that links to the real cache,
# so no personal path can appear in the recording, and with a plain PS1. The script checks its
# tools and never installs anything. `brew install asciinema agg` provides them.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.."

for tool in asciinema agg; do
  if ! command -v "${tool}" >/dev/null 2>&1; then
    echo "[readme] FAIL ${tool} is required (brew install asciinema agg)" >&2
    exit 1
  fi
done

workdir="$(mktemp -d "${TMPDIR:-/tmp}/ledgerline-proof.XXXXXX")"
tmp_home="$(mktemp -d "${TMPDIR:-/tmp}/ledgerline-home.XXXXXX")"
trap 'rm -rf "${workdir}" "${tmp_home}"' EXIT

# The real dependency cache through a neutral, temporary path: the build does not download the
# distribution or every dependency again, and a failure can only print the temporary path.
mkdir -p "${workdir}/gradle-home"
real_gradle="${GRADLE_USER_HOME:-${HOME}/.gradle}"
if [ -d "${real_gradle}" ]; then
  rmdir "${workdir}/gradle-home"
  ln -s "${real_gradle}" "${workdir}/gradle-home"
fi

HOME="${tmp_home}" GRADLE_USER_HOME="${workdir}/gradle-home" PS1='ledgerline $ ' \
  asciinema rec --overwrite --window-size 110x32 --idle-time-limit 5 --return \
  --command "bash scripts/readme/proof-session.sh" "${workdir}/proof.cast"

mkdir -p assets/readme
agg --theme github-dark --font-size 17 --line-height 1.35 --speed 1 \
  "${workdir}/proof.cast" assets/readme/ledgerline-proof.gif

gif="assets/readme/ledgerline-proof.gif"
size="$(wc -c < "${gif}" | tr -d ' ')"
echo "[readme] ${gif}: ${size} bytes"
if [ "${size}" -gt $((4 * 1024 * 1024)) ]; then
  echo "[readme] FAIL the proof GIF is larger than 4 MB; lower --font-size in this script" >&2
  exit 1
fi
