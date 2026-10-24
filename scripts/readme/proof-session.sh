#!/usr/bin/env bash
# The proof clip's terminal session (decision K51, PRD section 14). It runs the real nightly
# property tier at one million operations and the TransferRaceIT integration test, printing each
# command before it runs so the recording reads like a transcript.
#
# `--console=plain --warning-mode=none` trim Gradle's progress redraw and deprecation banner.
# `--quiet` is deliberately not used: in Gradle 9.8 it suppresses test standard output, which is
# where the `PROPERTY RUN: ... violations=0` line comes from.
#
# The wrapper `record-proof.sh` records this script with asciinema and converts the cast with agg.
set -euo pipefail

step() {
  local display="$1"
  shift
  printf '\n\033[1;32m$\033[0m %s\n' "${display}"
  "$@"
}

step "./gradlew :ledger-core:propertyTestNightly -Pledgerline.prop.ops=1000000 --console=plain --warning-mode=none" \
  ./gradlew :ledger-core:propertyTestNightly -Pledgerline.prop.ops=1000000 --console=plain --warning-mode=none
sleep 4

step "./gradlew :api:integrationTest --tests '*TransferRaceIT' --rerun --console=plain --warning-mode=none" \
  ./gradlew :api:integrationTest --tests '*TransferRaceIT' --rerun --console=plain --warning-mode=none

# Hold each result long enough to read in the GIF.
sleep 4
