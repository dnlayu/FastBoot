#!/usr/bin/env python3
# This file is part of FastBoot.
#
# Licensed under the PolyForm Shield License 1.0.0
# (https://polyformproject.org/licenses/shield/1.0.0).
"""FastBoot prefetch upkeep watch (P2-PLAN §6, design §13 G9). Reads PUBLIC data only and reports which new upstream
builds would make prefetch switch itself off ("newer than FastBoot has checked"), so a FastBoot update can cover them.

Checks (each one a subcommand; `all` runs every one):
  jech        Modrinth API: every JustEnoughCharacters NeoForge build for 1.21.9+/26.x not in tiera/inputs.txt is
              downloaded (sha512-checked against Modrinth) and its WHOLE nested coremod jar compared with the
              tier-a.txt sets (R4 fix 1). Any difference -> finding.
  neoforge    maven.neoforged.net: every NeoForge release on a line the jars support (21.1 on path ML; 21.10, 21.11,
              26.1.2, 26.2.0, 26.3.0 on path CP) not yet scanned: its .module names the FML, ModLauncher, SJH,
              JarJarFileSystems, access-transformer, Mixin and ASM builds; each is hashed over the allow-list's audited
              entries. On CP lines the universal jar's nested coremods jar is hashed too (C18). A digest that is not in
              allow-list.txt / neoforge-builds.txt -> finding. A NeoForge line FastBoot has never seen -> finding.
  fabric      meta.fabricmc.net: every Fabric Loader 0.18+ build and the Mixin/ASM builds its launcher profile names,
              hashed over the audited entries. Not allow-listed -> finding.
  connector   Modrinth API (P3b): every Sinytra Connector build for NeoForge 1.21.1 not in mlpins/inputs.txt is
              downloaded (sha512-checked) and its two audited launch plugin classes compared with the audited
              variants in ml-pins.txt. Not pinned -> finding (prefetch is off with that build until a FastBoot update).
  pins        every pinned jar (tools/prefetch/jars-*.txt, test-deps-*.txt, tiera/inputs.txt, mlpins/inputs.txt) re-checked: its SHA-256
              pin, and Maven's own .sha1 (NOTES-P2b: FML 12.0.16's .sha1 had timed out) or Modrinth's hashes.
  fabric-src  Fabric Loader's audited SOURCE files (sources jars, comments/whitespace ignored) per allow-listed build
              vs audit/fabric-src-reviewed.txt (NOTES-P2a open issue: 0.18.5, 0.18.6, 0.19.x). Unreviewed -> finding
              with the diff against the nearest reviewed build.
  jdk         the newest JDK 21 and 25 GA tags (github.com/openjdk): the audited JDK members (design §7.10 package
              step, C14's URLClassPath code, the ML route ladder) vs audit/jdk-members.txt; the first Java 26/27 GA.
  srcdiff     (runbook) watch.py srcdiff <component> <old jar url> <new jar url>: the audited source diff.
  selftest    this script's digests equal the Java generators' (allow-list.txt, tier-a.txt) on pinned jars.

Output: findings as JSON (--out) and a Markdown summary (--summary). Each finding has a stable key; issues.py opens one
issue per key (deduplicated). Exit status 0 unless the script itself failed (findings are not failures here).
No secrets (only the workflow's built-in GITHUB_TOKEN, sent to api.github.com when set); only GET requests to public hosts. Python 3.9+ standard library only.
"""
import argparse
import difflib
import hashlib
import io
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import zipfile

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", ".."))
RES = os.path.join(ROOT, "fastboot2", "src", "main", "resources", "prefetch")
TOOLS = os.path.join(ROOT, "tools", "prefetch")
NEO = "https://maven.neoforged.net/releases"
FABRIC = "https://maven.fabricmc.net"
CENTRAL = "https://repo1.maven.org/maven2"
MODRINTH = "https://api.modrinth.com/v2"
JECH_PROJECT = "I7k4B65h"
JECH_JAR = "META-INF/jarjar/JustEnoughCharacters.coremod-neoforge.jar"
CONNECTOR_PROJECT = "u58R1TMW"
CONNECTOR_CLASSES = ("org/sinytra/connector/service/hacks/LenientRuntimeEnumExtender.class",
                     "org/sinytra/connector/service/ConnectorPreLaunchPlugin.class")
UA = "fastboot-prefetch-audit/1 (+weekly upkeep job)"
# NeoForge lines the release jars load on and prefetch runs on: path ML (21.1) and path CP. 21.3-21.5 and 21.8 load
# but prefetch is knowingly off there (NOTES-P2c §5); they are listed as KNOWN so they don't open "new line" issues.
ML_LINES = {"21.1"}
CP_LINES = {"21.10", "21.11", "26.1.2", "26.2.0", "26.3.0"}
KNOWN_LINES = ML_LINES | CP_LINES | {
    "20.2", "20.3", "20.4", "20.5", "20.6", "21.0", "21.2", "21.3", "21.4", "21.5", "21.6", "21.7", "21.8", "21.9",
    "26.1.0", "26.1.1"}


