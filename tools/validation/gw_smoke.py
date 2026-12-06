#!/usr/bin/env python3
"""FastBoot 2.0 groundwork smoke / validation driver (stdlib only; run with python3 -I).

The current smoke and validation gate for FastBoot 2.0 release jars. It verifies:

  - the hook self-check at the count of the jar: 6/6 for the NeoForge 1.21.x jar, 4/4 for every other jar
    (the groundwork hooks plus the prefetch Main.main hook since P2a);
  - normal sound start ("Sound engine started") and NO FastBoot sound-deferral line;
  - the title (or, with quick play, in-world) milestone established independently of FastBoot: the
    test-only fbval mod (tools/validation/fbval) logs it from the game's own screen/overlay state, records
    every loading overlay (construction, completion callback calls, screen init after the callback,
    removal and who removed it), finishReload calls and every reloadResourcePacks future, can inject
    reload failures, drive F3+T / Options / language / resource-pack reloads, re-enter the startup
    overlay from its callback, check the icon through the loader, and audit access transformers;
  - no crash report, no Mixin error, no linkage error near a FastBoot frame;
  - per arm and scenario: the startup-fade outcome line, the AT target cache status (from real hits),
    full vanilla fades on every later overlay, callbacks and finishReload exactly once per reload.

    gw_smoke.py run --games G --out OUT --java 1.21=/w/jdk21/bin/java --java 26=/w/jdk25/bin/java \\
        --jar neoforge:1.21=fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar ... --fbval neoforge:1.21=fbval-...jar ... \\
        --case neoforge-1.21.1:on:boot:ew --case fabric-26.3:off:boot ...
    gw_smoke.py check OUT            re-evaluate every OUT/<case>/ (after changing a rule; no launch)
    gw_smoke.py summary OUT          OUT/summary.md + OUT/summary.json (matrix, audit pairs)
    gw_smoke.py server --dir D --java J --cmd ARGS --out O     dedicated server inert check

Case = <loader>-<mc>:<arm>:<scenario>[:ew][:opengl|vulkan]
  arm       on (FastBoot as shipped), off (-Dfastboot.enabled=false: kill switch, the control),
            noskip (-Dfastboot.skip_startup_fade=false), atoff (-Dfastboot.at_target_cache=false), nojar
  scenario  boot | reloads | failstart | faillater | reenter | audit | server   (see SCENARIOS)
  ew        NeoForge early loading window ON (config/fml.toml earlyWindowControl); otherwise OFF
Run as the desktop user with DISPLAY set (headless Linux: Xvfb :20, vglrun -d egl). ALSOFT_DRIVERS=null makes OpenAL
open its "No Output" device, so the sound engine really starts in a container.
"""
import argparse
import io
import json
import os
import re
import shutil
import signal
import struct
import subprocess
import sys
import threading
import time
import zipfile

PACK_ID = "file/fbval-pack.zip"
SERVER_ADDR = "127.0.0.1:25565"

# scenario -> fbval script, fbval properties, options
SCENARIOS = {
    "boot": {"script": "title,icon,wait:40,quit"},
    # F3+T while the startup reload loads (queued), inside the startup callback (same queued future), right
    # after the startup overlay is removed, then on the title, in Options, a language change and back, a
    # resource pack on and off.
    "reloads": {"script": "title,reload,options,reload,title_screen,lang:en_gb,lang:en_us,pack:on,pack:off,"
                          "waitreloads,wait:20,quit",
                "props": {"fbval.reload_during_startup": "5", "fbval.reload_in_callback": "true",
                          "fbval.reload_after_removal": "true"}},
    # the startup reload itself fails (injected listener exception); vanilla rolls back and recovers
    "failstart": {"script": "title,wait:40,quit", "props": {"fbval.fail_reloads": "1"}, "pack_selected": True},
    # the first later reload fails; vanilla rolls back and recovers
    "faillater": {"script": "title,reload_nowait,wait:200,quit", "props": {"fbval.fail_reloads": "2"},
                  "pack_selected": True},
    # review finding 6: the startup callback ticks the same overlay again
    "reenter": {"script": "title,wait:40,quit", "props": {"fbval.reenter": "true"}},
    # access-transformer audit (NeoForge): fingerprints of every AT target class
    "audit": {"script": "title,audit,quit"},
    # quick play into a local server with a server resource pack; F3+T in world; the server is stopped after
    # that reload (disconnect, pack removed)
    "server": {"script": "world,waitreloads,reload,wait:200,waitreloads,quit", "server": True,
               "game_args": ["--quickPlayMultiplayer", SERVER_ADDR]},
}

