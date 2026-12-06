import json
import os
import struct
import sys
import tempfile
import unittest
import zlib

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import compare_probe  # noqa: E402


def png(path, w, h, value):
    raw = b"".join(b"\x00" + bytes([value, value, value]) * w for _ in range(h))

    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body))
    with open(path, "wb") as fh:
        fh.write(b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0))
                 + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b""))


class CompareProbeTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()

    def probe(self, name, fastboot=False, luma=100, **override):
        sections = {
            "mods": {"minecraft": "1.21.1", "neoforge": "21.1.266", **({"fastboot": "2.0.0"} if fastboot else {})},
            "registry/minecraft:block": {"minecraft:air": "0", "minecraft:stone": "1"},
            "block_models": {"Block{minecraft:stone}": "SimpleBakedModel",
                             "Block{create:encased_fluid_pipe}[down=false]": "CTModel"},
            "packs_selected": ["vanilla", "mod_resources"] + (["mod/fastboot"] if fastboot else []),
            "sound": {"engine_loaded": "true"},
        }
        for k, v in override.items():
            if v is not None:
                sections[k.replace("__", "/")] = v
        sections.pop("registry/minecraft_block", None)
        shot = name.replace(".json", "-title.png")
        png(os.path.join(self.dir, shot), 8, 8, luma)
        data = {"format": "fbprobe/1", "status": "ok", "errors": {},
                "meta": {"loader": "neoforge", "minecraft": "1.21.1", "fastboot_present": fastboot},
                "timing": {}, "screenshot": {"file": shot}, "sections": sections}
        path = os.path.join(self.dir, name)
        with open(path, "w") as fh:
            json.dump(data, fh)
        return path

    def run_cmp(self, a, b):
        out = os.path.join(self.dir, "v.json")
        rc = compare_probe.main(["--a", *a, "--b", *b, "--json", out])
        with open(out) as fh:
            return rc, json.load(fh)

    def test_clean_with_allowed_fastboot_and_pipe_noise(self):
        a = self.probe("a.json")
        b = self.probe("b.json", fastboot=True, block_models={
            "Block{minecraft:stone}": "SimpleBakedModel",
            "Block{create:encased_fluid_pipe}[down=false]": "PipeAttachmentModel"})
        rc, v = self.run_cmp([a], [b])
        self.assertEqual(v["verdict"], "CLEAN")
        self.assertEqual(rc, 0)
        self.assertEqual(v["runs"][0]["allowed"], 3)

    def test_registry_id_change_is_unclean(self):
        a = self.probe("a.json")
        b2 = self.probe("b2.json", fastboot=True)
        with open(b2) as fh:
            d = json.load(fh)
        d["sections"]["registry/minecraft:block"]["minecraft:stone"] = "2"
        with open(b2, "w") as fh:
            json.dump(d, fh)
        rc, v = self.run_cmp([a], [b2])
        self.assertEqual(v["verdict"], "UNCLEAN")
        self.assertEqual(v["runs"][0]["differences"]["changed"], 1)
        self.assertEqual(rc, 1)

    def test_pack_order_change_is_unclean(self):
        a = self.probe("a.json")
        b = self.probe("b.json", packs_selected=["mod_resources", "vanilla"])
        _, v = self.run_cmp([a], [b])
        self.assertEqual(v["verdict"], "UNCLEAN")
        self.assertEqual(v["runs"][0]["differences"]["list"], 1)

    def test_reference_noise_is_ignored(self):
        a1 = self.probe("a1.json", sound={"engine_loaded": "true", "x": "1"})
        a2 = self.probe("a2.json", sound={"engine_loaded": "true", "x": "2"})
        b = self.probe("b.json", sound={"engine_loaded": "true", "x": "3"})
        _, v = self.run_cmp([a1, a2], [b])
        self.assertEqual(v["verdict"], "CLEAN")
        self.assertEqual(v["noise_keys"], 1)

    def test_black_screenshot_or_section_error_is_incomplete(self):
        a = self.probe("a.json")
        b = self.probe("b.json", luma=0)
        _, v = self.run_cmp([a], [b])
        self.assertEqual(v["verdict"], "INCOMPLETE")
        c = self.probe("c.json")
        with open(c) as fh:
            d = json.load(fh)
        d["status"], d["errors"] = "partial", {"atlases": "boom"}
        with open(c, "w") as fh:
            json.dump(d, fh)
        _, v = self.run_cmp([a], [c])
        self.assertEqual(v["verdict"], "INCOMPLETE")

    def test_summary_follows_detail_section(self):
        def with_mod(name, base_id, stone_id):
            reg = {"minecraft:air": "0", "minecraft:stone": stone_id, "lithostitched:x": base_id}
            return self.probe(name, registry__minecraft_block=None, **{
                "registry__minecraft:block": reg, "registries": {"minecraft:block": "size=3 h=" + base_id + stone_id}})
        a = with_mod("a.json", "2", "1")
        b = with_mod("b.json", "5", "1")   # only the allowed lithostitched id moved
        _, v = self.run_cmp([a], [b])
        self.assertEqual(v["verdict"], "CLEAN")
        c = with_mod("c.json", "5", "7")   # a vanilla id moved too: detail and summary both count
        _, v = self.run_cmp([a], [c])
        self.assertEqual(v["verdict"], "UNCLEAN")
        self.assertEqual(v["runs"][0]["differences"]["changed"], 2)

    def test_png_luma(self):
        path = os.path.join(self.dir, "x.png")
        png(path, 16, 9, 200)
        self.assertEqual(compare_probe.png_luma(path), (16, 9, 200.0))


if __name__ == "__main__":
    unittest.main()
