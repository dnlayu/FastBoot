#!/usr/bin/env python3
"""Compare light-probe outputs of two arms: CLEAN / UNCLEAN / INCOMPLETE with a readable diff.

    compare_probe.py --a r1-nojar.json r2-nojar.json --b r1-fastboot.json r2-fastboot.json \
                     [--allow tools/probe/allowlist.json] [--examples 8] [--json verdict.json]

Arm A is the reference (no FastBoot), arm B the candidate. Stdlib only (run with -I).

* Every section of a probe file is a flat map (key -> string) or an ordered list.
* Keys whose value differs between the runs of arm A are reference noise and are ignored
  (listed in the report). With one run per arm nothing can be learnt this way, which is
  what the allow-list is for.
* Each run of arm B is compared with the consensus of arm A, key by key: `changed`,
  `missing` (in A, not in B) and `extra` (in B, not in A). Ordered lists (resource packs)
  are compared as sequences after dropping allow-listed items.
* Allow-list (JSON list): {"section": regex, "key": regex} or {"section": regex,
  "value": regex} for list items; "why" says what the noise is. Allowed differences
  are counted and listed, never hidden.
* The title screenshot is informational (panorama angle and the footer mod count differ
  by design): its size and mean luma are reported; it only fails a run when it is
  missing or black (mean luma < 8 of 255).

Verdict per B run: INCOMPLETE if any probe file has status != ok, a section error, a
different loader or Minecraft version, or no screenshot; else UNCLEAN if any difference
is not allowed or noise; else CLEAN. The overall verdict is the worst one.
"""
import argparse
import difflib
import json
import os
import re
import struct
import sys
import zlib

DEFAULT_ALLOW = os.path.join(os.path.dirname(os.path.abspath(__file__)), "allowlist.json")
BLACK_LUMA = 8.0


def load(path):
    with open(path, encoding="utf-8") as fh:
        data = json.load(fh)
    if not str(data.get("format", "")).startswith("fbprobe/"):
        raise SystemExit(f"{path}: not a light-probe file (format {data.get('format')!r})")
    data["_path"] = path
    return data


def load_allow(path):
    if not path:
        return []
    with open(path, encoding="utf-8") as fh:
        rules = json.load(fh)
    for r in rules:
        r["_section"] = re.compile(r["section"])
        r["_key"] = re.compile(r["key"]) if "key" in r else None
        r["_value"] = re.compile(r["value"]) if "value" in r else None
    return rules


def allowed_key(rules, section, key):
    for r in rules:
        if r["_key"] is not None and r["_section"].search(section) and r["_key"].search(key):
            return r
    return None


def allowed_item(rules, section, item):
    for r in rules:
        if r["_value"] is not None and r["_section"].search(section) and r["_value"].search(item):
            return r
    return None


# ---- PNG (stdlib decoder; enough for Minecraft's 8-bit RGB/RGBA screenshots) ----------

def png_luma(path):
    """(width, height, mean luma 0-255) of an 8-bit RGB/RGBA PNG, sampled on every 4th pixel."""
    with open(path, "rb") as fh:
        data = fh.read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("not a PNG")
    pos, idat, width = 8, [], None
    while pos < len(data):
        length, kind = struct.unpack(">I4s", data[pos:pos + 8])
        body = data[pos + 8:pos + 8 + length]
        if kind == b"IHDR":
            width, height, depth, ctype, _, _, interlace = struct.unpack(">IIBBBBB", body)
            if depth != 8 or ctype not in (2, 6) or interlace:
                raise ValueError(f"unsupported PNG (depth {depth}, color type {ctype}, interlace {interlace})")
            bpp = 3 if ctype == 2 else 4
        elif kind == b"IDAT":
            idat.append(body)
        pos += 12 + length
    raw = zlib.decompress(b"".join(idat))
    stride = width * bpp
    prev = bytearray(stride)
    total, count, i = 0, 0, 0
    for y in range(height):
        f = raw[i]
        line = bytearray(raw[i + 1:i + 1 + stride])
        i += 1 + stride
        if f == 1:
            for x in range(bpp, stride):
                line[x] = (line[x] + line[x - bpp]) & 0xFF
        elif f == 2:
            for x in range(stride):
                line[x] = (line[x] + prev[x]) & 0xFF
        elif f == 3:
            for x in range(stride):
                left = line[x - bpp] if x >= bpp else 0
                line[x] = (line[x] + ((left + prev[x]) >> 1)) & 0xFF
        elif f == 4:
            for x in range(stride):
                a = line[x - bpp] if x >= bpp else 0
                b = prev[x]
                c = prev[x - bpp] if x >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pred = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
                line[x] = (line[x] + pred) & 0xFF
        elif f != 0:
            raise ValueError(f"bad PNG filter {f}")
        if y % 4 == 0:
            for x in range(0, stride, 4 * bpp):
                total += (299 * line[x] + 587 * line[x + 1] + 114 * line[x + 2]) // 1000
                count += 1
        prev = line
    return width, height, round(total / max(count, 1), 1)


