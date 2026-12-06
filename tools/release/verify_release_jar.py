#!/usr/bin/env python3
"""Release-jar checks for FastBoot 2.x (stdlib only; run with `python -I`).

    verify_release_jar.py verify JAR [--loader neoforge|fabric] [--mc RANGE]
                                     [--neo RANGE] [--java MAJOR]
                                     [--natives none|any] [--sha256 HEX]
                                     [--check-name] [--hooks GROUP]
    verify_release_jar.py entries JAR            > list.sha256
    verify_release_jar.py diff A B [--classes-only] [--allow-changed ENTRY ...]

`verify` prints what the jar actually contains and exits 1 if an expectation
fails. It reads the jar, not the build config: the metadata inside the jar is
what the loader enforces. The loader is detected from the metadata file
(META-INF/neoforge.mods.toml or fabric.mod.json); a jar must carry exactly one.
--mc compares against the minecraft dependency of that file (a NeoForge
version range, or the fabric.mod.json "depends" value; an array of exact
versions is compared as its comma-joined list, e.g. `1.21.1,1.21.2`).

--check-name requires the file name the metadata implies:
`fastboot-<loader>-<mod version>+mc<first>-<last>.jar`, where first/last are the lowest and
highest Minecraft versions the metadata names (`fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar`),
or `fastboot-<loader>-<mod version>+mc<version>.jar` when it names one. The NeoForge range must
then be a list of exact versions (`[1.21.1],[1.21.3]`). Test-harness packages (the light
probe `net/dnlayu/fbprobe/`, the groundwork validation mod `net/dnlayu/fbval/`, the bench agent `net/dnlayu/benchagent/`, the visual agent
`net/dnlayu/visualagent/`) always fail `verify`: they are never shipped.

--hooks GROUP reads the constant pools of the shipped classes and requires the 2.0 hook
set of that node: the startup-fade hooks on LoadingOverlay
(`<init>` RETURN and the completion method's HEAD/RETURN) with the selectors that version needs.
  1.21-neoforge  render(GuiGraphics,int,int,float) + tick() (completion moved to tick() in 1.21.9),
                 plus NeoForgeLoadingOverlayMixin (NeoForge 21.1-21.8's own overlay), added by the plugin
  1.21-fabric    the same in intermediary: method_25394(class_332,IIF), method_74217(), field_17771
  26.1           tick() only, Minecraft.getOverlay()
  26.2           26.1 with the overlay read through Minecraft.gui (Gui.overlay())
Every jar must also no longer carry the classes and resources the groundwork removed (the deferred
sound start, the old overlay dismisser and its hooks, pack.mcmeta), and the mixin config must list
exactly LoadingOverlayMixin.

Every jar must carry the icon its metadata names (fabric.mod.json "icon", neoforge.mods.toml
`logoFile`), and that file must decode as a valid PNG (stdlib only, decode_png): chunk structure and
CRCs, IHDR fields (bit depth / colour type, compression, filter and interlace methods), PLTE/tRNS and
chunk-order rules, a complete zlib stream of exactly the image's scanlines, filter types, palette indices.

`entries` prints one `sha256  entry-name` line per file entry (sha256sum
format), so a reference jar can be recorded in git without the jar itself.

`diff` compares two jars, or a jar and an `entries` list, entry by entry
(sha256 of the content). With --classes-only only .class entries count (the
"classes are byte-identical" check); otherwise every entry and, for two jars,
the entry order must match. --allow-changed names an entry whose content may
differ (it must exist in both); the diff still fails on any other difference.
"""

import argparse
import hashlib
import json
import os
import re
import sys
import tomllib
import zipfile
from collections import Counter

MODS_TOML = "META-INF/neoforge.mods.toml"
FABRIC_JSON = "fabric.mod.json"
MANIFEST = "META-INF/MANIFEST.MF"
NATIVE_PREFIX = "META-INF/natives/"
MIXINS_JSON = "fastboot.mixins.json"
# Loader-specific code lives in these packages; a jar carries only its own.
LOADER_PACKAGES = {"neoforge": "net/dnlayu/fastboot/neoforge/", "fabric": "net/dnlayu/fastboot/fabric/"}
# Loader-only mixins (same rule: a jar never carries the other loader's).
LOADER_MIXIN_PACKAGES = {"neoforge": "net/dnlayu/fastboot/mixin/client/neoforge/",
                         "fabric": "net/dnlayu/fastboot/mixin/client/fabric/"}
