# FastBoot 2.0.0 — release notes

**FastBoot 2.0: about 4–16% faster loading, depending on pack and PC.** Measured from launch until the game has
finished loading, with and without FastBoot on the same machine; the skipped fade is not counted.

FastBoot 2.0 is rebuilt from scratch for NeoForge and Fabric, Minecraft 1.21.1 to 26.3, in six files.

## What FastBoot 2.0 does

- **Background class loading ("prefetch").** While Minecraft starts, FastBoot loads the game's classes on spare
  processor threads, so the main thread finds them ready. It never changes a class and never runs another mod's
  code on its own threads. It checks your setup at startup and switches itself off, with one plain log line, when
  it can't be sure it is safe. The game always starts normally.
- **Access-transformer cache (NeoForge 21.10+ and 26.x).** NeoForge rebuilds its list of access-transformer
  targets for every class it loads; FastBoot keeps the list instead. Which classes get transformed never changes.
- **Startup fade skip.** Skips the 2-second fade-out after the first startup load; does not make loading faster.
  Later reloads (F3+T, resource packs, language) keep the vanilla fade. Switch it off with
  `skip_startup_fade=false`.

Everything else is vanilla: models, textures, sounds and resource loading are untouched.

## What you will notice

- The game finishes loading sooner, and the title screen appears without the 2-second fade.
- **The first launch after a mod change, a Java update, or a moved or renamed game folder is a normal-speed
  "learning" launch.** FastBoot records which classes the game needs; the launches after it use that record. Every
  20th launch records again so the record stays current.
- Where prefetch can't run, the log says so in one line and everything else works. See "Limits" below.

## Measured gain

**Method.** Time from JVM start until the first startup load is done, *before any fade*, so the fade skip is never
counted. Arms: FastBoot with every feature at its default (prefetch replaying its record) vs **no FastBoot jar**.
Per pack: one recording launch, one warm-up per arm, then pairs in ABBA order on one otherwise idle machine. Each
table is one machine; numbers from different machines are not combined. Every pair was faster with FastBoot.

### Linux desktop (2026-11-22)

Rented Linux desktop container: AMD Ryzen 9 9900X (23 CPUs available), RTX 4070 Ti SUPER, NVMe, Ubuntu 24.04,
Temurin 21 / 25, NeoForge early window off.

