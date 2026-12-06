"""Tests for gw_smoke.py's verdicts (run: python -m unittest discover -s tools/validation -p 'test_*.py').

Synthetic case directories (meta.json, latest.log, fbval.json) for the review's finding 1: a correct
launch logs 4/4 (6/6 only on the NeoForge 1.21.x jar; the prefetch Main hook since P2a), starts sound normally and has no
deferral line; the old M4-M7 gate rejected exactly that."""
import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(__file__))
import gw_smoke as g  # noqa: E402

SOUND = "[Render thread/INFO] [com.mojang.blaze3d.audio.Library/]: OpenAL initialized on device No Output\n" \
        "[Render thread/INFO] [net.minecraft.client.sounds.SoundEngine/SOUNDS]: Sound engine started\n" \
        "[Render thread/INFO] [fbval/]: [fbval] t=9000 f=300 QUIT\n"


def selfcheck(n, details):
    labels = ", ".join(f"hook{i}" for i in range(n))
    return f"[Render thread/INFO] [FastBoot/]: FastBoot 2.0.0 self-check OK: {n}/{n} hooks applied [{labels}]; {details}\n"


def fastboot_lines(loader, n, outcome, at=None, neo=None):
    details = "completion in tick(); startup fade: " + outcome
    if at is not None:
        details += "; AT target cache: " + at
    if neo is not None:
        details += "; NeoForge overlay: " + neo
    text = "[main/INFO] [FastBoot/]: FastBoot 2.0.0 loaded (enabled; skip_startup_fade=true, at_target_cache=true); " \
           f"{n} hooks expected: [...]\n"
    if at is not None:
        text += f"[main/INFO] [FastBoot/]: FastBoot: access-transformer target cache {at.split(' (')[0]} (x) [at mixin config load].\n"
    text += f"[Render thread/INFO] [FastBoot/]: FastBoot: first startup load finished; {outcome}.\n"
    return text + selfcheck(n, details)


def overlay(id_, cls, ms, frames, callbacks=("ok",), fade_in=False, in_ctor=True, by=None, clock=900000):
    return {"id": id_, "class": cls, "fade_in": fade_in, "built_in_game_constructor": in_ctor, "game_millis_at_callback": clock,
            "callbacks": [f"t=1 f=1 {c}" for c in callbacks], "screen_inits_after_callback": 1,
            "removed_by": by or (cls + ".render"), "ms_callback_to_removal": ms, "frames_callback_to_removal": frames}


def fbval(overlays, finish=None, title=12000, icon="400x400", reloads=(), problems=()):
    ok = sum(1 for o in overlays for c in o["callbacks"] if c.endswith("ok"))
    return {"title_ms": title, "world_ms": -1, "overlays": list(overlays), "reloads": list(reloads),
            "finish_reloads": [1] * (ok if finish is None else finish), "problems": list(problems),
            "events": ["t=1 f=1 TITLE", "t=2 f=2 QUIT"], "checks": {"icon": icon}}