# Removed by the 2.0 groundwork (deferred sound start, name-heuristic overlay dismissal, their hooks).
REMOVED_ENTRIES = (
    "net/dnlayu/fastboot/DeferredSound.class",
    "net/dnlayu/fastboot/OverlayDismisser.class",
    "net/dnlayu/fastboot/StartupLifecycle.class",
    "net/dnlayu/fastboot/mixin/client/SoundManagerMixin.class",
    "net/dnlayu/fastboot/mixin/client/ScreenMixin.class",
    "net/dnlayu/fastboot/mixin/client/MinecraftMixin.class",
    "net/dnlayu/fastboot/mixin/client/ReloadableResourceManagerMixin.class",
    "pack.mcmeta",
)
EXPECTED_MIXINS = ["LoadingOverlayMixin", "MainHeadMixin"]
# Prefetch (P2-PLAN §2): a jar carries only its loader's paths: Fabric = K; NeoForge = CP (+ ML on the 1.21.x jar).
PREFETCH_PATHS = {"fabric": ("k",), "neoforge": ("cp", "ml")}
PREFETCH_ALL = ("k", "cp", "ml")
JAVA_MAJOR = {21: 65, 25: 69}
HARNESS_PACKAGES = ("net/dnlayu/fbprobe/", "net/dnlayu/fbval/", "net/dnlayu/benchagent/", "net/dnlayu/visualagent/")
EXACT = re.compile(r"\[([^\],\[]+)\]")


def version_key(v):
    return [int(p) if p.isdigit() else 0 for p in re.split(r"[.-]", v)]


def expected_jar_name(loader, mc, mod_version):
    """fastboot-<loader>-<mod version>+mc<first>[-<last>].jar from the minecraft metadata, or None."""
    if not mc or not mod_version:
        return None
    if loader == "neoforge":
        versions = EXACT.findall(mc)
        if ",".join(f"[{v}]" for v in versions) != mc.replace(" ", ""):
            return None
    else:
        versions = [v.strip() for v in mc.split(",") if v.strip()]
        if any(not re.fullmatch(r"[0-9][0-9a-z.\-]*", v) for v in versions):
            return None
    if not versions:
        return None
    first, last = min(versions, key=version_key), max(versions, key=version_key)
    label = first if first == last else f"{first}-{last}"
    return f"fastboot-{loader}-{mod_version}+mc{label}.jar"


# Exact constant-pool strings per hook group (--hooks). "want" must each be present, "forbid" absent.
_MIXIN = "net/dnlayu/fastboot/mixin/client/LoadingOverlayMixin.class"
_NEO_MIXIN = "net/dnlayu/fastboot/mixin/client/neoforge/NeoForgeLoadingOverlayMixin.class"
_SELF_CHECK = "net/dnlayu/fastboot/HookSelfCheck.class"
_MAIN_MIXIN = "net/dnlayu/fastboot/mixin/client/MainHeadMixin.class"
# Prefetch's Main.main HEAD hook (design §3.6; require = 0, R4 finding 11): same strings on every node.
_MAIN_HOOK = {"want": ["fastboot$mainHead", "main([Ljava/lang/String;)V", "net/minecraft/client/main/Main",
                       "net/dnlayu/fastboot/prefetch/Prefetch", "atMainHead"], "forbid": []}