# ---------------------------------------------------------------- http + cache
class Net:
    def __init__(self, cache):
        self.cache = cache
        os.makedirs(cache, exist_ok=True)

    def get(self, url, tries=4, timeout=60):
        last = None
        for i in range(tries):
            try:
                headers = {"User-Agent": UA}
                token = os.environ.get("GITHUB_TOKEN")
                if token and url.startswith("https://api.github.com/"):
                    # the workflow's built-in token: GitHub's API rate limit per token, not per shared runner IP
                    headers["Authorization"] = "Bearer " + token
                req = urllib.request.Request(url, headers=headers)
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    return r.read()
            except urllib.error.HTTPError as e:
                if e.code == 404:
                    return None
                last = e
            except (urllib.error.URLError, TimeoutError, ConnectionError, OSError) as e:
                last = e
            time.sleep(3 * (i + 1))
        raise RuntimeError(f"GET {url} failed: {last}")

    def file(self, url, sha256=None):
        """Cached download; checks the SHA-256 pin when given. Returns the local path or None (404)."""
        name = hashlib.sha256(url.encode()).hexdigest()[:12] + "-" + os.path.basename(urllib.parse.urlparse(url).path)
        path = os.path.join(self.cache, name)
        if os.path.exists(path) and (sha256 is None or sha(path) == sha256):
            return path
        if sha256 is not None:  # the test harnesses' cache (tools/tests/run.sh) holds the same pinned jars
            tc = os.environ.get("FASTBOOT_TEST_CACHE", os.path.expanduser("~/.cache/fastboot-tests"))
            base = os.path.basename(urllib.parse.urlparse(url).path)
            for other in (os.path.join(tc, base), os.path.join(tc, "tiera", sha256[:12] + "-" + base)):
                if os.path.exists(other) and sha(other) == sha256:
                    return other
        data = self.get(url, timeout=120)
        if data is None:
            return None
        if sha256 is not None and hashlib.sha256(data).hexdigest() != sha256:
            raise RuntimeError(f"sha256 mismatch for {url}")
        with open(path + ".part", "wb") as f:
            f.write(data)
        os.replace(path + ".part", path)
        return path

    def json(self, url, cache_key=None):
        if cache_key:
            p = os.path.join(self.cache, "meta-" + re.sub(r"[^A-Za-z0-9._-]", "_", cache_key))
            if os.path.exists(p):
                with open(p) as f:
                    return json.load(f)
        raw = self.get(url)
        if raw is None:
            return None
        doc = json.loads(raw)
        if cache_key:
            with open(p, "w") as f:
                json.dump(doc, f)
        return doc


def sha(path, algo="sha256"):
    h = hashlib.new(algo)
    with open(path, "rb") as f:
        for b in iter(lambda: f.read(1 << 20), b""):
            h.update(b)
    return h.hexdigest()


# ---------------------------------------------------------------- the generators' digests, in Python
def allowlist_digest(jar_bytes_or_path, prefixes):
    """= tools/prefetch/allowlist/AllowList.digest: name LF sha256 LF over the audited .class entries, sorted."""
    z = zipfile.ZipFile(jar_bytes_or_path if not isinstance(jar_bytes_or_path, bytes) else io.BytesIO(jar_bytes_or_path))
    names = sorted(n for n in z.namelist() if n.endswith(".class") and any(n.startswith(p) for p in prefixes))
    h = hashlib.sha256()
    for n in names:
        h.update((n + "\n" + hashlib.sha256(z.read(n)).hexdigest() + "\n").encode("ascii"))
    return h.hexdigest()


def pinned_entries(jar_bytes, with_json):
    """= TierAGen.entries: every .class and META-INF/services/* (+ .json for NeoForge's coremods), name -> sha256."""
    z = zipfile.ZipFile(io.BytesIO(jar_bytes))
    out = {}
    for info in z.infolist():
        n = info.filename
        if n.endswith("/") or not (n.endswith(".class") or n.startswith("META-INF/services/") or with_json and n.endswith(".json")):
            continue
        out[n] = hashlib.sha256(z.read(n)).hexdigest()
    return out


def entries_digest(entries):
    h = hashlib.sha256()
    for k in sorted(entries):
        h.update((k + "\t" + entries[k] + "\n").encode("utf-8"))
    return h.hexdigest()


# ---------------------------------------------------------------- repository data
def read_allowlist():
    comps, builds = {}, {}
    with open(os.path.join(RES, "allow-list.txt")) as f:
        for line in f:
            if line.startswith("#") or not line.strip():
                continue
            p = line.rstrip("\n").split("\t")
            if p[0] == "component":
                comps[p[1]] = (p[2], p[3].split(","))
            elif p[0] == "build":
                builds.setdefault(p[1], {})[p[3]] = p[2]
    return comps, builds


def read_tier_a():
    """set id -> {entry: sha} per pin id."""
    sets = {}
    with open(os.path.join(RES, "tier-a.txt")) as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            if p[0] == "entry":
                sets.setdefault(p[1], {}).setdefault(p[2], {})[p[3]] = p[4]
    return sets


def read_nf_builds():
    out = {}
    with open(os.path.join(TOOLS, "tiera", "neoforge-builds.txt")) as f:
        for line in f:
            if line.startswith("#") or not line.strip():
                continue
            v, uni, dig = line.split()[:3]
            out[v] = (uni, dig)
    return out


def read_pins():
    pins = []
    for name in sorted(os.listdir(TOOLS)):
        if re.match(r"(jars|test-deps)-.*\.txt$", name):
            with open(os.path.join(TOOLS, name)) as f:
                for line in f:
                    if line.startswith("#") or not line.strip():
                        continue
                    url, s = line.split()[:2]
                    pins.append((url, s, name))
    for sub in ("tiera", "mlpins"):
        with open(os.path.join(TOOLS, sub, "inputs.txt")) as f:
            for line in f:
                if line.startswith("#") or not line.strip():
                    continue
                kind, url, s = line.rstrip("\n").split("\t")[:3]
                pins.append((url, s, sub + "/inputs.txt"))
    return pins