RX = {
    "selfcheck_ok": re.compile(r"FastBoot (\S+) self-check OK: (\d+)/(\d+) hooks applied (\[[^\]]*\]); (.*)$", re.M),
    "selfcheck_failed": re.compile(r"self-check FAILED"),
    "loaded": re.compile(r"FastBoot \S+ loaded \(enabled; skip_startup_fade=(\w+), at_target_cache=(\w+)\)"),
    "disabled": re.compile(r"FastBoot \S+ disabled \(fastboot\.enabled=false\): 0 hooks applied"),
    "fade_outcome": re.compile(r"FastBoot: first startup load finished; (.*)\.$", re.M),
    "not_startup": re.compile(r"FastBoot: the first loading overlay .* is not the game's own startup overlay"),
    "at_line": re.compile(r"FastBoot: access-transformer target cache (.*) \[at ([^\]]*)\]\.$", re.M),
    "sound_started": re.compile(r"Sound engine started"),
    "deferral": re.compile(r"Deferring SoundEngine\.reload\(\)|Ran deferred SoundEngine reload|defer_sound_init"),
    "mixin_error": re.compile(r"MixinApplyError|InvalidInjectionException|InvalidMixinException|MixinTransformerError|"
                              r"Critical injection failure|Mixin apply.*failed|InjectionError|MixinPrepareError"),
    "linkage": re.compile(r"NoClassDefFoundError|NoSuchMethodError|NoSuchFieldError|IncompatibleClassChangeError|"
                          r"AbstractMethodError|InaccessibleObjectException|IllegalAccessError"),
    "backend": re.compile(r"Using graphics backend ([A-Za-z]+)"),
}
OUTCOME = {
    "skipped": "skipped the 2 s fade-out after the first startup load",
    "option_off": "kept the vanilla fade (skip_startup_fade=false)",
    "reload_failed": "kept the vanilla fade (the startup reload failed; vanilla's error path ran)",
}
FULL_FADE_MS = 1990  # vanilla removes the overlay once (now - fadeOutStart) / 1000 >= 2


def group(mc):
    return "1.21" if mc.startswith("1.21") else "26.1" if mc.startswith("26.1") else "26.2"


def expected_hooks(loader, mc):
    # the groundwork hooks plus prefetch's Main.main HEAD hook (P2a): 6/6 on the NeoForge 1.21.x jar, 4/4 elsewhere
    return 6 if loader == "neoforge" and group(mc) == "1.21" else 4


def at_expected(loader, mc):
    """NOTES §3.1: the cache is on for FML 10+ (NeoForge 21.10, 21.11, 26.1.2, 26.2, 26.3), not applicable before."""
    if loader != "neoforge":
        return None
    return "active" if group(mc) != "1.21" or mc in ("1.21.10", "1.21.11") else "not applicable"


def parse_case(spec):
    parts = spec.split(":")
    name, arm, scenario = parts[0], parts[1], parts[2] if len(parts) > 2 else "boot"
    loader, mc = name.split("-", 1)
    flags = parts[3:]
    api = next((p for p in flags if p in ("opengl", "vulkan")), None)
    if arm not in ("on", "off", "noskip", "atoff", "nojar") or scenario not in SCENARIOS:
        raise SystemExit(f"bad case {spec}")
    return {"spec": spec, "loader": loader, "mc": mc, "arm": arm, "scenario": scenario, "ew": "ew" in flags,
            "api": api, "tag": "-".join([name, arm, scenario] + (["ew"] if "ew" in flags else []) + ([api] if api else []))}


# ---- game directory preparation ---------------------------------------------------------------------

def pack_metadata(root, mc, description):
    """pack.mcmeta for this version's resource packs, from the client jar's version.json."""
    with zipfile.ZipFile(os.path.join(root, "versions", mc, mc + ".jar")) as z:
        pv = json.loads(z.read("version.json"))["pack_version"]
    if "resource_major" in pv:
        pack = {"description": description, "min_format": pv["resource_major"], "max_format": pv["resource_major"]}
    else:
        pack = {"description": description, "pack_format": pv["resource"]}
    return json.dumps({"pack": pack}, indent=1)


def make_pack(path, root, mc, description, lang_value):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr("pack.mcmeta", pack_metadata(root, mc, description))
        z.writestr("assets/fbval/lang/en_us.json", json.dumps({"fbval.marker": lang_value}))
    with open(path, "wb") as fh:
        fh.write(buf.getvalue())


def set_option_list(text, key, values):
    line = f"{key}:{json.dumps(values, separators=(',', ':'))}"
    if re.search(rf"(?m)^{key}:.*$", text):
        return re.sub(rf"(?m)^{key}:.*$", lambda _: line, text)
    return text.rstrip("\n") + "\n" + line + "\n"


def nbt_servers_dat(ip, name):
    """Uncompressed NBT servers.dat with one server whose resource packs are accepted (no prompt)."""
    def s(text):
        b = text.encode("utf-8")
        return struct.pack(">H", len(b)) + b
    entry = (b"\x08" + s("ip") + s(ip) + b"\x08" + s("name") + s(name) + b"\x01" + s("acceptTextures") + b"\x01"
             + b"\x00")
    return b"\x0a" + s("") + b"\x09" + s("servers") + b"\x0a" + struct.pack(">i", 1) + entry + b"\x00"


def set_early_window(game, on):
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


