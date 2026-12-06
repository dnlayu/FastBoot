"""Unit tests for verify_release_jar.py's icon check (run: python -m unittest discover -s tools/release)."""
import io
import json
import os
import struct
import sys
import unittest
import zipfile
import zlib

sys.path.insert(0, os.path.dirname(__file__))
import verify_release_jar as v  # noqa: E402

ICON = os.path.join(os.path.dirname(__file__), "..", "..", "fastboot2", "src", "main", "resources",
                    "assets", "fastboot", "icon.png")


def chunk(kind, body=b""):
    return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))


def ihdr(width, height, depth, colour, compression=0, filtering=0, interlace=0):
    return chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, depth, colour, compression, filtering, interlace))


def idat(raw, extra=b""):
    return chunk(b"IDAT", zlib.compress(raw) + extra)


def png(*chunks):
    return v.PNG_SIGNATURE + b"".join(chunks) + chunk(b"IEND")


def scanlines(rows, stride, filter_type=0, value=0):
    return b"".join(bytes([filter_type]) + bytes([value]) * stride for _ in range(rows))


def adam7_raw(width, height, samples, depth):
    out = b""
    for x0, y0, dx, dy in v.ADAM7:
        w = (width - x0 + dx - 1) // dx if width > x0 else 0
        h = (height - y0 + dy - 1) // dy if height > y0 else 0
        if w and h:
            out += scanlines(h, (w * samples * depth + 7) // 8)
    return out


GREY = png(ihdr(4, 4, 8, 0), idat(scanlines(4, 4)))
PALETTE = png(ihdr(4, 2, 2, 3), chunk(b"PLTE", bytes(9)), chunk(b"tRNS", b"\x00"), idat(scanlines(2, 1, value=0b00011000)))


def fabric_jar(meta, files):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as z:
        z.writestr(v.FABRIC_JSON, json.dumps(meta))
        for name, data in files.items():
            z.writestr(name, data)
    return zipfile.ZipFile(buf)


class IconTest(unittest.TestCase):
    def setUp(self):
        with open(ICON, "rb") as fh:
            self.icon = fh.read()

    def test_shipped_icon_decodes(self):
        self.assertEqual(v.decode_png(self.icon), (400, 400, 8, 6))

    def test_bad_crc_rejected(self):
        bad = bytearray(self.icon)
        bad[40] ^= 0xFF  # inside the first IDAT/IHDR region
        with self.assertRaises(ValueError):
            v.decode_png(bytes(bad))

    def test_truncated_rejected(self):
        with self.assertRaises(ValueError):
            v.decode_png(self.icon[: len(self.icon) // 2])

    def test_not_png_rejected(self):
        with self.assertRaises(ValueError):
            v.decode_png(b"GIF89a" + self.icon[6:])

    def test_valid_variants_decode(self):
        self.assertEqual(v.decode_png(GREY), (4, 4, 8, 0))
        self.assertEqual(v.decode_png(PALETTE), (4, 2, 2, 3))
        interlaced = png(ihdr(9, 7, 8, 6, interlace=1), chunk(b"gAMA", bytes(4)), idat(adam7_raw(9, 7, 4, 8)),
                         chunk(b"tEXt", b"k\x00v"), chunk(b"tEXt", b"k\x00w"))
        self.assertEqual(v.decode_png(interlaced), (9, 7, 8, 6))
        split = v.PNG_SIGNATURE + ihdr(4, 4, 8, 0)
        stream = zlib.compress(scanlines(4, 4))
        split += chunk(b"IDAT", stream[:5]) + chunk(b"IDAT", stream[5:]) + chunk(b"IEND")
        self.assertEqual(v.decode_png(split), (4, 4, 8, 0))
        for fil in range(5):
            self.assertEqual(v.decode_png(png(ihdr(3, 3, 8, 2), idat(scanlines(3, 9, filter_type=fil, value=7)))),
                             (3, 3, 8, 2))

    def test_invalid_headers_rejected(self):
        # review finding 4: the IHDR filter method 1, CRC recomputed, used to pass
        bad_icon = bytearray(self.icon)
        assert bad_icon[12:16] == b"IHDR"
        bad_icon[16 + 11] = 1
        bad_icon[29:33] = struct.pack(">I", zlib.crc32(bytes(bad_icon[12:29])))
        cases = {
            "icon with IHDR filter method 1": bytes(bad_icon),
            "compression method 1": png(ihdr(4, 4, 8, 0, compression=1), idat(scanlines(4, 4))),
            "filter method 1": png(ihdr(4, 4, 8, 0, filtering=1), idat(scanlines(4, 4))),
            "interlace method 2": png(ihdr(4, 4, 8, 0, interlace=2), idat(scanlines(4, 4))),
            "RGB at depth 4": png(ihdr(4, 4, 4, 2), idat(scanlines(4, 6))),
            "RGBA at depth 4": png(ihdr(4, 4, 4, 6), idat(scanlines(4, 8))),
            "palette at depth 16": png(ihdr(4, 4, 16, 3), chunk(b"PLTE", bytes(3)), idat(scanlines(4, 8))),
            "grey at depth 3": png(ihdr(4, 4, 3, 0), idat(scanlines(4, 2))),
            "colour type 5": png(ihdr(4, 4, 8, 5), idat(scanlines(4, 4))),
            "zero width": png(ihdr(0, 4, 8, 0), idat(b"")),
            "IHDR of 12 bytes": png(chunk(b"IHDR", struct.pack(">IIBBBB", 4, 4, 8, 0, 0, 0)), idat(scanlines(4, 4))),
        }
        for name, data in cases.items():
            with self.subTest(name), self.assertRaises(ValueError):
                v.decode_png(data)

    def test_invalid_chunk_structure_rejected(self):
        h, d = ihdr(4, 4, 8, 0), idat(scanlines(4, 4))
        pal = chunk(b"PLTE", bytes(9))
        cases = {
            "IHDR not first": v.PNG_SIGNATURE + chunk(b"gAMA", bytes(4)) + h + d + chunk(b"IEND"),
            "two IHDR": png(h, h, d),
            "no IDAT": png(h),
            "IDAT not consecutive": v.PNG_SIGNATURE + h + chunk(b"IDAT", zlib.compress(scanlines(4, 4))[:6])
                                    + chunk(b"tEXt", b"k\x00v") + chunk(b"IDAT", zlib.compress(scanlines(4, 4))[6:])
                                    + chunk(b"IEND"),
            "palette image without PLTE": png(ihdr(4, 2, 2, 3), idat(scanlines(2, 1))),
            "PLTE on a grey image": png(h, pal, d),
            "PLTE on grey+alpha": png(ihdr(4, 4, 8, 4), pal, idat(scanlines(4, 8))),
            "PLTE of 10 bytes": png(ihdr(4, 2, 2, 3), chunk(b"PLTE", bytes(10)), idat(scanlines(2, 1))),
            "PLTE over 2^depth entries": png(ihdr(4, 2, 1, 3), chunk(b"PLTE", bytes(9)), idat(scanlines(2, 1))),
            "two PLTE": png(ihdr(4, 2, 2, 3), pal, pal, idat(scanlines(2, 1))),
            "PLTE after IDAT": png(ihdr(4, 4, 8, 2), idat(scanlines(4, 12)), pal),
            "tRNS on RGBA": png(ihdr(4, 4, 8, 6), chunk(b"tRNS", bytes(6)), idat(scanlines(4, 16))),
            "tRNS of 3 bytes on grey": png(h, chunk(b"tRNS", bytes(3)), d),
            "tRNS longer than the palette": png(ihdr(4, 2, 2, 3), pal, chunk(b"tRNS", bytes(4)), idat(scanlines(2, 1))),
            "gAMA after IDAT": png(h, d, chunk(b"gAMA", bytes(4))),
            "two gAMA": png(h, chunk(b"gAMA", bytes(4)), chunk(b"gAMA", bytes(4)), d),
            "unknown critical chunk": png(h, chunk(b"CRIT", b"x"), d),
            "reserved bit set": png(h, chunk(b"abcd", b"x"), d),
            "type code not letters": png(h, chunk(b"ab1d", b"x"), d),
            "IEND with data": v.PNG_SIGNATURE + h + d + chunk(b"IEND", b"x"),
            "data after IEND": png(h, d) + b"junk",
            "two IEND": png(h, d) + chunk(b"IEND"),
        }
        for name, data in cases.items():
            with self.subTest(name), self.assertRaises(ValueError):
                v.decode_png(data)

    def test_invalid_image_data_rejected(self):
        h = ihdr(4, 4, 8, 0)
        stream = zlib.compress(scanlines(4, 4))
        cases = {
            "zlib stream truncated": v.PNG_SIGNATURE + h + chunk(b"IDAT", stream[:-6]) + chunk(b"IEND"),
            "bytes after the zlib stream": png(h, idat(scanlines(4, 4), extra=b"\x00\x01")),
            "one row short": png(h, idat(scanlines(3, 4))),
            "one byte too many": png(h, idat(scanlines(4, 4) + b"\x00")),
            "filter type 5": png(h, idat(scanlines(4, 4, filter_type=5))),
            "palette index outside the palette": png(ihdr(4, 2, 2, 3), chunk(b"PLTE", bytes(9)),
                                                     idat(scanlines(2, 1, value=0b11000000))),
            "interlaced data sized as non-interlaced": png(ihdr(9, 7, 8, 6, interlace=1), idat(scanlines(7, 36))),
        }
        for name, data in cases.items():
            with self.subTest(name), self.assertRaises(ValueError):
                v.decode_png(data)

    def test_agrees_with_pillow_when_available(self):
        try:
            from PIL import Image
        except ImportError:
            self.skipTest("Pillow not installed (the verifier itself uses only the standard library)")
        bad_icon = bytearray(self.icon)
        bad_icon[16 + 11] = 1
        bad_icon[29:33] = struct.pack(">I", zlib.crc32(bytes(bad_icon[12:29])))
        for name, data, ok in [("icon", self.icon, True), ("grey", GREY, True), ("palette", PALETTE, True),
                               ("icon with filter method 1", bytes(bad_icon), False)]:
            with self.subTest(name):
                try:
                    with Image.open(io.BytesIO(data)) as im:
                        im.load()
                    pillow_ok = True
                except Exception:  # noqa: BLE001 - any Pillow failure counts as "does not decode"
                    pillow_ok = False
                try:
                    v.decode_png(data)
                    ours = True
                except ValueError:
                    ours = False
                self.assertEqual((ours, pillow_ok), (ok, ok))

    def test_check_icon(self):
        path = "assets/fastboot/icon.png"
        cases = [
            ({"icon": path}, {path: self.icon}, False),
            ({}, {path: self.icon}, True),
            ({"icon": path}, {}, True),
            ({"icon": path}, {path: b"not a png"}, True),
        ]
        for meta, files, fails in cases:
            z = fabric_jar(meta, files)
            failures = []
            v.check_icon(z, z.namelist(), "fabric", failures)
            self.assertEqual(bool(failures), fails, (meta, list(files), failures))

    def test_expected_jar_name(self):
        self.assertEqual(
            v.expected_jar_name("neoforge", "[1.21.1],[1.21.3],[1.21.11]", "2.0.0"),
            "fastboot-neoforge-2.0.0+mc1.21.1-1.21.11.jar",
        )
        self.assertEqual(
            v.expected_jar_name("neoforge", "[26.1.2]", "2.0.0"),
            "fastboot-neoforge-2.0.0+mc26.1.2.jar",
        )
        self.assertEqual(
            v.expected_jar_name("fabric", "26.2,26.3", "2.0.0"),
            "fastboot-fabric-2.0.0+mc26.2-26.3.jar",
        )


if __name__ == "__main__":
    unittest.main()
