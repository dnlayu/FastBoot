# Prefetch audit runbook

What to do when the weekly **prefetch-audit** workflow (`.github/workflows/prefetch-audit.yml`) opens an issue.

The workflow reads public data only (Modrinth's API, maven.neoforged.net, maven.fabricmc.net, meta.fabricmc.net, Maven
Central, github.com/openjdk) and opens one issue per finding in this repository, labelled `prefetch-audit`. Each issue
carries a hidden key (``). A key never gets a second issue, open or closed, so **closing
the issue is how you acknowledge it**. A different upstream build gets a new key and a new issue.

Nothing here is urgent for players. A build FastBoot hasn't checked never breaks a game: prefetch switches itself off
with one log line ("… newer than the ones FastBoot has checked … A FastBoot update will cover it.") and everything else
in FastBoot keeps working. The runbook is how the next FastBoot update covers it.

Run the tool locally the way CI does: `python3 -I tools/prefetch/audit/watch.py <check>` (checks: `jech`, `neoforge`,
`fabric`, `pins`, `fabric-src`, `jdk`, `selftest`, `all`). Downloads are cached in `~/.cache/fastboot-audit`
(`FASTBOOT_AUDIT_CACHE`).

## Common steps after any data change

1. Regenerate what you changed: `tools/prefetch/allowlist/gen.sh` (allow-list), `tools/prefetch/tiera/gen.sh` (tier-A
   pins; Java 25), or the closure lists (docs/BUILD.md, "Prefetch data").
2. If the new build is a new combination, add a row to the matching test matrix in `tools/tests/run.sh`
   (`K_MATRIX`, `CP_MATRIX`, `ML_MATRIX`) so the adapter smoke runs on its real jars.