def prepare(a, case, game, out):
    sc = SCENARIOS[case["scenario"]]
    mods = os.path.join(game, "mods")
    for f in os.listdir(mods):
        if f.startswith(("fastboot", "fbval")):
            os.remove(os.path.join(mods, f))
    key = f"{case['loader']}:{group(case['mc'])}"
    if case["arm"] != "nojar":
        shutil.copy2(a.jars[key], mods)
    shutil.copy2(a.fbval[key], mods)
    for d in ("logs", "crash-reports"):
        shutil.rmtree(os.path.join(game, d), ignore_errors=True)
    cfg = os.path.join(game, "config", "fastboot.properties")
    if os.path.exists(cfg):
        os.remove(cfg)  # every launch is FastBoot's first start: it must write its defaults
    os.makedirs(os.path.join(game, "resourcepacks"), exist_ok=True)
    make_pack(os.path.join(game, "resourcepacks", "fbval-pack.zip"), a.root, case["mc"], "fbval test pack", "pack")
    opts_path = os.path.join(game, "options.txt")
    with open(opts_path, encoding="utf-8") as fh:
        opts = fh.read()
    selected = ["vanilla"] + ([PACK_ID] if sc.get("pack_selected") else [])
    opts = set_option_list(opts, "resourcePacks", selected)
    opts = set_option_list(opts, "incompatibleResourcePacks", [PACK_ID] if sc.get("pack_selected") else [])
    opts = re.sub(r"(?m)^lang:.*$", "lang:en_us", opts)
    with open(opts_path, "w", encoding="utf-8") as fh:
        fh.write(opts)
    if sc.get("server"):
        with open(os.path.join(game, "servers.dat"), "wb") as fh:
            fh.write(nbt_servers_dat(SERVER_ADDR, "fbval"))
    return set_early_window(game, case["ew"]) if case["loader"] == "neoforge" else None


# ---- launching --------------------------------------------------------------------------------------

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


def screenshot(path, display):
    try:
        subprocess.run(["ffmpeg", "-loglevel", "error", "-y", "-f", "x11grab", "-video_size", "1920x1080",
                        "-i", display, "-frames:v", "1", path], timeout=30)
        raw = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-vf", "scale=96:54,format=gray",
                              "-f", "rawvideo", "-"], capture_output=True, timeout=30).stdout
        return round(sum(raw) / len(raw), 1) if raw else None
    except (OSError, subprocess.SubprocessError):
        return None


def sha256_file(path):
    import hashlib
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_json(path):
    with open(path, encoding="utf-8") as fh:
        return json.load(fh)


def read(path):
    try:
        with open(path, encoding="utf-8", errors="replace") as fh:
            return fh.read()
    except FileNotFoundError:
        return ""


class Server:
    """A dedicated server for the quick-play scenario: started before the client, stopped after the client's
    in-world F3+T reload (that disconnects the client and removes the server pack)."""

    def __init__(self, a, out):
        self.dir, self.out = a.server_dir, out
        cmd = a.server_cmd.split()
        shutil.rmtree(os.path.join(self.dir, "logs"), ignore_errors=True)
        shutil.rmtree(os.path.join(self.dir, "world"), ignore_errors=True)
        self.log = open(os.path.join(out, "server-stdout.txt"), "wb")
        self.proc = subprocess.Popen(cmd, cwd=self.dir, stdin=subprocess.PIPE, stdout=self.log,
                                     stderr=subprocess.STDOUT, start_new_session=True)
        self.stopped = False

    def wait_ready(self, timeout=240):
        t0 = time.monotonic()
        while time.monotonic() - t0 < timeout:
            if re.search(r"Done \([0-9.]+s\)!", read(os.path.join(self.dir, "logs", "latest.log"))):
                return True
            if self.proc.poll() is not None:
                return False
            time.sleep(1)
        return False

    def stop(self):
        if self.stopped:
            return
        self.stopped = True
        try:
            self.proc.stdin.write(b"stop\n")
            self.proc.stdin.flush()
        except OSError:
            pass
        try:
            self.proc.wait(60)
        except subprocess.TimeoutExpired:
            kill_group(self.proc)

    def finish(self):
        self.stop()
        self.log.close()
        log = os.path.join(self.dir, "logs", "latest.log")
        if os.path.exists(log):
            shutil.copy2(log, os.path.join(self.out, "server-latest.log"))


