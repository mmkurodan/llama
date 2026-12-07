#!/usr/bin/env bash
# =============================================================================
# regression_quick.sh — run regression_test.sh with "quick test" parameters
#
# Quick profile:
#   --fast                     skip the per-profile generation sweeps (§3/§4/§5/§12)
#   --section 6 … --section 11 streaming / embeddings / tokenize / structured output /
#                              sampling / error handling (§1 sanity + §2 discovery always run)
#   --section 13               multimodal / mmproj image-model tests, "default Vision" only
#                              (the heavy E4B "Test11 mmproj MTP" is left to the full run;
#                              use --no-vision to skip §13)
#   --section 14               MCP / tool calling against the MCP server (--mcp-url,
#                              default http://localhost:8000/sse), model "default Chat"
#                              (override with --mcp-model NAME, repeatable); skipped if the
#                              MCP server is down; use --no-mcp to skip §14
#
# The run is logged like any regression_test.sh run:
#   logs/regression/latest.log  (→ regression_<timestamp>.log)
#
# Usage: ./scripts/regression_quick.sh [--no-vision] [--timeout N] [regression_test.sh options...]
#   --no-vision     skip §13 (mmproj / image input) — the heaviest part of the quick run
#   --no-mcp        skip §14 (MCP / tool calling)
#   --timeout N     per-request timeout in seconds
#                   (quick default: 600 with vision — model load + image encode; 180 with --no-vision)
#   Any other option is passed through to regression_test.sh
#   (e.g. --base-url URL, --no-color, --log FILE, --no-log, --profile NAME).
# =============================================================================

set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BASE_URL="http://127.0.0.1:11434"
TIMEOUT=""
VISION=1
VISION_SECTIONS=(13)
MCP_SECTIONS=(14)
BASE_SECTIONS=(6 7 8 9 10 11)
PASSTHRU=()

while [[ $# -gt 0 ]]; do
  case "$1" in
    --no-vision)   VISION_SECTIONS=(); VISION=0; shift ;;
    --no-mcp)      MCP_SECTIONS=(); shift ;;
    --with-vision) shift ;;  # now the default; kept for compatibility
    --timeout)     TIMEOUT="$2"; shift 2 ;;
    --base-url)    BASE_URL="$2"; PASSTHRU+=("$1" "$2"); shift 2 ;;
    -h|--help)     sed -n '3,26p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *)             PASSTHRU+=("$1"); shift ;;
  esac
done

# Preflight: fail fast with a clear message if the API server is not up,
# instead of a screen of FAILs from §1.
if ! curl -sf --max-time 5 "$BASE_URL/health" >/dev/null 2>&1; then
  echo "ERROR: API server not reachable at $BASE_URL/health"
  echo "       Start the app's API server (or pass --base-url) and retry."
  exit 2
fi

if [[ -z "$TIMEOUT" ]]; then
  if [[ $VISION -eq 1 ]]; then TIMEOUT=600; else TIMEOUT=180; fi
fi

SECTIONS=("${BASE_SECTIONS[@]}" "${VISION_SECTIONS[@]}" "${MCP_SECTIONS[@]}")
ARGS=(--fast --timeout "$TIMEOUT")
[[ $VISION -eq 1 ]] && ARGS+=(--vision-profile "default Vision")
for s in "${SECTIONS[@]}"; do ARGS+=(--section "$s"); done
ARGS+=("${PASSTHRU[@]}")

echo "Quick regression: sections 1,2,$(IFS=,; echo "${SECTIONS[*]}") (fast) timeout=${TIMEOUT}s"
start=$(date +%s)
"$SCRIPT_DIR/regression_test.sh" "${ARGS[@]}"
rc=$?
echo "Elapsed: $(( $(date +%s) - start ))s  (exit $rc)"
exit $rc
