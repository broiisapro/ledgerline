#!/usr/bin/env bash
# The README's demo GIF.
#
#   ./scripts/readme/record-demo.sh
#
# Records the seeded compose stack's story with Playwright (headed viewport 1280x800, video on),
# then converts the WebM with ffmpeg and gifski to assets/readme/ledgerline-demo.gif. The stack
# must already be running and seeded: `docker compose up -d --build --wait` on a fresh volume.
#
# The script checks its tools and never installs anything. `brew install ffmpeg gifski` provides
# the two converters.
set -euo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")/../.."

BASE_URL="${LEDGERLINE_BASE_URL:-http://localhost:${LEDGERLINE_API_PORT:-8080}}"
SINK_URL="${LEDGERLINE_WEBHOOK_SINK_URL:-http://localhost:${LEDGERLINE_WEBHOOK_SINK_PORT:-8090}}"

for tool in node ffmpeg ffprobe gifski; do
  if ! command -v "${tool}" >/dev/null 2>&1; then
    echo "[readme] FAIL ${tool} is required (brew install ffmpeg gifski)" >&2
    exit 1
  fi
done

workdir="$(mktemp -d "${TMPDIR:-/tmp}/ledgerline-demo.XXXXXX")"
trap 'rm -rf "${workdir}"' EXIT

LEDGERLINE_BASE_URL="${BASE_URL}" LEDGERLINE_WEBHOOK_SINK_URL="${SINK_URL}" \
  node scripts/readme/record-demo.mjs "${workdir}/video"

video="$(find "${workdir}/video" -name '*.webm' -print -quit)"
if [ -z "${video}" ]; then
  echo "[readme] FAIL the recorder produced no video in ${workdir}/video" >&2
  exit 1
fi

mkdir -p assets/readme
# ffmpeg normalises the recording to the README's frame size and rate without audio; gifski does
# the palette and dithering.
ffmpeg -hide_banner -loglevel error -y -ss "$(cat "${workdir}/video/lead-seconds")" -i "${video}" \
  -vf "scale=960:-2:flags=lanczos,fps=12" -an "${workdir}/demo.mp4"
gifski --fps 12 --width 960 --quality 82 \
  --output assets/readme/ledgerline-demo.gif "${workdir}/demo.mp4"

gif="assets/readme/ledgerline-demo.gif"
size="$(wc -c < "${gif}" | tr -d ' ')"
duration="$(ffprobe -v error -show_entries format=duration -of default=nw=1:nk=1 "${gif}")"
echo "[readme] ${gif}: ${size} bytes, ${duration}s"
if [ "${size}" -gt $((8 * 1024 * 1024)) ]; then
  echo "[readme] FAIL the demo GIF is larger than 8 MB; lower --quality or the scale in this script" >&2
  exit 1
fi
duration_seconds="${duration%%.*}"
if [ "${duration_seconds}" -lt 30 ]; then
  echo "[readme] FAIL the demo GIF is shorter than 30 s; increase the pauses in record-demo.mjs" >&2
  exit 1
fi