def screenshot_info(probe):
    name = (probe.get("screenshot") or {}).get("file")
    if not name:
        return None
    path = os.path.join(os.path.dirname(os.path.abspath(probe["_path"])), name)
    if not os.path.exists(path):
        return {"file": name, "error": "file not found next to the probe file"}
    try:
        w, h, luma = png_luma(path)
        return {"file": name, "size": f"{w}x{h}", "luma": luma}
    except (ValueError, zlib.error, struct.error) as e:
        return {"file": name, "error": str(e)}


# ---- comparison ----------------------------------------------------------------------------

def problems(probe):
    out = []
    if probe.get("status") != "ok":
        out.append(f"status {probe.get('status')!r}")
    for section, err in sorted((probe.get("errors") or {}).items()):
        out.append(f"section {section} failed: {err}")
    return out


def consensus(runs):
    """{section: {key: value}} agreed by every run, {section: {key: [values]}} noise, lists."""
    maps, noise, lists = {}, {}, {}
    sections = set().union(*(r.get("sections", {}).keys() for r in runs))
    for s in sorted(sections):
        vals = [r.get("sections", {}).get(s) for r in runs]
        if any(isinstance(v, list) for v in vals):
            lists[s] = vals
            continue
        keys = set().union(*((v or {}).keys() for v in vals))
        for k in keys:
            got = [(v or {}).get(k) for v in vals]
            if len(set(got)) == 1:
                maps.setdefault(s, {})[k] = got[0]
            else:
                noise.setdefault(s, {})[k] = got
    return maps, noise, lists


def detail_section(summary, key):
    """The detail section a summary entry is derived from (its size and hash), or None."""
    if summary == "registries":
        return "registry/" + key
    if summary == "atlases":
        return "atlas/" + key
    if summary == "models":
        return "block_models" if key == "block_models" else "model_map/" + key
    return None


def compare_run(ref, ref_noise, ref_lists, cand, rules):
    diffs = {"changed": [], "missing": [], "extra": [], "list": []}
    allowed = []
    cand_sections = cand.get("sections", {})
    sections = sorted(set(ref) | {k for k, v in cand_sections.items() if isinstance(v, dict)},
                      key=lambda x: (x in ("registries", "atlases", "models"), x))   # details first
    for s in sections:
        a = ref.get(s, {})
        b = cand_sections.get(s)
        if b is not None and not isinstance(b, dict):
            diffs["changed"].append((s, "<section type>", "map", type(b).__name__))
            continue
        b = b or {}
        for k in sorted(set(a) | set(b)):
            if k in ref_noise.get(s, {}):
                continue
            va, vb = a.get(k), b.get(k)
            if va == vb:
                continue
            kind = "missing" if vb is None else "extra" if va is None else "changed"
            rule = allowed_key(rules, s, k)
            detail = detail_section(s, k)
            if (rule is None and kind == "changed" and detail and detail in ref and detail in cand_sections
                    and not any(d[0] == detail for v in diffs.values() for d in v)):
                # Derived summary (size + hash of the detail section): its detail section differs only in
                # allowed or noisy keys, which are reported there.
                allowed.append((s, k, va, vb, f"summary of {detail}, which differs only in allowed/noise keys"))
                continue
            if rule:
                allowed.append((s, k, va, vb, rule.get("why", "")))
            else:
                diffs[kind].append((s, k, va, vb))
    for s, ref_vals in sorted(ref_lists.items()):
        b = cand_sections.get(s)
        if len({json.dumps(v) for v in ref_vals}) != 1:
            diffs["list"].append((s, "reference runs disagree", ref_vals, b))
            continue
        a = ref_vals[0] or []
        b = b or []
        fa = [x for x in a if not allowed_item(rules, s, x)]
        fb = [x for x in b if not allowed_item(rules, s, x)]
        for x in [x for x in a if allowed_item(rules, s, x)] + [x for x in b if allowed_item(rules, s, x)]:
            if (x in a) != (x in b):
                allowed.append((s, x, x if x in a else None, x if x in b else None,
                                allowed_item(rules, s, x).get("why", "")))
        if fa != fb:
            delta = [d for d in difflib.unified_diff(fa, fb, "A", "B", lineterm="", n=1)][2:]
            diffs["list"].append((s, "order/content", fa, delta))
    return diffs, allowed


def short(v, width=110):
    s = json.dumps(v) if not isinstance(v, str) else v
    return s if len(s) <= width else s[:width - 3] + "..."