def read_ml_pins():
    """(sha256 -> label of every pinned Connector jar, class name -> audited class-digest prefixes) from ml-pins.txt."""
    jars, audited = {}, {}
    with open(os.path.join(RES, "ml-pins.txt")) as f:
        for line in f:
            p = line.rstrip("\n").split("\t")
            if p[0] == "jar" and p[1] == "connector":
                jars[p[2]] = p[3]
                for kv in p[4].split(","):
                    k, d = kv.split("=")
                    audited.setdefault(k, set()).add(d)
    return jars, audited


def vkey(v):
    return [int(x) if x.isdigit() else x for x in re.split(r"[.+-]", v)]


# ---------------------------------------------------------------- findings
class Report:
    def __init__(self):
        self.findings = []
        self.notes = []

    def finding(self, key, title, body):
        self.findings.append({"key": key, "title": title, "body": body})
        print(f"FINDING [{key}] {title}")

    def note(self, text):
        self.notes.append(text)
        print("note: " + text)


class Components:
    """Hashes a component jar over its audited entries and says whether the digest is allow-listed."""

    def __init__(self, net, rep):
        self.net, self.rep = net, rep
        self.comps, self.builds = read_allowlist()
        self.done = {}

    def check(self, comp, version, url, used_by):
        key = (comp, version)
        if key not in self.done:
            path = self.net.file(url)
            if path is None:
                self.done[key] = ("missing", None)
            else:
                d = allowlist_digest(path, self.comps[comp][1])
                self.done[key] = ("ok" if d in self.builds.get(comp, {}) else "new", d)
        state, digest = self.done[key]
        display = self.comps[comp][0]
        if state == "missing":
            self.rep.note(f"{display} {version} ({url}) not found on Maven (used by {used_by})")
        elif state == "new":
            self.rep.finding(f"component:{comp}:{version}",
                             f"{display} {version} differs from every build FastBoot has checked",
                             f"`{comp}` {version} (`{url}`), used by {used_by}, has audited-entry digest `{digest}`, which is "
                             f"not in `allow-list.txt`. Prefetch switches itself off there with the \"newer than the ones "
                             f"FastBoot has checked\" line until a FastBoot update. Runbook: docs/prefetch-audit-runbook.md "
                             f"(\"a new loader component build\").")
        return state


# ---------------------------------------------------------------- jech
def watch_jech(net, rep, args):
    sets = read_tier_a().get("jecharacters-coremod", {})
    known = {entries_digest(e)[:12]: e for e in sets.values()}
    if set(known) != set(sets):
        raise RuntimeError("tier-a.txt JustEnoughCharacters set names do not match their entries (generator drift)")
    have = {p[0] for p in read_pins() if p[2] == "tiera/inputs.txt"}
    versions = net.json(f"{MODRINTH}/project/{JECH_PROJECT}/version?loaders=%5B%22neoforge%22%5D")
    checked = 0
    for v in versions or []:
        gv = v.get("game_versions", [])
        if not any(re.match(r"^(1\.21\.(9|1[0-9])|2[6-9]\.)", g) for g in gv):
            continue
        for f in v.get("files", []):
            if not f.get("primary") and len(v["files"]) > 1:
                continue
            url = f["url"]
            if url in have:
                # pinned already: Modrinth's hash must still match the pinned download (re-check)
                continue
            data = net.get(url, timeout=300)
            if hashlib.sha512(data).hexdigest() != f["hashes"]["sha512"]:
                rep.finding(f"jech-hash:{f['hashes']['sha512'][:16]}", f"JustEnoughCharacters {v['version_number']}: download "
                            "does not match Modrinth's sha512", f"`{url}`")
                continue
            checked += 1
            z = zipfile.ZipFile(io.BytesIO(data))
            if JECH_JAR not in z.namelist():
                rep.finding(f"jech-layout:{v['id']}", f"JustEnoughCharacters {v['version_number']} has no nested coremod jar "
                            f"at the pinned path", f"`{url}` ({', '.join(gv)}): `{JECH_JAR}` is missing. Prefetch will refuse "
                            "only if the mod still registers a coremod; review the new layout (runbook: JEch).")
                continue
            ent = pinned_entries(z.read(JECH_JAR), False)
            set_id = entries_digest(ent)[:12]
            sha256 = hashlib.sha256(data).hexdigest()
            line = f"jech\t{url}\t{sha256}\t{v['version_number']} ({gv[0]}..{gv[-1]})"
            if set_id in known:
                rep.note(f"JustEnoughCharacters {v['version_number']} ({', '.join(gv)}): nested coremod jar = audited set "
                         f"{set_id} (prefetch stays on); record it with this inputs.txt line: {line}")
            else:
                closest = min(known.items(), key=lambda kv: len(set(kv[1].items()) ^ set(ent.items())))
                diff = sorted({k for k in set(ent) | set(closest[1]) if ent.get(k) != closest[1].get(k)})
                rep.finding(f"jech-set:{set_id}", f"JustEnoughCharacters {v['version_number']}: its coremod jar changed "
                            f"(new set {set_id})",
                            f"Build `{v['version_number']}` for {', '.join(gv)} (`{url}`, sha256 `{sha256}`) carries a nested "
                            f"coremod jar that matches none of the {len(known)} audited sets in `tier-a.txt`. Prefetch "
                            f"switches itself off with this build (\"this JustEnoughCharacters version is newer than the "
                            f"ones FastBoot has checked\").\n\nEntries that differ from the closest set `{closest[0]}`:\n"
                            + "\n".join(f"- `{k}`" for k in diff[:40]) + f"\n\ninputs.txt line:\n```\n{line}\n```\n"
                            "Runbook: docs/prefetch-audit-runbook.md (\"JustEnoughCharacters\").")
    rep.note(f"jech: {len(versions or [])} Modrinth NeoForge versions listed, {checked} new builds checked")


