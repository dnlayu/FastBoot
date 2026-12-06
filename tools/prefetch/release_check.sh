#!/usr/bin/env bash
# This file is part of FastBoot.
#
# Licensed under the PolyForm Shield License 1.0.0
# (https://polyformproject.org/licenses/shield/1.0.0).
#
# Prefetch release check (P2-PLAN §6): fails if anything the product ships or the audit relies on is stale.
#   1. allow-list.txt   = AllowList.java over the SHA-256-pinned component jars (tools/prefetch/jars-*.txt)
#   2. tier-a.txt       = TierAGen.java over the pinned JustEnoughCharacters / NeoForge inputs (needs Java 25)
#   2b. ml-pins.txt     = MlPinsGen.java over the pinned Sinytra Connector builds (P3b)
#   3. closure-{k,cp,ml}.txt = ClosureTool's static walk over freshly compiled prefetch classes; no indy (R4 fix 4)
#   4. the audit tool's Python digests = the Java generators' (watch.py selftest), so the weekly watch can't drift
#   5. every allow-listed Fabric Loader build has a reviewed audited-source record (audit/fabric-src-reviewed.txt)
#   6. the JDK baseline covers JDK 21 and 25 (audit/jdk-members.txt)
# Usage: JAVA=<java 25> tools/prefetch/release_check.sh   (CI: build.yml job "prefetch release check")
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
JAVA="${JAVA:-java}"
JAVAC="${JAVAC:-$(dirname "$(command -v "$JAVA")")/javac}"
PF="$ROOT/fastboot2/src/main/java/net/dnlayu/fastboot/prefetch"
RES="$ROOT/fastboot2/src/main/resources/prefetch"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
fail=0
step() { echo "== $*"; }

step "1. allow-list.txt vs the pinned jars"
JAVA="$JAVA" "$ROOT/tools/prefetch/allowlist/gen.sh" --check || fail=1

step "2. tier-a.txt vs the pinned inputs"
JAVA="$JAVA" "$ROOT/tools/prefetch/tiera/gen.sh" --check || fail=1

step "2b. ml-pins.txt (Sinytra Connector builds, P3b) vs the pinned inputs"
JAVA="$JAVA" "$ROOT/tools/prefetch/mlpins/gen.sh" --check || fail=1

step "3. closure lists vs the static walk (and source rules)"
"$ROOT/tools/prefetch/static_check.sh" || fail=1
mkdir -p "$WORK/classes" "$WORK/res"
"$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$WORK/classes" "$PF"/core/*.java "$PF"/k/*.java "$PF"/cp/*.java \
  "$PF"/ml/*.java "$PF"/probe/*.java
"$JAVA" "$ROOT/tools/prefetch/closure/ClosureTool.java" generate "$WORK/classes" "$WORK/res" > /dev/null
for k in k cp ml; do
  if diff -u "$RES/closure-$k.txt" "$WORK/res/prefetch/closure-$k.txt"; then echo "closure-$k.txt matches the walk"
  else echo "closure-$k.txt is STALE: regenerate it (docs/BUILD.md)"; fail=1; fi
done

step "4. audit tool digests = the generators'"
python3 -I "$ROOT/tools/prefetch/audit/watch.py" selftest || fail=1

step "5. Fabric Loader audited-source review record covers every allow-listed build"
python3 -I "$ROOT/tools/prefetch/audit/watch.py" fabric-src --out "$WORK/fsrc.json" > /dev/null || fail=1
python3 -I -c "import json,sys; d=json.load(open(sys.argv[1])); [print('UNREVIEWED: '+f['title']) for f in d['findings']]; sys.exit(1 if d['findings'] or d['failed'] else 0)" \
  "$WORK/fsrc.json" && echo "every allow-listed Fabric Loader build's audited sources are reviewed" || fail=1

step "6. JDK baseline"
for f in 21 25; do
  grep -q "^$f	" "$ROOT/tools/prefetch/audit/jdk-members.txt" || { echo "no JDK $f baseline in audit/jdk-members.txt"; fail=1; }
done
echo "JDK baseline: $(cut -f2 "$ROOT/tools/prefetch/audit/jdk-members.txt" | grep -v '^#\|^$' | sort -u | tr '\n' ' ')"

if [ "$fail" != 0 ]; then echo "prefetch release check: FAILED"; exit 1; fi
echo "prefetch release check: everything current"
