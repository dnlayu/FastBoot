# JEI search settings for large packs (pack-author notes)

These are **JEI settings, not FastBoot features**. FastBoot does not change
JEI and does not need either setting. The numbers below are JEI's own
effect on one Linux host. They were measured without FastBoot installed.

## Why JEI matters for join time on large packs

When you join a world, JEI 19.25 builds its whole state on the render
thread. That happens after login, before the client leaves the loading
screen. On ATM10 (418 mods) this took **56 s** (median of 3 launches):

| JEI stage | ATM10 | 32-mod reference pack |
|---|---:|---:|
| Whole JEI start | 56.3 s | 3.95 s |
| Registering ingredients (creative-tab contents) | 8.2 s | 0.37 s |
| Registering recipes (all plugins) | 23.6 s | 1.28 s |
| Building the search index | 22.3 s | 1.93 s |

About 86% of the search-index time on ATM10 is tooltip generation. JEI runs
every mod's tooltip code for every ingredient, so that tooltip text can be
searched.

The two settings below each remove most of the search-index build. They
don't touch recipes or ingredients.

## The two settings

Both live in `config/jei/jei-client.ini`.

### 1. Tooltip search off

```ini
[search]
	tooltipSearchMode = DISABLED
```

- **Measured, ATM10, launch to playable world:** −25.7, −18.4, −20.7 s per
  paired round. Median **−20.7 s (−7.5%)**, faster in 3/3 rounds. JEI's
  start fell from 56.3 s to 37.5 s; the search-index build fell from 22.3 s
  to 2.3 s.
- **Measured, 32-mod pack:** inconclusive (−3.62, −1.45, +1.30 s; the first
  round was disturbed). On small packs, the time JEI saves is hidden behind
  chunk loading.
- **What it costs:** search no longer matches tooltip text. Names, mod names
  (`@`), tags (`#`) and the other search modes still work. Players who search
  for words that only appear in tooltips (for example enchantment or
  attribute text) get no match.

### 2. Low-memory search

```ini
[performance]
	lowMemorySlowSearchEnabled = true
```

- **Measured, ATM10, launch to playable world:** −27.0, −18.7, −19.7 s per
  paired round. Median **−19.7 s (−7.2%)**, faster in 3/3 rounds. JEI's
  start fell to 38.8 s; the search-index build fell to 0.3 s.
- **Measured, 32-mod pack:** inconclusive (−3.60, −0.75, +1.77 s; the first
  round was disturbed).
- **What it costs:** JEI builds no search index. Every search instead scans
  every ingredient. With about 40k ingredients on a pack like ATM10, typing
  in the JEI search box becomes slow. All search modes keep working.

## Choosing

| | Join time, ATM10 | Search keeps tooltip text | Search typing speed |
|---|---|---|---|
| Default | — | yes | fast |
| Tooltip search off | −20.7 s | **no** | fast |
| Low-memory search | −19.7 s | yes | **slow** |

The two settings were measured separately, not together. Within this
measurement's noise, they give the same join-time saving.

Not measured:
- `tooltipSearchMode = REQUIRE_PREFIX` (tooltip search only with `$`);
- both settings combined;
- any other JEI version than 19.25.1.332;
- Windows or slower storage.

## What these settings do not fix

- Recipe registration (23.6 s on ATM10) and ingredient registration
  (8.2 s) still run on the render thread at every join.
- About 13 s of JEI's ATM10 cost lands after the player is in the world,
  before it's playable. Neither setting changes that part.
- Newer JEI: 19.39 (the newest that runs on NeoForge 21.1.218) was slower on
  both packs. JEI 19.42 and later need NeoForge 21.1.238 or newer. ATM10 as
  shipped doesn't reach the world on NeoForge 21.1.262 (an unrelated mod
  disconnects at login), so the newest JEI couldn't be measured there.

## How this was measured

- Host: one Linux machine (12 threads, NVMe, OpenJDK 21, performance CPU
  governor). ATM10 ran at a 6 GB heap.
- Method: paired, interleaved launches with the arm order rotated every
  round. Each setting was compared with the default config inside the same
  round.
- "Playable": every visible chunk section around the player has been built
  (meshed).
- "ATM10" is ATM10's mod list (418 mods, pack version not recorded)
  without the pack's KubeJS scripts or stock config. JEI's registration and
  search-index times depend on the recipe and ingredient set, which those
  scripts change, so a stock ATM10 install may differ.
