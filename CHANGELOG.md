# Changelog

## 2.0.0

- **About 4–16% faster loading, depending on pack and PC.** Measured from launch until the game has finished
  loading, with and without FastBoot on the same machine, fade excluded. About 6% on ATM10's 418-mod list and about
  5% with Sinytra Connector. Every paired launch was faster. Details are in the release notes.
- New: **background class loading ("prefetch")**. FastBoot loads the game's classes on spare processor threads
  while Minecraft starts. It checks your setup first and switches itself off, with one log line, when it can't be
  sure it is safe; the game always starts normally.
- New: **access-transformer cache** on NeoForge 21.10+ and 26.x.
- New: **skips the 2-second fade-out after the first startup load; does not make loading faster.** Later reloads keep
  the vanilla fade. Option `skip_startup_fade`.
- The first launch after a mod change, a Java update, or a moved or renamed game folder is a normal-speed
  "learning" launch; the launches after it are the fast ones.
- Prefetch stays off (one log line, everything else works) with a Java agent such as authlib-injector, with
  CustomSkinLoader or I18nUpdateMod, on NeoForge 21.3/21.4/21.5/21.8, on Java 26/27 until checked, and on PCs with
  fewer than 4 processor threads.
- FastBoot has been rebuilt from scratch: no model caching, no parallel model baking, no resource index, no
  "preparing caches" screen, no native library. Models, textures and sounds load exactly as in vanilla.
- `-Dfastboot.enabled=false` switches FastBoot off completely. Settings are in `config/fastboot.properties`.
- FastBoot's icon shows in the mod list again.
- Available for NeoForge and Fabric, Minecraft 1.21.1 – 1.21.11 and 26.1 – 26.3, in six files:
  - `fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar` (1.21.1, 1.21.3, 1.21.4, 1.21.5, 1.21.8, 1.21.10, 1.21.11)
  - `fastboot-fabric-2.0.0+mc1.21.1-1.21.11.jar` (1.21.1 – 1.21.11)
  - `fastboot-neoforge-2.0.0+mc26.1.2.jar` (26.1.2)
  - `fastboot-fabric-2.0.0+mc26.1-26.1.2.jar` (26.1, 26.1.1, 26.1.2)
  - `fastboot-neoforge-2.0.0+mc26.2-26.3.jar` (26.2, 26.3)
  - `fastboot-fabric-2.0.0+mc26.2-26.3.jar` (26.2, 26.3)
- Java 21 for 1.21.x, Java 25 for 26.x. Fabric files don't need Fabric API; prefetch needs Fabric Loader 0.18 or
  newer.
- Known issue (not caused by FastBoot): NeoForge 26.2 with the Vulkan renderer and the early loading window on does
  not start. Use OpenGL, turn the early window off, or use NeoForge 26.3.

### For modpack makers

- Nothing to configure. Keep only one FastBoot jar, remove old 1.x FastBoot jars, and don't ship the `fastboot/`
  folder (it is per installation).
- To compare timings, launch once with `-Dfastboot.enabled=false` and compare the time to loading done, not to the
  title screen (that includes the fade).
- NeoForge files load FastBoot before ModernFix. On large packs this moves ModernFix's own resource pack a few places
  down the pack list; our checks found no difference in textures, models, translations or sounds. If your pack
  relies on a fixed pack order, check it after adding FastBoot.
- We measured clients only. Test it on dedicated servers yourself before shipping it there.