3. `FASTBOOT_TEST_JDKS="<jdk 21> <jdk 25>" tools/tests/run.sh` and `JAVA=<jdk 25>/bin/java tools/prefetch/release_check.sh`.
4. Rebuild the jars (`cd fastboot2 && ./gradlew chiseledBuild`; the resources changed, so every jar's hash changes) and
   update the six `sha:` pins in `.github/workflows/build.yml` (CI prints each jar's sha256).
5. Push, wait for CI green, close the issue with a link to the commit.

## By issue key

### `component:<id>:<version>`: a new loader component build

A Fabric Loader, FML, ModLauncher, SecureJarHandler, JarJarFileSystems, access-transformer, Mixin or ASM build whose
audited classes differ from every allow-listed build.

1. Diff the audited sources against the nearest allow-listed build:
   `python3 -I tools/prefetch/audit/watch.py srcdiff <id> <old jar url> <new jar url>` (URLs as in
   `tools/prefetch/jars-*.txt`; `<id>` is the allow-list component, e.g. `fml-loader`, `mixin`, `fabric-loader`).
   No sources jar: compare `javap -c -p` of the audited classes (the prefixes are in `allow-list.txt`).
2. Decide. A change in code P runs or relies on (the class-loading path, the processor/transformer pipeline, Mixin's
   selection state, the package code on NeoForge 1.21.1) needs a design note and a review before it is allowed; do
   nothing else and leave the issue open (prefetch stays off on that build). Anything else (version strings, logging,
   start-up code before `Main`, unrelated features) can be allowed.
3. To allow it: add `<url> <sha256>` to the right `tools/prefetch/jars-*.txt` (check the download against Maven's
   `.sha1` first), widen the component's version regex in `tools/prefetch/allowlist/AllowList.java` only if it doesn't
   match yet (path ML admits only the audited Mixin builds on purpose), then the common steps.
4. Fabric Loader: also record the source review (next section).

### `fabric-src:<version>:<digest>`: Fabric Loader audited sources not reviewed

The issue shows the diff against the nearest reviewed build. If it is harmless, append
`<version> TAB <digest> TAB <one-line note>` to `tools/prefetch/audit/fabric-src-reviewed.txt` (the digest is in the
issue, or `watch.py fabric-src --print-digests`). The release check fails while any allow-listed Fabric Loader build
lacks a review line.

### `neoforge-coremods:<set>`: a new NeoForge coremods jar (NeoForge 21.10+/26.x)

NeoForge's own coremods are pinned as a whole jar plus their target census (C18). A release with a different nested
coremods jar gets prefetch off.

1. Append the issue's row to `tools/prefetch/tiera/neoforge-builds.txt`, and add the release's universal jar as a
   `neoforge` input in `tools/prefetch/tiera/inputs.txt` (one input per distinct coremods jar).
2. `tools/prefetch/tiera/gen.sh` (Java 25). It runs NeoForge's own coremod provider to compute the census. Review the
   class diff against the previous set and the census change (new targets are fine; a new processor *kind* or a
   `name()` that isn't a constant needs a review).
3. If the release also uses a new FML build, handle its `component:fml-loader:…` issue too and add a `CP_MATRIX` row.
4. Common steps.

Releases whose coremods jar matches an audited set need nothing (the weekly summary lists them with their
`neoforge-builds.txt` row; adding them keeps the scan record complete but is optional).

### `jech-set:<set>`: JustEnoughCharacters' coremod jar changed

JustEnoughCharacters is the one mod transformer FastBoot admits by an exact pin (tier A, R4 fix 1): the WHOLE nested
coremod jar must equal an audited set.

1. Add the issue's `inputs.txt` line to `tools/prefetch/tiera/inputs.txt` and run `tools/prefetch/tiera/gen.sh`: a new
   `jecharacters-coremod` set appears in `tier-a.txt`.
2. `tools/tests/run.sh prefetch-tiera` (Java 25) runs the mechanical audit on every set: each provider's
   `targetClasses()` must keep one of the two audited shapes, and `JechCoreMod`/`JechClassTransformer` must match the
   audited bytecode. If a check fails, or a provider is new, audit it by hand before allowing the build.
3. Common steps.

Builds whose coremod jar matches an audited set need nothing (they appear in the summary only).

### `connector:<sha256>`: a Sinytra Connector build for NeoForge 1.21.1 is not pinned

Connector replaces NeoForge's `runtime_enum_extender` launch plugin with `LenientRuntimeEnumExtender` and adds
`connector_pre_launch` (`ConnectorPreLaunchPlugin`). FastBoot admits both only for exact builds, pinned by the SHA-256 of
the whole Connector jar in `ml-pins.txt`.

1. The issue says whether both plugin classes are byte-identical to an audited variant. If yes, add the issue's line to
   `tools/prefetch/mlpins/inputs.txt` and run `tools/prefetch/mlpins/gen.sh`, then the common steps.
2. If a class is new code, review it against the proof first: `LenientRuntimeEnumExtender` must still extend NeoForge's
   `RuntimeEnumExtender`, override neither `handlesClass` nor `name`, and change only classes `handlesClass` selects;
   `ConnectorPreLaunchPlugin` must still select by a fixed name prefix. Then add its SHA-256 to `MlPinsGen.AUDITED`
   with a note in the evidence. If the proof no longer holds, don't pin: prefetch stays off with that build (one line).

### `jech-hash:…`, `jech-layout:…`, `connector-hash:…`, `pin:…`, `pin-sha1:…`, `pin-gone:…`

A published file changed, disappeared or doesn't match its host's checksum. Don't re-pin. Find out why (a re-upload, a
mirror problem, a compromised file). If the file is gone, the tests that use it fail on a fresh cache: replace it with
the same bytes from another trusted mirror, or drop that build from the matrix.

### `neoforge-line:<line>`: a new NeoForge line

The jars don't declare it, so FastBoot doesn't load there at all. Supporting it is a port milestone (a node or a wider
range, `docs/BUILD.md` "Adding a node"), plus its loader components through the steps above. Close the issue once the
plan exists.

### `jdk:<tag>`: an audited JDK member changed in a 21/25 update

The issue lists the changed members (the package step on NeoForge 1.21.1, C14's `URLClassPath` code, the route
ladder's `ReflectionFactory`/`Unsafe`/`Lookup` members). Diff them on GitHub (`openjdk/jdk21u` or `jdk25u`, old tag
… new tag). Harmless: `python3 -I tools/prefetch/audit/watch.py jdk --write-jdk-baseline`, commit. Not harmless: a fix
in FastBoot (or prefetch refusing that update) before the next release.

### `jdk-new-feature:<N>`: Java N is out

Prefetch is off on Java N (the paths allow 21-25), so nothing breaks. The planned audit (design §14 "J26") re-checks
the define path and the package code on N, re-runs the route matrix and one smoke per path, then widens the feature
range. Close the issue when the audit is scheduled.

### `run-failed:<check>`

A check couldn't run (an API or host was down, or the format changed). Re-run the workflow; if it repeats, fix
`tools/prefetch/audit/watch.py`.