_PLUGIN = "net/dnlayu/fastboot/mixin/FastBootMixinPlugin.class"
_HANDLERS = ["fastboot$onCreated", "fastboot$beforeCompletion", "fastboot$afterCompletion", "<init>"]
_LABELS_121 = ["LoadingOverlay.<init>", "LoadingOverlay.render|tick HEAD", "LoadingOverlay.render|tick RETURN", "Main.main HEAD"]
_LABELS_26 = ["LoadingOverlay.<init>", "LoadingOverlay.tick HEAD", "LoadingOverlay.tick RETURN", "Main.main HEAD"]
HOOK_GROUPS = {
    "1.21-neoforge": {
        _MIXIN: {"want": _HANDLERS + ["render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V", "tick()V",
                                      "fadeOutStart", "getOverlay"],
                 "forbid": ["method_74217()V", "extractRenderState"]},
        _NEO_MIXIN: {"want": ["render", "fastboot$neoBeforeCompletion", "fastboot$neoAfterCompletion",
                              "net/neoforged/neoforge/client/loading/NeoForgeLoadingOverlay"], "forbid": []},
        _PLUGIN: {"want": ["neoforge.NeoForgeLoadingOverlayMixin"], "forbid": []},
        _MAIN_MIXIN: _MAIN_HOOK,
        _SELF_CHECK: {"want": _LABELS_121 + ["NeoForgeLoadingOverlay.render HEAD",
                                             "NeoForgeLoadingOverlay.render RETURN"], "forbid": []},
    },
    "1.21-fabric": {
        _MIXIN: {"want": _HANDLERS + ["method_25394(Lnet/minecraft/class_332;IIF)V", "method_74217()V",
                                      "field_17771"],
                 "forbid": ["tick()V", "fadeOutStart", "render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V"]},
        _SELF_CHECK: {"want": _LABELS_121 + ["method_74217"],
                      "forbid": ["NeoForgeLoadingOverlay.render HEAD"]},
        _MAIN_MIXIN: _MAIN_HOOK,
    },
    "26.1": {
        _MIXIN: {"want": _HANDLERS + ["tick()V", "fadeOutStart", "getOverlay"],
                 "forbid": ["render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V", "GuiGraphics", "method_74217()V"]},
        _SELF_CHECK: {"want": _LABELS_26,
                      "forbid": _LABELS_121[1:3] + ["NeoForgeLoadingOverlay.render HEAD", "method_74217"]},
        _MAIN_MIXIN: _MAIN_HOOK,
    },
}
# 26.2 moved the current overlay from Minecraft to Minecraft.gui (Gui.overlay()); 26.2/26.3 have no
# Minecraft.getOverlay (checked against the 26.2 and 26.3 client jars in M7).
HOOK_GROUPS["26.2"] = dict(HOOK_GROUPS["26.1"], **{
    _MIXIN: {"want": _HANDLERS + ["tick()V", "fadeOutStart", "net/minecraft/client/gui/Gui", "overlay",
                                  "()Lnet/minecraft/client/gui/screens/Overlay;"],
             "forbid": ["getOverlay", "render(Lnet/minecraft/client/gui/GuiGraphics;IIF)V", "GuiGraphics",
                        "method_74217()V"]},
})


def class_utf8(data):
    """The CONSTANT_Utf8 strings of a class file (modified UTF-8 decoded leniently)."""
    count, i, out, n = int.from_bytes(data[8:10], "big"), 10, set(), 1
    sizes = {3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2}
    while n < count:
        tag = data[i]
        if tag == 1:
            length = int.from_bytes(data[i + 1:i + 3], "big")
            out.add(data[i + 3:i + 3 + length].decode("utf-8", "replace"))
            i += 3 + length
        else:
            i += 1 + sizes[tag]
        n += 2 if tag in (5, 6) else 1
    return out


def check_hooks(z, names, group, failures):
    for entry, rule in HOOK_GROUPS[group].items():
        if entry not in names:
            failures.append(f"--hooks {group}: {entry} missing")
            continue
        pool = class_utf8(z.read(entry))
        missing = [w for w in rule["want"] if w not in pool]
        present = [f for f in rule["forbid"] if f in pool]
        print(f"hooks      {entry.rsplit('/', 1)[1]}: {'ok' if not (missing or present) else 'BAD'}"
              f" (want {rule['want']}, forbid {rule['forbid']})")
        if missing:
            failures.append(f"--hooks {group}: {entry} lacks {missing}")
        if present:
            failures.append(f"--hooks {group}: {entry} still names {present}")


PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
# Colour type -> (samples per pixel, allowed bit depths), PNG spec (ISO/IEC 15948) table 11.1.
PNG_COLOUR = {0: (1, (1, 2, 4, 8, 16)), 2: (3, (8, 16)), 3: (1, (1, 2, 4, 8)), 4: (2, (8, 16)), 6: (4, (8, 16))}
# Ancillary chunks the spec orders: where they may appear and whether they may repeat.
PNG_BEFORE_PLTE = {b"cHRM", b"gAMA", b"iCCP", b"sBIT", b"sRGB", b"cICP", b"mDCV", b"cLLI"}
PNG_AFTER_PLTE = {b"bKGD", b"hIST", b"tRNS"}
PNG_BEFORE_IDAT = PNG_BEFORE_PLTE | PNG_AFTER_PLTE | {b"pHYs", b"sPLT", b"eXIf", b"acTL"}
PNG_REPEATABLE = {b"sPLT", b"iTXt", b"tEXt", b"zTXt", b"fcTL", b"fdAT"}
# Adam7 passes: (x start, y start, x step, y step).
ADAM7 = ((0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2))