def run_case(a, case):
    loader, mc, sc = case["loader"], case["mc"], SCENARIOS[case["scenario"]]
    game = os.path.join(a.games, f"{loader}-{mc}")
    out = os.path.join(a.out, case["tag"])
    shutil.rmtree(out, ignore_errors=True)
    os.makedirs(out)
    fml_toml = prepare(a, case, game, out)
    fbval_out = os.path.join(out, "fbval.json")
    script = sc["script"].replace("icon,", "") if case["arm"] == "nojar" else sc["script"]
    props = {"fbval.out": fbval_out, "fbval.script": script, **sc.get("props", {})}
    if case["arm"] == "off":
        props["fastboot.enabled"] = "false"
    elif case["arm"] == "noskip":
        props["fastboot.skip_startup_fade"] = "false"
    elif case["arm"] == "atoff":
        props["fastboot.at_target_cache"] = "false"
    java = a.javas["1.21" if group(mc) == "1.21" else "26"]
    wrap = a.vk_wrap if case["api"] == "vulkan" else a.wrap
    game_args = (["--graphicsBackend", case["api"]] if case["api"] else []) + sc.get("game_args", [])
    cmd = wrap.split() + [java] + [f"-D{k}={v}" for k, v in props.items()] + ["@" + os.path.join(game, "base.args")] \
        + game_args
    meta = {"case": case, "cmd": cmd, "fml_toml": fml_toml, "jar": None if case["arm"] == "nojar" else
            os.path.basename(a.jars[f"{loader}:{group(mc)}"]), "fbval_jar": os.path.basename(a.fbval[f"{loader}:{group(mc)}"]),
            "jar_sha256": None if case["arm"] == "nojar" else sha256_file(a.jars[f"{loader}:{group(mc)}"]),
            "fbval_sha256": sha256_file(a.fbval[f"{loader}:{group(mc)}"]), "started_utc": time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())}
    server = None
    if sc.get("server"):
        server = Server(a, out)
        meta["server_ready"] = server.wait_ready()
    env = dict(os.environ, ALSOFT_DRIVERS="null")
    t0 = time.monotonic()
    log_path = os.path.join(game, "logs", "latest.log")
    with open(os.path.join(out, "stdout.txt"), "wb") as so:
        proc = subprocess.Popen(cmd, cwd=game, stdout=so, stderr=subprocess.STDOUT, env=env, start_new_session=True)
    shot_done, ended = False, None
    while True:
        time.sleep(1)
        el = time.monotonic() - t0
        text = read(log_path)
        if not shot_done and re.search(r"\[fbval\] .* (TITLE|IN_WORLD)$", text, re.M):
            time.sleep(2)
            meta["title_luma"] = screenshot(os.path.join(out, "milestone.png"), a.display)
            shot_done = True
        if server and not server.stopped and re.search(r"\[fbval\] .* STEP_DONE reload ", text):
            time.sleep(3)
            server.stop()
            meta["server_stopped_at_s"] = round(el, 1)
        if proc.poll() is not None:
            ended = f"exited rc={proc.returncode}"
            break
        if el > a.timeout:
            ended = f"timeout {a.timeout}s"
            break
    kill_group(proc)
    if server:
        server.finish()
    meta["ended"] = ended
    meta["wall_s"] = round(time.monotonic() - t0, 1)
    if os.path.exists(log_path):
        shutil.copy2(log_path, os.path.join(out, "latest.log"))
    crash_dir = os.path.join(game, "crash-reports")
    meta["crash_reports"] = sorted(os.listdir(crash_dir)) if os.path.isdir(crash_dir) else []
    for f in meta["crash_reports"]:
        shutil.copy2(os.path.join(crash_dir, f), os.path.join(out, f))
    cfg = os.path.join(game, "config", "fastboot.properties")
    meta["config_written"] = os.path.exists(cfg)
    if meta["config_written"]:
        shutil.copy2(cfg, os.path.join(out, "fastboot.properties"))
    with open(os.path.join(out, "meta.json"), "w") as fh:
        json.dump(meta, fh, indent=1)
    res = evaluate(out)
    print(json.dumps({"tag": case["tag"], "pass": res["pass"], "failed": [c["name"] for c in res["checks"] if not c["ok"]],
                      "wall_s": meta["wall_s"]}), flush=True)
    return res


# ---- evaluation ---------------------------------------------------------------------------------------

def fastboot_context(lines, i, span=40):
    return any("fastboot" in x.lower() for x in lines[max(0, i - 2):i + span])