# ---------------------------------------------------------------- connector (P3b)
def watch_connector(net, rep, args):
    jars, audited = read_ml_pins()
    have = {p[0] for p in read_pins() if p[2] == "mlpins/inputs.txt"}
    q = "loaders=%5B%22neoforge%22%5D&game_versions=%5B%221.21.1%22%5D"
    versions = net.json(f"{MODRINTH}/project/{CONNECTOR_PROJECT}/version?{q}")
    checked = 0
    for v in versions or []:
        for f in v.get("files", []):
            if not f.get("primary") and len(v["files"]) > 1:
                continue
            url = f["url"]
            if url in have:
                continue  # pinned; `pins` re-verifies the download
            data = net.get(url, timeout=300)
            if data is None or hashlib.sha512(data).hexdigest() != f["hashes"]["sha512"]:
                rep.finding(f"connector-hash:{f['hashes']['sha512'][:16]}", f"Sinytra Connector {v['version_number']}: download "
                            "does not match Modrinth's sha512", f"`{url}`")
                continue
            checked += 1
            sha256 = hashlib.sha256(data).hexdigest()
            if sha256 in jars:
                rep.note(f"Connector {v['version_number']}: same jar as pinned {jars[sha256]}")
                continue
            z = zipfile.ZipFile(io.BytesIO(data))
            same = []
            for c in CONNECTOR_CLASSES:
                k = c.rsplit("/", 1)[1][:-6]
                d = hashlib.sha256(z.read(c)).hexdigest()[:12] if c in z.namelist() else None
                same.append(f"`{k}` " + ("missing" if d is None else (f"= audited {d}" if d in audited.get(k, set())
                                                                         else f"{d}: NEW CODE, review it")))
            line = f"connector\t{url}\t{sha256}\t{v['version_number']}"
            rep.finding(f"connector:{sha256[:16]}", f"Sinytra Connector {v['version_number']} for NeoForge 1.21.1 is not pinned",
                        f"Build `{v['version_number']}` (`{url}`, sha256 `{sha256}`) is not in `ml-pins.txt`. Prefetch switches "
                        "itself off with it (\"this Sinytra Connector build is newer than the ones FastBoot has checked\").\n\n"
                        "Its launch plugin classes: " + "; ".join(same) + ".\n\nIf both are audited variants, add this line to "
                        f"`tools/prefetch/mlpins/inputs.txt` and run `tools/prefetch/mlpins/gen.sh`:\n```\n{line}\n```\n"
                        "Otherwise review the new code first. Runbook: "
                        "docs/prefetch-audit-runbook.md (\"Sinytra Connector\").")
    rep.note(f"connector: {len(versions or [])} Modrinth NeoForge 1.21.1 versions listed, {checked} new builds checked")


# ---------------------------------------------------------------- neoforge
def nf_line(v):
    p = v.split(".")
    return ".".join(p[:2]) if p[0] in ("20", "21") else ".".join(p[:3])


