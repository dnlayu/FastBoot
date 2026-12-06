#!/usr/bin/env python3
"""Paired timing of the AT target cache (stdlib only; python3 -I timing_stats.py RUNS_DIR).

Reads RUNS_DIR/timing-p<i>/<tag>/fbval.json (gw_smoke.py, FastBoot on in both arms; the "atoff" arm adds
-Dfastboot.at_target_cache=false). Metric: reload done = the startup overlay's completion callback, in ms
since JVM start (wall clock). That point is before any fade, so the startup-fade skip (identical in both
arms anyway) cannot enter it. Title is printed too. Warm-up launches (timing-w0) are not counted.
"""
import json
import os
import statistics
import sys


def load(path):
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def main():
    root = sys.argv[1]
    pairs = []
    for d in sorted(os.listdir(root), key=lambda x: (len(x), x)):
        if not d.startswith("timing-p"):
            continue
        arms = {}
        for tag in os.listdir(os.path.join(root, d)):
            p = os.path.join(root, d, tag, "fbval.json")
            if not os.path.isfile(p):
                continue
            fb = load(p)
            first = (fb.get("overlays") or [{}])[0]
            arm = "atoff" if "-atoff-" in tag else "on"
            arms[arm] = {"done": first.get("first_callback_ms"), "title": fb.get("title_ms"), "tag": tag}
        if "on" in arms and "atoff" in arms and arms["on"]["done"] and arms["atoff"]["done"]:
            pairs.append((d, arms))
    if not pairs:
        print("no complete pairs")
        return 1
    rows = []
    for name, arms in pairs:
        d_done = arms["on"]["done"] - arms["atoff"]["done"]
        d_title = arms["on"]["title"] - arms["atoff"]["title"]
        rows.append((name, arms["atoff"]["done"], arms["on"]["done"], d_done, arms["atoff"]["title"], arms["on"]["title"], d_title))
        print(f"{name}: reload done off {arms['atoff']['done']} on {arms['on']['done']} delta {d_done:+d} ms | "
              f"title off {arms['atoff']['title']} on {arms['on']['title']} delta {d_title:+d} ms")
    off = [r[1] for r in rows]
    on = [r[2] for r in rows]
    deltas = [r[3] for r in rows]
    out = {
        "pairs": len(rows),
        "reload_done_median_off_ms": statistics.median(off),
        "reload_done_median_on_ms": statistics.median(on),
        "median_paired_delta_ms": statistics.median(deltas),
        "mean_paired_delta_ms": round(statistics.mean(deltas), 1),
        "pairs_cache_faster": sum(1 for x in deltas if x < 0),
        "relative_median_delta": round(statistics.median(deltas) / statistics.median(off), 4),
        "title_median_paired_delta_ms": statistics.median([r[6] for r in rows]),
        "rows": rows,
    }
    print(json.dumps({k: v for k, v in out.items() if k != "rows"}))
    with open(os.path.join(root, "timing-stats.json"), "w") as fh:
        json.dump(out, fh, indent=1)
    return 0


if __name__ == "__main__":
    sys.exit(main())
