#!/usr/bin/env bash
# Unit/harness tests for FastBoot 2.x code that can run without Minecraft:
#   fade         StartupFade against control-flow models of every hooked overlay shape
#   atcache      AtTargetsCache against the real accesstransformers/at-parser 11.0.2 jars and a stand-in
#                for FML's AccessTransformerService
#   realservice  AtTargetsCache against FML's REAL AccessTransformerService from the loader jar of every
#                NeoForge line the cache is on (FML 10.0.32, 10.0.36, 11.0.15, 11.0.16, 12.0.12), with
#                publication boundaries, plus the final-field status check (review findings 2 and 3)
#   prefetch-core     prefetch core (no Minecraft): SHA-256 vs JCA; the class-file parser vs ASM on every class of
#                     the pinned jars; Ad9'/Ad11/Ad12 fixtures; build ids vs the allow-list (+ cache); the tier-A pin
#                     format (R4 fix 1); list store, re-record rules, unclean marker, fingerprint, the scaled cap;
#                     the Mixin replica; the refusal lines
#   prefetch-c14      C14 (R4 fix 2) against the JDK's real URLClassLoader: the design's fixtures, R4's S1-S4, the
#                     CR/LF main-section cut, D2 (own JVM with the JDK's jar check on)
#   prefetch-mixin    the fields and API the Mixin snapshot reads, on Mixin 0.16.5 and 0.17.0-0.17.5
#   prefetch-k        the K adapter against a REAL KnotClassLoader of every Fabric Loader 0.18.0-0.20.1 (handles,
#                     shapes, C14, U4 dry run, P's loop on fixture jars, the signed-jar policy, the R-row stop)
#   prefetch-static   source rules (static_check.sh), the static P-closure lists vs the walk over freshly compiled
#                     classes (R4 fix 4) and the method-level handle rules 6-7 (P3b), the allow-list vs the pinned jars
# They compile the shipped sources from fastboot2/src (as committed, i.e. the 1.21.1-neoforge
# Stonecutter state) with small stand-ins for the loader classes in tools/tests/*/stubs.
#
#   prefetch-tierv    the strict tier-V verifier and rule N (cp/TierV) over R3/R4's counterexamples R1-R14, the v3.1
#                     corpus, the ML cases, the real Connector generator, CustomSkinLoader 15.1 and I18nUpdateMod 3.8.0
#                     (each refused in exactly one line); FML 10.0.32 on Java 21, 12.0.12 on Java 25
#   prefetch-cp       the CP adapter against a REAL TransformingClassLoader of every FML build NeoForge 21.10-26.3 uses
#                     (10.0.32-12.0.16), with NeoForge's real nested coremods: handles, tiers, C5/C8/C18/C20/C24, the
#                     dry run, P's admissions, FML's statistics vs the game's own counting, R-row, refusals
#   prefetch-tiera    tier-a.txt = the generator over the pinned inputs (gen.sh --check); R4 fix 1 on every
#                     JustEnoughCharacters build 1.21.9-26.3 (whole-jar pin, element check, mechanical audit); Java 25
#   prefetch-ml       the ML adapter (NeoForge 21.1) against a REAL ModLauncher TransformingClassLoader over SJH 3.0.8
#                     modules, FML 4's launch plugins, Mixin's ModLauncher plugin, a Java ITransformer and a REAL JS
#                     coremod (NeoForge's coremods engine on Nashorn), on three stacks (21.1.1 / 21.1.219 / 21.1.267);
#                     SJH + ASM on the module path with only --add-opens java.lang.invoke=cpw.mods.securejarhandler
#                     (production); route-ladder modes (silent, forced Unsafe + friendly-line order, already warned, deny)
#   prefetch-env      Env.check (C1/C7/C9/C13/C16/C22) in real JVM launches: -javaagent, JAVA_TOOL_OPTIONS, JDK_JAVA_OPTIONS,
#                     jdwp, java -jar with Launcher-Agent-Class, the attach listener, JFR method tracing (P2-PLAN "v3checks")
#   prefetch-stats    FML's real ClassTransformStatistics 25% check through the product's FmlCounters (P2-PLAN "stats")
#   prefetch-model    the design's v3.1 lock model, reduced: P in 0 cycles, both negative controls still hang ("model")
#   closure drift     (inside prefetch-k/-cp/-ml) every adapter smoke runs with JFR class events + -Xlog:class+init and
#                     ClosureDrift.java checks P's threads loaded/initialised nothing outside the static closure ("closure");
#                     P3b (G3): each smoke adds a bulk list (140 packages) so P calls every handle > 127 times, checks
#                     every handle is customised after U4's pre-warm, and K runs a positive control (handles not
#                     pre-warmed must show up as LambdaForm customisation on P)
#   prefetch-pkg      the package step (ml/PackageStep) on real SJH 3.0.8: stock-equivalence rounds, the controls,
#                     the adversary rounds, the directed adversary (the wrong-way control must deadlock), R4's fixtures
# Usage: tools/tests/run.sh [fade] [atcache] [realservice] [prefetch] [prefetch-<set>]   (default: all)
# JDKs:  FASTBOOT_TEST_JDKS="<java home> <java home> ..." runs every set on each JDK (default: JAVA_HOME,
#        else java/javac on PATH). FML 11/12 are Java 25 class files: realservice fails unless every FML
#        version ran on at least one JDK, so give it a JDK 25 (CI: 21 and 25).
# Needs: curl, sha256sum, perl. Downloads the jars sha256-pinned below and in tools/prefetch/jars-*.txt into
# ${FASTBOOT_TEST_CACHE:-~/.cache/fastboot-tests}. prefetch-k also needs keytool and jarsigner (in every JDK).
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TESTS="$ROOT/tools/tests"
SRC="$ROOT/fastboot2/src/main/java/net/dnlayu/fastboot"
CACHE="${FASTBOOT_TEST_CACHE:-$HOME/.cache/fastboot-tests}"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT

CENTRAL=https://repo1.maven.org/maven2
NEO=https://maven.neoforged.net/releases
# url sha256
JARS="
$NEO/net/neoforged/accesstransformers/11.0.2/accesstransformers-11.0.2.jar e5f175eca04f3ab68dab45742323f5c38d1b61cf9a098b5ad85bd1d19621cdba
$NEO/net/neoforged/accesstransformers/at-parser/11.0.2/at-parser-11.0.2.jar 546bf36537c606b4d14cb1a313873f41fba13837d067987a32170c4a3199f08a
$CENTRAL/org/ow2/asm/asm/9.7.1/asm-9.7.1.jar 8cadd43ac5eb6d09de05faecca38b917a040bb9139c7edeb4cc81c740b713281
$CENTRAL/org/ow2/asm/asm-tree/9.7.1/asm-tree-9.7.1.jar 9929881f59eb6b840e86d54570c77b59ce721d104e6dfd7a40978991c2d3b41f
$CENTRAL/org/slf4j/slf4j-api/2.0.16/slf4j-api-2.0.16.jar a12578dde1ba00bd9b816d388a0b879928d00bab3c83c240f7013bf4196c579a
$CENTRAL/org/slf4j/slf4j-simple/2.0.16/slf4j-simple-2.0.16.jar effc32018658bea09d1e08c7d1060ccad46c086960f583d07dd7ffe9c1172a47
$NEO/net/neoforged/fancymodloader/loader/10.0.32/loader-10.0.32.jar 36935dd6403d291439f4478f40acd9dcb853aedab835dd301a028edc9b1a7298
$NEO/net/neoforged/fancymodloader/loader/10.0.36/loader-10.0.36.jar 5711bb95b45b421ada6e5f0f4600ac441c3509446178da5de927135f8bd6b0c9
$NEO/net/neoforged/fancymodloader/loader/11.0.15/loader-11.0.15.jar dad0947efdfbc1b09f52c7779c86c3660ed6d385fd5c07b3b649332f6f75a429
$NEO/net/neoforged/fancymodloader/loader/11.0.16/loader-11.0.16.jar 73a5cc860b452e80cf0a9789f32ae08a43be180221819b7d339b84391e1e5a97
$NEO/net/neoforged/fancymodloader/loader/12.0.12/loader-12.0.12.jar 24e64f915da20669431445ffab5f567552c3e01fd3c5c2cf000e5ceb75424a27
"
# FML version : Java feature its classes need (class file 65 = 21, 69 = 25)
FML_VERSIONS="10.0.32:21 10.0.36:21 11.0.13:25 11.0.15:25 11.0.16:25 12.0.12:25 12.0.16:25"