def watch_neoforge(net, rep, args):
    meta = net.get(f"{NEO}/net/neoforged/neoforge/maven-metadata.xml")
    versions = re.findall(r"<version>([^<]+)</version>", meta.decode())
    releases = [v for v in versions if re.match(r"^\d+\.\d+(\.\d+)*$", v)]
    scanned = read_nf_builds()
    nf_digests = {d for _, d in scanned.values()}
    comps = Components(net, rep)
    lines = {}
    for v in releases:
        lines.setdefault(nf_line(v), []).append(v)
    for line in sorted(set(lines) - KNOWN_LINES, key=vkey):
        rep.finding(f"neoforge-line:{line}", f"New NeoForge line {line} (FastBoot has never checked it)",
                    f"NeoForge {line} has {len(lines[line])} release(s) on Maven ({lines[line][0]} .. {lines[line][-1]}). "
                    "The release jars don't declare it, so FastBoot doesn't load there yet; a new jar/node needs the full "
                    "port + audit (runbook: \"a new NeoForge line\").")
    todo = [v for v in releases if nf_line(v) in ML_LINES | CP_LINES and v not in scanned]
    if args.limit:
        todo = todo[-args.limit:]
    for v in todo:
        mod = net.json(f"{NEO}/net/neoforged/neoforge/{v}/neoforge-{v}.module", cache_key=f"neoforge-{v}.module")
        if mod is None:
            rep.note(f"NeoForge {v}: no .module on Maven")
            continue
        deps = {}
        for var in mod.get("variants", []):
            if var.get("name") in ("modDevRuntimeElements", "modDevApiElements"):
                for d in var.get("dependencies", []):
                    ver = (d.get("version") or {}).get("requires") or (d.get("version") or {}).get("strictly")
                    deps[d["group"] + ":" + d["module"]] = ver
        line = nf_line(v)
        ml = line in ML_LINES
        who = f"NeoForge {v}"
        fml = deps.get("net.neoforged.fancymodloader:loader")
        if fml:
            comps.check("fml-ml" if ml else "fml-loader", fml,
                        f"{NEO}/net/neoforged/fancymodloader/loader/{fml}/loader-{fml}.jar", who)
        at = deps.get("net.neoforged:accesstransformers")
        if at:
            if ml:
                comps.check("at-engine-ml", at, f"{NEO}/net/neoforged/accesstransformers/{at}/accesstransformers-{at}.jar", who)
                comps.check("at-modlauncher", at,
                            f"{NEO}/net/neoforged/accesstransformers/at-modlauncher/{at}/at-modlauncher-{at}.jar", who)
            else:
                comps.check("accesstransformers", at, f"{NEO}/net/neoforged/accesstransformers/{at}/accesstransformers-{at}.jar", who)
                comps.check("at-parser", at, f"{NEO}/net/neoforged/accesstransformers/at-parser/{at}/at-parser-{at}.jar", who)
        for dep, comp, url in (("cpw.mods:modlauncher", "modlauncher", "{n}/cpw/mods/modlauncher/{v}/modlauncher-{v}.jar"),
                               ("cpw.mods:securejarhandler", "securejarhandler",
                                "{n}/cpw/mods/securejarhandler/{v}/securejarhandler-{v}.jar"),
                               ("net.neoforged:JarJarFileSystems", "jarjar-fs",
                                "{n}/net/neoforged/JarJarFileSystems/{v}/JarJarFileSystems-{v}.jar")):
            if ml and deps.get(dep):
                comps.check(comp, deps[dep], url.format(n=NEO, v=deps[dep]), who)
        mx = deps.get("net.fabricmc:sponge-mixin")
        if mx:
            murl = f"{FABRIC}/net/fabricmc/sponge-mixin/{mx}/sponge-mixin-{mx}.jar"
            comps.check("mixin", mx.split("+")[0], murl, who)
            if ml:
                comps.check("mixin-ml", mx.split("+")[0], murl, who)
        asm = deps.get("org.ow2.asm:asm")
        if asm:
            comps.check("asm", asm, f"{CENTRAL}/org/ow2/asm/asm/{asm}/asm-{asm}.jar", who)
            if ml:
                comps.check("asm-tree", asm, f"{CENTRAL}/org/ow2/asm/asm-tree/{asm}/asm-tree-{asm}.jar", who)
        if not ml:
            uni = net.file(f"{NEO}/net/neoforged/neoforge/{v}/neoforge-{v}-universal.jar")
            if uni is None:
                rep.note(f"NeoForge {v}: no universal jar")
                continue
            z = zipfile.ZipFile(uni)
            nested = [n for n in z.namelist() if n.startswith("META-INF/jarjar/") and "coremods" in n and n.endswith(".jar")]
            if not nested:
                rep.finding(f"neoforge-coremods-layout:{v}", f"NeoForge {v}: no nested coremods jar", f"Review the layout of {v}.")
                continue
            d = entries_digest(pinned_entries(z.read(nested[0]), True))
            row = f"{v}\t{sha(uni)}\t{d}"
            if d in nf_digests:
                rep.note(f"NeoForge {v}: coremods jar = an audited set (prefetch stays on); neoforge-builds.txt row: {row}")
            else:
                rep.finding(f"neoforge-coremods:{d[:12]}", f"NeoForge {v}: its coremods jar is new (set {d[:12]})",
                            f"NeoForge {v}'s nested coremods jar (`{nested[0]}`) matches none of the audited sets in "
                            f"`tier-a.txt`. Prefetch switches itself off on it (\"this NeoForge build is newer than the ones "
                            f"FastBoot has checked\") until a FastBoot update.\n\nneoforge-builds.txt row:\n```\n{row}\n```\n"
                            "Runbook: docs/prefetch-audit-runbook.md (\"a new NeoForge coremods jar\").")
    rep.note(f"neoforge: {len(releases)} releases on Maven, {len(todo)} not yet scanned on the supported lines checked")


# ---------------------------------------------------------------- fabric
def watch_fabric(net, rep, args):
    comps = Components(net, rep)
    loaders = net.json("https://meta.fabricmc.net/v2/versions/loader") or []
    vs = [x["version"] for x in loaders if re.match(r"^\d+\.\d+\.\d+$", x["version"]) and vkey(x["version"]) >= vkey("0.18.0")]
    for v in sorted(vs, key=vkey):
        who = f"Fabric Loader {v}"
        comps.check("fabric-loader", v, f"{FABRIC}/net/fabricmc/fabric-loader/{v}/fabric-loader-{v}.jar", who)
        prof = net.json(f"https://meta.fabricmc.net/v2/versions/loader/1.21.1/{v}/profile/json", cache_key=f"fabric-profile-{v}")
        for lib in (prof or {}).get("libraries", []):
            g, a, ver = lib["name"].split(":")[:3]
            if (g, a) == ("net.fabricmc", "sponge-mixin"):
                comps.check("mixin", ver.split("+")[0], f"{FABRIC}/net/fabricmc/sponge-mixin/{ver}/sponge-mixin-{ver}.jar", who)
            elif (g, a) == ("org.ow2.asm", "asm"):
                comps.check("asm", ver, f"{CENTRAL}/org/ow2/asm/asm/{ver}/asm-{ver}.jar", who)
    rep.note(f"fabric: {len(vs)} Fabric Loader builds 0.18+ checked with their Mixin/ASM builds")


