# How FastBoot Works

FastBoot 2.0 speeds up Minecraft Java startup without touching models, textures, sounds, resource loading, or shipping
native code. It combines three independent features, each configurable in `config/fastboot.properties`
([configuration reference](configuration.md)).

## 1. Background class loading ("prefetch")

**Overview.** During startup, Minecraft loads tens of thousands of classes sequentially on the main thread. FastBoot
records which classes your mod set loads during its first launch after a change, and on subsequent launches pre-loads
eligible classes on 1–2 background threads while the game starts so the main thread finds them already defined.

- **Learning launches.** After you add, remove, or update a mod, update Java, or move/rename the game folder, the next
  launch is a normal-speed recording launch (up to ~5% slower on Fabric / NeoForge 1.21.1; still faster on NeoForge
  26.x because of the access-transformer cache). FastBoot also re-records every 20th launch by default so the list
  stays current.
- **No mod code on background threads.** Prefetch never runs another mod's code or Mixin transformers on its own
  threads, and only defines classes that no active transformer modifies.
- **Self-check & graceful fallback.** FastBoot verifies the environment once at `Main.main` before starting background
  threads. Whenever it cannot prove prefetch is safe, it switches prefetch off and writes one plain `INFO` line (never
  a warning or error), while the game and FastBoot's other features run normally:

```text
FastBoot: background class loading is off because a Java agent is active. Everything else in FastBoot works.
FastBoot: background class loading is off because this JustEnoughCharacters version is newer than the ones FastBoot has checked. Everything else in FastBoot works. A FastBoot update will cover it.
```

### Setups where prefetch switches itself off

- Any Java agent on the command line (including `authlib-injector`).
- `CustomSkinLoader` 15.1 and `I18nUpdateMod` 3.8.0 (they transform game classes in ways FastBoot cannot statically
  verify).
- NeoForge 21.3, 21.4, 21.5, and 21.8 (planned for a 2.0.x update).
- Java 26 and newer, until audited against that JDK release.
- Fewer than 4 logical processor threads.
- Fabric Loader older than 0.18.0.
- A mod loader, Mixin, JustEnoughCharacters, or Sinytra Connector build newer than the ones FastBoot has checked (until
  a FastBoot update covers it).
- Two incomplete launches in a row for the same mod set (until mods change or `fastboot/prefetch.running` is removed).

### Safety boundary (precise statement)

FastBoot's class prefetch never runs a mod's or Mixin's code on its own threads, and only defines classes no
transformer changes. It checks your setup once at startup and stays off if it cannot prove it is safe. Four external
conditions cannot be checked from inside the game and are outside what FastBoot supports:

1. A Java or native agent dynamically attached to the running JVM after startup.
2. Mod or library jars modified on disk while the game is running.
3. A mod mutating the loader's, Mixin's, or another mod's class-transformer state after startup.
4. Java 25's JFR method tracing enabled dynamically against game classes (if already active at startup, prefetch stays
   off).

### Technical notes for mod and pack developers

- **NeoForge 1.21.1 (`ML` path).** Prefetch obtains the JDK's trusted method lookup via
  `sun.reflect.ReflectionFactory` (falling back to `sun.misc.Unsafe`), because NeoForge 21.1 grants the required module
  access only to its own module. On Java 24+, if Java prints a `sun.misc.Unsafe` notice and FastBoot is the first to
  trigger it, FastBoot logs one explanatory line immediately before. When defining a package, there is a brief window
  before the package is bound to its module; nothing in NeoForge, ModLauncher, SecureJarHandler, or Mixin observes it.
- **NeoForge 21.10+ / 26.x (`CP` path).** FML's class-transform statistics count classes FastBoot loads identically to
  vanilla. Because prefetch may also load classes the game would otherwise load later, a processor's
  `transformed/loaded` percentage can only decrease (so a mod processor near NeoForge's 25% warning threshold should be
  tested with `prefetch=false`).