def evaluate(out):
    """Re-derives every check from OUT/<case>/ (latest.log, fbval.json, meta.json) and writes result.json."""
    meta = load_json(os.path.join(out, "meta.json"))
    case = meta["case"]
    loader, mc, arm, scenario = case["loader"], case["mc"], case["arm"], case["scenario"]
    text = read(os.path.join(out, "latest.log"))
    lines = text.splitlines()
    try:
        fb = load_json(os.path.join(out, "fbval.json"))
    except (OSError, ValueError):
        fb = None
    checks = []
    notes = []

    def check(name, ok, detail=""):
        checks.append({"name": name, "ok": bool(ok), "detail": detail})

    fastboot = arm in ("on", "noskip", "atoff")
    check("no_crash_report", not meta["crash_reports"], ", ".join(meta["crash_reports"]))
    # fbval writes its JSON just before it logs QUIT and stops the game
    check("fbval_quit", fb is not None and re.search(r"\[fbval\] t=\d+ f=\d+ QUIT$", text, re.M),
          meta.get("ended", "") + ("" if fb else "; no fbval.json"))
    mix = [ln.strip()[:200] for ln in lines if RX["mixin_error"].search(ln)]
    check("no_mixin_error", not mix, "; ".join(mix[:3]))
    link = [lines[i].strip()[:200] for i, ln in enumerate(lines) if RX["linkage"].search(ln) and fastboot_context(lines, i)]
    check("no_linkage_error_near_fastboot", not link, "; ".join(link[:3]))
    check("sound_engine_started", RX["sound_started"].search(text), f"{len(RX['sound_started'].findall(text))} line(s)")
    defer = RX["deferral"].findall(text)
    check("no_sound_deferral", not defer, f"{len(defer)} deferral line(s)")
    if fb:
        if SCENARIOS[scenario].get("server"):
            check("milestone_in_world", fb.get("world_ms", -1) >= 0, f"in world at {fb.get('world_ms')} ms")
        else:
            check("milestone_title", fb.get("title_ms", -1) >= 0, f"title at {fb.get('title_ms')} ms")
        # vanilla never completes the public future of a reload that failed (its error path rolls back instead);
        # the first faillater runs still waited for it
        expected_problems = ["step waitreloads timed out"] if scenario == "faillater" else []
        probs = [p for p in fb.get("problems", []) if not any(e in p for e in expected_problems)]
        check("fbval_no_problem", not probs, "; ".join(probs[:3]))
    if case["api"]:
        b = RX["backend"].search(text)
        check("graphics_backend", b and b.group(1).lower() == case["api"], b.group(1) if b else "none logged")

    # FastBoot's own lines
    sc_lines = RX["selfcheck_ok"].findall(text)
    details = sc_lines[0][4] if sc_lines else ""
    if fastboot:
        want = expected_hooks(loader, mc)
        ok = len(sc_lines) == 1 and sc_lines[0][1] == sc_lines[0][2] == str(want) and not RX["selfcheck_failed"].search(text)
        check("selfcheck", ok, (f"{sc_lines[0][1]}/{sc_lines[0][2]} (want {want}/{want}) {sc_lines[0][3]}" if sc_lines
                                else "no self-check OK line") + ("; FAILED line present" if RX["selfcheck_failed"].search(text) else ""))
        check("loaded_line", len(RX["loaded"].findall(text)) == 1, f"{len(RX['loaded'].findall(text))} line(s)")
        check("config_written", meta.get("config_written"), "config/fastboot.properties after the launch")
        want_outcome = OUTCOME["option_off"] if arm == "noskip" else \
            OUTCOME["reload_failed"] if scenario == "failstart" else OUTCOME["skipped"]
        got = RX["fade_outcome"].findall(text)
        check("fade_outcome", got == [want_outcome], f"got {got}; want [{want_outcome}]")
        check("selfcheck_outcome", ("startup fade: " + want_outcome) in details, details[:160])
        check("not_startup_line_absent", not RX["not_startup"].search(text), "first overlay recognised as the game's own")
        if loader == "neoforge":
            m = re.search(r"AT target cache: (.*?)(?:; NeoForge overlay: .*)?$", details)
            status = m.group(1) if m else ""
            exp = "off (at_target_cache=false)" if arm == "atoff" else at_expected(loader, mc)
            ok = status.startswith(exp)
            if ok and exp == "active":
                hm = re.search(r"; (\d+) hits, (\d+) rebuilds, (\d+)/64 hits re-checked", status)
                ok = bool(hm) and int(hm.group(1)) > 0 and int(hm.group(3)) == min(64, int(hm.group(1)))
            check("at_status", ok, f"{status} (want {exp})")
            at_lines = RX["at_line"].findall(text)
            check("at_install_line_once", len(at_lines) == 1, "; ".join(f"{s} [{w}]" for s, w in at_lines))
            if group(mc) == "1.21":
                m = re.search(r"NeoForge overlay: (.*)$", details)
                neo = m.group(1) if m else ""
                # early window off: vanilla's LoadingOverlay, NeoForge's own-overlay hooks never run
                want = ("own fadeOutStart" if mc in ("1.21.1", "1.21.3", "1.21.4", "1.21.5", "1.21.8")
                        else "vanilla fadeOutStart") if case["ew"] else "not used yet"
                check("neoforge_overlay_path", neo == want, f"{neo} (want {want}; early window {'on' if case['ew'] else 'off'})")
    else:
        check("no_selfcheck_line", not sc_lines and not RX["selfcheck_failed"].search(text), "")
        at_lines = RX["at_line"].findall(text)
        # Kill switch: nothing may be installed. NeoForge's mod constructor still logs one status line,
        # "off (at_target_cache=false)": nothing installed, but the reason names the wrong switch (finding K1).
        check("kill_switch_no_at_install", all(st.startswith(("off (", "not applicable")) for st, _ in at_lines),
              "; ".join(f"{st} [{w}]" for st, w in at_lines) or "no AT line")
        if at_lines:
            notes.append("K1: with fastboot.enabled=false the NeoForge constructor logs 'access-transformer target cache "
                         + at_lines[0][0] + "': nothing installed, but the reason should be fastboot.enabled=false")
        if arm == "off":
            check("disabled_line", len(RX["disabled"].findall(text)) == 1, f"{len(RX['disabled'].findall(text))} line(s)")
        else:
            fbl = re.findall(r"FastBoot \S+ (?:loaded|disabled|self-check)|FastBoot: ", text)
            check("no_fastboot_line", not fbl, f"{len(fbl)} FastBoot line(s)")
        check("no_fade_outcome_line", not RX["fade_outcome"].search(text), "")

    if fb:
        evaluate_overlays(fb, case, fastboot, check)
        if scenario == "boot" and fastboot:
            icon = fb.get("checks", {}).get("icon")
            check("icon_resolved_and_decoded", icon == "400x400", f"{icon}")
        if scenario == "audit" and loader == "neoforge":
            st = fb.get("checks", {})
            check("at_audit_ran", st.get("status") == "ok" if at_expected(loader, mc) == "active" else True,
                  f"{st.get('status')}; {st.get('targets')} targets; {st.get('load_errors')} load errors; digest "
                  f"{str(st.get('digest'))[:16]}")
    res = {"tag": case["tag"], "case": case, "pass": all(c["ok"] for c in checks), "checks": checks, "notes": notes,
           "wall_s": meta.get("wall_s"), "title_luma": meta.get("title_luma"), "selfcheck_details": details,
           "fade_outcome": RX["fade_outcome"].findall(text), "at_lines": RX["at_line"].findall(text)}
    if fb:
        res["overlays"] = [{k: o.get(k) for k in ("id", "class", "fade_in", "built_in_game_constructor", "callbacks",
                                                   "screen_inits_after_callback", "removed_by", "game_millis_at_callback",
                                                   "ms_callback_to_removal", "frames_callback_to_removal")}
                           for o in fb.get("overlays", [])]
        res["reloads"] = fb.get("reloads", [])
        res["finish_reloads"] = len(fb.get("finish_reloads", []))
        res["title_ms"], res["world_ms"] = fb.get("title_ms"), fb.get("world_ms")
        res["audit"] = {k: v for k, v in fb.get("checks", {}).items() if k not in ("classes", "classes_access")}
    with open(os.path.join(out, "result.json"), "w") as fh:
        json.dump(res, fh, indent=1)
    return res