# ---------------------------------------------------------------- pins
def watch_pins(net, rep, args):
    n = 0
    for url, pin, src in read_pins():
        try:
            path = net.file(url, pin)
        except RuntimeError as e:
            rep.finding(f"pin:{pin[:16]}", f"Pinned jar no longer matches its SHA-256 ({os.path.basename(url)})",
                        f"`{url}` from `{src}`: {e}. Somebody changed a published file; do not re-pin without review.")
            continue
        if path is None:
            rep.finding(f"pin-gone:{pin[:16]}", f"Pinned jar is gone from its host ({os.path.basename(url)})", f"`{url}` ({src})")
            continue
        if "cdn.modrinth.com" in url:
            n += 1
            continue  # checked against Modrinth's sha512 by `jech` when first pinned; Modrinth has no .sha1 files
        remote = net.get(url + ".sha1")
        if remote is None:
            rep.note(f"{url}: no .sha1 on the host")
            continue
        want = remote.decode().split()[0].strip().lower()
        if want != sha(path, "sha1"):
            rep.finding(f"pin-sha1:{pin[:16]}", f"Maven's .sha1 disagrees with the pinned jar ({os.path.basename(url)})",
                        f"`{url}` ({src}): Maven says sha1 `{want}`, the pinned download has `{sha(path, 'sha1')}`.")
        n += 1
    rep.note(f"pins: {n} pinned jars re-verified (SHA-256 pin + host checksum)")


# ---------------------------------------------------------------- fabric-src
def norm_java(text):
    text = re.sub(r"/\*.*?\*/", "", text, flags=re.S)
    text = re.sub(r"//[^\n]*", "", text)
    text = re.sub(r"^\s*import [^;]+;\s*$", "", text, flags=re.M)
    lines = [re.sub(r"\s+", " ", l).strip() for l in text.splitlines()]
    return [l for l in lines if l]


def audited_sources(net, version, prefixes, url=None):
    url = url or f"{FABRIC}/net/fabricmc/fabric-loader/{version}/fabric-loader-{version}-sources.jar"
    path = net.file(url)
    if path is None:
        return None
    z = zipfile.ZipFile(path)
    out = {}
    for n in sorted(z.namelist()):
        if n.endswith(".java") and any(n.startswith(p) or n[:-5] == p for p in prefixes):
            out[n] = norm_java(z.read(n).decode("utf-8", "replace"))
    return out


def src_digest(files):
    h = hashlib.sha256()
    for n in sorted(files):
        h.update((n + "\n" + "\n".join(files[n]) + "\n").encode())
    return h.hexdigest()


def watch_fabric_src(net, rep, args):
    comps, builds = read_allowlist()
    prefixes = comps["fabric-loader"][1]
    reviewed = {}
    path = os.path.join(TOOLS, "audit", "fabric-src-reviewed.txt")
    with open(path) as f:
        for line in f:
            if line.startswith("#") or not line.strip():
                continue
            v, d = line.split("\t")[:2]
            reviewed[v] = d
    versions = sorted({l for labels in builds["fabric-loader"].values() for l in labels.split(",")}, key=vkey)
    srcs = {}
    for v in versions:
        s = audited_sources(net, v, prefixes)
        if s is None:
            rep.note(f"Fabric Loader {v}: no sources jar")
            continue
        srcs[v] = s
        d = src_digest(s)
        if args.print_digests:
            print(f"{v}\t{d}")
        if reviewed.get(v) == d:
            continue
        base = max((r for r in reviewed if vkey(r) < vkey(v) and r in srcs), key=vkey, default=None)
        body = [f"Fabric Loader {v}'s audited source files (comments, imports and whitespace ignored) have digest `{d}`, "
                f"which is not in `tools/prefetch/audit/fabric-src-reviewed.txt`" +
                (f" (recorded: `{reviewed[v]}`)" if v in reviewed else "") + "."]
        if base:
            changed = sorted(n for n in set(s) | set(srcs[base]) if s.get(n) != srcs[base].get(n))
            body.append(f"\nChanged files against the reviewed {base}: {len(changed)}\n")
            for n in changed[:12]:
                dl = list(difflib.unified_diff(srcs[base].get(n, []), s.get(n, []), base, v, lineterm="", n=1))
                body.append(f"`{n}`\n```diff\n" + "\n".join(dl[:60]) + ("\n…" if len(dl) > 60 else "") + "\n```")
        body.append("\nRunbook: docs/prefetch-audit-runbook.md (\"Fabric Loader source review\").")
        rep.finding(f"fabric-src:{v}:{d[:12]}", f"Fabric Loader {v}: audited sources need a review", "\n".join(body))
    rep.note(f"fabric-src: {len(srcs)} allow-listed Fabric Loader builds' audited sources compared with the review record")


