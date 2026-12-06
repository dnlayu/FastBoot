# Building FastBoot 2.x

The release build is `fastboot2/`, a [Stonecutter](https://stonecutter.kikugie.dev/)
tree: one source tree (`fastboot2/src/`) builds one jar per **node**, i.e. per
loader × Minecraft version group. The legacy modules in the repository root are
not part of it.

| Piece | Version |
|---|---|
| Gradle (wrapper) | 9.8.1 |
| Stonecutter | 0.9.8 |
| ModDevGradle (NeoForge nodes) | 2.0.148 |
| Fabric Loom (Fabric nodes) | 1.18.4: `fabric-loom-remap` for 1.21.x, `fabric-loom` for 26.x |
| JDK | Gradle itself runs on 25 (Loom 1.18 needs it); nodes compile with 21 (group A, 1.21.x) or 25 (groups B and C, 26.x) |

## Layout

```
fastboot2/
  settings.gradle.kts        node list (allNodes), vcs node, FASTBOOT_NODES filter
  stonecutter.gradle.kts     active node, loader constants, string replacements, chiseledBuild
  build.neoforge.gradle.kts  NeoForge nodes (ModDevGradle)
  build.fabric.gradle.kts    Fabric nodes (Loom; picks the remapping Loom below 26.1)
  gradle/common.gradle.kts   shared: jar name, toolchain, BuildInfo, metadata templating, reproducible jars
  gradle.properties          shared mod properties
  versions/<node>/gradle.properties   per-node: Minecraft / loader version, Java, metadata ranges
  src/main/java/net/dnlayu/fastboot/            shared code (all hooks are vanilla mixins)
  src/main/java/net/dnlayu/fastboot/neoforge/   NeoForge entry point (excluded from Fabric nodes)
  src/main/java/net/dnlayu/fastboot/fabric/     Fabric entry point (excluded from NeoForge nodes)
  src/main/resources/        fastboot.mixins.json, META-INF/neoforge.mods.toml, fabric.mod.json, pack.mcmeta
```

A node is named `<minecraft version>-<loader>`, for example `1.21.1-neoforge`.
The Minecraft part is the version the node compiles against. Its jar is named after the
mod version and the first and last Minecraft version its metadata lists:
`versions/<node>/build/libs/fastboot-<loader>-<mod version>+mc<first>-<last>.jar`, for example
`fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar`, or `fastboot-<loader>-<mod version>+mc<version>.jar`
when it lists one version (`fastboot-neoforge-2.0.0+mc26.1.2.jar`). `gradle/common.gradle.kts`
derives the name from `minecraft_version_range` (NeoForge: a list of exact versions,
`[1.21.1],[1.21.3],...`) or `fabric_minecraft_versions` (Fabric), so widening a range renames
the jar; `verify_release_jar.py verify --check-name` checks the built jar's name against its
metadata in CI.

| Node | Jar (2.0.0) |
|---|---|
| `1.21.1-neoforge` | `fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar` |
| `1.21.1-fabric` | `fastboot-fabric-2.0.0+mc1.21.1-1.21.11.jar` |
| `26.1.2-neoforge` | `fastboot-neoforge-2.0.0+mc26.1.2.jar` (26.1 / 26.1.1 have only beta NeoForge) |
| `26.1.2-fabric` | `fastboot-fabric-2.0.0+mc26.1-26.1.2.jar` (26.1, 26.1.1, 26.1.2) |
| `26.3-neoforge` | `fastboot-neoforge-2.0.0+mc26.2-26.3.jar` (built against 26.3) |
| `26.3-fabric` | `fastboot-fabric-2.0.0+mc26.2-26.3.jar` |

The test-only light parity probe is a separate Stonecutter tree with the same nodes:
`tools/probe/` (README there); it is never part of a release jar.

## Commands (run in `fastboot2/`)

```sh
./gradlew :1.21.1-neoforge:build      # one node
./gradlew chiseledBuild               # every configured node
FASTBOOT_NODES=26.1.2-fabric ./gradlew :26.1.2-fabric:build   # configure only that node (+ the vcs node)
```

Configuring a Fabric node downloads and remaps Minecraft, so on a loaded machine
set `FASTBOOT_NODES` to the node you need. CI builds one node per job this way.

## Version-specific code

The committed source is written for the **vcs / active node `1.21.1-neoforge`**
and must stay that way: that node compiles the source exactly as written, and its
classes are checked against M1's jar. Don't switch the active node in a commit.

On **Fabric 1.21.x** the game runs on intermediary names: Loom remaps class references and mixins,
but never strings. Never look up a game class, field or method by its Mojang name in a string; on
Fabric go through `fabric/FabricNames` (class literals, or a field found by its type). Fabric's
`MappingResolver` cannot map Mojang names at runtime.

In Gradle scripts, `Jar` means `org.gradle.api.tasks.bundling.Jar`; Loom's `remapJar` is only an
`org.gradle.jvm.tasks.Jar`. Configure jars through the latter (see the manifest strip in
`gradle/common.gradle.kts`).

Use the least visible tool that works:

1. **No difference**: nothing to do. Most code is the same everywhere.
2. **A rename used in many places**: a string replacement in
   `stonecutter.gradle.kts` (`replacements.string(condition, "id") { replace("old", "new") }`).
   The two strings must each be unique to that use, because replacements work in
   both directions. Current one: `remap = false` → `remap = true` on Fabric below
   26.1. **Check the generated source** (`versions/<node>/build/generated/stonecutter/`)
   after adding one: M2-M6 had replacements for the 26.2 `Minecraft.gui` move, and the
   first 26.2+ compile (M7) showed Stonecutter had left every call site unchanged. They
   are now same-line conditions (3.).
3. **A local difference**: an inline condition **on the same line**:
   `/*? if <26.1 {*/"render"/*?} else {*//*"extractRenderState"*//*?}*/`, or for the
   26.2 move `/*? if <26.2 {*/mc.getOverlay()/*?} else {*//*mc.gui.overlay()*//*?}*/`.
   Keep it on one line. A `//? if` block on lines of its own shifts the line
   numbers of the 1.21.1 source, which changes its class files (the line-number
   table) and breaks the identity check.
4. **A loader difference**: a class in the loader's package (`neoforge/`,
   `fabric/`). For a one-liner, `/*? if fabric {*/ ... /*?}*/` also works.