def evaluate_overlays(fb, case, fastboot, check):
    """The callback-level checks: from fbval's own observation, not FastBoot's lines."""
    scenario, arm, mc, loader = case["scenario"], case["arm"], case["mc"], case["loader"]
    overlays = fb.get("overlays", [])
    if not overlays:
        check("startup_overlay_seen", False, "fbval saw no LoadingOverlay")
        return
    first = overlays[0]
    skip = fastboot and arm != "noskip" and scenario != "failstart"
    check("startup_overlay_identity", first["fade_in"] is False and first["built_in_game_constructor"] is True,
          f"{first['class']} fadeIn={first['fade_in']} inGameConstructor={first['built_in_game_constructor']}")
    cbs = first.get("callbacks", [])
    want_cb = "error" if scenario == "failstart" else "ok"
    check("startup_callback_once", len(cbs) == 1 and cbs[0].split()[-1].startswith(want_cb), f"{cbs}")
    if loader == "neoforge" and group(mc) == "1.21" and case["ew"]:
        check("neoforge_overlay_class", first["class"].endswith("NeoForgeLoadingOverlay"), first["class"])
    ok_callbacks = sum(1 for o in overlays for c in o.get("callbacks", []) if c.split()[-1] == "ok")
    check("finish_reload_once_per_success", len(fb.get("finish_reloads", [])) == ok_callbacks,
          f"{len(fb.get('finish_reloads', []))} finishReload, {ok_callbacks} successful callbacks")
    many = [o["id"] for o in overlays if len(o.get("callbacks", [])) > 1]
    check("every_callback_once", not many, f"overlays with >1 callback: {many}")
    screen_hook = not (loader == "fabric" and mc == "1.21.11")  # Screen.init(II) has no 1.21.1 intermediary name
    if screen_hook and scenario not in ("failstart",):
        check("startup_screen_init_after_callback", first.get("screen_inits_after_callback", 0) >= 1,
              f"{first.get('screen_inits_after_callback')} screen init(s) after the callback, same frame")
    if scenario != "failstart":
        by = str(first.get("removed_by"))
        check("startup_removed_by_overlay_render", "LoadingOverlay" in by or "class_425" in by,
              f"removed by {by}")
        ms, frames = first.get("ms_callback_to_removal"), first.get("frames_callback_to_removal")
        clock = first.get("game_millis_at_callback")
        if skip:
            # FastBoot moves fadeOutStart back 2000 ms but never below 0; vanilla removes the overlay once
            # Util.getMillis() - fadeOutStart >= 2000. On 1.21.x Util.getMillis() is GLFW time since window
            # creation, so a startup reload done within 2 s of it keeps the overlay until that clock reads 2 s.
            cap = max(0, 2000 - clock) if isinstance(clock, int) and clock >= 0 else 0
            ok = ms is not None and frames is not None and ms <= cap + 120 and (cap > 0 or frames <= 3)
            check("startup_fade_skipped", ok, f"{ms} ms / {frames} frames from callback to removal; game clock at callback "
                                              f"{clock} ms -> earliest possible removal {cap} ms after it")
        else:
            check("startup_full_fade", ms is not None and ms >= FULL_FADE_MS, f"{ms} ms from callback to removal")
    later = [o for o in overlays[1:] if o.get("removed_by")]
    short = [(o["id"], o.get("ms_callback_to_removal")) for o in later
             if ("LoadingOverlay" in str(o["removed_by"]) or "class_425" in str(o["removed_by"]))
             and (o.get("ms_callback_to_removal") is None or o["ms_callback_to_removal"] < FULL_FADE_MS)]
    if later:
        check("later_overlays_full_fade", not short,
              f"{len(later)} later overlay(s); shortened: {short}; ms: {[o.get('ms_callback_to_removal') for o in later]}")
        others = [o["id"] for o in later if o.get("fade_in") is False and o.get("built_in_game_constructor")]
        check("later_overlays_not_startup", not others, f"{others}")
    reloads = fb.get("reloads", [])
    if scenario in ("reloads", "server"):
        pending = [(r["k"], r["why"], r["result"]) for r in reloads if r["result"] != "ok"]
        check("public_reload_futures_complete", reloads and not pending, f"{len(reloads)} futures; not ok: {pending}")
    if scenario == "reloads":
        whys = " | ".join(r["why"] for r in reloads)
        check("reload_triggers_covered", all(w in whys for w in ("during-startup-load", "right-after-startup-removal",
                                                                 "script reload", "language", "resource pack on")),
              whys[:300])
    if scenario == "failstart":
        rec = [o for o in overlays[1:2]]
        ok = rec and rec[0]["fade_in"] is False and [c.split()[-1] for c in rec[0].get("callbacks", [])] == ["ok"] \
            and rec[0].get("ms_callback_to_removal") is not None and rec[0]["ms_callback_to_removal"] >= FULL_FADE_MS
        check("recovery_overlay_vanilla", ok, f"{rec[0] if rec else 'no recovery overlay'}")
    if scenario == "faillater":
        failed = [o["id"] for o in overlays if any(c.split()[-1].startswith("error") for c in o.get("callbacks", []))]
        check("later_failure_seen_and_recovered", failed and failed[0] >= 2 and len(overlays) >= failed[0] + 1,
              f"failed overlay(s) {failed}; {len(overlays)} overlays")
    if scenario == "reenter":
        ev = " ".join(fb.get("events", []))
        if "REENTER_SKIPPED" in ev:
            check("reentry_ran", True, "render-completion line: no Overlay.tick(); nothing to re-enter")
        else:
            check("reentry_ran", "REENTER_DONE" in ev, "nested tick() from the startup callback")