def srcdiff(net, component, old_jar_url, new_jar_url):
    """Runbook helper: unified diff of a component's audited SOURCE files between two builds (Maven -sources.jar next
    to each jar URL; comments, imports and whitespace ignored)."""
    comps, _ = read_allowlist()
    prefixes = comps[component][1]
    a = audited_sources(net, None, prefixes, old_jar_url.replace(".jar", "-sources.jar"))
    b = audited_sources(net, None, prefixes, new_jar_url.replace(".jar", "-sources.jar"))
    if a is None or b is None:
        raise RuntimeError("no sources jar on Maven for one of the builds: diff the class files instead (javap -c -p)")
    changed = sorted(n for n in set(a) | set(b) if a.get(n) != b.get(n))
    for n in changed:
        print("\n".join(difflib.unified_diff(a.get(n, []), b.get(n, []), "old/" + n, "new/" + n, lineterm="", n=2)))
    print(f"srcdiff {component}: {len(changed)} audited source file(s) differ ({len(a)} vs {len(b)} files)")


# ---------------------------------------------------------------- jdk
def strip_comments(src):
    src = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    return re.sub(r"//[^\n]*", "", src)


def member_hash(src, sig):
    """= the design's jdk/jmeth.py: the brace-matched member after the signature (LINE: = the matching line), comments and
    whitespace ignored; MISSING when the signature isn't there."""
    if sig.startswith("LINE:"):
        m = re.search(r"^.*" + sig[5:] + r".*$", src, flags=re.M)
        body = m.group(0) if m else None
    else:
        m = re.search(sig, src)
        body = None
        if m:
            i = src.find("{", m.start())
            depth = 0
            for j in range(i, len(src)):
                if src[j] == "{":
                    depth += 1
                elif src[j] == "}":
                    depth -= 1
                    if depth == 0:
                        body = src[m.start():j + 1]
                        break
    if body is None:
        return "MISSING"
    return hashlib.sha256(re.sub(r"\s+", " ", strip_comments(body)).strip().encode()).hexdigest()[:16]


def latest_ga(net, repo, feature):
    tags = []
    for page in (1, 2, 3):
        doc = net.json(f"https://api.github.com/repos/openjdk/{repo}/tags?per_page=100&page={page}")
        if not doc:
            break
        tags += [t["name"] for t in doc]
    ga = [t for t in tags if re.fullmatch(rf"jdk-{feature}(\.\d+)*-ga", t)]
    return max(ga, key=lambda t: [int(x) for x in re.findall(r"\d+", t)]) if ga else None


def jdk_members(net, repo, tag, spec):
    rows = {}
    for path, sigs in spec.items():
        if path.startswith("_"):
            continue
        raw = net.get(f"https://raw.githubusercontent.com/openjdk/{repo}/{tag}/{path}")
        src = raw.decode("utf-8", "replace") if raw else ""
        for sig in sigs:
            rows[(path, sig)] = member_hash(src, sig) if src else "MISSING"
    return rows


def watch_jdk(net, rep, args):
    with open(os.path.join(TOOLS, "audit", "jdk-spec.json")) as f:
        spec = json.load(f)
    base_path = os.path.join(TOOLS, "audit", "jdk-members.txt")
    base = {}
    if os.path.exists(base_path):
        with open(base_path) as f:
            for line in f:
                if line.startswith("#") or not line.strip():
                    continue
                feat, tag, path, sig, h = line.rstrip("\n").split("\t")
                base.setdefault(feat, {"tag": tag, "rows": {}})["rows"][(path, sig)] = h
    out = []
    for feat, repo in (("21", "jdk21u"), ("25", "jdk25u")):
        tag = latest_ga(net, repo, feat)
        if tag is None:
            rep.note(f"JDK {feat}: no GA tag found on GitHub")
            continue
        b = base.get(feat)
        if b and b["tag"] == tag and not args.write_jdk_baseline:
            for (path, sig), h in b["rows"].items():
                out.append(f"{feat}\t{tag}\t{path}\t{sig}\t{h}")
            rep.note(f"JDK {feat}: newest GA {tag} = the audited baseline")
            continue
        rows = jdk_members(net, repo, tag, spec)
        for (path, sig), h in sorted(rows.items()):
            out.append(f"{feat}\t{tag}\t{path}\t{sig}\t{h}")
        if b:
            changed = [(p, s, b["rows"].get((p, s)), h) for (p, s), h in sorted(rows.items()) if b["rows"].get((p, s)) != h]
            if changed:
                rep.finding(f"jdk:{tag}", f"JDK {tag}: {len(changed)} audited JDK member(s) changed since {b['tag']}",
                            f"The newest JDK {feat} GA ({tag}) changed code FastBoot's prefetch relies on (design §7.10 package "
                            "step, C14, the NeoForge 1.21.1 route ladder):\n" + "\n".join(
                                f"- `{os.path.basename(p)}` `{s}`: {old} -> {new}" for p, s, old, new in changed)
                            + "\n\nReview the diff on GitHub (openjdk/" + repo + f" {b['tag']}...{tag}); if harmless, refresh "
                            "the baseline (runbook: \"a new JDK update\").")
            else:
                rep.note(f"JDK {tag}: every audited member identical to {b['tag']}; refresh jdk-members.txt with --write-jdk-baseline")
    for feat, repo in (("26", "jdk26u"), ("27", "jdk27u")):
        tag = latest_ga(net, repo, feat)
        if tag:
            rep.finding(f"jdk-new-feature:{feat}", f"Java {feat} is out: the J{feat} audit is due",
                        f"`{tag}` exists. Prefetch is off on Java {feat} (it allows 21-25), so nothing breaks; the planned Java "
                        f"{feat} audit (design §14 J26) decides whether to allow it.")
    if args.write_jdk_baseline:
        with open(base_path, "w") as f:
            f.write("# Audited JDK members per newest GA (tools/prefetch/audit/watch.py jdk --write-jdk-baseline).\n"
                    "# feature TAB tag TAB source path TAB member signature TAB hash (comments/whitespace ignored)\n")
            f.write("\n".join(out) + "\n")
        print(f"wrote {base_path}")