Conditions compare the node's Minecraft version (`<1.21.9`, `>=26.1`) and the
loader constants `fabric` / `neoforge`.

## Adding a node

1. Add the name to `allNodes` in `settings.gradle.kts`.
2. Create `versions/<node>/gradle.properties` (copy the nearest node). Set
   `minecraft_version`, `java_version` (21 for 1.21.x, 25 for 26.x), the loader
   version (`neo_version`, or `fabric_loader_version` to override the shared one),
   and the metadata ranges: `minecraft_version_range` / `neo_version_range` /
   `loader_version_range` (NeoForge) or `fabric_minecraft_versions` (a comma
   list of exact versions, written as an array into `fabric.mod.json`) /
   `fabric_loader_range` (Fabric). **A range names only versions that were
   actually launched**; a new node starts with its build version only.
3. Build it alone: `FASTBOOT_NODES=<node> ./gradlew :<node>:build`. Fix compile
   errors with the tools above, from the least to the most visible.
4. Add the node to the matrix in `.github/workflows/build.yml` with its loader,
   Java major and expected ranges. Mark it `stub: true` until its milestone has
   made it build; a stub job may fail without failing the workflow.
5. Check the jar:
   `python3 -I tools/release/verify_release_jar.py verify <jar> --loader <loader> --java <21|25> --mc '<range>' --natives none`.

## Release-jar checks

`tools/release/verify_release_jar.py`:

- `verify JAR …` prints the jar's metadata, mixins, entry point, class versions
  and manifest, and fails on a wrong range, loader, Java version, a class of the
  other loader, a missing LICENSE, natives or CRLF line endings.
- `entries JAR` writes `sha256  entry` lines, so a reference jar can be recorded
  and diffed without committing the jar itself.
- `diff A B [--classes-only]` compares two jars or a jar and an entries list.

## Prefetch (2.0)

