# FastBoot configuration

FastBoot reads `config/fastboot.properties` in the game directory. The file is written with comments the first time
the game starts; delete it to get the defaults back. Every key can also be set for one launch with a JVM argument
`-Dfastboot.<key>=<value>`, which overrides the file. A value FastBoot can't read keeps its default, with one warning
line in the log.

| Key | Default | What it does |
|---|---|---|
| `skip_startup_fade` | `true` | Skips the 2-second fade-out after the first startup load; does not make loading faster. Later reloads (F3+T, resource packs, language, server resource packs) keep the vanilla fade. |
| `at_target_cache` | `true` | NeoForge only: keeps NeoForge's list of access-transformer target classes instead of rebuilding it for every class the game loads. Never changes which classes are transformed; turns itself off where NeoForge doesn't have this cost (NeoForge 21.1-21.8 and 26.3.0.115+) or when its startup check fails. |
| `prefetch` | `true` | Loads game classes in the background on spare processor threads while Minecraft starts. Switches itself off, with one log line, whenever it can't be sure it is safe. `false` turns it off; everything else keeps working. |
| `prefetch_threads` | `auto` | Background threads for `prefetch`: `auto` (none below 4 processor threads, 1 below 8, otherwise 2), or `0`, `1`, `2`. `0` is the same as `prefetch=false`. |
| `prefetch_record_every` | `20` | Records again which classes the game loads at startup on every Nth launch, so the record follows the game; `0` = only after the mods change. A recording launch loads nothing in the background. |
| `prefetch_stop_seconds` | `auto` | Stops background loading at the latest this many seconds after the game starts (10-3600). `auto` = 120, or 1.5 times the recorded startup time when that is longer (at most 600). It normally stops by itself when the first loading screen finishes. |

JVM-only switch (not in the file):

| Argument | What it does |
|---|---|
| `-Dfastboot.enabled=false` | Applies no FastBoot mixin at all and switches every feature off (troubleshooting, comparisons). Only `true` and `false` count; anything else keeps FastBoot enabled and logs one warning. |

Files FastBoot writes: `config/fastboot.properties`, and in `<game directory>/fastboot/` the prefetch record
(`prefetch-<mod set>.list`), its state file, the checked-build cache (`prefetch-builds.txt`), the jar content-id cache
(`prefetch-jars.txt`: a mod that rewrites its own jar with the same contents at every start no longer counts as a
mod change) and a marker that exists
only while the game is starting (`prefetch.running`; if two starts in a row don't finish, prefetch stays off for that
mod set until the mods change or the marker is deleted). Deleting the `fastboot/` folder is always safe; the next
launch records again.