# ---------------------------------------------------------------- selftest
def selftest(net, rep, args):
    comps, builds = read_allowlist()
    n = 0
    for url, pin, src in read_pins():
        base = os.path.basename(url)
        for cid, pat in (("fabric-loader", r"fabric-loader-([0-9.]+)\.jar"), ("asm", r"asm-([0-9.]+)\.jar"),
                         ("fml-loader", r"loader-(1[0-9][0-9.]*)\.jar"), ("modlauncher", r"modlauncher-([0-9.]+)\.jar")):
            m = re.fullmatch(pat, base)
            if m and src.startswith("jars-"):
                d = allowlist_digest(net.file(url, pin), comps[cid][1])
                if builds[cid].get(d) is None or m.group(1) not in builds[cid][d].split(","):
                    raise RuntimeError(f"selftest: {base}: Python digest {d} is not the allow-list's {cid} {m.group(1)}")
                n += 1
    sets = read_tier_a()
    for pid, ss in sets.items():
        for sid, ent in ss.items():
            if entries_digest(ent)[:12] != sid:
                raise RuntimeError(f"selftest: tier-a {pid} set {sid}: entries digest {entries_digest(ent)[:12]}")
    nf = [p for p in read_pins() if p[2] == "tiera/inputs.txt" and p[0].startswith(NEO + "/net/neoforged/neoforge/")][:1]
    for url, pin, _ in nf:
        z = zipfile.ZipFile(net.file(url, pin))
        nested = [x for x in z.namelist() if x.startswith("META-INF/jarjar/") and "coremods" in x and x.endswith(".jar")][0]
        d = entries_digest(pinned_entries(z.read(nested), True))
        if d not in {dd for _, dd in read_nf_builds().values()}:
            raise RuntimeError(f"selftest: {url}: coremods digest {d} not in neoforge-builds.txt")
    jars, _ = read_ml_pins()
    want = {p[1] for p in read_pins() if p[2] == "mlpins/inputs.txt"}
    if want != set(jars):
        raise RuntimeError("selftest: ml-pins.txt jar pins differ from mlpins/inputs.txt (run mlpins/gen.sh)")
    print(f"selftest: {n} component jars, every tier-a set and {len(jars)} Connector pins: Python = the Java generators'")


def main():
    if len(sys.argv) == 5 and sys.argv[1] == "srcdiff":
        cache = os.environ.get("FASTBOOT_AUDIT_CACHE", os.path.expanduser("~/.cache/fastboot-audit"))
        srcdiff(Net(cache), sys.argv[2], sys.argv[3], sys.argv[4])
        return
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("checks", nargs="+", choices=["jech", "connector", "neoforge", "fabric", "pins", "fabric-src", "jdk",
                                                  "selftest", "all"])
    ap.add_argument("--cache", default=os.environ.get("FASTBOOT_AUDIT_CACHE", os.path.expanduser("~/.cache/fastboot-audit")))
    ap.add_argument("--out", help="findings JSON")
    ap.add_argument("--summary", help="Markdown summary (appended)")
    ap.add_argument("--limit", type=int, default=0, help="neoforge: only the newest N unscanned releases")
    ap.add_argument("--print-digests", action="store_true", help="fabric-src: print version TAB digest")
    ap.add_argument("--write-jdk-baseline", action="store_true", help="jdk: (re)write jdk-members.txt for the newest GA tags")
    args = ap.parse_args()
    net, rep = Net(args.cache), Report()
    checks = ["selftest", "pins", "jech", "connector", "neoforge", "fabric", "fabric-src", "jdk"] if "all" in args.checks else args.checks
    failed = []
    for c in checks:
        print(f"== {c}")
        try:
            {"jech": watch_jech, "connector": watch_connector, "neoforge": watch_neoforge, "fabric": watch_fabric, "pins": watch_pins,
             "fabric-src": watch_fabric_src, "jdk": watch_jdk, "selftest": selftest}[c](net, rep, args)
        except Exception as e:  # one failing source must not hide the others
            failed.append(f"{c}: {e}")
            print(f"ERROR in {c}: {e}", file=sys.stderr)
    if args.out:
        with open(args.out, "w") as f:
            json.dump({"findings": rep.findings, "notes": rep.notes, "failed": failed}, f, indent=1)
    if args.summary:
        with open(args.summary, "a") as f:
            f.write(f"## Prefetch audit ({', '.join(checks)})\n\n")
            f.write(f"**{len(rep.findings)} finding(s)**" + (f", **{len(failed)} check(s) failed to run**" if failed else "") + "\n\n")
            for x in rep.findings:
                f.write(f"- `{x['key']}`: {x['title']}\n")
            for x in failed:
                f.write(f"- check failed: {x}\n")
            if rep.notes:
                f.write("\n<details><summary>notes</summary>\n\n" + "\n".join("- " + n for n in rep.notes) + "\n\n</details>\n")
    if failed:
        sys.exit(2)


if __name__ == "__main__":
    main()
