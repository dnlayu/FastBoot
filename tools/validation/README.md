# Groundwork validation (2.0 groundwork, review of 2026-11-17)

Test harness only; nothing here is shipped. `verify_release_jar.py` rejects any release jar that
contains a test-harness package.

- `gw_smoke.py`: smoke and validation gate for FastBoot 2.0 jars. It requires the expected hook count
  (`6/6` on the NeoForge 1.21.x jar, `4/4` otherwise), a normal `"Sound engine started"` log line, and the
  title / in-world milestone from `fbval` (independent of FastBoot's own self-check), plus the per-scenario
  callback checks below. `test_gw_smoke.py` tests the verdicts (CI `tools` job).
- `fbval/`: a small client mod, its own Stonecutter tree with the release nodes (CI job `fbval` builds
  `fbval-<loader>-<node mc>-1.0.0.jar`). Inactive unless `-Dfbval.out=<file.json>` is set. It records every
  `LoadingOverlay` (construction, fade-in flag, whether `Minecraft.<init>` built it, each completion-callback
  call through a wrapper, screen inits after the callback in the same frame, removal: by whom, ms and
  frames after the callback), `ResourceLoadStateTracker.finishReload()` calls, every
  `reloadResourcePacks` future, the title / in-world milestones, and the icon as the loader resolves it.
  It can fail chosen client reloads for real (`fbval.fail_reloads`, an extra reload listener that throws),
  request reloads during, inside and right after the startup completion, tick the startup overlay again
  from its own callback (`fbval.reenter`, review finding 6), run a step script (`fbval.script`: title,
  world, wait:N, reload, reload_nowait, options, title_screen, lang:CODE, pack:on|off, waitreloads, icon,
  audit, quit) and, on NeoForge FML 10+, fingerprint every access-transformer target class (`audit`).

Scenarios (`gw_smoke.py`, `SCENARIOS`): `boot`, `reloads`, `failstart`, `faillater`, `reenter`, `audit`,
`server` (quick play into a local server with a server resource pack; the driver stops the server after the
in-world F3+T). Arms: `on`, `off` (`-Dfastboot.enabled=false`), `noskip`, `atoff`, `nojar`.
`gw_smoke.py server` checks that a dedicated server with FastBoot in `mods/` stays inert.

Fade savings are never timing: the timing arm, if any, measures reload-done / title with the AT cache on
and off only.
