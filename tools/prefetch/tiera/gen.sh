#!/usr/bin/env bash
# Regenerates fastboot2/src/main/resources/prefetch/tier-a.txt (tier-A pins: JustEnoughCharacters' whole nested
# coremod jar, R4 fix 1; NeoForge's own coremods with their census, C18) from tools/prefetch/tiera/inputs.txt.
# Usage: tools/prefetch/tiera/gen.sh [--check]   (--check: fail if the committed file differs). Needs JDK 25 (FML 12).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
CACHE="${FASTBOOT_TEST_CACHE:-$HOME/.cache/fastboot-tests}"
JAVA="${JAVA:-java}"
OUT_FILE="$ROOT/fastboot2/src/main/resources/prefetch/tier-a.txt"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$CACHE/tiera" "$WORK/jars"
fetch() { # url sha256 dest
  if [ ! -s "$3" ] || [ "$(sha256sum "$3" | cut -d' ' -f1)" != "$2" ]; then
    curl -sfL --retry 4 -o "$3.part" "$1"
    got=$(sha256sum "$3.part" | cut -d' ' -f1)
    [ "$got" = "$2" ] || { echo "sha256 mismatch for $1: $got"; exit 1; }
    mv "$3.part" "$3"
  fi
}
grep -v '^#' "$ROOT/tools/prefetch/tiera/inputs.txt" | while IFS=$'\t' read -r kind url sha label; do
  [ -n "$url" ] || continue
  f="$CACHE/tiera/${sha:0:12}-$(basename "$url")"
  fetch "$url" "$sha" "$f"
  ln -sf "$f" "$WORK/jars/$(basename "$f")"
done
cp=""
while read -r url sha; do
  case "$url" in */loader-12.0.12.jar|*/asm-9.10.1.jar|*/asm-tree-9.10.1.jar|*/gson-2.11.0.jar|*/slf4j-api-2.0.16.jar|*/log4j-api-2.24.3.jar) ;; *) continue ;; esac
  f="$CACHE/$(basename "$url")"
  fetch "$url" "$sha" "$f"
  cp="$cp:$f"
done < <(grep -hv '^#' "$ROOT"/tools/prefetch/jars-*.txt "$ROOT/tools/prefetch/test-deps-cp.txt")
"$JAVA" -cp "${cp#:}" "$ROOT/tools/prefetch/tiera/TierAGen.java" "$ROOT/tools/prefetch/tiera/inputs.txt" \
  "$ROOT/tools/prefetch/tiera/neoforge-builds.txt" "$WORK/jars" "$WORK/tier-a.txt"
if [ "${1:-}" = "--check" ]; then
  diff -u "$OUT_FILE" "$WORK/tier-a.txt" && echo "tier-a.txt matches the pinned inputs"
else
  cp "$WORK/tier-a.txt" "$OUT_FILE"
  echo "wrote $OUT_FILE"
fi