| Pack | Loader, Minecraft | Pairs | No FastBoot (median) | FastBoot (median) | Difference (median of pairs) | Faster by | Faster in |
|---|---|---:|---:|---:|---:|---:|---:|
| 39-mod Fabric pack (Sodium, Iris, EMI, Cobblemon, …) | Fabric 1.21.1 | 8 | 15.03 s | 13.71 s | −1.28 s | **8.5%** | 8/8 |
| 41-mod Fabric pack (Sodium, Iris, REI, Jade, BoP, …) | Fabric 26.3 | 8 | 8.46 s | 7.42 s | −1.04 s | **12.3%** | 8/8 |
| 30-mod reference pack (Create, Mekanism, AE2, JEI, ModernFix, …) | NeoForge 1.21.1, Java 21 | 8 | 9.80 s | 8.76 s | −1.06 s | **10.8%** | 8/8 |
| 36-mod NeoForge pack (JEI, Jade, Xaero's, BoP, Terralith, …) | NeoForge 26.3 | 8 | 8.42 s | 7.06 s | −1.33 s | **15.8%** | 8/8 |
| 38-jar pack with mod class processors | NeoForge 26.1.2 | 6 | 8.20 s | 6.83 s | −1.34 s | **16.4%** | 6/6 |
| reference pack + Sinytra Connector beta.17, Forgified Fabric API and 4 Fabric mods | NeoForge 1.21.1 | 10 | 10.83 s | 10.33 s | −0.55 s | **5.1%** | 10/10 |
| ATM10's mod list (418 mods, 6 GB heap) | NeoForge 1.21.1 | 5 | 54.73 s | 51.69 s | −3.33 s | **6.1%** | 5/5 |

Same machine limited to 6 CPUs (prefetch then uses one background thread): Fabric 1.21.1 8.6%, NeoForge 1.21.1
10.2%, Fabric 26.3 12.4%, NeoForge 26.3 16.1%, 6/6 pairs each.

### Windows (2026-11-22)

Cloud PC: AMD EPYC 7R13, 4 cores / 8 threads at 2.65 GHz, 32 GB, NVIDIA L4 (virtual GPU), Windows Server 2025,
Defender on, NeoForge early window off.

| Pack | Loader, Minecraft | Pairs | No FastBoot (median) | FastBoot (median) | Difference (median of pairs) | Faster by | Faster in |
|---|---|---:|---:|---:|---:|---:|---:|
| 39-mod Fabric pack | Fabric 1.21.1 | 6 | 37.63 s | 35.30 s | −2.42 s | **6.4%** | 6/6 |
| 41-mod Fabric pack | Fabric 26.3 | 6 | 20.77 s | 18.96 s | −1.76 s | **8.5%** | 6/6 |
| 30-mod reference pack | NeoForge 1.21.1, Java 21 | 6 | 27.00 s | 26.00 s | −1.00 s | **3.7%** | 6/6 |
| 36-mod NeoForge pack | NeoForge 26.3 | 6 | 20.70 s | 17.41 s | −3.15 s | **15.2%** | 6/6 |

Limited to 6 CPUs (one background thread), NeoForge 1.21.1: 4.9%, 5/5 pairs.

### Reading the numbers

- **NeoForge 26.x rows include the access-transformer cache.** NeoForge 1.21.1 doesn't have that cost, so its rows
  are prefetch alone.
- **Slower processors, smaller percentage.** On the 4-core Windows machine startups took 2.5–2.8× as long as on
  the Linux desktop. The time saved was similar or larger, but the total grew faster. Expect most gaming PCs
  between the two tables; NeoForge 1.21.1 on 4-core processors is the low end.
- **Sinytra Connector:** Connector changes every Minecraft class as it loads, so FastBoot leaves those to the game
  and the gain is smaller.
- **The fade is not in these numbers.** From "loading done" to the title screen, the game without FastBoot spends
  2.0–2.1 s on the fade (2.2 s on ATM10); with FastBoot 0.03–0.10 s.
- **Learning launches** cost a little: on the Linux desktop +3.7% (Fabric 1.21.1) and +5.2% (NeoForge 1.21.1) vs no
  FastBoot, about +5% on Windows; on NeoForge 26.x a learning launch is still faster (−4.4%, −7.6%) because of the
  access-transformer cache. With the default of one recording launch in 20, that averages out to a few hundredths
  of a second per launch.
- **Not measured:** macOS, laptops, HDDs, cold disk caches, dedicated servers, ATM10 on Windows. Versions other than
  NeoForge 1.21.1/26.1.2/26.3 and Fabric 1.21.1/26.3 were started and checked but not timed; we don't state a
  figure for them.

## Safety checks (summary)

- **Same classes.** In-game, every class FastBoot defined was compared with the class the game defines without it:
  0 differences in 140,232 comparisons on Linux and 45,114 on Windows (bytes, code source, protection domain,
  package).
- **Same game.** A light probe compared registries, resource packs and their order, texture atlases, models,
  translations, sound events and a title screenshot with a launch without FastBoot: identical on every pack, Linux
  (5/5) and Windows (4/4).
- **Closed code.** Prefetch threads load and initialise nothing outside FastBoot's audited list (JFR class-event
  check on every path, Linux 12/12, Windows 4/4).
- **No new warnings or errors** in the logs compared with no FastBoot, on every pack, and no FastBoot WARN/ERROR line
  in about 520 launches. No hang or crash.
- Checked on Windows: paths with drive letters, spaces and accents, Defender real-time scanning, Microsoft and
  Temurin JDKs 21 and 25, a mod that rewrites its own jar at every start.

## Limits

Prefetch switches itself off, with one friendly log line, in these setups. The game always launches, and the other
features keep working:

- a Java agent on the command line, including authlib-injector;
- CustomSkinLoader 15.1 and I18nUpdateMod 3.8.0;
- NeoForge 21.3, 21.4, 21.5 and 21.8 (planned for a 2.0.x update);
- Java 26 and 27, until audited;
- fewer than 4 processor threads;
- Fabric Loader older than 0.18.0;
- loader, Mixin or Sinytra Connector builds newer than the ones FastBoot has checked, until a FastBoot update.

The technical deep-dive ([how-it-works.md](how-it-works.md)) has the precise safety statement and the four things
FastBoot can't check from inside the game (late agent attach, jars changed while the game runs, mods that change
transformer state after startup, JFR method tracing on Java 25).

## Files in this release

