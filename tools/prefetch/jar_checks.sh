#!/usr/bin/env bash
# Per-jar prefetch checks for a built release jar (CI node job; P2-PLAN §5-§8, R4 finding 4):
#   ClosureTool check: the shipped closure lists equal the static walk; no invokedynamic, no loader internals,
#                      no loadClass/LOGGER in prefetch/**;
#   LoadAll:           every prefetch class loads with only the JDK, ASM and Mixin on the class path.
# Usage: tools/prefetch/jar_checks.sh <jar>
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CACHE="${FASTBOOT_TEST_CACHE:-$HOME/.cache/fastboot-tests}"
JAVA="${JAVA:-java}"
mkdir -p "$CACHE"
deps=()
while read -r url sha; do
  case "$url" in */asm-9.10.1.jar|*/sponge-mixin-0.17.5+mixin.0.8.7.jar) ;; *) continue ;; esac
  f="$CACHE/$(basename "$url")"
  if [ ! -s "$f" ] || [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$sha" ]; then
    curl -sfL --retry 4 -o "$f.part" "$url"
    [ "$(sha256sum "$f.part" | cut -d' ' -f1)" = "$sha" ] || { echo "sha256 mismatch for $url"; exit 1; }
    mv "$f.part" "$f"
  fi
  deps+=("$f")
done < <(grep -hv '^#' "$ROOT/tools/prefetch/jars-k.txt")
[ "${#deps[@]}" = 2 ] || { echo "pinned ASM/Mixin jars not found in jars-k.txt"; exit 1; }
"$JAVA" "$ROOT/tools/prefetch/closure/ClosureTool.java" check "$1"
"$JAVA" "$ROOT/tools/prefetch/closure/LoadAll.java" "$1" "${deps[@]}"
