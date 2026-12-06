# Light parity probe (`fbprobe`)

Test harness for the FastBoot 2.0 port (M5). A small client mod that, at the title screen,
records a deterministic fingerprint of what FastBoot could affect, plus one in-process
screenshot. **Never shipped**: it builds in its own tree, and `verify_release_jar.py` fails any
release jar that contains `net/dnlayu/fbprobe/`.

It does not replace the full model/atlas probe (`visualagent-v7.jar`, ParityProbe, NeoForge
1.21.1 only), which also hashes quad geometry and atlas pixels. On NeoForge 1.21.1 the two gave
the same verdict.

## What it records

At the first client tick with the title screen up and no overlay, it waits
`fbprobe.delay_ticks` (60) ticks and for the sound engine to start (at most
`fbprobe.sound_wait_ticks`, 600, more), then writes `<out>.json`:

| Section | Content |
|---|---|
| `registries`, `registry/<name>` | every built-in registry: size, and id per entry key |
| `packs_selected`, `packs_loaded` | selected resource pack ids and the resource manager's packs, in order |
| `atlases`, `atlas/<name>` | every `TextureAtlas` in the texture manager: size and mip fields, sprite count; per sprite its position and size |
| `models`, `model_map/<field>`, `block_models` | every map the `ModelManager` holds (key → model class), and the block state → model map |
| `language`, `languages`, `language_keys` | selected language, available languages, every translation key with a hash of its text |
| `sound`, `sound_events` | sound engine started or not; every sound event with a hash of its sound list |
| `screen` | active screen class, overlay |
| `mods` | loaded mods and versions (from the loader) |

`timing` (title, sound start, snapshot, in ms since JVM start), `meta` and `errors` are recorded
but not compared. Then it saves `<out>-title.png` (Minecraft's own screenshot of the main
framebuffer) and, with `fbprobe.exit=true` (default), stops the game.

One probe jar per loader covers a whole version group, like the release jars: names and
signatures that change inside 1.21.x (`ResourceLocation` → `Identifier` in 1.21.11, the model
classes in 1.21.5, `getBlockRenderer()` gone in 26.1) are only touched as `Object` /
`toString()` or found by field type. Field names in the output are the runtime names
(intermediary `field_…` on Fabric 1.21.x); compare only runs of one loader and version.

## Build

Same Stonecutter setup and nodes as `fastboot2/` (CI checks the node lists match):

```sh
cd tools/probe
../../fastboot2/gradlew -p . :1.21.1-neoforge:build    # versions/1.21.1-neoforge/build/libs/fbprobe-neoforge-1.21.1-1.0.0.jar
FASTBOOT_NODES=1.21.1-fabric ../../fastboot2/gradlew -p . :1.21.1-fabric:build
```

CI (`probe` job) builds every node and uploads `fbprobe-<node>-jar`. The 26.1.2 jars ran
on NeoForge 26.1.2 and Fabric 26.1 / 26.1.1 / 26.1.2 with every section filled and no probe errors.

## Run

Put the probe jar in `mods/` and add JVM properties:

| Property | Default | Meaning |
|---|---|---|
| `fbprobe.out` | (unset: probe off) | output file, e.g. `/runs/r1-nojar.json` |
| `fbprobe.delay_ticks` | 60 | title ticks before the snapshot |
| `fbprobe.sound_wait_ticks` | 600 | extra ticks to wait for the sound engine |
| `fbprobe.screenshot` | true | write `<out stem>-title.png` |
| `fbprobe.exit` | true | stop the game afterwards |

`run_probe.py` does this per arm and keeps every text artifact (log, ERROR lines with stack
traces, crash reports, a result JSON); arms alternate order per pair:

```sh
python3 -I run_probe.py --game-dir GAME --argfile GAME/base.args --java JAVA --out runs/x \
  --probe-jar fbprobe-neoforge-1.21.1-1.0.0.jar \
  --arm nojar= --arm fastboot=fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar --pairs 2 \
  [--old-probe visualagent-v7.jar]          # also run the old ParityProbe in the same launches
```

Use `--warmup` on a freshly set-up instance: the first launch writes the mods' config files, so without a
discarded first launch the first measured arm starts from a different state (seen on the Fabric rep pack).
In a headless Linux container, the default `--wrap "vglrun -d egl"` and `ALSOFT_DRIVERS=null` (set by the
script) handle offscreen OpenGL and null audio.

## Compare

```sh
python3 -I compare_probe.py --a runs/x/r*-nojar.json --b runs/x/r*-fastboot.json [--json verdict.json]
```

Arm A (no FastBoot) is the reference. Keys that differ between A runs are reported as noise and
ignored; each B run is compared with A key by key (changed / missing / extra; ordered lists as
sequences). `allowlist.json` lists known differences, each with its reason:

- Create fluid-pipe model class (varies between runs in both arms);
- the `fastboot` mod itself (also why the title footer's mod count differs by 1);
- FastBoot's own resource pack, where a loader lists one pack per mod;
- Lithostitched's registry ids (it registers in a different order every run; Fabric rep pack).

Add an entry only with evidence that the difference also occurs between no-jar runs, and say so in `why`.

The title screenshot is informational (panorama angle and footer differ by design): its size and
mean luma are printed, and only a missing or black screenshot fails a run.

Verdicts: **CLEAN** (no difference outside the allow-list), **UNCLEAN** (any other difference;
the report shows them), **INCOMPLETE** (a probe failed a section, status not `ok`, no or black
screenshot, or the two arms ran different versions). Exit code 0 / 1 / 2.