| File | sha256 | Minecraft | Loader | Java |
|---|---|---|---|---|
| `fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar` | `5bbd19822b28d8ba53fee16488988bb2f20856da9e710b73f2294b64cc2bd424` | 1.21.1, 1.21.3, 1.21.4, 1.21.5, 1.21.8, 1.21.10, 1.21.11 | NeoForge `[21.1,21.2),[21.3,21.6),[21.8,21.9),[21.10,21.12)` | 21 |
| `fastboot-fabric-2.0.0+mc1.21.1-1.21.11.jar` | `b2f1adf398399f0d02805fbf60de21b4625861b689143c6045f880777e931df3` | 1.21.1 – 1.21.11 | Fabric Loader ≥ 0.16.0 (prefetch: ≥ 0.18.0), no Fabric API needed | 21 |
| `fastboot-neoforge-2.0.0+mc26.1.2.jar` | `923de8830ac89bd6f4575f3637ffd52e9a055d7d7226c6128503b97ae998915d` | 26.1.2 | NeoForge `[26.1.2,26.1.3)` | 25 |
| `fastboot-fabric-2.0.0+mc26.1-26.1.2.jar` | `9358ac24699cd1fdab75ad81def6fbe68c8fe56a977ef66fecd86e513b45a311` | 26.1, 26.1.1, 26.1.2 | Fabric Loader ≥ 0.20.1 | 25 |
| `fastboot-neoforge-2.0.0+mc26.2-26.3.jar` | `4a0b35db983e858df3197a97430cee159c9991d4dac8b3c8c9485b573d578609` | 26.2, 26.3 | NeoForge `[26.2.0,26.2.1),[26.3.0,26.3.1)` | 25 |
| `fastboot-fabric-2.0.0+mc26.2-26.3.jar` | `e57bda8ec21b2c8b85924afce958695296564d53aea22927314947d904b3d332` | 26.2, 26.3 | Fabric Loader ≥ 0.20.1 | 25 |

- Every Minecraft version listed was started with its file (both renderers on 26.2 and 26.3).
- Not listed, not claimed: NeoForge 1.21.2, 1.21.6, 1.21.7, 1.21.9, 26.1 and 26.1.1 (no stable NeoForge build when
  tested); 26.4; Forge.
- One source tree (`fastboot2/`, Stonecutter). The jars are reproducible byte for byte. Source code:
  [github.com/dnlayu/FastBoot](https://github.com/dnlayu/FastBoot).

## What changed from FastBoot 1.x

- **Rebuilt from scratch.** Model caching, parallel model baking, the resource index and the "preparing caches"
  screen are gone; model loading is vanilla again.
- **No native library.** The jar is plain Java.
- **The deferred sound start of the 2.0 test builds is gone;** sound starts exactly as in vanilla.
- **`-Dfastboot.enabled=false` is a real off switch.** It applies no mixins and starts nothing.

## For modpack makers

- Nothing to configure. Keep only one FastBoot jar; remove old 1.x jars. Don't ship the `fastboot/` folder.
- To compare timings, launch once with `-Dfastboot.enabled=false`; time to loading done, not to the title screen
  (the title time includes the fade FastBoot skips).
- **Load order next to ModernFix.** FastBoot's NeoForge files ask to load before ModernFix (`ordering="BEFORE"`,
  optional; nothing happens without ModernFix). On large packs this can move ModernFix's own resource pack a few
  places down the pack list. On ATM10's 418-mod list no texture, model, translation or sound differed. If your pack
  relies on a resource pack sitting at a fixed position relative to ModernFix's, check the pack list after adding
  FastBoot.
- On big packs, much of the wait after loading is other mods' work at world join, especially JEI's. FastBoot doesn't
  change that; see [JEI search settings for large packs](pack-authors-jei-search.md).
- Only clients were measured. Test dedicated servers yourself before shipping FastBoot there.

## Known issues

- **NeoForge 26.2 with the Vulkan renderer and the early loading window on does not start**, with or without
  FastBoot (NeoForge 26.2.0.93). Use OpenGL, turn the early window off (`earlyWindowControl = false` in
  `config/fml.toml`), or use NeoForge 26.3.
- **Windows:** starting the same game from a different path spelling (another drive letter, `subst`, folder-name case)
  makes that launch a learning launch. Planned improvement for 2.0.x.
- **Fabric:** classes changed by mods' access wideners are left to the game, which costs a little of the gain
  (about 0.1 s on the 39-mod 1.21.1 pack). Planned improvement for 2.0.x.

## Related pages

- [How FastBoot works](how-it-works.md). Technical overview, safety boundary, and loader details.
- [Configuration reference](configuration.md). Every `config/fastboot.properties` option and JVM switch.
- [JEI search settings for large packs](pack-authors-jei-search.md). Pack-author notes; not part of FastBoot.
