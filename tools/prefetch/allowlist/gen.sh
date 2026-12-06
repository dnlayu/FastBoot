#!/usr/bin/env bash
# Regenerates fastboot2/src/main/resources/prefetch/allow-list.txt from the pinned jars in tools/prefetch/jars-*.txt.
# Usage: tools/prefetch/allowlist/gen.sh [--check]   (--check: fail if the committed file differs; CI runs this)
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
CACHE="${FASTBOOT_TEST_CACHE:-$HOME/.cache/fastboot-tests}"
JAVA="${JAVA:-java}"
OUT_FILE="$ROOT/fastboot2/src/main/resources/prefetch/allow-list.txt"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$CACHE" "$WORK/jars"
grep -hv '^#' "$ROOT"/tools/prefetch/jars-*.txt | while read -r url sha; do
  [ -n "$url" ] || continue
  f="$CACHE/$(basename "$url")"
  if [ ! -s "$f" ] || [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$sha" ]; then
    curl -sfL --retry 4 -o "$f.part" "$url"
    got=$(sha256sum "$f.part" | cut -d' ' -f1)
    [ "$got" = "$sha" ] || { echo "sha256 mismatch for $url: $got"; exit 1; }
    mv "$f.part" "$f"
  fi
  ln -sf "$f" "$WORK/jars/$(basename "$url")"
done
"$JAVA" "$ROOT/tools/prefetch/allowlist/AllowList.java" "$WORK/jars" "$WORK/allow-list.txt"
if [ "${1:-}" = "--check" ]; then
  diff -u "$OUT_FILE" "$WORK/allow-list.txt" && echo "allow-list.txt matches the pinned jars"
else
  cp "$WORK/allow-list.txt" "$OUT_FILE"
  echo "wrote $OUT_FILE"
fi