def png_chunks(data):
    """Split a PNG into (type, body) after checking the signature, each length, type code and CRC."""
    import struct
    import zlib
    if data[:8] != PNG_SIGNATURE:
        raise ValueError("not a PNG signature")
    pos, chunks = 8, []
    while pos < len(data):
        if pos + 8 > len(data):
            raise ValueError("truncated chunk header")
        length, kind = struct.unpack(">I4s", data[pos:pos + 8])
        if length > 0x7FFFFFFF:
            raise ValueError(f"chunk length {length} over 2^31-1")
        if not all(65 <= b <= 90 or 97 <= b <= 122 for b in kind):
            raise ValueError(f"chunk type {kind!r} is not four ASCII letters")
        if not 65 <= kind[2] <= 90:
            raise ValueError(f"chunk type {kind!r} has the reserved bit set")
        body = data[pos + 8:pos + 8 + length]
        crc = data[pos + 8 + length:pos + 12 + length]
        if len(body) != length or len(crc) != 4:
            raise ValueError(f"truncated {kind!r} chunk")
        if zlib.crc32(kind + body) != struct.unpack(">I", crc)[0]:
            raise ValueError(f"bad CRC in {kind!r} chunk")
        chunks.append((kind, body))
        pos += 12 + length
        if kind == b"IEND" and pos != len(data):
            raise ValueError(f"{len(data) - pos} bytes after IEND")
    return chunks


