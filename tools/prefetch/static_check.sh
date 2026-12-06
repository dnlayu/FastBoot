#!/usr/bin/env bash
# Source-level rules for fastboot2/src/main/java/net/dnlayu/fastboot/prefetch/** (P2-PLAN §1, R4 finding 4). The
# bytecode rules (no invokedynamic, no loader internals, the static P-closure) are in closure/ClosureTool.java.
#   1. LOGGER only in Prefetch.java (P never logs; the friendly line is logged on M0 by Prefetch).
#   2. Class.forName(..., true, ...) only in core/Closure.java (U4 initialises the closure on M0).
#   3. no loadClass( anywhere (P never runs a loader's loadClass for a list entry).
#   4. no lambdas or method references ('->', '::') anywhere (no invokedynamic linked on P).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DIR="$ROOT/fastboot2/src/main/java/net/dnlayu/fastboot/prefetch"
fail=0
report() { echo "FAIL: $1"; echo "$2" | sed 's/^/    /'; fail=1; }
strip() { sed -e 's#//.*$##' "$1" | perl -0pe 's#/\*.*?\*/##gs'; }   # code without comments
for f in $(find "$DIR" -name '*.java' | sort); do
  rel="${f#$DIR/}"
  code="$(strip "$f")"
  if [ "$rel" != "Prefetch.java" ] && hits=$(grep -n 'LOGGER' <<< "$code"); then report "$rel uses LOGGER (rule 1)" "$hits"; fi
  if [ "$rel" != "core/Closure.java" ] && hits=$(tr '\n' ' ' <<< "$code" | grep -oE 'forName\([^;]*,[[:space:]]*true[[:space:]]*,' ); then
    report "$rel calls Class.forName(..., true, ...) (rule 2)" "$hits"
  fi
  if hits=$(grep -n 'loadClass[[:space:]]*(' <<< "$code"); then report "$rel calls loadClass( (rule 3)" "$hits"; fi
  if hits=$(grep -nE -- '->|::' <<< "$code"); then report "$rel has a lambda or method reference (rule 4)" "$hits"; fi
done
n=$(find "$DIR" -name '*.java' | wc -l)
[ "$fail" = 0 ] && echo "static check: $n files under prefetch/ pass rules 1-4" || exit 1