def main(argv=None):
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--a", nargs="+", required=True, help="reference arm (no FastBoot) probe files")
    p.add_argument("--b", nargs="+", required=True, help="candidate arm (FastBoot) probe files")
    p.add_argument("--allow", default=DEFAULT_ALLOW, help="allow-list JSON ('' for none)")
    p.add_argument("--examples", type=int, default=8)
    p.add_argument("--json", help="write the verdicts as JSON here")
    p.add_argument("--no-screenshots", action="store_true", help="skip decoding the title screenshots")
    args = p.parse_args(argv)

    rules = load_allow(args.allow)
    a_runs = [load(x) for x in args.a]
    b_runs = [load(x) for x in args.b]
    ref, noise, lists = consensus(a_runs)
    report = {"reference": [r["_path"] for r in a_runs], "runs": []}

    ident = lambda r: (r.get("meta", {}).get("loader"), r.get("meta", {}).get("minecraft"))
    print(f"reference A: {len(a_runs)} run(s), loader/minecraft {ident(a_runs[0])}, "
          f"{sum(len(v) for v in ref.values())} stable keys in {len(ref)} map sections, "
          f"{len(lists)} list sections")
    for r in a_runs:
        print(f"  {r['_path']}: status {r.get('status')}, fastboot_present {r.get('meta', {}).get('fastboot_present')}, "
              f"title {r.get('timing', {}).get('title_ms')} ms, sound loaded {r.get('timing', {}).get('sound_loaded_ms')} ms")
    n_noise = sum(len(v) for v in noise.values())
    if n_noise:
        print(f"reference noise (differs between A runs, ignored): {n_noise} keys "
              f"{ {s: len(v) for s, v in noise.items()} }")
        for s, keys in sorted(noise.items()):
            for k, vals in sorted(keys.items())[:args.examples]:
                print(f"  noise {s} | {k}: " + " | ".join(short(v, 50) for v in vals))
    ref_problems = [f"A {r['_path']}: {x}" for r in a_runs for x in problems(r)]

    worst = "CLEAN"
    rank = {"CLEAN": 0, "UNCLEAN": 1, "INCOMPLETE": 2}
    for cand in b_runs:
        diffs, allowed = compare_run(ref, noise, lists, cand, rules)
        issues = ref_problems + [f"B: {x}" for x in problems(cand)]
        if ident(cand) != ident(a_runs[0]):
            issues.append(f"B is {ident(cand)}, A is {ident(a_runs[0])}")
        shots = {}
        if not args.no_screenshots:
            for label, r in [("A", a_runs[0]), ("B", cand)]:
                info = screenshot_info(r)
                shots[label] = info
                if info is None:
                    issues.append(f"{label}: no title screenshot")
                elif "error" in info:
                    issues.append(f"{label}: screenshot {info['error']}")
                elif info["luma"] < BLACK_LUMA:
                    issues.append(f"{label}: black title screenshot (luma {info['luma']})")
        n_diff = sum(len(v) for v in diffs.values())
        verdict = "INCOMPLETE" if issues else ("UNCLEAN" if n_diff else "CLEAN")
        worst = max(worst, verdict, key=rank.get)
        counts = ", ".join(f"{k}={len(v)}" for k, v in diffs.items() if v) or "no differences"
        print(f"\n{cand['_path']}: {verdict} ({counts}; {len(allowed)} allowed)")
        t = cand.get("timing", {})
        print(f"  status {cand.get('status')}, fastboot_present {cand.get('meta', {}).get('fastboot_present')}, "
              f"title {t.get('title_ms')} ms, sound loaded {t.get('sound_loaded_ms')} ms")
        for x in issues:
            print(f"  ISSUE {x}")
        for label, info in shots.items():
            if info:
                print(f"  screenshot {label}: {info}")
        for kind, items in diffs.items():
            if not items:
                continue
            by_section = {}
            for it in items:
                by_section[it[0]] = by_section.get(it[0], 0) + 1
            print(f"  {kind}: {by_section}")
            for it in items[:args.examples]:
                if kind == "list":
                    print(f"    {it[0]} ({it[1]}):")
                    for line in (it[3] if isinstance(it[3], list) else [short(it[3])])[:args.examples * 2]:
                        print(f"      {line}")
                else:
                    print(f"    {it[0]} | {it[1]}\n      A: {short(it[2])}\n      B: {short(it[3])}")
        if allowed:
            why = {}
            for s, k, va, vb, w in allowed:
                why.setdefault(w, []).append(f"{s} | {k}")
            print("  allowed:")
            for w, keys in why.items():
                print(f"    {len(keys)} x {w}: {', '.join(keys[:3])}{' ...' if len(keys) > 3 else ''}")
        report["runs"].append({"file": cand["_path"], "verdict": verdict, "issues": issues,
                               "differences": {k: len(v) for k, v in diffs.items()},
                               "allowed": len(allowed), "screenshots": shots,
                               "examples": {k: [list(map(short, it)) for it in v[:args.examples]]
                                            for k, v in diffs.items() if v}})
    report["noise_keys"] = n_noise
    report["verdict"] = worst
    print(f"\nVERDICT {worst} ({len(b_runs)} candidate run(s) vs {len(a_runs)} reference run(s))")
    if args.json:
        with open(args.json, "w", encoding="utf-8") as fh:
            json.dump(report, fh, indent=1)
    return {"CLEAN": 0, "UNCLEAN": 1, "INCOMPLETE": 2}[worst]


if __name__ == "__main__":
    sys.exit(main())
