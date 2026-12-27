from __future__ import annotations

import json
import os
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest

PLAYGROUND = Path(__file__).resolve().parent
REPO = PLAYGROUND.parents[1]
DOTS_ASSETS = REPO / "apps" / "gui" / "app" / "src" / "main" / "assets" / "dots"
CLI = DOTS_ASSETS / "luma-dots"

if str(PLAYGROUND) not in sys.path:
    sys.path.insert(0, str(PLAYGROUND))

import lumadots


def _png_size(path: Path) -> tuple[int, int]:
    data = path.read_bytes()
    assert data[:8] == b"\x89PNG\r\n\x1a\n"
    assert data[12:16] == b"IHDR"
    return struct.unpack(">II", data[16:24])


class PreviewAndCliTest(unittest.TestCase):
    def _cli_env(self) -> dict[str, str]:
        env = os.environ.copy()
        env["LUMA_DOTS_ROOT"] = str(DOTS_ASSETS)
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        return env

    def _run_cli(self, *args: str, input_data: bytes = b"") -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, "-B", str(CLI), *args],
            env=self._cli_env(),
            input=input_data,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=20,
        )

    def test_vtd_proto_rev_is_13(self):
        self.assertEqual(lumadots.VTD_PROTO_REV, 13)

    def test_preview_draw_portrait_landscape_gestures_and_events(self):
        seen_taps = []
        seen_keys = []
        seen_sizes = []

        def draw(s, t):
            seen_sizes.append((s.width, s.height))
            seen_keys.extend(s.keys)
            for f in s.taps:
                seen_taps.append((round(f.x, 1), round(f.y, 1)))
            s.clear((10, 20, 30))
            s.circle(s.width * 0.5, s.height * 0.5, 10, (255, 100, 50))
            for f in s.fingers:
                s.light(f.x, f.y, 12, (80, 220, 255))

        with tempfile.TemporaryDirectory() as tmp:
            out = Path(tmp) / "shot.png"
            events = [
                {"frame": 2, "type": "touch_down", "id": 7, "x": 0.5, "y": 0.25},
                {"frame": 3, "type": "touch_move", "id": 7, "x": 0.6, "y": 0.35},
                {"frame": 4, "type": "touch_up", "id": 7, "x": 0.6, "y": 0.35},
                {"frame": 5, "type": "key", "key": "space"},
                {"frame": 6, "type": "resize", "cols": 40, "rows": 20},
            ]
            res = lumadots.preview_draw(draw, cols=32, rows=24, frames=10, events=events, out=out, scale=2)
            self.assertTrue(res["ok"])
            self.assertEqual(res["previewKind"], "dot-buffer")
            self.assertEqual(res["cols"], 40)
            self.assertEqual(res["rows"], 20)
            self.assertEqual(res["dotWidth"], 80)
            self.assertEqual(res["dotHeight"], 80)
            self.assertEqual(_png_size(out), (160, 160))
            self.assertTrue(res["nonBlack"])
            self.assertEqual(len(seen_taps), 1)
            self.assertIn(" ", seen_keys)
            self.assertIn((64, 96), seen_sizes)
            self.assertIn((80, 80), seen_sizes)

    def test_pure_python_fallback_without_numpy(self):
        code = """
import os, sys, tempfile
from pathlib import Path
sys.modules["numpy"] = None
sys.path.insert(0, os.environ["SDK_DIR"])
import lumadots
assert lumadots.HAS_NUMPY is False
def draw(s, t):
    s.clear((4, 8, 12))
    s.fade(0.5)
    s.dot(2, 2, (255, 255, 255))
    s.circle(s.width / 2, s.height / 2, 8, (240, 80, 20))
    s.line(1, 1, s.width - 2, s.height - 2, (20, 200, 255), width=2.0)
    s.light(s.width * 0.4, s.height * 0.4, 14, (80, 80, 200))
with tempfile.TemporaryDirectory() as tmp:
    out = Path(tmp) / "p.png"
    res = lumadots.preview_draw(draw, cols=16, rows=12, frames=6, gesture="pinch", out=out)
    assert res["ok"] and res["nonBlack"] and res["numpy"] is False
    assert out.is_file() and out.stat().st_size > 100
    scr = lumadots.Screen(8, 8, 0.1, 0.46)
    try:
        _ = scr.px
    except RuntimeError as exc:
        assert "numpy" in str(exc).lower()
    else:
        raise AssertionError("expected RuntimeError when accessing s.px without numpy")
"""
        env = os.environ.copy()
        env["SDK_DIR"] = str(DOTS_ASSETS / "sdk")
        proc = subprocess.run([sys.executable, "-B", "-c", code], env=env, capture_output=True, text=True)
        self.assertEqual(proc.returncode, 0, proc.stderr)

    def test_cli_skill_capabilities_and_examples(self):
        p_skill = self._run_cli("skill")
        self.assertEqual(p_skill.returncode, 0, p_skill.stderr)
        self.assertIn("luma-dots preview", p_skill.stdout.decode("utf-8"))

        p_caps = self._run_cli("capabilities", "--json")
        self.assertEqual(p_caps.returncode, 0, p_caps.stderr)
        caps = json.loads(p_caps.stdout.decode("utf-8"))
        self.assertTrue(caps["ok"])
        self.assertTrue(caps["sdkReady"])
        self.assertEqual(caps["terminal"]["state"], "unprobed")
        self.assertFalse(caps["terminal"]["interactive"])

        p_ex = self._run_cli("examples", "--json")
        self.assertEqual(p_ex.returncode, 0, p_ex.stderr)
        ex = json.loads(p_ex.stdout.decode("utf-8"))
        self.assertTrue(ex["ok"])
        ids = {item["id"]: item["runnable"] for item in ex["examples"]}
        for expected in ("dots-knead", "dots-pet-next", "dots-ripple", "dots-life", "dots-sand", "luma-dotplay"):
            self.assertTrue(ids.get(expected), f"missing or non-executable example: {expected}")

    def test_cli_preview_portrait_landscape_and_error_guards(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            portrait_py = tmp_dir / "toy.dots.py"
            portrait_py.write_text(
                "import lumadots\n"
                "def draw(s, t):\n"
                "    s.clear((8, 12, 24))\n"
                "    s.circle(s.width * 0.5, s.height * 0.5, 16, (0, 220, 255))\n"
                "lumadots.run(draw, fps=30)\n",
                encoding="utf-8",
            )
            out1 = tmp_dir / "portrait.png"
            p1 = self._run_cli("preview", str(portrait_py), "--out", str(out1), "--frames", "10", "--gesture", "tap", "--json")
            self.assertEqual(p1.returncode, 0, p1.stderr)
            r1 = json.loads(p1.stdout.decode("utf-8"))
            self.assertTrue(r1["ok"])
            self.assertEqual((r1["cols"], r1["rows"]), (64, 48))
            self.assertEqual(_png_size(out1), (128, 192))
            self.assertEqual(r1["previewKind"], "dot-buffer")

            land_py = tmp_dir / "land.dots.py"
            land_py.write_text(
                "import lumadots\n"
                "lumadots.run(lambda s, t: s.circle(20, 20, 8, (255, 80, 40)), landscape=True)\n",
                encoding="utf-8",
            )
            out2 = tmp_dir / "land.png"
            p2 = self._run_cli("preview", str(land_py), "--out", str(out2), "--frames", "4", "--json")
            self.assertEqual(p2.returncode, 0, p2.stderr)
            r2 = json.loads(p2.stdout.decode("utf-8"))
            self.assertEqual((r2["cols"], r2["rows"]), (96, 32))
            self.assertEqual(_png_size(out2), (192, 128))

            hang_py = tmp_dir / "hang.dots.py"
            hang_py.write_text("import time\nwhile True:\n    time.sleep(0.2)\n", encoding="utf-8")
            p_hang = self._run_cli("preview", str(hang_py), "--out", str(tmp_dir / "h.png"), "--timeout", "1", "--json")
            self.assertNotEqual(p_hang.returncode, 0)
            self.assertIn("timed out", json.loads(p_hang.stdout.decode("utf-8"))["error"])

            noop_py = tmp_dir / "noop.dots.py"
            noop_py.write_text("x = 1 + 1\n", encoding="utf-8")
            p_noop = self._run_cli("preview", str(noop_py), "--out", str(tmp_dir / "n.png"), "--json")
            self.assertNotEqual(p_noop.returncode, 0)
            self.assertIn("lumadots.run()", json.loads(p_noop.stdout.decode("utf-8"))["error"])

    def test_cli_run_hold_on_error_behavior(self):
        with tempfile.TemporaryDirectory() as tmp:
            ok_py = Path(tmp) / "ok.dots.py"
            ok_py.write_text("print('clean-ok')\n", encoding="utf-8")
            p_ok = self._run_cli("run", "--hold-on-error", str(ok_py))
            self.assertEqual(p_ok.returncode, 0, p_ok.stderr)
            self.assertIn(b"clean-ok", p_ok.stdout)
            self.assertNotIn(b"press any key", p_ok.stderr)

            bad_py = Path(tmp) / "bad.dots.py"
            bad_py.write_text("raise ValueError('boom-from-dots')\n", encoding="utf-8")
            p_bad = self._run_cli("run", "--hold-on-error", "--", str(bad_py))
            self.assertNotEqual(p_bad.returncode, 0)
            self.assertIn(b"boom-from-dots", p_bad.stderr)
            self.assertIn(b"press any key to close", p_bad.stderr)
            self.assertIn(b"\x1b[?1049l", p_bad.stdout)

            p_ex_help = self._run_cli("run", "--example", "luma-dotplay", "--", "--help")
            self.assertEqual(p_ex_help.returncode, 0, p_ex_help.stderr)
            self.assertIn(b"usage:", p_ex_help.stdout.lower())


if __name__ == "__main__":
    unittest.main()
