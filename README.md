<img src="fastboot2/src/main/resources/assets/fastboot/icon.png" width="128" alt="FastBoot">

# FastBoot

FastBoot makes Minecraft Java start faster by loading game classes in the background on spare processor threads while
the game boots. Client-side mod for **NeoForge** and **Fabric** (Minecraft **1.21.1 – 26.3**), no Fabric API or native
code required.

**About 4–16% faster loading, depending on pack and PC.** Measured from launch until startup loading finishes, with and
without FastBoot on the same machine (the optional 2-second fade skip is never counted).

---

## Downloads

Download stable releases from:

- [CurseForge](https://www.curseforge.com/minecraft/mc-mods/fastboot)
- [Modrinth](https://modrinth.com/mod/fastboot)
- [GitHub Releases](https://github.com/dnlayu/FastBoot/releases)

## What FastBoot 2.0 does

Everything outside these three features stays vanilla (models, textures, sounds, and resource loading are untouched).
Each feature can be switched off independently in `config/fastboot.properties`
([configuration reference](docs/configuration.md)).

| Feature | What it does | Default |
|---|---|---|
| Background class loading ("prefetch") | Loads eligible game classes on 1–2 background threads while Minecraft starts so the main thread finds them ready. Never runs mod or Mixin code on background threads. | on |
| Access-transformer cache | NeoForge 21.10+ and 26.x: caches NeoForge's access-transformer target list instead of rebuilding it per class load. | on |
| Startup fade skip | Skips the 2-second fade-out after the first startup load (cosmetic; not counted in speedups). Later reloads (`F3+T`, resource packs) keep the vanilla fade. | on |

For how prefetch works, the exact safety boundary, and full Linux/Windows benchmark tables, see
[docs/how-it-works.md](docs/how-it-works.md) and [docs/release-notes.md](docs/release-notes.md).

## Supported versions

| Loader | Minecraft | File | Notes |
|---|---|---|---|
| NeoForge | 1.21.1, 1.21.3–1.21.5, 1.21.8, 1.21.10–1.21.11 | `fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar` | Prefetch on 21.1, 21.10, 21.11 (off with one log line on 21.3–21.8 for now) |
| NeoForge | 26.1.2 | `fastboot-neoforge-2.0.0+mc26.1.2.jar` | Java 25 |
| NeoForge | 26.2, 26.3 | `fastboot-neoforge-2.0.0+mc26.2-26.3.jar` | Java 25 |
| Fabric | 1.21.1 – 1.21.11 | `fastboot-fabric-2.0.0+mc1.21.1-1.21.11.jar` | Fabric Loader ≥ 0.16.0 (prefetch needs ≥ 0.18.0); no Fabric API needed |
| Fabric | 26.1 – 26.1.2 | `fastboot-fabric-2.0.0+mc26.1-26.1.2.jar` | Fabric Loader ≥ 0.20.1, Java 25 |
| Fabric | 26.2, 26.3 | `fastboot-fabric-2.0.0+mc26.2-26.3.jar` | Fabric Loader ≥ 0.20.1, Java 25 |

- **Java:** Java 21 for 1.21.x, Java 25 for 26.x. Prefetch runs on Java 21–25 and stays off on Java 26+ until audited.
- **CPU:** Prefetch needs at least 4 logical threads (1 worker below 8 threads, 2 workers at 8+).
- **Side:** Client only; dedicated servers were not measured. No Forge builds in 2.0.

## Installation & configuration

Drop the matching jar into your instance's `mods` folder (keep only one FastBoot jar and remove any 1.x version). No
configuration is needed.

- **Config file:** `config/fastboot.properties`, created with comments on first launch ([reference](docs/configuration.md)).
- **Kill switch:** Pass `-Dfastboot.enabled=false` as a JVM argument to disable every FastBoot hook for comparisons or
  troubleshooting.
- **Verification:** Right after startup finishes, `logs/latest.log` includes a single status line:
  `FastBoot 2.0.0 self-check OK: ...; prefetch: on (...)`.

## Good to know

- **First launch is a "learning" launch:** After adding/removing/updating mods, updating Java, or moving the game
  folder, FastBoot records the startup class list at normal speed (up to ~5% slower); subsequent launches replay it.
- **Safe fallback:** Prefetch turns itself off with one plain `INFO` log line (never blocking startup) if a Java agent
  (e.g. `authlib-injector`), `CustomSkinLoader` 15.1, `I18nUpdateMod` 3.8.0, fewer than 4 CPU threads, or an unaudited
  loader/Mixin/Connector build is detected. See [docs/how-it-works.md](docs/how-it-works.md) for the full list.
- **Modpack makers:** Don't ship the `fastboot/` folder (it is per-installation). On NeoForge, FastBoot declares
  optional `ordering="BEFORE"` ModernFix, which can shift ModernFix's resource pack a few entries down; check pack
  order if your pack relies on a fixed position. For world-join waits on large packs, see
  [JEI search notes](docs/pack-authors-jei-search.md).
- **Known issues:** NeoForge 26.2 fails to start with Vulkan + early loading window enabled with or without FastBoot
  (use OpenGL, disable `earlyWindowControl`, or use NeoForge 26.3). On Windows, launching from a different drive letter
  or folder-name casing triggers a fresh learning launch.

## Building from source

FastBoot uses a multi-version [Stonecutter](https://stonecutter.kikugie.dev/) Gradle build under `fastboot2/`. See
[docs/BUILD.md](docs/BUILD.md) for requirements, tests, and prefetch tooling.

```bash
cd fastboot2
./gradlew chiseledBuild    # builds all six jars under versions/<node>/build/libs/
```

Release jars are reproducible byte for byte; SHA-256 checksums are published in [docs/release-notes.md](docs/release-notes.md).

## Reporting issues

Open an issue on the [GitHub issue tracker](https://github.com/dnlayu/FastBoot/issues) using the bug report template.
Please include your Minecraft/loader/Java versions, the FastBoot jar filename, the `FastBoot 2.0.0 self-check` line,
whether the issue still occurs with `prefetch=false`, your mod list, and `logs/latest.log`.

## Development

FastBoot 2.0 was rewritten in a private repo alongside internal benchmark setups and published here as a 2.0.0 release
snapshot. All ongoing and future work will happen right here in this repository.

During development, I used AI coding tools to help out with implementation, refactoring, and writing docs. All the
design, JVM safety rules, profiling, benchmarks, and release testing were handled by me, though. The release jars are
built reproducibly on GitHub Actions with published SHA-256 checksums for anyone who wants to verify them.

## License

FastBoot is licensed under the [PolyForm Shield License 1.0.0](LICENSE). See [CONTRIBUTING.md](CONTRIBUTING.md) if you
would like to contribute.