JARS="$JARS
$(grep -hv '^#' "$ROOT"/tools/prefetch/jars-*.txt "$ROOT"/tools/prefetch/test-deps-cp.txt "$ROOT"/tools/prefetch/test-deps-ml.txt)"
mkdir -p "$CACHE"
while read -r url sha; do
  [ -n "$url" ] || continue
  f="$CACHE/$(basename "$url")"
  if [ ! -s "$f" ] || [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$sha" ]; then
    curl -sfL --retry 4 -o "$f.part" "$url"
    got=$(sha256sum "$f.part" | cut -d' ' -f1)
    [ "$got" = "$sha" ] || { echo "sha256 mismatch for $url: $got"; exit 1; }
    mv "$f.part" "$f"
  fi
done <<< "$JARS"
LOG="$CACHE/slf4j-api-2.0.16.jar:$CACHE/slf4j-simple-2.0.16.jar"
AT="$CACHE/accesstransformers-11.0.2.jar:$CACHE/at-parser-11.0.2.jar:$CACHE/asm-9.7.1.jar:$CACHE/asm-tree-9.7.1.jar"

run_fade() {
  echo "== fade harness (Java $FEATURE)"
  local out="$OUT/$FEATURE/fade"
  mkdir -p "$out"
  "$JAVAC" -Xlint:all -Werror -d "$out" -cp "$LOG" \
    "$TESTS/common/FastBoot.java" "$SRC/StartupFade.java" "$TESTS/fade/FadeHarness.java"
  "$JAVA" -ea -Dorg.slf4j.simpleLogger.defaultLogLevel=info -cp "$out:$LOG" net.dnlayu.fastboot.FadeHarness
}

run_atcache() {
  echo "== atcache harness (Java $FEATURE)"
  local out="$OUT/$FEATURE/atcache"
  mkdir -p "$out"
  "$JAVAC" -Xlint:all,-serial -d "$out" -cp "$LOG:$AT" \
    "$TESTS/common/FastBoot.java" "$SRC/Reflection.java" "$SRC/FastBootConfig.java" \
    "$SRC/neoforge/AtTargetsCache.java" $(find "$TESTS/atcache/stubs" -name '*.java') \
    "$TESTS/atcache/AtCacheHarness.java" "$TESTS/atcache/KillSwitchCheck.java" "$TESTS/atcache/EnabledPropertyCheck.java"
  "$JAVA" -ea -Dtest.configdir="$OUT/config" -cp "$out:$LOG:$AT" net.dnlayu.fastboot.neoforge.AtCacheHarness
  "$JAVA" -ea -Dfastboot.enabled=false -Dtest.configdir="$OUT/config" -cp "$out:$LOG:$AT" net.dnlayu.fastboot.neoforge.KillSwitchCheck
  "$JAVA" -ea -Dfastboot.enabled=tru -cp "$out:$LOG:$AT" net.dnlayu.fastboot.EnabledPropertyCheck 2>&1 | grep -v -e '^PASS' -e 'WARN FastBoot'
  # exactly one friendly warning for the typo, never a stack trace
  [ "$("$JAVA" -Dfastboot.enabled=yes -cp "$out:$LOG:$AT" net.dnlayu.fastboot.EnabledPropertyCheck once 2>&1 | grep -c 'is not true or false; FastBoot stays enabled')" = 1 ] \
    || { echo "enabled property: expected exactly one warning line for -Dfastboot.enabled=yes"; exit 1; }
  echo "enabled property: -Dfastboot.enabled=yes logs exactly one warning and stays enabled"
}

FML_RAN=""
run_realservice() {
  local out="$OUT/$FEATURE/realservice"
  mkdir -p "$out"
  # Compiled once per JDK against FML 10.0.32 (the service API used here is the same in 10-12).
  "$JAVAC" --release 21 -Xlint:all,-serial,-options -d "$out" -cp "$LOG:$AT:$CACHE/loader-10.0.32.jar" \
    "$TESTS/common/FastBoot.java" "$SRC/Reflection.java" "$SRC/FastBootConfig.java" "$SRC/neoforge/AtTargetsCache.java" \
    "$TESTS/realservice/RealServiceChecks.java" "$TESTS/realservice/FinalFieldStatusCheck.java"
  for entry in $FML_VERSIONS; do
    local version="${entry%%:*}" need="${entry#*:}"
    if [ "$FEATURE" -lt "$need" ]; then
      echo "== realservice FML $version: skipped on Java $FEATURE (its classes need Java $need)"
      continue
    fi
    local cp="$out:$LOG:$AT:$CACHE/loader-$version.jar"
    echo "== realservice FML $version (Java $FEATURE)"
    "$JAVA" -ea -cp "$cp" net.dnlayu.fastboot.neoforge.RealServiceChecks "$out"
    "$JAVA" -ea -Xbatch -XX:-TieredCompilation -cp "$cp" net.dnlayu.fastboot.neoforge.FinalFieldStatusCheck default
    "$JAVA" -ea -Xbatch -XX:-TieredCompilation -XX:+UnlockExperimentalVMOptions -XX:+TrustFinalNonStaticFields \
      -cp "$cp" net.dnlayu.fastboot.neoforge.FinalFieldStatusCheck trust-final
    FML_RAN="$FML_RAN $version"
  done
}

PF="$ROOT/fastboot2/src/main/java/net/dnlayu/fastboot/prefetch"
PT="$TESTS/prefetch"
ASM="$CACHE/asm-9.10.1.jar"
# Fabric Loader : the Mixin and ASM builds its installer metadata names
K_MATRIX="0.18.0:0.16.5:9.9 0.18.1:0.16.5:9.9 0.18.2:0.16.5:9.9 0.18.3:0.16.5:9.9 0.18.4:0.17.0:9.9 0.18.5:0.17.0:9.9
0.18.6:0.17.0:9.9 0.19.0:0.17.1:9.9 0.19.1:0.17.1:9.9 0.19.2:0.17.2:9.9 0.19.3:0.17.3:9.10.1 0.19.4:0.17.4:9.10.1
0.19.5:0.17.4:9.10.1 0.20.0:0.17.5:9.11 0.20.1:0.17.5:9.10.1"
pinned() { grep -hv '^#' "$ROOT"/tools/prefetch/jars-k.txt | while read -r url sha; do [ -n "$url" ] && echo "$CACHE/$(basename "$url")"; done; }

# P2-PLAN §5 "closure": every adapter smoke runs with JFR class events and -Xlog:class+init; ClosureDrift then checks
# that P's threads loaded/initialised nothing outside the static closure (only game-loader targets).
drift_opts() { echo "-Xlog:class+init=info:file=$1.log:tid -Xlog:jfr+startup=error -XX:StartFlightRecording:filename=$1.jfr,jdk.ClassLoad#enabled=true,jdk.ClassLoad#stackTrace=true,jdk.ClassDefine#enabled=true,jdk.ClassDefine#stackTrace=true"; }
drift_check() { local o; o=$("$JAVA" "$PT/ClosureDrift.java" "$1.jfr" "$1.log" "$2") || { echo "$o"; exit 1; }
  [ "$DRIFT_RUNS" -gt 0 ] || echo "$o"; DRIFT_RUNS=$((DRIFT_RUNS + 1)); }
DRIFT_RUNS=0

run_prefetch_core() {
  echo "== prefetch core (Java $FEATURE)"
  local out="$OUT/$FEATURE/pcore"
  mkdir -p "$out"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out" -cp "$ASM" "$PF"/core/*.java "$PT/Fixtures.java" "$PT/CoreTest.java"
  # shellcheck disable=SC2046
  "$JAVA" -ea -cp "$out:$ASM" net.dnlayu.fastboot.prefetch.core.CoreTest "$ROOT/fastboot2/src/main/resources/prefetch/allow-list.txt" \
    $(pinned) "$CACHE"/loader-1[0-2].*.jar | grep -v '^PASS: buildids: [a-z]*-' 
}

run_prefetch_c14() {
  echo "== prefetch C14 (Java $FEATURE)"
  local out="$OUT/$FEATURE/pc14"
  mkdir -p "$out"
  "$JAVAC" --release 21 -nowarn -d "$out" "$PF/k/C14.java" "$PT/C14Test.java"
  "$JAVA" -ea -cp "$out" net.dnlayu.fastboot.prefetch.k.C14Test main
  "$JAVA" -ea -Dsun.misc.URLClassPath.disableJarChecking=false -cp "$out" net.dnlayu.fastboot.prefetch.k.C14Test d2
}

run_prefetch_mixin() {
  echo "== prefetch Mixin shapes (Java $FEATURE)"
  local out="$OUT/$FEATURE/pmixin" v
  mkdir -p "$out"
  "$JAVAC" --release 21 -nowarn -d "$out" "$PT/MixinShapes.java"
  v=9.10.1
  # 0.14.0, 0.15.2, 0.16.4: NeoForge 21.1 (path ML, + the ModLauncher glue: needs ModLauncher on the class path)
  "$JAVA" -cp "$out:$CACHE/asm-$v.jar:$CACHE/asm-tree-$v.jar:$CACHE/asm-commons-$v.jar:$CACHE/asm-util-$v.jar:$CACHE/asm-analysis-$v.jar:$CACHE/modlauncher-11.0.5.jar" \
    fbtest.MixinShapes "$CACHE"/sponge-mixin-0.1[4567].*+mixin.0.8.[67].jar | grep -v '^PASS'
}

run_prefetch_k() {
  DRIFT_RUNS=0
  echo "== prefetch K adapter smoke against real Fabric Loader jars (Java $FEATURE)"
  local out="$OUT/$FEATURE/pk" e l m a n=0
  mkdir -p "$out/prod" "$out/test"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/prod" "$PF"/core/*.java "$PF"/k/*.java "$PF"/probe/*.java
  cp -r "$ROOT/fastboot2/src/main/resources/prefetch" "$out/prod/"
  (cd "$out/prod" && "$JAR" cf ../fb.jar .)
  "$JAVAC" --release 21 -nowarn -d "$out/test" -cp "$out/fb.jar" "$PT/Fixtures.java" "$PT/Customised.java" "$PT/KSmoke.java"
  for e in $K_MATRIX; do
    IFS=: read -r l m a <<< "$e"
    local deps="$CACHE/fabric-loader-$l.jar:$CACHE/sponge-mixin-$m+mixin.0.8.7.jar:$CACHE/asm-$a.jar:$CACHE/asm-tree-$a.jar"
    deps="$deps:$CACHE/asm-commons-$a.jar:$CACHE/asm-util-$a.jar:$CACHE/asm-analysis-$a.jar"
    rm -rf "$out/work"
    # shellcheck disable=SC2046
    "$JAVA" -ea $(drift_opts "$out/drift-$l") --add-opens java.base/java.lang.invoke=ALL-UNNAMED -cp "$out/fb.jar:$out/test:$deps" \
      fbtest.KSmoke "$out/work" "$out/fb.jar" "$JARSIGNER" "$KEYTOOL" | grep -v '^PASS'
    drift_check "$out/drift-$l" "K Fabric Loader $l"
    n=$((n + 1))
  done
  echo "prefetch K smoke: $n Fabric Loader builds passed (closure drift: none on P, every handle pre-warmed)"
  # P3b (G3) positive control, last loader build: handles that skipped U4's pre-warm are customised ON P over the bulk
  # list, and the drift check must say so (it sees the hazard; the bulk list is big enough to show it)
  rm -rf "$out/work"
  # shellcheck disable=SC2046
  "$JAVA" -ea $(drift_opts "$out/drift-control") -cp "$out/fb.jar:$out/test:$deps" fbtest.KSmoke "$out/work" "$out/fb.jar" \
    "$JARSIGNER" "$KEYTOOL" control | grep -v '^PASS'
  "$JAVA" "$PT/ClosureDrift.java" "$out/drift-control.jfr" "$out/drift-control.log" "K control (no pre-warm)" expect-customisation
}

run_prefetch_static() {
  echo "== prefetch static checks (Java $FEATURE)"
  local out="$OUT/$FEATURE/pstatic" k
  mkdir -p "$out/classes" "$out/res"
  "$ROOT/tools/prefetch/static_check.sh"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/classes" "$PF"/core/*.java "$PF"/k/*.java "$PF"/cp/*.java \
    "$PF"/ml/*.java "$PF"/probe/*.java
  "$JAVA" "$ROOT/tools/prefetch/closure/ClosureTool.java" generate "$out/classes" "$out/res" > /dev/null
  for k in k cp ml; do
    diff -u "$ROOT/fastboot2/src/main/resources/prefetch/closure-$k.txt" "$out/res/prefetch/closure-$k.txt" \
      || { echo "closure-$k.txt is stale: regenerate (see docs/BUILD.md)"; exit 1; }
  done
  echo "closure lists k, cp, ml equal the static walk"
  JAVA="$JAVA" "$ROOT/tools/prefetch/allowlist/gen.sh" --check
}

# ---- path CP (P2b) ----
# FML version : NeoForge universal jar (its nested coremods) : Mixin : Java feature the FML classes need
CP_MATRIX="10.0.32:21.10.63:0.16.5:21 10.0.36:21.11.42:0.16.5:21 11.0.13:26.1.2.71:0.17.3:25 11.0.15:26.1.2.71:0.17.4:25
11.0.16:26.2.0.57:0.17.4:25 12.0.12:26.3.0.76:0.17.4:25 12.0.12:26.3.0.102:0.17.4:25 12.0.16:26.3.0.102:0.17.5:25"
cpdep() { echo "$CACHE/$1"; }
cp_testdeps() { # the CP sets' shared class path (FML excluded)
  local a=9.10.1
  echo "$CACHE/asm-$a.jar:$CACHE/asm-tree-$a.jar:$CACHE/asm-commons-$a.jar:$CACHE/asm-util-$a.jar:$CACHE/asm-analysis-$a.jar:$(cpdep guava-33.4.8-jre.jar):$(cpdep log4j-api-2.24.3.jar):$(cpdep slf4j-api-2.0.16.jar):$(cpdep gson-2.11.0.jar):$(cpdep logging-1.7.12.jar):$(cpdep mergetool-2.0.7-api.jar):$AT"
}
tiera_jar() { # cached tier-A input for a label/version
  grep -v '^#' "$ROOT/tools/prefetch/tiera/inputs.txt" | awk -F'\t' -v k="$1" -v v="$2" '$1 == k && $2 ~ v { print $3 " " $2; exit }' | {
    read -r sha url; echo "$CACHE/tiera/${sha:0:12}-$(basename "$url")"; }
}
fetch_tiera() { # downloads the tier-A inputs (gen.sh --check does too)
  mkdir -p "$CACHE/tiera"
  grep -v '^#' "$ROOT/tools/prefetch/tiera/inputs.txt" | while IFS=$'\t' read -r kind url sha label; do
    [ -n "$url" ] || continue
    local f="$CACHE/tiera/${sha:0:12}-$(basename "$url")"
    if [ ! -s "$f" ] || [ "$(sha256sum "$f" | cut -d' ' -f1)" != "$sha" ]; then
      curl -sfL --retry 4 -o "$f.part" "$url"
      [ "$(sha256sum "$f.part" | cut -d' ' -f1)" = "$sha" ] || { echo "sha256 mismatch for $url"; exit 1; }
      mv "$f.part" "$f"
    fi
  done
}
CONNECTOR="$CACHE/connector-3.0.0-beta.7%2B26.1.2-full.jar"
CSL="$CACHE/CustomSkinLoader_Universal-15.1.jar"
I18N="$CACHE/I18nUpdateMod-3.8.0-all.jar"

run_prefetch_tierv() {
  # the strict verifier + rule N over R3/R4's counterexamples and the real processors; JDK 21 on FML 10.0.32, 25 on 12.0.12
  local fml=10.0.32 rel=21 out="$OUT/$FEATURE/ptierv"
  [ "$FEATURE" -ge 25 ] && { fml=12.0.12; rel=25; }
  echo "== prefetch tier V verifier + rule N (Java $FEATURE, FML $fml)"
  mkdir -p "$out/prod" "$out/cases" "$out/test"
  local deps="$CACHE/loader-$fml.jar:$(cp_testdeps):$(cpdep modlauncher-11.0.5.jar)"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/prod" "$PF"/core/*.java "$PF"/cp/*.java "$PF"/probe/*.java
  "$JAVAC" --release "$rel" -nowarn -d "$out/cases" -cp "$deps" $(find "$PT/tierv" -name '*.java')
  "$JAVAC" --release "$rel" -nowarn -d "$out/test" -cp "$out/prod:$deps" "$PT/TierVTest.java"
  local conn="$CONNECTOR"
  [ "$FEATURE" -ge 25 ] || conn=-   # Connector for 26.1.2 is Java 25 bytecode
  "$JAVA" -cp "$out/prod:$out/cases:$out/test:$deps" net.dnlayu.fastboot.prefetch.cp.TierVTest "$conn" "$CSL" "$I18N" 2>&1 \
    | grep -v '^PASS\|^SLF4J\|Log4j API could not'
}

run_prefetch_cp() {
  DRIFT_RUNS=0
  echo "== prefetch CP adapter smoke against real FML/NeoForge jars (Java $FEATURE)"
  local out="$OUT/$FEATURE/pcp" e f nf mx need n=0
  fetch_tiera
  mkdir -p "$out/prod"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/prod" "$PF"/core/*.java "$PF"/cp/*.java "$PF"/probe/*.java
  cp -r "$ROOT/fastboot2/src/main/resources/prefetch" "$out/prod/"
  for e in $CP_MATRIX; do
    IFS=: read -r f nf mx need <<< "$e"
    if [ "$FEATURE" -lt "$need" ]; then echo "== CP smoke FML $f: skipped on Java $FEATURE (needs Java $need)"; continue; fi
    local deps="$CACHE/loader-$f.jar:$(cp_testdeps):$CACHE/sponge-mixin-$mx+mixin.0.8.7.jar" t="$out/t-$f-$nf"
    mkdir -p "$t"
    "$JAVAC" --release "$need" -nowarn -d "$t" -cp "$out/prod:$deps" "$PT/Fixtures.java" "$PT/Customised.java" "$PT/CpSmoke.java" "$PT/CpProcs.java" \
      "$PT/TierVTest.java" "$TESTS/common/FastBoot.java" "$SRC/Reflection.java" "$SRC/FastBootConfig.java" "$SRC/neoforge/AtTargetsCache.java"
    # shellcheck disable=SC2046
    "$JAVA" -ea $(drift_opts "$out/drift-$f-$nf") --add-opens java.base/java.lang.invoke=ALL-UNNAMED -Dmixin.service=net.neoforged.fml.loading.mixin.FMLMixinService \
      -cp "$out/prod:$t:$deps" net.dnlayu.fastboot.prefetch.cp.CpSmoke "$out/work-$f-$nf" "$(tiera_jar neoforge "/$nf/")" "$CSL" "$I18N" 2>&1 \
      | grep -v '^PASS\|^SLF4J\|Log4j API could not'
    drift_check "$out/drift-$f-$nf" "CP FML $f / NeoForge $nf"
    "$JAVA" -ea -cp "$out/prod:$t:$deps" net.dnlayu.fastboot.prefetch.cp.CpSmoke noopens | grep -v '^PASS'
    n=$((n + 1))
  done
  echo "prefetch CP smoke: $n FML/NeoForge pairs passed (closure drift: none on P)"
}

run_prefetch_tiera() {
  if [ "$FEATURE" -lt 25 ]; then echo "== prefetch tier A: skipped on Java $FEATURE (FML 12 and the 26.x builds need Java 25)"; return; fi
  echo "== prefetch tier A: tier-a.txt = the generator over the pinned inputs; JustEnoughCharacters' real coremod (Java $FEATURE)"
  JAVA="$JAVA" "$ROOT/tools/prefetch/tiera/gen.sh" --check
  local out="$OUT/$FEATURE/ptiera" deps="$CACHE/loader-12.0.12.jar:$(cp_testdeps)"
  mkdir -p "$out/prod" "$out/test"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/prod" "$PF"/core/*.java "$PF"/cp/*.java "$PF"/probe/*.java
  cp -r "$ROOT/fastboot2/src/main/resources/prefetch" "$out/prod/"
  "$JAVAC" --release 25 -nowarn -d "$out/test" -cp "$out/prod:$deps" "$PT/TierATest.java" "$PT/TierVTest.java" "$PT/Fixtures.java"
  # shellcheck disable=SC2046
  "$JAVA" -cp "$out/prod:$out/test:$deps" net.dnlayu.fastboot.prefetch.cp.TierATest "$out/work" "$CACHE"/tiera/*-jecharacters-*.jar 2>&1 \
    | grep -v '^PASS\|^SLF4J\|Log4j API could not'
}

# ---- path ML (P2c) ----
# FML : ModLauncher : Mixin : ASM, the stacks of NeoForge 21.1.1, 21.1.219 and 21.1.267 (tools/prefetch/jars-ml.txt)
ML_MATRIX="4.0.24:11.0.4:0.14.0+mixin.0.8.6:9.5 4.0.42:11.0.5:0.15.2+mixin.0.8.7:9.8 4.0.45:11.0.5:0.16.4+mixin.0.8.7:9.8"
run_prefetch_ml() {
  DRIFT_RUNS=0
  echo "== prefetch ML adapter smoke against real NeoForge 21.1 loader jars (Java $FEATURE)"
  local out="$OUT/$FEATURE/pml" e f ml mx a n=0
  mkdir -p "$out/prod"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/prod" "$PF"/core/*.java "$PF"/cp/*.java "$PF"/ml/*.java "$PF"/probe/*.java
  cp -r "$ROOT/fastboot2/src/main/resources/prefetch" "$out/prod/"
  for e in $ML_MATRIX; do
    IFS=: read -r f ml mx a <<< "$e"
    local mp="$CACHE/securejarhandler-3.0.8.jar:$CACHE/asm-$a.jar:$CACHE/asm-tree-$a.jar:$CACHE/JarJarFileSystems-0.4.1.jar"
    local deps="$CACHE/modlauncher-$ml.jar:$CACHE/loader-$f.jar:$CACHE/sponge-mixin-$mx.jar:$CACHE/at-modlauncher-10.0.1.jar"
    deps="$deps:$CACHE/accesstransformers-10.0.1.jar:$CACHE/antlr4-runtime-4.13.1.jar:$CACHE/coremods-7.0.3.jar:$CACHE/nashorn-core-15.4.jar"
    deps="$deps:$CACHE/asm-commons-$a.jar:$CACHE/asm-util-$a.jar:$CACHE/asm-analysis-$a.jar:$(cpdep log4j-api-2.24.3.jar):$(cpdep slf4j-api-2.0.16.jar)"
    deps="$deps:$(cpdep logging-1.7.12.jar):$(cpdep guava-33.4.8-jre.jar):$(cpdep gson-2.11.0.jar):$(cpdep mergetool-2.0.7-api.jar)"
    local t="$out/t-$f"
    mkdir -p "$t/cases" "$t/test"
    "$JAVAC" --release 21 -nowarn -d "$t/cases" -cp "$mp:$deps" "$PT/tierv/vcases/MlCases.java"
    "$JAVAC" --release 21 -nowarn -d "$t/test" -cp "$out/prod:$t/cases:$mp:$deps" "$PT/Fixtures.java" "$PT/Customised.java" "$PT/MlSmoke.java"
    local j=("$JAVA" --module-path "$mp" --add-modules ALL-MODULE-PATH --add-opens java.base/java.lang.invoke=cpw.mods.securejarhandler
      -cp "$out/prod:$t/cases:$t/test:$deps")
    # shellcheck disable=SC2046
    "${j[@]}" -ea $(drift_opts "$out/drift-$f") -Dfbtest.connector="$CACHE/connector-2.0.0-beta.17%2B1.21.1-full.jar" \
      net.dnlayu.fastboot.prefetch.ml.MlSmoke main "$out/work-$f" "$JARSIGNER" "$KEYTOOL" 2>&1 \
      | grep -v '^PASS\|^SLF4J\|Log4j API could not\|^WARNING: .*sun.misc.Unsafe\|^WARNING: Please consider reporting'
    drift_check "$out/drift-$f" "ML FML $f"
    n=$((n + 1))
  done
  echo "prefetch ML smoke: $n NeoForge 21.1 stacks passed (closure drift: none on P)"
  # the route ladder alone, each in a fresh JVM (the last stack's class path)
  "${j[@]}" net.dnlayu.fastboot.prefetch.ml.MlSmoke routes silent | grep -v '^PASS'
  "${j[@]}" -Dfastboot.test.mlRung=Unsafe net.dnlayu.fastboot.prefetch.ml.MlSmoke routes warned 2>/dev/null | grep -v '^PASS'
  local err="$out/routes-unsafe.err"
  "${j[@]}" -Dfastboot.test.mlRung=Unsafe net.dnlayu.fastboot.prefetch.ml.MlSmoke routes unsafe 2> "$err" | grep -v '^PASS'
  if [ "$FEATURE" -ge 24 ]; then
    # exactly one friendly line, immediately before the JDK's one notice
    [ "$(grep -c FASTBOOT-FRIENDLY-LINE "$err")" = 1 ] && [ "$(grep -c 'terminally deprecated method in sun.misc.Unsafe' "$err")" = 1 ] \
      && [ "$(grep -n -m1 . "$err" | cut -d: -f2-)" = FASTBOOT-FRIENDLY-LINE ] \
      || { echo "routes: expected the friendly line once, right before the JDK's one Unsafe notice:"; cat "$err"; exit 1; }
    echo "routes: Java $FEATURE: the friendly line printed once, immediately before the JDK's one sun.misc.Unsafe notice"
  else
    [ ! -s "$err" ] || { echo "routes: Java $FEATURE must print nothing on the Unsafe rung:"; cat "$err"; exit 1; }
    echo "routes: Java $FEATURE: the Unsafe rung printed nothing"
  fi
  if [ "$FEATURE" -ge 23 ]; then
    "${j[@]}" --sun-misc-unsafe-memory-access=deny -Dfastboot.test.mlRung=Unsafe net.dnlayu.fastboot.prefetch.ml.MlSmoke routes deny | grep -v '^PASS'
    "${j[@]}" --sun-misc-unsafe-memory-access=deny net.dnlayu.fastboot.prefetch.ml.MlSmoke routes silent | grep -v '^PASS'
    # the design's route matrix (v3.1 priv/run-matrix.sh): every --sun-misc-unsafe-memory-access value. The default
    # ladder prints nothing; the forced Unsafe rung prints the friendly line exactly once, first, exactly when the JDK
    # itself prints its notice.
    local o notices friendlies
    for o in allow warn debug; do
      "${j[@]}" --sun-misc-unsafe-memory-access=$o net.dnlayu.fastboot.prefetch.ml.MlSmoke routes silent 2> "$err" | grep -v '^PASS'
      [ ! -s "$err" ] || { echo "routes: the default ladder printed something with $o:"; cat "$err"; exit 1; }
      "${j[@]}" --sun-misc-unsafe-memory-access=$o -Dfastboot.test.mlRung=Unsafe net.dnlayu.fastboot.prefetch.ml.MlSmoke routes unsafe-any \
        2> "$err" | grep -v '^PASS'
      notices=$(grep -c 'terminally deprecated method in sun.misc.Unsafe\|^WARNING: sun.misc.Unsafe::' "$err" || true)
      friendlies=$(grep -c FASTBOOT-FRIENDLY-LINE "$err" || true)
      if [ "$notices" -gt 0 ]; then
        [ "$friendlies" = 1 ] && [ "$(grep -n -m1 . "$err" | cut -d: -f2-)" = FASTBOOT-FRIENDLY-LINE ] \
          || { echo "routes ($o): the JDK printed its notice but the friendly line was not printed once, first:"; cat "$err"; exit 1; }
      else
        [ "$friendlies" = 0 ] || { echo "routes ($o): friendly line without a JDK notice:"; cat "$err"; exit 1; }
      fi
      echo "routes: Java $FEATURE --sun-misc-unsafe-memory-access=$o: default ladder silent; Unsafe rung: JDK notices $notices, friendly lines $friendlies"
    done
  fi
}

run_prefetch_pkg() {
  echo "== prefetch package step on real SJH 3.0.8 (Java $FEATURE)"
  local out="$OUT/$FEATURE/ppkg" m
  local mp="$CACHE/securejarhandler-3.0.8.jar:$CACHE/asm-9.8.jar:$CACHE/asm-tree-9.8.jar"
  mkdir -p "$out/prod" "$out/test"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/prod" "$PF"/core/*.java "$PF"/cp/*.java "$PF"/ml/*.java
  "$JAVAC" --release 21 -nowarn -d "$out/test" -cp "$out/prod:$mp" "$PT/PkgHarness.java"
  local j=("$JAVA" -Xss1m -Djava.io.tmpdir="$out" --module-path "$mp" --add-modules ALL-MODULE-PATH
    --add-opens java.base/java.lang.invoke=cpw.mods.securejarhandler -cp "$out/prod:$out/test" net.dnlayu.fastboot.prefetch.ml.PkgHarness)
  "${j[@]}" fixtures "$CACHE/securejarhandler-3.0.8.jar" 2>/dev/null | grep -v '^PASS'
  "${j[@]}" directed 2>/dev/null | grep -v '^PASS'
  for m in "V32 150" "WRONGMF 10" "NOBIND 10" "V31 40" "OFF 30 adv" "V32 60 adv" "NAIVE 60 adv"; do
    # shellcheck disable=SC2086
    "${j[@]}" $m 2>/dev/null | grep -v '^PASS\|^  DIFF'
  done
}

run_prefetch_stats() {
  # P2-PLAN §5 "stats": FML's real ClassTransformStatistics + 25% check, driven through the product's FmlCounters
  local fml=10.0.32 out="$OUT/$FEATURE/pstats" c
  [ "$FEATURE" -ge 25 ] && fml=12.0.12
  echo "== prefetch FML statistics with FML $fml's real ClassTransformStatistics (Java $FEATURE)"
  local deps="$CACHE/loader-$fml.jar:$(cp_testdeps)"
  mkdir -p "$out"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out" -cp "$deps" "$PF/cp/FmlCounters.java" "$PT/StatsTest.java"
  for c in "2000 300 1200 false error" "2000 300 1200 true clean" "2000 300 0 false clean" "6000 400 5000 false error" \
      "6000 400 5000 true clean" "500 100 0 false clean"; do
    # shellcheck disable=SC2086
    "$JAVA" -Dlog4j2.simplelogLevel=TRACE -Dlog4j2.statusLoggerLevel=OFF -cp "$out:$deps" net.dnlayu.fastboot.prefetch.cp.StatsTest $c
  done
}

run_prefetch_model() {
  # P2-PLAN §5 "model": the design's lock model (v3.1), reduced; P never in a cycle, the negative control still hangs
  echo "== prefetch lock model regression (Java $FEATURE)"
  local out="$OUT/$FEATURE/pmodel" r
  mkdir -p "$out"
  "$JAVAC" -nowarn -d "$out" -cp "$ASM" "$PT"/model/*.java
  for r in "40 7 noadv SPLIT_V31" "40 23 adversary SPLIT_V31" "60 31 trackerAdversary SPLIT_V31" "20 23 adversary NAIVE"; do
    # shellcheck disable=SC2086
    o=$(timeout 600 "$JAVA" -cp "$out:$ASM" PrefetchModelV31 $r)
    echo "$o" | grep -v '^java \|first cycle (game threads only)'
    case "$r" in
      *NAIVE) grep -Eq '^NAIVE: .*rounds with P in the cycle [1-9]' <<< "$o" \
        || { echo "model: the negative control ($r) no longer puts P in a cycle"; exit 1; } ;;
      *trackerAdversary*) grep -Eq '^SPLIT_V31: .*rounds with P in the cycle [1-9]|P BLOCKED on TrackerLeaf holding' <<< "$o" \
        || { echo "model: the negative control ($r) no longer puts P in a cycle"; exit 1; } ;;
      # a watchdog round (no progress on slow runners) counts as "P in the cycle" in the model whenever a thread waits
      # on a monitor P owns, so "P in the cycle 0" is the whole gate; game-only hangs are the model's own hazard
      *) grep -q 'rounds with P in the cycle 0;' <<< "$o" \
        || { echo "model: P in a cycle under $r"; exit 1; } ;;
    esac
  done
  echo "model: P in a cycle 0 (noadv, adversary); both negative controls (NAIVE; an adversary holding the tracker, a non-leaf) put P in cycles"
}

run_prefetch_env() {
  # P2-PLAN §5 "v3checks": Env.check (C1/C7/C9/C13/C16/C22) in JVMs started the way launchers start them
  echo "== prefetch start-up environment checks in real JVM launches (Java $FEATURE)"
  local out="$OUT/$FEATURE/penv" n=0
  mkdir -p "$out/c"
  "$JAVAC" --release 21 -XDstringConcat=inline -nowarn -d "$out/c" "$PF"/core/*.java "$PT/EnvChecks.java"
  printf 'Premain-Class: net.dnlayu.fastboot.prefetch.core.EnvChecks\nAgent-Class: net.dnlayu.fastboot.prefetch.core.EnvChecks\n' > "$out/agent.mf"
  printf 'Main-Class: net.dnlayu.fastboot.prefetch.core.EnvChecks\nLauncher-Agent-Class: net.dnlayu.fastboot.prefetch.core.EnvChecks\n' > "$out/lac.mf"
  "$JAR" cfm "$out/agent.jar" "$out/agent.mf" -C "$out/c" .
  "$JAR" cfm "$out/lac.jar" "$out/lac.mf" -C "$out/c" .
  local M=net.dnlayu.fastboot.prefetch.core.EnvChecks cp=(-cp "$out/c")
  envcase() { # expected label [env assignments...] -- java args...
    local exp=$1 label=$2; shift 2
    local envs=(); while [ "$1" != "--" ]; do envs+=("$1"); shift; done; shift
    local o
    o=$(env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS "${envs[@]}" "$JAVA" "$@" 2>/dev/null || true)
    grep -q '^PASS' <<< "$o" || { echo "$o"; echo "prefetch-env: case '$label' failed"; exit 1; }
    n=$((n + 1))
  }
  envcase ok "plain launch" -- "${cp[@]}" $M ok "plain launch"
  envcase AGENT "-javaagent" -- -javaagent:"$out/agent.jar" "${cp[@]}" $M AGENT "-javaagent"
  envcase AGENT:JAVA_TOOL_OPTIONS "JAVA_TOOL_OPTIONS=-javaagent" JAVA_TOOL_OPTIONS=-javaagent:"$out/agent.jar" -- "${cp[@]}" $M \
    AGENT "JAVA_TOOL_OPTIONS=-javaagent"
  envcase AGENT "JDK_JAVA_OPTIONS=-javaagent" JDK_JAVA_OPTIONS=-javaagent:"$out/agent.jar" -- "${cp[@]}" $M AGENT "JDK_JAVA_OPTIONS=-javaagent"
  envcase AGENT "-agentlib:jdwp" -- -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0 "${cp[@]}" $M AGENT "-agentlib:jdwp"
  envcase AGENT "-Xrunjdwp" -- -Xrunjdwp:transport=dt_socket,server=y,suspend=n,address=127.0.0.1:0 "${cp[@]}" $M AGENT "-Xrunjdwp"
  envcase AGENT "java -jar with Launcher-Agent-Class" -- -jar "$out/lac.jar" AGENT:Launcher-Agent-Class "java -jar with Launcher-Agent-Class"
  envcase AGENT "-XX:+StartAttachListener" -- -XX:+StartAttachListener "${cp[@]}" $M "AGENT:Attach Listener" "-XX:+StartAttachListener"
  # P5: HotSpot on Windows starts the Attach Listener with the VM (every plain launch has the thread there), so C7's
  # thread check applies only where it starts on demand; agents on the command line are refused on Windows too
  envcase ok "C7 operating-system rule" -- "${cp[@]}" $M ok "C7 operating-system rule (Windows names only)" os-rule
  envcase ok "listener thread with os.name=Windows" -- -XX:+StartAttachListener "-Dos.name=Windows Server 2025" "${cp[@]}" $M ok \
    "Attach Listener running with os.name=Windows Server 2025 (started with the VM there, no agent signal)"
  envcase AGENT "-javaagent with os.name=Windows" -- -javaagent:"$out/agent.jar" "-Dos.name=Windows 11" "${cp[@]}" $M \
    "AGENT:-javaagent" "-javaagent with os.name=Windows 11"
  envcase DIAGNOSTIC "java.security.debug" -- -Djava.security.debug=jar "${cp[@]}" $M DIAGNOSTIC:C22 "-Djava.security.debug"
  envcase DIAGNOSTIC "DefaultFileSystemProvider" -- "${cp[@]}" $M DIAGNOSTIC:C13 "DefaultFileSystemProvider" fs-provider
  envcase ok "control: an ordinary -D option" -- "${cp[@]}" -Dx=1 $M ok "control: an ordinary -D option"
  envcase DIAGNOSTIC "JFR method tracing on the command line" -- \
    "-XX:StartFlightRecording:jdk.MethodTrace#filter=net.minecraft.client.Minecraft,filename=$out/x.jfr" "${cp[@]}" $M DIAGNOSTIC:C16 \
    "-XX:StartFlightRecording with a method-trace filter"
  envcase ok "JFR recording without method tracing" -- "-XX:StartFlightRecording:filename=$out/y.jfr" "${cp[@]}" $M ok \
    "-XX:StartFlightRecording without a method filter"
  if [ "$FEATURE" -ge 25 ]; then
    envcase DIAGNOSTIC "JFR method tracing started in-process" -- "${cp[@]}" $M DIAGNOSTIC:C16 "in-process jdk.MethodTrace filter" jfr-trace
  fi
  if [ "$FEATURE" -le 23 ]; then
    envcase DIAGNOSTIC "security manager" -- -Djava.security.manager "${cp[@]}" $M DIAGNOSTIC \
      "-Djava.security.manager (fails closed earlier: the manager hides the JVM's arguments)"
  fi
  echo "prefetch-env: $n JVM launches as expected"
}

targets=("$@")
[ ${#targets[@]} -gt 0 ] || targets=(fade atcache realservice prefetch)
expanded=()
for t in "${targets[@]}"; do
  if [ "$t" = prefetch ]; then
    expanded+=(prefetch-static prefetch-core prefetch-c14 prefetch-mixin prefetch-k prefetch-tierv prefetch-cp prefetch-tiera
      prefetch-ml prefetch-pkg prefetch-env prefetch-stats prefetch-model)
  else expanded+=("$t"); fi
done
targets=("${expanded[@]}")
read -r -a jdks <<< "${FASTBOOT_TEST_JDKS:-${JAVA_HOME:-PATH}}"
for jdk in "${jdks[@]}"; do
  if [ "$jdk" = PATH ]; then JAVA=java; JAVAC=javac; JAR=jar; JARSIGNER=jarsigner; KEYTOOL=keytool
  else JAVA="$jdk/bin/java"; JAVAC="$jdk/bin/javac"; JAR="$jdk/bin/jar"; JARSIGNER="$jdk/bin/jarsigner"; KEYTOOL="$jdk/bin/keytool"; fi
  FEATURE=$("$JAVA" -XshowSettings:properties -version 2>&1 | sed -n 's/^ *java.specification.version = //p')
  echo "#### JDK $jdk: Java $FEATURE ($("$JAVA" -version 2>&1 | head -1))"
  for t in "${targets[@]}"; do
    case "$t" in
      fade) run_fade ;;
      atcache) run_atcache ;;
      realservice) run_realservice ;;
      prefetch-core) run_prefetch_core ;;
      prefetch-c14) run_prefetch_c14 ;;
      prefetch-mixin) run_prefetch_mixin ;;
      prefetch-k) run_prefetch_k ;;
      prefetch-static) run_prefetch_static ;;
      prefetch-tierv) run_prefetch_tierv ;;
      prefetch-cp) run_prefetch_cp ;;
      prefetch-tiera) run_prefetch_tiera ;;
      prefetch-ml) run_prefetch_ml ;;
      prefetch-pkg) run_prefetch_pkg ;;
      prefetch-env) run_prefetch_env ;;
      prefetch-stats) run_prefetch_stats ;;
      prefetch-model) run_prefetch_model ;;
      *) echo "unknown test set: $t"; exit 2 ;;
    esac
  done
done
if [[ " ${targets[*]} " == *" realservice "* ]]; then
  for entry in $FML_VERSIONS; do
    version="${entry%%:*}"
    [[ " $FML_RAN " == *" $version "* ]] || { echo "realservice: FML $version never ran (needs Java ${entry#*:}; set FASTBOOT_TEST_JDKS)"; exit 1; }
  done
  echo "realservice ran FML:$FML_RAN"
fi
echo "all requested harnesses passed"