def png_unfilter(raw, offset, rows, stride, bpp):
    """Reverse the five scanline filters of one (sub)image; returns its rows and the next offset."""
    out, prev = [], bytearray(stride)
    for _ in range(rows):
        kind = raw[offset]
        line = bytearray(raw[offset + 1:offset + 1 + stride])
        offset += 1 + stride
        if kind == 1:
            for i in range(bpp, stride):
                line[i] = (line[i] + line[i - bpp]) & 0xFF
        elif kind == 2:
            for i in range(stride):
                line[i] = (line[i] + prev[i]) & 0xFF
        elif kind == 3:
            for i in range(stride):
                left = line[i - bpp] if i >= bpp else 0
                line[i] = (line[i] + ((left + prev[i]) >> 1)) & 0xFF
        elif kind == 4:
            for i in range(stride):
                a = line[i - bpp] if i >= bpp else 0
                b, c = prev[i], prev[i - bpp] if i >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                line[i] = (line[i] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 0xFF
        elif kind != 0:
            raise ValueError(f"bad row filter byte {kind}")
        out.append(line)
        prev = line
    return out, offset


def decode_png(data):
    """Decode a PNG completely, with the standard library only (the verifier runs with python3 -I), and
    reject anything the PNG specification does not allow:
      - signature; every chunk's length, type code (four letters, reserved bit clear) and CRC;
      - IHDR first and exactly once, 13 bytes; width and height 1..2^31-1; a bit depth allowed for the
        colour type; compression method 0; filter method 0; interlace method 0 or 1 (Adam7);
      - PLTE at most once and before IDAT, 1..256 entries (at most 2^depth for colour type 3); required for
        colour type 3, forbidden for 0 and 4; tRNS of the right size for the colour type, none for 4 and 6;
        the ancillary chunks the spec orders in their place, unrepeatable ones once; no unknown critical
        chunk; IDAT chunks present and consecutive; IEND last, empty, nothing after it;
      - the zlib stream complete with nothing after it, inflating to exactly the bytes of every scanline
        (of every Adam7 pass), each row's filter type 0-4, unfiltered; for colour type 3 every pixel's
        palette index inside the palette.
    Returns (width, height, bit depth, colour type); raises ValueError otherwise."""
    import struct
    import zlib
    chunks = png_chunks(data)
    kinds = [k for k, _ in chunks]
    if not kinds or kinds[0] != b"IHDR" or kinds.count(b"IHDR") != 1:
        raise ValueError("IHDR must be the first chunk, exactly once")
    if kinds[-1] != b"IEND" or kinds.count(b"IEND") != 1 or chunks[-1][1]:
        raise ValueError("IEND must be the last chunk, once, and empty")
    ihdr = chunks[0][1]
    if len(ihdr) != 13:
        raise ValueError(f"IHDR is {len(ihdr)} bytes, not 13")
    width, height, depth, colour, compression, filtering, interlace = struct.unpack(">IIBBBBB", ihdr)
    if not 0 < width <= 0x7FFFFFFF or not 0 < height <= 0x7FFFFFFF:
        raise ValueError(f"bad image size {width}x{height}")
    if colour not in PNG_COLOUR or depth not in PNG_COLOUR[colour][1]:
        raise ValueError(f"bit depth {depth} is not allowed for colour type {colour}")
    if compression != 0:
        raise ValueError(f"IHDR compression method {compression} (only 0 exists)")
    if filtering != 0:
        raise ValueError(f"IHDR filter method {filtering} (only 0 exists)")
    if interlace not in (0, 1):
        raise ValueError(f"IHDR interlace method {interlace} (only 0 and 1 exist)")

    idat_at = [i for i, k in enumerate(kinds) if k == b"IDAT"]
    if not idat_at or idat_at != list(range(idat_at[0], idat_at[-1] + 1)):
        raise ValueError("IDAT chunks missing or not consecutive")
    plte_at = [i for i, k in enumerate(kinds) if k == b"PLTE"]
    palette = None
    if len(plte_at) > 1:
        raise ValueError("more than one PLTE")
    if plte_at:
        if colour in (0, 4):
            raise ValueError(f"PLTE is not allowed for colour type {colour}")
        if plte_at[0] > idat_at[0]:
            raise ValueError("PLTE after IDAT")
        body = chunks[plte_at[0]][1]
        entries = len(body) // 3
        if len(body) % 3 or not 1 <= entries <= 256 or (colour == 3 and entries > 1 << depth):
            raise ValueError(f"PLTE of {len(body)} bytes is not a valid palette for this image")
        palette = entries
    elif colour == 3:
        raise ValueError("colour type 3 without PLTE")
    seen = set()
    for i, (kind, body) in enumerate(chunks[1:-1], 1):
        if kind in (b"IDAT", b"PLTE"):
            continue
        if 65 <= kind[0] <= 90:
            raise ValueError(f"unknown critical chunk {kind!r}")
        if kind in seen and kind not in PNG_REPEATABLE:
            raise ValueError(f"{kind!r} appears more than once")
        seen.add(kind)
        if kind in PNG_BEFORE_IDAT and i > idat_at[0]:
            raise ValueError(f"{kind!r} after IDAT")
        if kind in PNG_BEFORE_PLTE and plte_at and i > plte_at[0]:
            raise ValueError(f"{kind!r} after PLTE")
        if kind in PNG_AFTER_PLTE and plte_at and i < plte_at[0]:
            raise ValueError(f"{kind!r} before PLTE")
        if kind == b"tRNS":
            want = {0: 2, 2: 6}.get(colour)
            if colour in (4, 6) or (want is not None and len(body) != want) \
                    or (colour == 3 and not 0 < len(body) <= palette):
                raise ValueError(f"tRNS of {len(body)} bytes is not valid for colour type {colour}")

    inflater = zlib.decompressobj()
    raw = inflater.decompress(b"".join(body for kind, body in chunks if kind == b"IDAT"))
    if not inflater.eof:
        raise ValueError("zlib stream in IDAT is incomplete")
    if inflater.unused_data:
        raise ValueError(f"{len(inflater.unused_data)} bytes after the zlib stream in IDAT")
    samples = PNG_COLOUR[colour][0]
    bpp = max(1, samples * depth // 8)
    passes = ADAM7 if interlace else ((0, 0, 1, 1),)
    sub = []
    expected = 0
    for x0, y0, dx, dy in passes:
        w = (width - x0 + dx - 1) // dx if width > x0 else 0
        h = (height - y0 + dy - 1) // dy if height > y0 else 0
        if w and h:
            stride = (w * samples * depth + 7) // 8
            sub.append((w, h, stride))
            expected += h * (stride + 1)
    if len(raw) != expected:
        raise ValueError(f"IDAT inflates to {len(raw)} bytes, expected {expected}")
    offset = 0
    for w, h, stride in sub:
        if colour == 3:
            rows, offset = png_unfilter(raw, offset, h, stride, bpp)
            mask = (1 << depth) - 1
            for row in rows:
                for x in range(w):
                    bit = x * depth
                    index = (row[bit // 8] >> (8 - depth - bit % 8)) & mask
                    if index >= palette:
                        raise ValueError(f"palette index {index} outside a {palette}-entry palette")
        else:
            # Any unfiltered value is a valid sample for colour types 0, 2, 4 and 6: check each row's filter type.
            for row in range(h):
                if raw[offset + row * (stride + 1)] > 4:
                    raise ValueError("bad row filter byte")
            offset += h * (stride + 1)
    return width, height, depth, colour


def check_icon(z, names, loader, failures):
    path = None
    if loader == "fabric":
        path = json.loads(z.read(FABRIC_JSON).decode("utf-8")).get("icon")
    elif loader == "neoforge":
        mods = tomllib.loads(z.read(MODS_TOML).decode("utf-8")).get("mods", [{}])
        path = mods[0].get("logoFile")
    if not path:
        failures.append("metadata names no icon (fabric.mod.json icon / neoforge.mods.toml logoFile)")
        print("icon       none named")
        return
    if path not in names:
        failures.append(f"icon {path} named by the metadata but missing from the jar")
        print(f"icon       {path} MISSING")
        return
    try:
        width, height, depth, colour = decode_png(z.read(path))
    except (ValueError, Exception) as e:  # zlib.error included
        failures.append(f"icon {path} does not decode as PNG: {e}")
        print(f"icon       {path} BAD ({e})")
        return
    print(f"icon       {path} {width}x{height} PNG depth {depth} colour type {colour}")
    if width != height or width < 16:
        failures.append(f"icon {path} is {width}x{height}; expected a square of at least 16 px")


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def neoforge_metadata(z, failures):
    data = tomllib.loads(z.read(MODS_TOML).decode("utf-8"))
    deps = {}
    for mod_id, entries in data.get("dependencies", {}).items():
        for dep in entries:
            deps[(mod_id, dep["modId"])] = (dep.get("type", "required"), dep.get("versionRange"))
    mod = data["mods"][0]
    print(f"mod        {mod['modId']} {mod.get('version')}  license={data.get('license')}  (neoforge.mods.toml)")
    for (owner, dep), (kind, rng) in sorted(deps.items()):
        print(f"  dep      {dep:12} {kind:9} {rng}")
    mixins = [m.get("config") for m in data.get("mixins", [])]
    print(f"  mixins   {mixins}")
    if MIXINS_JSON not in mixins:
        failures.append(f"{MODS_TOML} does not list {MIXINS_JSON}")
    return (deps.get(("fastboot", "minecraft"), (None, None))[1],
            deps.get(("fastboot", "neoforge"), (None, None))[1], mod.get("version"))


def fabric_metadata(z, failures):
    data = json.loads(z.read(FABRIC_JSON).decode("utf-8"))
    print(f"mod        {data.get('id')} {data.get('version')}  license={data.get('license')}  "
          f"environment={data.get('environment')}  (fabric.mod.json)")
    for dep, rng in sorted(data.get("depends", {}).items()):
        print(f"  dep      {dep:12} required  {rng}")
    print(f"  entry    {data.get('entrypoints')}")
    mixins = [m if isinstance(m, str) else m.get("config") for m in data.get("mixins", [])]
    print(f"  mixins   {mixins}")
    if MIXINS_JSON not in mixins:
        failures.append(f"{FABRIC_JSON} does not list {MIXINS_JSON}")
    if "fabric-api" in data.get("depends", {}):
        failures.append("fabric.mod.json depends on fabric-api (2.x takes no Fabric API dependency)")
    mc = data.get("depends", {}).get("minecraft")
    if isinstance(mc, list):
        mc = ",".join(mc)
    return mc, None, data.get("version")


def cmd_verify(args):
    failures = []
    sha = sha256_file(args.jar)
    z = zipfile.ZipFile(args.jar)
    names = z.namelist()
    classes = [n for n in names if n.endswith(".class")]
    other = [n for n in names if not n.endswith(".class") and not n.endswith("/")]

    print(f"jar        {args.jar}")
    print(f"sha256     {sha}")
    print(f"size       {len(names)} entries, "
          f"{sum(i.compress_size for i in z.infolist())} B compressed")

    if args.sha256 and args.sha256.lower() != sha:
        failures.append(f"sha256 mismatch: expected {args.sha256.lower()}")

    # --- loader metadata actually shipped ---------------------------------
    present = [f for f in (MODS_TOML, FABRIC_JSON) if f in names]
    loader = {MODS_TOML: "neoforge", FABRIC_JSON: "fabric"}.get(present[0]) if len(present) == 1 else None
    print(f"loader     {loader or present}")
    if len(present) != 1:
        failures.append(f"expected exactly one loader metadata file, found {present}")
    if args.loader and loader != args.loader:
        failures.append(f"loader is {loader!r}, expected {args.loader!r}")
    got_mc = got_neo = mod_version = None
    if loader == "neoforge":
        got_mc, got_neo, mod_version = neoforge_metadata(z, failures)
    elif loader == "fabric":
        got_mc, got_neo, mod_version = fabric_metadata(z, failures)
    if args.mc and got_mc != args.mc:
        failures.append(f"minecraft range is {got_mc!r}, expected {args.mc!r}")
    if args.neo and got_neo != args.neo:
        failures.append(f"neoforge range is {got_neo!r}, expected {args.neo!r}")

    if args.check_name:
        want_name = expected_jar_name(loader, got_mc, mod_version)
        print(f"file name  {os.path.basename(args.jar)} (metadata implies {want_name})")
        if want_name is None:
            failures.append(f"cannot derive the release file name from minecraft {got_mc!r} / version {mod_version!r}")
        elif os.path.basename(args.jar) != want_name:
            failures.append(f"file name is {os.path.basename(args.jar)!r}, metadata implies {want_name!r}")

    if args.hooks:
        check_hooks(z, names, args.hooks, failures)

    harness = [n for n in names if n.startswith(HARNESS_PACKAGES)]
    if harness:
        failures.append(f"test-harness classes in a release jar: {harness[:5]}")

    removed = [n for n in REMOVED_ENTRIES if n in names]
    if removed:
        failures.append(f"entries the 2.0 groundwork removed are back: {removed}")

    check_icon(z, names, loader, failures)

    # --- loader-specific code ----------------------------------------------
    if loader:
        foreign = [n for n in names for other_loader, pkgs in
                   ((l, (LOADER_PACKAGES[l], LOADER_MIXIN_PACKAGES[l])) for l in LOADER_PACKAGES)
                   if other_loader != loader and n.startswith(pkgs) and not n.endswith("/")]
        own = [n for n in classes if n.startswith(LOADER_PACKAGES[loader])]
        print(f"entry pt   {own}")
        if foreign:
            failures.append(f"classes of another loader: {foreign}")
        if not own:
            failures.append(f"no {loader} entry point class under {LOADER_PACKAGES[loader]}")
        # prefetch paths of the other loader never ship; the jar's own adapter and closure list must
        wrong = [n for n in names if any(n.startswith(f"net/dnlayu/fastboot/prefetch/{p}/") or n == f"prefetch/closure-{p}.txt"
                                         for p in PREFETCH_ALL if p not in PREFETCH_PATHS[loader])]
        paths = [p for p in PREFETCH_PATHS[loader] if f"prefetch/closure-{p}.txt" in names]
        print(f"prefetch   paths {paths}, allow-list {'present' if 'prefetch/allow-list.txt' in names else 'MISSING'}")
        if wrong:
            failures.append(f"prefetch classes or lists of another loader's path: {wrong[:5]}")
        if not paths or "prefetch/allow-list.txt" not in names:
            failures.append("prefetch: no closure list for this loader's path, or no allow-list")

    # --- mixins ---------------------------------------------------------------
    if MIXINS_JSON in names:
        mixins = json.loads(z.read(MIXINS_JSON).decode("utf-8"))
        refmap = mixins.get("refmap")
        print(f"mixins     {len(mixins.get('client', []))} client, defaultRequire="
              f"{mixins.get('injectors', {}).get('defaultRequire')}, refmap={refmap}")
        if mixins.get("injectors", {}).get("defaultRequire") != 1:
            failures.append("fastboot.mixins.json: injectors.defaultRequire is not 1")
        listed = mixins.get("mixins", []) + mixins.get("client", []) + mixins.get("server", [])
        if listed != EXPECTED_MIXINS:
            failures.append(f"fastboot.mixins.json lists {listed}, expected {EXPECTED_MIXINS}")
        if refmap and refmap not in names:
            failures.append(f"mixin refmap {refmap} named but missing from the jar")
    else:
        failures.append(f"{MIXINS_JSON} missing")

    # --- natives ----------------------------------------------------------
    natives = [n for n in names if n.startswith(NATIVE_PREFIX) and not n.endswith("/")]
    print(f"natives    {natives if natives else 'none'}")
    if args.natives == "none" and natives:
        failures.append(f"natives present but --natives none: {natives}")

    # --- manifest ---------------------------------------------------------
    manifest = z.read(MANIFEST).decode("utf-8", "replace") if MANIFEST in names else ""
    print("manifest   " + manifest.strip().replace("\r\n", "\n").replace("\n", "\n           "))
    if "Implementation-Timestamp" in manifest:
        print("  note     manifest carries a build timestamp (jar hash is not reproducible)")
    stray = [line for line in manifest.splitlines() if line.startswith("Stonecutter-")]
    if stray:
        failures.append(f"manifest carries Stonecutter build attributes: {stray}")

    # --- class files --------------------------------------------------------
    majors = Counter()
    for n in classes:
        head = z.read(n)[:8]
        majors[int.from_bytes(head[6:8], "big")] += 1
    print(f"classes    {len(classes)}  major-version histogram {dict(majors)} (65 = Java 21, 69 = Java 25)")
    if args.java:
        want = JAVA_MAJOR[args.java]
        if set(majors) != {want}:
            failures.append(f"class major versions {dict(majors)}, expected only {want} (Java {args.java})")
    print(f"non-class  {len(other)}: {[n for n in other if n != MANIFEST]}")
    if "LICENSE" not in names:
        failures.append("LICENSE missing")

    # --- CRLF in text resources (Windows checkouts) ---------------------------
    crlf = [n for n in other if n.endswith((".toml", ".json", ".mcmeta")) and b"\r\n" in z.read(n)]
    if crlf:
        failures.append(f"CRLF line endings in text resources: {crlf}")
    # --- timestamps ------------------------------------------------------------
    stamps = Counter(i.date_time for i in z.infolist())
    print(f"zip times  {len(stamps)} distinct entry timestamp(s); earliest {min(stamps)}")

    if failures:
        print("\nFAIL")
        for f in failures:
            print("  - " + f)
        return 1
    print("\nOK")
    return 0


def load_entries(path):
    """{name: sha256} and the entry order (None for a list file)."""
    if zipfile.is_zipfile(path):
        z = zipfile.ZipFile(path)
        infos = z.infolist()
        return ({i.filename: sha256_bytes(z.read(i)) for i in infos if not i.filename.endswith("/")},
                [i.filename for i in infos], sha256_file(path))
    out = {}
    with open(path, encoding="utf-8") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if line and not line.startswith("#"):
                digest, name = line.split("  ", 1)
                out[name] = digest
    return out, None, None


def cmd_entries(args):
    entries, _, sha = load_entries(args.jar)
    print(f"# entries of {args.jar.rsplit('/', 1)[-1]} (jar sha256 {sha})")
    for name, digest in entries.items():
        print(f"{digest}  {name}")
    return 0


def cmd_diff(args):
    a, order_a, sha_a = load_entries(args.a)
    b, order_b, sha_b = load_entries(args.b)
    if args.classes_only:
        a = {k: v for k, v in a.items() if k.endswith(".class")}
        b = {k: v for k, v in b.items() if k.endswith(".class")}
    same = [k for k in a if k in b and a[k] == b[k]]
    changed = [k for k in a if k in b and a[k] != b[k]]
    only_a = sorted(set(a) - set(b))
    only_b = sorted(set(b) - set(a))
    check_order = not args.classes_only and order_a is not None and order_b is not None
    print(f"A {args.a}\n  sha256 {sha_a or '(entry list)'}")
    print(f"B {args.b}\n  sha256 {sha_b or '(entry list)'}")
    print(f"{'classes' if args.classes_only else 'entries'}: identical {len(same)}  content-differs {len(changed)}  "
          f"only-in-A {len(only_a)}  only-in-B {len(only_b)}"
          + (f"  entry order {'same' if order_a == order_b else 'DIFFERENT'}" if check_order else ""))
    for label, items in (("content differs", changed), ("only in A", only_a), ("only in B", only_b)):
        for k in items[:20]:
            print(f"  {label}: {k}")
        if len(items) > 20:
            print(f"  {label}: ... {len(items) - 20} more")
    allowed = set(args.allow_changed or ())
    for k in sorted(allowed):
        if k not in a or k not in b:
            print(f"  allowed-to-change entry missing: {k}")
            only_a.append(k)
        elif k in changed:
            print(f"  allowed to differ: {k}")
    changed = [k for k in changed if k not in allowed]
    ok = not (changed or only_a or only_b) and (not check_order or order_a == order_b)
    print(("IDENTICAL" + (" (apart from --allow-changed entries)" if allowed else "")) if ok else "DIFFERENT")
    return 0 if ok else 1


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = p.add_subparsers(dest="cmd", required=True)
    v = sub.add_parser("verify")
    v.add_argument("jar")
    v.add_argument("--loader", choices=("neoforge", "fabric"))
    v.add_argument("--mc")
    v.add_argument("--neo")
    v.add_argument("--java", type=int, choices=sorted(JAVA_MAJOR))
    v.add_argument("--natives", choices=("none", "any"), default="any")
    v.add_argument("--sha256")
    v.add_argument("--check-name", action="store_true",
                   help="require fastboot-<loader>-<version>+mc<first>[-<last>].jar from the metadata")
    v.add_argument("--hooks", choices=sorted(HOOK_GROUPS),
                   help="require the hook selectors of this Minecraft group in the mixin classes")
    v.set_defaults(fn=cmd_verify)
    e = sub.add_parser("entries")
    e.add_argument("jar")
    e.set_defaults(fn=cmd_entries)
    d = sub.add_parser("diff")
    d.add_argument("a")
    d.add_argument("b")
    d.add_argument("--classes-only", action="store_true")
    d.add_argument("--allow-changed", action="append", metavar="ENTRY")
    d.set_defaults(fn=cmd_diff)
    args = p.parse_args()
    sys.exit(args.fn(args))


if __name__ == "__main__":
    main()
