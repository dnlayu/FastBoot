#!/usr/bin/env bash
# Regenerates fastboot2/src/main/resources/prefetch/ml-pins.txt (P3b: Sinytra Connector builds for NeoForge 1.21.1
# whose launch plugins are hand-audited, pinned by whole-jar SHA-256) from tools/prefetch/mlpins/inputs.txt.
# Usage: tools/prefetch/mlpins/gen.sh [--check]   (--check: fail if the committed file differs). Java 17+.
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
CACHE="${FASTBOOT_TEST_CACHE:-$HOME/.cache/fastboot-tests}"
JAVA="${JAVA:-java}"
OUT_FILE="$ROOT/fastboot2/src/main/resources/prefetch/ml-pins.txt"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$CACHE/mlpins"
grep -v '^#' "$ROOT/tools/prefetch/mlpins/inputs.txt" | while IFS=$'\t' read -r kind url sha label; do
  [ -n "$url" ] || continue
  f="$CACHE/mlpins/${sha:0:12}-$(basename "$url")"
  if [ ! -s "$f" ] || [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$sha" ]; then
    curl -sfL --retry 4 -o "$f.part" "$url"
    got=$(sha256sum "$f.part" | cut -d' ' -f1)
    [ "$got" = "$sha" ] || { echo "sha256 mismatch for $url: $got"; exit 1; }
    mv "$f.part" "$f"
  fi
done
"$JAVA" "$ROOT/tools/prefetch/mlpins/MlPinsGen.java" "$ROOT/tools/prefetch/mlpins/inputs.txt" "$CACHE/mlpins" "$WORK/ml-pins.txt"
if [ "${1:-}" = "--check" ]; then
  diff -u "$OUT_FILE" "$WORK/ml-pins.txt" && echo "ml-pins.txt matches the pinned inputs"
else
  cp "$WORK/ml-pins.txt" "$OUT_FILE"
  echo "wrote $OUT_FILE"
fi