class VerdictTest(unittest.TestCase):
    def case(self, spec, log, fb, crash=(), config=True):
        d = tempfile.mkdtemp()
        self.addCleanup(lambda: __import__("shutil").rmtree(d))
        meta = {"case": g.parse_case(spec), "crash_reports": list(crash), "ended": "exited rc=0", "config_written": config}
        for name, value in (("meta.json", json.dumps(meta)), ("latest.log", log),
                            ("fbval.json", None if fb is None else json.dumps(fb))):
            if value is not None:
                with open(os.path.join(d, name), "w", encoding="utf-8") as fh:
                    fh.write(value)
        res = g.evaluate(d)
        return res, [c["name"] for c in res["checks"] if not c["ok"]]

    def test_fabric_26_three_hooks_normal_sound_passes(self):
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        res, failed = self.case("fabric-26.3:on:boot", log, fbval([overlay(1, "net.minecraft.client.gui.screens.LoadingOverlay", 20, 1)]))
        self.assertTrue(res["pass"], failed)

    def test_five_hooks_rejected_outside_neoforge_121(self):
        log = SOUND + fastboot_lines("fabric", 6, g.OUTCOME["skipped"])
        _, failed = self.case("fabric-26.3:on:boot", log, fbval([overlay(1, "x.LoadingOverlay", 20, 1)]))
        self.assertIn("selfcheck", failed)

    def test_neoforge_121_five_hooks_early_window_own_path(self):
        log = SOUND + fastboot_lines("neoforge", 6, g.OUTCOME["skipped"],
                                     at="not applicable (no FML 10+ access-transformer class processor; NeoForge 21.1-21.8)",
                                     neo="own fadeOutStart")  # early window on, 21.1
        fb = fbval([overlay(1, "net.neoforged.neoforge.client.loading.NeoForgeLoadingOverlay", 30, 2)])
        res, failed = self.case("neoforge-1.21.1:on:boot:ew", log, fb)
        self.assertTrue(res["pass"], failed)
        _, failed = self.case("neoforge-1.21.1:on:boot:ew", log.replace("6/6", "4/4"), fb)
        self.assertIn("selfcheck", failed)

    def test_sound_deferral_line_fails(self):
        log = SOUND + "[Render thread/INFO] [FastBoot/]: Deferring SoundEngine.reload() until the title screen\n" \
            + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        _, failed = self.case("fabric-1.21.1:on:boot", log, fbval([overlay(1, "net.minecraft.class_425", 20, 1)]))
        self.assertIn("no_sound_deferral", failed)

    def test_fade_capped_by_young_game_clock(self):
        # 1.21.x: Util.getMillis() is GLFW time; done 1571 ms after window creation -> removal 429 ms later is right
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        res, failed = self.case("fabric-1.21.1:on:boot", log, fbval([overlay(1, "net.minecraft.class_425", 429, 26, clock=1571)]))
        self.assertTrue(res["pass"], failed)
        _, failed = self.case("fabric-1.21.1:on:boot", log, fbval([overlay(1, "net.minecraft.class_425", 1900, 110, clock=1571)]))
        self.assertIn("startup_fade_skipped", failed)

    def test_no_sound_start_fails(self):
        log = fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        _, failed = self.case("fabric-1.21.1:on:boot", log, fbval([overlay(1, "net.minecraft.class_425", 20, 1)]))
        self.assertIn("sound_engine_started", failed)

    def test_title_needs_fbval_not_the_selfcheck(self):
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        _, failed = self.case("fabric-26.3:on:boot", log, fbval([overlay(1, "x.LoadingOverlay", 20, 1)], title=-1))
        self.assertIn("milestone_title", failed)
        _, failed = self.case("fabric-26.3:on:boot", log, None)
        self.assertIn("fbval_quit", failed)

    def test_at_status_must_be_active_from_hits(self):
        base = SOUND
        fb = fbval([overlay(1, "x.LoadingOverlay", 20, 1)])
        active = "active (900 targets; 41234 hits, 3 rebuilds, 64/64 hits re-checked)"
        res, failed = self.case("neoforge-26.3:on:boot", base + fastboot_lines("neoforge", 4, g.OUTCOME["skipped"], at=active), fb)
        self.assertTrue(res["pass"], failed)
        idle = "installed, not observed active (900 targets; 0 hits, 0 rebuilds, 0/64 hits re-checked; no cache hit since installation)"
        _, failed = self.case("neoforge-26.3:on:boot", base + fastboot_lines("neoforge", 4, g.OUTCOME["skipped"], at=idle), fb)
        self.assertIn("at_status", failed)
        na = "not applicable (no FML 10+ access-transformer class processor; NeoForge 21.1-21.8)"
        _, failed = self.case("neoforge-1.21.10:on:boot", base + fastboot_lines("neoforge", 6, g.OUTCOME["skipped"], at=na,
                                                                                  neo="vanilla fadeOutStart"), fb)
        self.assertIn("at_status", failed)

    def test_off_arm_needs_full_fade(self):
        log = SOUND + "[main/INFO] [FastBoot/]: FastBoot 2.0.0 disabled (fastboot.enabled=false): 0 hooks applied.\n"
        res, failed = self.case("fabric-1.21.1:off:boot", log, fbval([overlay(1, "net.minecraft.class_425", 2050, 120)]))
        self.assertTrue(res["pass"], failed)
        _, failed = self.case("fabric-1.21.1:off:boot", log, fbval([overlay(1, "net.minecraft.class_425", 40, 2)]))
        self.assertIn("startup_full_fade", failed)

    def test_on_arm_needs_skip_and_later_full_fade(self):
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        slow = fbval([overlay(1, "x.LoadingOverlay", 2040, 120)])
        _, failed = self.case("fabric-26.3:on:boot", log, slow)
        self.assertIn("startup_fade_skipped", failed)
        shortened_later = fbval([overlay(1, "x.LoadingOverlay", 20, 1), overlay(2, "x.LoadingOverlay", 30, 1, fade_in=True,
                                                                                 in_ctor=False)])
        _, failed = self.case("fabric-26.3:on:boot", log, shortened_later)
        self.assertIn("later_overlays_full_fade", failed)

    def test_callbacks_and_finish_reload_exactly_once(self):
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        _, failed = self.case("fabric-26.3:on:boot", log, fbval([overlay(1, "x.LoadingOverlay", 20, 1, callbacks=("ok", "ok"))]))
        self.assertIn("startup_callback_once", failed)
        _, failed = self.case("fabric-26.3:on:boot", log, fbval([overlay(1, "x.LoadingOverlay", 20, 1)], finish=2))
        self.assertIn("finish_reload_once_per_success", failed)

    def test_failed_startup_keeps_vanilla_and_recovers(self):
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["reload_failed"])
        fb = fbval([overlay(1, "x.LoadingOverlay", None, None, callbacks=("error:IllegalStateException",),
                            by="net.minecraft.client.Minecraft.reloadResourcePacks"),
                    overlay(2, "x.LoadingOverlay", 2010, 120, in_ctor=False)])
        res, failed = self.case("fabric-26.3:on:failstart", log, fb)
        self.assertTrue(res["pass"], failed)
        fb["overlays"][1]["ms_callback_to_removal"] = 15
        _, failed = self.case("fabric-26.3:on:failstart", log, fb)
        self.assertIn("recovery_overlay_vanilla", failed)

    def test_crash_and_mixin_errors_fail(self):
        log = SOUND + fastboot_lines("fabric", 4, g.OUTCOME["skipped"])
        fb = fbval([overlay(1, "x.LoadingOverlay", 20, 1)])
        _, failed = self.case("fabric-26.3:on:boot", log, fb, crash=("crash-1.txt",))
        self.assertIn("no_crash_report", failed)
        _, failed = self.case("fabric-26.3:on:boot", log + "org.spongepowered.asm.mixin.injection.throwables."
                                                           "InvalidInjectionException: Critical injection failure\n", fb)
        self.assertIn("no_mixin_error", failed)

    def test_expected_hooks_and_at_table(self):
        self.assertEqual([g.expected_hooks("neoforge", "1.21.1"), g.expected_hooks("neoforge", "1.21.11"),
                          g.expected_hooks("neoforge", "26.1.2"), g.expected_hooks("fabric", "1.21.1"),
                          g.expected_hooks("fabric", "26.3")], [6, 6, 4, 4, 4])
        self.assertEqual([g.at_expected("neoforge", v) for v in ("1.21.1", "1.21.5", "1.21.8", "1.21.10", "1.21.11",
                                                                 "26.1.2", "26.2", "26.3")],
                         ["not applicable"] * 3 + ["active"] * 5)
        self.assertIsNone(g.at_expected("fabric", "26.3"))

    def test_servers_dat_and_pack_options(self):
        data = g.nbt_servers_dat("127.0.0.1:25565", "fbval")
        self.assertTrue(data.startswith(b"\x0a\x00\x00\x09\x00\x07servers\x0a\x00\x00\x00\x01"))
        self.assertIn(b"acceptTextures\x01", data)
        text = g.set_option_list("lang:en_us\nresourcePacks:[\"vanilla\"]\n", "resourcePacks", ["vanilla", g.PACK_ID])
        self.assertIn('resourcePacks:["vanilla","file/fbval-pack.zip"]', text)
        self.assertIn('incompatibleResourcePacks:[]', g.set_option_list(text, "incompatibleResourcePacks", []))


if __name__ == "__main__":
    unittest.main()