- **Sinytra Connector (NeoForge 1.21.1).** Prefetch runs only with audited Connector builds (`2.0.0-beta.2` through
  `beta.17`, pinned by SHA-256). Because Connector's launch plugin transforms all Minecraft classes, FastBoot leaves
  `net.minecraft.*` to the game, reducing the speedup on Connector packs.
- **Fabric (`K` path).** Classes modified by mods' access wideners (class tweakers) are left to the game.
- **Closed execution list.** Prefetch threads execute only audited JDK and loader byte-reading paths. To prevent
  HotSpot from spinning hidden `LambdaForm$MH/$DMH` helper classes on background threads, FastBoot exercises every
  method handle and call site it uses on the main thread before starting prefetch workers. Loader-internal lambdas on
  the byte-reading path are linked by the game's own earlier execution.

## 2. Access-transformer target cache (NeoForge 21.10+ and 26.x)

On NeoForge 21.10+ through 26.3.0.114, FML's access-transformer class processor rebuilds its set of target classes on
every class load. FastBoot caches the target set without altering which classes are transformed, and automatically stands
aside on versions that do not have this cost (NeoForge 21.1–21.8 and 26.3.0.115+).

## 3. Startup fade skip

FastBoot skips the 2-second fade-out animation after the initial startup load finishes so the title screen appears
immediately. This is cosmetic and is **never** counted in FastBoot's loading-time measurements. Subsequent reloads
(`F3+T`, resource packs, language changes) keep the vanilla fade. Disable with `skip_startup_fade=false`.

## Measured gain

Time from JVM launch until the first startup load finishes (**before any fade**), FastBoot vs no FastBoot jar, paired
alternating launches on one idle machine per table. Every pair was faster with FastBoot. Full tables with medians,
seconds, and methodology are in [release-notes.md](release-notes.md).

**Linux desktop** (AMD Ryzen 9 9900X, 2026-11-22):

| Pack | Loader, Minecraft | Pairs | Faster by |
|---|---|---:|---:|
| 39-mod Fabric pack | Fabric 1.21.1 | 8 | 8.5% |
| 41-mod Fabric pack | Fabric 26.3 | 8 | 12.3% |
| 30-mod reference pack (Create, Mekanism, AE2, JEI, ModernFix, …) | NeoForge 1.21.1, Java 21 | 8 | 10.8% |
| 36-mod NeoForge pack | NeoForge 26.3 | 8 | 15.8% |
| 38-jar pack with mod class processors | NeoForge 26.1.2 | 6 | 16.4% |
| Reference pack + Sinytra Connector and 4 Fabric mods | NeoForge 1.21.1 | 10 | ~5% |
| ATM10 mod list (418 mods) | NeoForge 1.21.1 | 5 | ~6% |

**Windows** (AMD EPYC 4 cores / 8 threads @ 2.65 GHz, Windows Server 2025, Defender on, 2026-11-22):

| Pack | Loader, Minecraft | Pairs | Faster by |
|---|---|---:|---:|
| 39-mod Fabric pack | Fabric 1.21.1 | 6 | 6.4% |
| 41-mod Fabric pack | Fabric 26.3 | 6 | 8.5% |
| 30-mod reference pack | NeoForge 1.21.1, Java 21 | 6 | 3.7% |
| 36-mod NeoForge pack | NeoForge 26.3 | 6 | 15.2% |

## Verification

- **Byte-for-byte class parity:** In-game comparison of every class defined by FastBoot against the class defined
  without FastBoot showed **0 differences** across ~185,000 comparisons (140,232 on Linux, 45,114 on Windows: bytes,
  code source, protection domain, package).
- **Game-state parity:** An automated probe compared registries, resource packs and pack order, texture atlases,
  models, translations, sound events, and title screenshots across Linux (5/5 packs) and Windows (4/4 packs) with zero
  unexpected differences.
- **Closure & log checks:** JFR class-event verification confirmed prefetch threads load nothing outside FastBoot's
  audited closure, with zero new warnings or errors across ~520 launches.