# ---- summary ------------------------------------------------------------------------------------------

def summary(out_root):
    results = []
    for d in sorted(os.listdir(out_root)):
        p = os.path.join(out_root, d, "meta.json")
        if os.path.isfile(p):
            results.append(evaluate(os.path.join(out_root, d)))
    rows = ["| case | loader | mc | arm | scenario | EW | result | failed checks | self-check | AT status | startup ms→removal |",
            "|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in results:
        c = r["case"]
        det = r.get("selfcheck_details", "")
        at = re.search(r"AT target cache: (.*?)(?:; NeoForge overlay: .*)?$", det)
        first = (r.get("overlays") or [{}])[0]
        rows.append(f"| {r['tag']} | {c['loader']} | {c['mc']} | {c['arm']} | {c['scenario']} | {'on' if c['ew'] else ''} | "
                    f"{'PASS' if r['pass'] else 'FAIL'} | {', '.join(x['name'] for x in r['checks'] if not x['ok'])} | "
                    f"{next((x['detail'].split(' ')[0] for x in r['checks'] if x['name'] == 'selfcheck'), '')} | "
                    f"{at.group(1)[:70] if at else ''} | {first.get('ms_callback_to_removal')} |")
    audits = {}
    for r in results:
        if r["case"]["scenario"] == "audit":
            audits.setdefault(r["case"]["loader"] + "-" + r["case"]["mc"], {})[r["case"]["arm"]] = r.get("audit", {})
    lines = [f"# groundwork validation: {sum(r['pass'] for r in results)}/{len(results)} cases pass", ""] + rows
    # FastBoot on vs its kill-switch control on the same target and scenario: what vanilla does must not change
    def shape(r):
        return {"reloads": [(x["why"].split(" on ")[0], x["result"]) for x in r.get("reloads", [])],
                "callbacks": [[c.split()[-1] for c in o.get("callbacks", [])] for o in r.get("overlays", [])],
                "finish_reloads": r.get("finish_reloads")}
    by = {}
    for r in results:
        c = r["case"]
        by.setdefault((c["loader"], c["mc"], c["scenario"], c["ew"], c["api"]), {})[c["arm"]] = r
    comp = []
    for k, arms in sorted(by.items(), key=str):
        if "on" in arms and "off" in arms:
            a, b = shape(arms["on"]), shape(arms["off"])
            comp.append(f"| {k[0]}-{k[1]} {k[2]}{' ew' if k[3] else ''} | {'same' if a == b else 'DIFFERENT'} | "
                        f"{a['reloads']} | {a['callbacks']} | {a['finish_reloads']} / {b['finish_reloads']} |")
    if comp:
        lines += ["", "## FastBoot on vs kill switch (same target, same scenario)", "",
                  "| target | reload futures, callbacks, finishReload | on: reload futures | on: callbacks per overlay | finishReload on / off |",
                  "|---|---|---|---|---|"] + comp
    notes = sorted({n for r in results for n in r.get("notes", [])})
    if notes:
        lines += ["", "## Notes", ""] + [f"- {n}" for n in notes]
    if audits:
        lines += ["", "## AT audit (cache on vs at_target_cache=false)", "",
                  "Full digest = every declared member's name and flags; access digest = the same without the members "
                  "Mixin names with counters ($ in the name) and synthetic members.", "",
                  "| target | on: targets / errors / digest / access | atoff: targets / errors / digest / access | full equal | access equal |",
                  "|---|---|---|---|---|"]
        for k, v in sorted(audits.items()):
            on, off = v.get("on", {}), v.get("atoff", {})
            eq = bool(on.get("digest")) and on.get("digest") == off.get("digest") and on.get("targets") == off.get("targets")
            aeq = bool(on.get("access_digest")) and on.get("access_digest") == off.get("access_digest")
            lines.append(f"| {k} | {on.get('targets')} / {on.get('load_errors')} / {str(on.get('digest'))[:12]} / "
                         f"{str(on.get('access_digest'))[:12]} | {off.get('targets')} / {off.get('load_errors')} / "
                         f"{str(off.get('digest'))[:12]} / {str(off.get('access_digest'))[:12]} | {'yes' if eq else 'NO'} | "
                         f"{'yes' if aeq else ('NO' if on.get('access_digest') else 'n/a')} |")
    with open(os.path.join(out_root, "summary.md"), "w") as fh:
        fh.write("\n".join(lines) + "\n")
    with open(os.path.join(out_root, "summary.json"), "w") as fh:
        json.dump({"results": results, "audits": audits}, fh, indent=1)
    print("\n".join(lines))


def server_inert(a):
    """Dedicated server with FastBoot in mods/: it must start, log no FastBoot hook/cache/fade line, and stop."""
    os.makedirs(a.out, exist_ok=True)
    shutil.rmtree(os.path.join(a.dir, "logs"), ignore_errors=True)
    with open(os.path.join(a.out, "stdout.txt"), "wb") as so:
        proc = subprocess.Popen(a.server_cmd.split(), cwd=a.dir, stdin=subprocess.PIPE, stdout=so, stderr=subprocess.STDOUT,
                                start_new_session=True)
    t0, ready = time.monotonic(), False
    while time.monotonic() - t0 < a.timeout and proc.poll() is None:
        if re.search(r"Done \([0-9.]+s\)!", read(os.path.join(a.dir, "logs", "latest.log"))):
            ready = True
            break
        time.sleep(1)
    time.sleep(5)
    try:
        proc.stdin.write(b"stop\n")
        proc.stdin.flush()
        proc.wait(60)
    except (OSError, subprocess.TimeoutExpired):
        kill_group(proc)
    text = read(os.path.join(a.dir, "logs", "latest.log"))
    shutil.copy2(os.path.join(a.dir, "logs", "latest.log"), os.path.join(a.out, "latest.log"))
    bad = [ln.strip()[:200] for ln in text.splitlines()
           if re.search(r"FastBoot \S+ (loaded|self-check)|access-transformer target cache|first startup load|"
                        r"hooks expected|LoadingOverlay", ln)]
    mix = [ln.strip()[:200] for ln in text.splitlines() if RX["mixin_error"].search(ln)]
    res = {"dir": a.dir, "ready": ready, "fastboot_lines": bad, "mixin_errors": mix,
           "fastboot_mentions": [ln.strip()[:200] for ln in text.splitlines() if "fastboot" in ln.lower()][:10],
           "pass": ready and not bad and not mix}
    with open(os.path.join(a.out, "result.json"), "w") as fh:
        json.dump(res, fh, indent=1)
    print(json.dumps(res), flush=True)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    r = sub.add_parser("run")
    r.add_argument("--games", required=True)
    r.add_argument("--root", required=True, help="setup_smoke.py --root (client jars for the pack format)")
    r.add_argument("--out", required=True)
    r.add_argument("--java", action="append", required=True, help="1.21=PATH and 26=PATH")
    r.add_argument("--jar", action="append", required=True, help="<loader>:<1.21|26.1|26.2>=PATH")
    r.add_argument("--fbval", action="append", required=True, help="<loader>:<1.21|26.1|26.2>=PATH")
    r.add_argument("--case", action="append", required=True)
    r.add_argument("--server-dir")
    r.add_argument("--server-cmd")
    r.add_argument("--wrap", default="vglrun -d egl")
    r.add_argument("--vk-wrap", default="")
    r.add_argument("--display", default=os.environ.get("DISPLAY", ":20"))
    r.add_argument("--timeout", type=int, default=480)
    c = sub.add_parser("check")
    c.add_argument("out")
    s = sub.add_parser("summary")
    s.add_argument("out")
    v = sub.add_parser("server")
    v.add_argument("--dir", required=True)
    v.add_argument("--cmd", required=True, dest="server_cmd")  # not "cmd": that is the subcommand's dest
    v.add_argument("--out", required=True)
    v.add_argument("--timeout", type=int, default=300)
    a = p.parse_args()
    if a.cmd == "run":
        a.games, a.out, a.root = map(os.path.abspath, (a.games, a.out, a.root))
        a.javas = dict(x.split("=", 1) for x in a.java)
        a.jars = dict(x.split("=", 1) for x in a.jar)
        a.fbval = dict(x.split("=", 1) for x in a.fbval)
        os.makedirs(a.out, exist_ok=True)
        results = [run_case(a, parse_case(spec)) for spec in a.case]
        print("GW-SMOKE-DONE", sum(x["pass"] for x in results), "/", len(results), flush=True)
    elif a.cmd == "check":
        for d in sorted(os.listdir(a.out)):
            if os.path.isfile(os.path.join(a.out, d, "meta.json")):
                res = evaluate(os.path.join(a.out, d))
                print(f"{'PASS' if res['pass'] else 'FAIL'} {d} " +
                      "; ".join(f"{x['name']}: {x['detail']}" for x in res["checks"] if not x["ok"]))
    elif a.cmd == "summary":
        summary(a.out)
    elif a.cmd == "server":
        server_inert(a)


if __name__ == "__main__":
    sys.exit(main())
