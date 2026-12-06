#!/usr/bin/env python3
"""Launch the game with the light probe, arm by arm, and keep every text artifact (stdlib only, -I).

    run_probe.py --game-dir G --argfile G/base.args --java JAVA --out OUT \
        --probe-jar fbprobe-neoforge-1.21.1-1.0.0.jar \
        --arm nojar= --arm fastboot=/path/fastboot-neoforge-1.21.1-1.21.11-2.0.0.jar \
        [--pairs 2] [--old-probe visualagent-v7.jar --old-delay-ticks 300] [--wrap "vglrun -d egl"]

Per launch (tag r<pair>-<arm>): mods/ gets the probe jar, the arm's FastBoot jar (none for an
empty arm) and, with --old-probe, the NeoForge 1.21.1 visual agent (ParityProbe) in the same
launch. The light probe writes OUT/<tag>.json and OUT/<tag>-title.png; the old probe
OUT/<tag>.probe. Arms alternate order per pair (A B, B A, ...). NeoForge launches get
the early loading window OFF via config/fml.toml earlyWindowControl = false, unless --early-window
(NeoForge's default, as players have it). M1-M6 passed -Dfml.earlydisplay=false instead, which no
NeoForge/FML version reads (M7), so their NeoForge launches ran with the early window on. ALSOFT_DRIVERS=null lets OpenAL open its
"No Output" device so the sound engine really starts in a container.

--graphics-backend opengl|vulkan (26.2+) pins the renderer with the game's `--graphicsBackend`
launch argument; the backend the game really used ("Using graphics backend ...") is recorded in
every result (graphics_backend), pinned or not. --vk-wrap replaces --wrap for Vulkan launches.

--warmup first launches each arm once (tags w0-<arm>, not compared): a fresh instance's mods
write their config files on the first launch, so without it the first measured launch starts
from a different state than the others (seen on the Fabric rep pack, M5).

Kept per launch: OUT/<tag>.latest.log, OUT/<tag>.stdout.txt, OUT/<tag>.errors.txt (every
ERROR/FATAL log line with its stack trace lines), crash reports, OUT/<tag>.result.json. All
results go to OUT/summary.json. The game is stopped by the probe (or killed after --timeout).
"""
import argparse
import json
import os
import re
import shutil
import signal
import subprocess
import time

ERROR_LINE = re.compile(r"(/ERROR\]|/FATAL\]|\[ERROR\]|\[FATAL\])")
CONT_LINE = re.compile(r"^(\s+at |\s+\.\.\. \d+ more|Caused by:|\s+Caused by:|\tat |\s+Suppressed:|"
                       r"[\w.$]+(Exception|Error|Throwable)(: |$))")
FASTBOOT_LINES = re.compile(r"FastBoot|fastboot")
HARNESS = ("fastboot", "fbprobe", "visualagent")


def kill_group(proc):
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(proc.pid, sig)
        except ProcessLookupError:
            return
        for _ in range(20):
            if proc.poll() is not None:
                return
            time.sleep(0.5)


def error_blocks(text):
    """Every ERROR/FATAL line plus the stack-trace lines that follow it."""
    out, lines, i = [], text.splitlines(), 0
    while i < len(lines):
        if ERROR_LINE.search(lines[i]):
            block = [lines[i]]
            j = i + 1
            while j < len(lines) and CONT_LINE.match(lines[j]) and len(block) < 40:
                block.append(lines[j])
                j += 1
            out.append(block)
            i = j
        else:
            i += 1
    return out


def set_early_window(game, on):
    """NeoForge's early loading window: config/fml.toml earlyWindowControl (the only switch FML reads;
    M7 found no NeoForge/FML version that reads -Dfml.earlydisplay, so M1-M6 never turned it off).
    Returns the line written."""
    path = os.path.join(game, "config", "fml.toml")
    os.makedirs(os.path.dirname(path), exist_ok=True)
    line = f"earlyWindowControl = {'true' if on else 'false'}"
    try:
        with open(path, encoding="utf-8") as fh:
            text = fh.read()
    except FileNotFoundError:
        text = ""
    if re.search(r"(?m)^\s*earlyWindowControl\s*=.*$", text):
        text = re.sub(r"(?m)^\s*earlyWindowControl\s*=.*$", line, text)
    else:
        text = line + "\n" + text
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)
    return line


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as fh:
            return fh.read()
    except FileNotFoundError:
        return ""