Prefetch's code is `src/main/java/net/dnlayu/fastboot/prefetch/` (`core/` shared, `k/` Fabric, `cp/` NeoForge 21.10+/26.x,
`ml/` NeoForge 21.1, `probe/` the dry-run class). Which paths a node compiles is set in `build.fabric.gradle.kts` /
`build.neoforge.gradle.kts` (Fabric = core + K; NeoForge 1.21.x = core + CP + ML; NeoForge 26.x = core + CP), always
with `-XDstringConcat=inline`. Building needs a full JDK 25 as `JAVA_HOME` (NeoForm's 26.x recompile), plus a JDK 21:

```sh
cd fastboot2 && JAVA_HOME=<jdk 25> ./gradlew --no-daemon chiseledBuild \
  -Porg.gradle.java.installations.paths=<jdk 21>,<jdk 25>
```

### Rules for `prefetch/**` (CI-enforced)

- No lambdas, method references, streams or string-concat `invokedynamic` (`tools/prefetch/static_check.sh`, and
  `tools/prefetch/jar_checks.sh` on every built jar).
- P-side code calls only JDK `java.*` types and FastBoot's own classes, no logging, no `loadClass`, no initialising
  `Class.forName` (only `Closure` and M0 code may).
- Everything P can execute is listed in `resources/prefetch/closure-{k,cp,ml}.txt`, the static P-closure (R4 fix 4).
  After changing anything under `prefetch/`, regenerate them:

  ```sh
  javac --release 21 -XDstringConcat=inline -d /tmp/pf $(find fastboot2/src/main/java/net/dnlayu/fastboot/prefetch -name '*.java')
  java tools/prefetch/closure/ClosureTool.java generate /tmp/pf fastboot2/src/main/resources
  ```

### Prefetch data (generated; never edit by hand)

| File | Generator | Inputs |
|---|---|---|
| `resources/prefetch/allow-list.txt` | `tools/prefetch/allowlist/gen.sh` | SHA-256-pinned component jars in `tools/prefetch/jars-k.txt`, `jars-cp.txt`, and `jars-ml.txt`; components and audited prefixes in `allowlist/AllowList.java` |
| `resources/prefetch/tier-a.txt` | `tools/prefetch/tiera/gen.sh` (Java 25) | `tools/prefetch/tiera/inputs.txt` (JustEnoughCharacters builds, one NeoForge universal jar per coremods set), `tiera/neoforge-builds.txt` |
| `resources/prefetch/closure-*.txt` | `ClosureTool.java generate` | the compiled prefetch classes |
| `tools/prefetch/audit/fabric-src-reviewed.txt` | by hand after a review (`watch.py fabric-src --print-digests`) | Fabric Loader sources jars |
| `tools/prefetch/audit/jdk-members.txt` | `watch.py jdk --write-jdk-baseline` after a review | openjdk/jdk21u, jdk25u GA tags; `audit/jdk-spec.json` |

`tools/prefetch/release_check.sh` (CI job "prefetch release check") fails when any of them is stale. New upstream
builds come in through the weekly audit and `docs/prefetch-audit-runbook.md`.

### Tests (`tools/tests/run.sh`, no Minecraft)

`FASTBOOT_TEST_JDKS="<jdk 21> <jdk 25>" tools/tests/run.sh [set…]` (default: everything, ~8 min). Sets: `fade`,
`atcache`, `realservice` (groundwork); `prefetch` = `prefetch-static`, `-core`, `-c14`, `-mixin`, `-k` (15 Fabric
Loader builds on a real Knot), `-tierv`, `-cp` (8 FML/NeoForge pairs on a real FML class loader), `-tiera`, `-ml` (3
NeoForge 21.1 stacks on real ModLauncher/SJH + the route-ladder matrix), `-pkg` (package step on real SJH), `-env`
(start-up checks in real JVM launches), `-stats` (FML's real statistics check), `-model` (the design's lock model). The
K/CP/ML smokes also run the closure-drift check: P's threads must load or initialise nothing outside the closure lists
(JFR class events + `-Xlog:class+init`). Jars are downloaded once, SHA-256-pinned, into `~/.cache/fastboot-tests`.

CI (`build.yml`): `tools` runs everything on Microsoft JDK 21 and 25; `prefetch on Java 22/23/24` runs the prefetch
sets on Temurin 22-24; `prefetch release check`; one `node` job per jar (build, sha256 pin, hooks, `jar_checks.sh`).
`prefetch-audit.yml` is the weekly upstream watch.