def run_one(a, arm, jar, tag):
    game = a.game_dir
    mods = os.path.join(game, "mods")
    for f in os.listdir(mods):
        if f.lower().startswith(HARNESS) and f.endswith(".jar"):
            os.remove(os.path.join(mods, f))
    shutil.copy2(a.probe_jar, os.path.join(mods, "fbprobe.jar"))
    if a.old_probe:
        shutil.copy2(a.old_probe, os.path.join(mods, "visualagent-probe.jar"))
    if jar:
        shutil.copy2(jar, os.path.join(mods, os.path.basename(jar)))
    for d in ("logs", "crash-reports"):
        shutil.rmtree(os.path.join(game, d), ignore_errors=True)
    out_json = os.path.join(a.out, f"{tag}.json")
    old_out = os.path.join(a.out, f"{tag}.probe")
    for p in (out_json, old_out, os.path.join(a.out, f"{tag}-title.png")):
        if os.path.exists(p):
            os.remove(p)
    props = [f"-Dfbprobe.out={out_json}", f"-Dfbprobe.exit={'false' if a.old_probe else 'true'}",
             f"-Dfbprobe.delay_ticks={a.delay_ticks}"]
    if a.old_probe:
        props += [f"-Dvisualagent.probe={old_out}", f"-Dvisualagent.probe.delay_ticks={a.old_delay_ticks}"]
    argfile_text = read(a.argfile)
    loader = "neoforge" if "neoforge" in argfile_text.lower() else "fabric" if "fabric" in argfile_text.lower() else "?"
    fml_toml = set_early_window(game, a.early_window) if loader == "neoforge" else None
    wrap = a.vk_wrap if a.graphics_backend == "vulkan" else a.wrap
    game_args = ["--graphicsBackend", a.graphics_backend] if a.graphics_backend else []
    cmd = (wrap.split() if wrap else []) + [a.java] + props + ["@" + a.argfile] + game_args
    env = dict(os.environ, ALSOFT_DRIVERS="null")
    log_path = os.path.join(game, "logs", "latest.log")
    stdout_path = os.path.join(a.out, f"{tag}.stdout.txt")
    t0 = time.monotonic()
    with open(stdout_path, "wb") as so:
        proc = subprocess.Popen(cmd, cwd=game, stdout=so, stderr=subprocess.STDOUT, env=env, start_new_session=True)
    res = {"tag": tag, "arm": arm, "jar": os.path.basename(jar) if jar else None, "loader": loader,
           "old_probe": bool(a.old_probe)}
    while True:
        time.sleep(1)
        el = time.monotonic() - t0
        exited = proc.poll() is not None
        crash_dir = os.path.join(game, "crash-reports")
        crashed = os.path.isdir(crash_dir) and os.listdir(crash_dir)
        light_done = "[fbprobe] wrote" in read(stdout_path)
        old_done = (not a.old_probe) or os.path.exists(old_out)
        if exited:
            res["ended"] = f"game exited rc={proc.returncode}"
            break
        if crashed:
            res["ended"] = "crash report written"
            break
        if light_done and old_done:
            res["ended"] = "probes done"
            time.sleep(3)
            break
        if el > a.timeout:
            res["ended"] = f"timeout {a.timeout}s"
            break
    kill_group(proc)
    res["wall_s"] = round(time.monotonic() - t0, 1)
    text = read(log_path)
    if text:
        shutil.copy2(log_path, os.path.join(a.out, f"{tag}.latest.log"))
    crash_dir = os.path.join(game, "crash-reports")
    res["crash_reports"] = sorted(os.listdir(crash_dir)) if os.path.isdir(crash_dir) else []
    for f in res["crash_reports"]:
        shutil.copy2(os.path.join(crash_dir, f), os.path.join(a.out, f"{tag}.{f}"))
    blocks = error_blocks(text)
    with open(os.path.join(a.out, f"{tag}.errors.txt"), "w", encoding="utf-8") as fh:
        for b in blocks:
            fh.write("\n".join(b) + "\n\n")
    res["error_lines"] = len(blocks)
    res["error_heads"] = [b[0][:300] for b in blocks]
    res["error_mentions_fastboot"] = sum(1 for b in blocks if any(FASTBOOT_LINES.search(x) for x in b))
    m = re.search(r"FastBoot \S+ self-check (OK: \d+/\d+|FAILED[^\n]*)", text)
    res["selfcheck"] = m.group(0) if m else None
    g = re.search(r"Using graphics backend ([A-Za-z]+)", text)
    res["graphics_backend"] = g.group(1) if g else None
    res["graphics_pinned"] = a.graphics_backend
    res["early_window"] = bool(a.early_window) if loader == "neoforge" else None
    res["fml_toml"] = fml_toml
    try:
        with open(out_json, encoding="utf-8") as fh:
            probe = json.load(fh)
        res["probe_status"] = probe.get("status")
        res["probe_errors"] = probe.get("errors")
        res["probe_timing"] = probe.get("timing")
        res["fastboot_present"] = probe.get("meta", {}).get("fastboot_present")
    except (OSError, ValueError) as e:
        res["probe_status"] = f"missing ({e.__class__.__name__})"
    if a.old_probe:
        status = None
        for line in read(old_out).splitlines():
            if line.startswith("meta\tstatus\t"):
                status = line.split("\t", 2)[2]
        res["old_probe_status"] = status or "missing"
    with open(os.path.join(a.out, f"{tag}.result.json"), "w") as fh:
        json.dump(res, fh, indent=1)
    print(json.dumps({k: res[k] for k in ("tag", "ended", "wall_s", "probe_status", "error_lines", "selfcheck")}),
          flush=True)
    return res


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--game-dir", required=True)
    p.add_argument("--argfile", required=True)
    p.add_argument("--java", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--probe-jar", required=True)
    p.add_argument("--arm", action="append", required=True, help="NAME=JAR (empty JAR: no FastBoot)")
    p.add_argument("--pairs", type=int, default=1)
    p.add_argument("--warmup", action="store_true",
                   help="one discarded launch per arm first (w0-<arm>): mods write their first-run config")
    p.add_argument("--delay-ticks", type=int, default=60)
    p.add_argument("--old-probe", help="visualagent-v7.jar: run the old ParityProbe in the same launches")
    p.add_argument("--old-delay-ticks", type=int, default=300)
    p.add_argument("--wrap", default="vglrun -d egl")
    p.add_argument("--vk-wrap", default="", help="wrapper for --graphics-backend vulkan launches")
    p.add_argument("--graphics-backend", choices=["opengl", "vulkan"], help="26.2+: pin the renderer")
    p.add_argument("--early-window", action="store_true", help="NeoForge: leave the early loading window on")
    p.add_argument("--timeout", type=int, default=600)
    a = p.parse_args()
    a.game_dir, a.argfile, a.out = map(os.path.abspath, (a.game_dir, a.argfile, a.out))
    os.makedirs(a.out, exist_ok=True)
    arms = [tuple(x.split("=", 1)) for x in a.arm]
    summary_path = os.path.join(a.out, "summary.json")
    results = []
    if a.warmup:
        for name, jar in arms:
            results.append(run_one(a, name, jar or None, f"w0-{name}"))
    for pair in range(1, a.pairs + 1):
        order = arms if pair % 2 == 1 else list(reversed(arms))
        for name, jar in order:
            results.append(run_one(a, name, jar or None, f"r{pair}-{name}"))
            with open(summary_path, "w") as fh:
                json.dump(results, fh, indent=1)
    for f in os.listdir(os.path.join(a.game_dir, "mods")):
        if f.lower().startswith(HARNESS) and f.endswith(".jar"):
            os.remove(os.path.join(a.game_dir, "mods", f))
    print("RUN-DONE", len(results), flush=True)


if __name__ == "__main__":
    main()
