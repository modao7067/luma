#!/usr/bin/env python3
import base64
import dataclasses
import json
import os
import pty
import re
import select
import shlex
import struct
import subprocess
import sys
import tempfile
import termios
import time
import unittest
import uuid
import zlib
from fcntl import ioctl
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import luma_dotplay as core
import lumadots
import test_dotplay_vtd as vtd
from dots_life import Life
from dots_ripple import Ripple

FENCE = re.compile(rb"\x1b_Lv=1,a=k,i=(\d+)\x1b\\")
BLOCK = re.compile(rb"\x1b_L(v=1,a=[tf][^;]*);([^\x1b]*)\x1b\\")
CAPS = core.Capabilities(
    ok=True,
    layouts=frozenset(("2x4", "1x2")),
    frame_update=True,
    zlib=True,
    orient=True,
    ui_ack=True,
    no_cursor_move=True,
    ambient_bg=True,
)


class Clock:
    now = 0.0

    def __call__(self):
        return self.now


class Terminal:
    def __init__(self, clock, size=(20, 10, 200, 200), ack=True):
        self.clock = clock
        self.size = size
        self.ack = ack
        self.inputs = []
        self.replies = b""
        self.output = bytearray()

    def winsize(self):
        return self.size

    def write(self, data):
        self.output += data
        if self.ack:
            self.replies += b"".join(m[0] for m in FENCE.finditer(data))
            self.replies += b"\x1b[?62c" * data.count(core.DA1_QUERY)

    def read(self, timeout):
        while self.inputs and self.inputs[0][0] <= self.clock.now + 1e-9:
            self.replies += self.inputs.pop(0)[1]
        if not self.replies:
            self.clock.now += timeout
            return b""
        data, self.replies = self.replies, b""
        return data


def play(draw, terminal, clock, caps=CAPS, fps=20):
    app = lumadots._App(
        draw, terminal, caps, fps, 0.10, 0.42, 1.0, ("q", "esc"), clock=clock
    )
    app.play()
    return app


def blocks(output):
    frames = []
    for match in BLOCK.finditer(bytes(output)):
        fields = dict(item.split("=") for item in match[1].decode().split(","))
        if fields["n"] == "0":
            frames.append((fields, bytearray()))
        frames[-1][1].extend(base64.b64decode(match[2]))
    return [
        (fields, zlib.decompress(data) if fields.get("z") == "1" else bytes(data))
        for fields, data in frames
    ]


class ScreenTest(unittest.TestCase):
    def test_primitives_stay_inside_and_land_where_asked(self):
        s = lumadots.Screen(20, 12, 0.1, 0.42)
        s.circle(10, 6, 2, (200, 100, 50))
        np.testing.assert_allclose(s.px[6, 10], (200, 100, 50))
        self.assertEqual(s.px[0, 0].sum(), 0)
        s.clear()
        s.line(2, 3.5, 17, 3.5, (255, 255, 255))
        self.assertTrue((s.px[3, 3:16] > 250).all())
        self.assertEqual(s.px[8].sum(), 0)
        for x, y in ((-50, -50), (0, 0), (19.9, 11.9), (500, 5)):
            s.circle(x, y, 3, (255, 0, 0))
            s.light(x, y, 4, (0, 255, 0))
            s.line(x, y, x, y, (0, 0, 255))
            s.dot(x, y, (1, 2, 3))
        self.assertEqual(len(s.to_bytes()), 20 * 12 * 3)
        s.px = np.zeros((3, 3, 3))
        with self.assertRaisesRegex(ValueError, "expected"):
            s.to_bytes()


class LoopTest(unittest.TestCase):
    def test_finger_lives_for_one_drawn_frame_on_tap_and_follows_drag(self):
        clock = Clock()
        terminal = Terminal(clock)
        terminal.inputs = [
            (0.12, b"\x1b[<0;101;101M\x1b[<0;101;101m"),
            (0.32, b"\x1b[<0;11;21M"),
            (0.42, b"\x1b[<32;51;"),
            (0.44, b"41M"),
            (0.62, b"\x1b[<0;51;41m"),
            (0.72, b"\x1b[<65;1;1M\x1b[<65;1;1M\x1b[<64;1;1M"),
            (0.82, b"\x1b[A\x1bOCx"),
            (0.92, b"\x1b"),
        ]
        seen, scrolls, keys = [], [], []

        def draw(s, t):
            seen.append(
                [(f.id, round(f.x, 1), round(f.y, 1), f.down) for f in s.fingers]
            )
            scrolls.append(s.scroll)
            keys.extend(s.keys)

        play(draw, terminal, clock)
        touched = [frame for frame in seen if frame]
        self.assertEqual(touched[0], [(0, 20.1, 20.1, True)])
        self.assertEqual([f[0][0] for f in touched].count(0), 1)
        self.assertEqual(touched[1], [(1, 2.1, 4.1, True)])
        self.assertIn([(1, 10.1, 8.1, False)], touched)
        self.assertEqual(seen[-1], [])
        self.assertEqual(sum(scrolls), 1)
        self.assertEqual(keys, ["up", "right", "x"])

    def test_first_places_then_updates_and_style_is_sent_only_on_change(self):
        clock = Clock()
        terminal = Terminal(clock)

        def draw(s, t):
            s.clear((s.frame, 0, 0))
            if s.frame == 2:
                s.glow, s.dot_radius = 0.0, 0.30
            if s.frame == 4:
                s.quit()

        play(draw, terminal, clock)
        frames = blocks(terminal.output)
        self.assertEqual([f["a"] for f, _ in frames], ["t", "f", "f", "f", "f"])
        self.assertEqual(
            [(f.get("b"), f.get("d")) for f, _ in frames],
            [("26", "42"), (None, None), ("0", "30"), (None, None), (None, None)],
        )
        self.assertEqual([data[0] for _, data in frames], [0, 1, 2, 3, 4])
        self.assertEqual((frames[0][0]["c"], frames[0][0]["r"]), ("20", "10"))

    def test_hdr_is_sent_only_when_asked_and_advertised(self):
        for asked, advertised, expected in (
            (None, True, [None, None]),
            (3.0, True, ["30", None]),
            (3.0, False, [None, None]),
        ):
            clock = Clock()
            terminal = Terminal(clock)
            caps = dataclasses.replace(CAPS, hdr=advertised)
            app = lumadots._App(
                lambda s, t: s.quit() if s.frame else None,
                terminal, caps, 20, 0.1, 0.46, None, ("q",), clock=clock, hdr=asked,
            )
            app.play()
            got = [f.get("h") for f, _ in blocks(terminal.output)]
            self.assertEqual(got, expected)

    def test_resize_settles_then_replaces_with_new_state(self):
        clock = Clock()
        terminal = Terminal(clock)
        sizes = []

        def draw(s, t):
            if s.resized:
                sizes.append((s.width, s.height))
            if s.frame == 5:
                terminal.size = (30, 6, 300, 120)
            if s.frame == 14:
                s.quit()

        play(draw, terminal, clock)
        self.assertEqual(sizes, [(40, 40), (60, 24)])
        self.assertEqual([f["a"] for f, _ in blocks(terminal.output)].count("t"), 2)

    def test_stops_drawing_while_ui_is_away_and_resumes(self):
        clock = Clock()
        terminal = Terminal(clock, ack=False)
        times = []

        def draw(s, t):
            times.append((clock.now, t))
            if s.frame == 4:
                s.quit()

        original = terminal.read

        def read(timeout):
            if clock.now > 30 and not terminal.ack:
                terminal.ack = True
                last = FENCE.findall(bytes(terminal.output))[-1]
                terminal.replies += b"\x1b_Lv=1,a=k,i=" + last + b"\x1b\\"
            return original(timeout)

        terminal.read = read
        play(draw, terminal, clock)
        self.assertEqual(len(times), 5)
        self.assertGreater(times[2][0], 30)
        self.assertLess(times[2][1], 1)

    def test_plain_terminal_uses_cells_and_ansi(self):
        clock = Clock()
        terminal = Terminal(clock)
        terminal.inputs = [(0.05, b"\x1b[<0;20;1M\x1b[<0;20;1m"), (0.3, b"q")]
        taps = []
        play(lambda s, t: taps.extend(s.taps), terminal, clock, core.Capabilities())
        self.assertEqual([(f.x, f.y) for f in taps], [(39.0, 2.0)])
        self.assertNotIn(b"\x1b_L", terminal.output)


class ToyTest(unittest.TestCase):
    def drive(self, toy, frames, taps=(), keys=(), size=(80, 48), resize_at=None):
        s = lumadots.Screen(*size, 0.1, 0.42)
        shots = []
        for index in range(frames):
            if index == resize_at:
                s._resize(size[1], size[0])
            s.dt = 1 / 30
            s.fingers = [lumadots.Finger(0, *taps[index])] if index in taps else []
            s.keys = [" "] if index in keys else []
            toy.draw(s, index / 30)
            s.to_bytes()
            s.resized = False
            s.frame += 1
            shots.append(s.px.copy())
        return shots

    def test_ripple_moves_outward_and_survives_resize(self):
        toy = Ripple(seed=1)
        self.drive(toy, 12, taps={2: (40, 24)})
        self.assertGreater(np.abs(toy.level[24, 50:62]).max(), 0.05)
        self.assertLess(np.abs(toy.level[:, :6]).max(), 0.01)
        self.drive(Ripple(seed=1), 400, taps={3: (0, 0)}, resize_at=20)

    def test_life_follows_conway_rules_and_inherits_color(self):
        toy = Life(seed=1)
        toy.soup(9, 9)
        toy.alive[:] = False
        toy.alive[4, 3:6] = True
        toy.color[4, 3:6] = (30, 60, 90)
        before = toy.alive.copy()
        toy.step()
        np.testing.assert_array_equal(toy.alive, before.T)
        np.testing.assert_allclose(toy.color[3, 4], (30, 60, 90), rtol=1e-5)
        toy.step()
        np.testing.assert_array_equal(toy.alive, before)

    def test_movie_plays_loops_holds_stills_and_feeds_life(self):
        with tempfile.TemporaryDirectory() as temp:
            clip, still = f"{temp}/clip.mkv", f"{temp}/still.png"
            make = ["/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i"]
            subprocess.check_call(
                make + ["color=red:s=64x64:d=0.5:r=10,format=rgb24", "-vf",
                        "geq=r=20*N:g=0:b=0", "-c:v", "ffv1", clip]
            )
            subprocess.check_call(
                make + ["color=blue:s=64x32", "-frames:v", "1", still]
            )
            movie = lumadots.Movie(clip, fps=10)
            levels = [int(movie.read(16, 8, i / 10)[0, 0, 0]) for i in range(12)]
            np.testing.assert_allclose(
                levels, [0, 10, 20, 30, 40] * 2 + [0, 10], atol=2
            )
            self.assertEqual(movie.read(8, 16, 1.2).shape, (16, 8, 3))
            movie.close()

            picture = lumadots.Movie(still)
            for index in range(20):
                self.assertGreater(picture.read(8, 8, index)[4, 4, 2], 240)
            self.assertIsNone(picture.source)
            self.assertEqual(picture.read(12, 8, 21).shape, (8, 12, 3))
            picture.close()

            movie = lumadots.Movie(clip, fps=10)
            toy = Life(movie, seed=1)
            self.drive(toy, 60, taps={5: (9, 9)}, keys=(20, 30), resize_at=40)
            self.assertTrue(toy.watching)
            movie.close()


TOY = """
import json, sys
sys.path.insert(0, {here!r})
from lumadots import run
log = open({log!r}, "a", buffering=1)
def draw(s, t):
    if s.resized:
        log.write(json.dumps(["size", s.width, s.height]) + "\\n")
        s.clear((9, 8, 7))
    for f in s.taps:
        log.write(json.dumps(["tap", round(f.x, 2), round(f.y, 2)]) + "\\n")
        s.clear((201, 102, 53))
        s.glow = 0.2
run(draw{options})
"""


class RealTerminalTest(unittest.TestCase):
    def test_pty_fallback_quits_and_restores_terminal(self):
        with tempfile.TemporaryDirectory() as temp:
            script, log = f"{temp}/toy.py", f"{temp}/log"
            Path(script).write_text(TOY.format(here=str(HERE), log=log, options=""))
            for key, crash in ((b"q", False), (b"\x03", False), (b"", True)):
                if crash:
                    Path(script).write_text(
                        Path(script).read_text().replace(
                            "def draw(s, t):", "def draw(s, t):\n    if t > 0.3: 1 / 0"
                        )
                    )
                master, slave = pty.openpty()
                ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 24, 80, 0, 0))
                before = termios.tcgetattr(slave)
                process = subprocess.Popen(
                    [sys.executable, script], stdin=slave, stdout=slave,
                    stderr=subprocess.PIPE, start_new_session=True,
                    preexec_fn=lambda: ioctl(0, termios.TIOCSCTTY, 0),
                )
                output, sent, deadline = b"", False, time.monotonic() + 8
                dropped = False
                while process.poll() is None and time.monotonic() < deadline:
                    if select.select([master], [], [], 0.05)[0]:
                        chunk = os.read(master, 65536)
                        output += chunk
                        queries = chunk.count(b"\x1b[c")
                        if queries and not dropped and "⣿".encode() in output:
                            dropped = True
                            queries -= 1
                        os.write(master, b"\x1b[?62c" * queries)
                    if not sent and output.count("⣿".encode()) > 4000:
                        os.write(master, key)
                        sent = True
                self.assertIsNotNone(process.poll(), (key, crash, sent, output[-200:]))
                code = process.wait()
                while select.select([master], [], [], 0)[0]:
                    output += os.read(master, 65536)
                errors = process.stderr.read()
                process.stderr.close()
                self.assertEqual(code, 1 if crash else 0, errors)
                self.assertEqual(b"ZeroDivisionError" in errors, crash)
                self.assertEqual(termios.tcgetattr(slave), before)
                self.assertTrue(output.endswith(core.EXIT_ALT_SCREEN + core.SHOW_CURSOR))
                self.assertIn(b"\x1b[?1002l", output)
                os.close(master)
                os.close(slave)

    @unittest.skipUnless(vtd.DAEMON.exists(), "luma-vtd is not built")
    def test_real_luma_vtd_tap_style_rotation_reattach_and_quit(self):
        with vtd.daemon() as (root, name, token, abi, control):
            script, log, status, go = (
                root / leaf for leaf in ("toy.py", "log", "status", "go")
            )
            script.write_text(
                TOY.format(here=str(HERE), log=str(log), options=", landscape=True")
            )
            window = uuid.uuid4().hex
            vtd.create_window(
                control,
                window,
                f"while [ ! -f {go} ]; do sleep 0.02; done; "
                f"python3 -B {shlex.quote(str(script))}; printf $? > {status}",
            )
            ui, _ = vtd.attach(name, token, abi, window, 1, True)
            buffer, acked = bytearray(), 0

            def until(done, generation):
                nonlocal acked
                deadline = time.monotonic() + 8
                while not done():
                    self.assertLess(time.monotonic(), deadline, bytes(buffer[-300:]))
                    kind, _, payload = vtd.receive_frame(ui)
                    self.assertEqual(kind, 8)
                    if payload[12] != 1:
                        continue
                    buffer.extend(payload[13:])
                    fences = list(FENCE.finditer(buffer))
                    for fence in fences[acked:]:
                        send(fence[0], generation)
                    acked = len(fences)

            def send(data, generation):
                ui.sendall(vtd.pack(9, struct.pack("<I", generation) + data))

            def resize(columns, rows, generation):
                ui.sendall(vtd.pack(10, struct.pack(
                    "<IHHHHH", generation, columns, rows, 10, 20, columns * 10
                )))

            def lines():
                return [json.loads(x) for x in log.read_text().splitlines()]

            go.touch()
            until(lambda: b"a=o,m=landscape" in buffer, 1)
            resize(100, 30, 1)
            until(lambda: acked > 3, 1)
            self.assertIn(b"\x1b[?1002h\x1b[?1016h", buffer)
            self.assertIn(b"a=t,i=1,c=100,r=30,", buffer)
            self.assertEqual(lines(), [["size", 200, 120]])

            send(b"\x1b[<0;505;301M\x1b[<0;505;301m", 1)
            until(lambda: b",b=51,d=46," in buffer, 1)
            self.assertEqual(lines()[-1], ["tap", 100.9, 60.1])
            target = acked + 3
            until(lambda: acked > target, 1)

            ui.close()
            ui, snapshot = vtd.attach(name, token, abi, window, 2, True)
            self.assertIn(bytes((201, 102, 53)) * 500, snapshot)
            buffer.clear()
            acked = 0
            resize(60, 40, 2)
            until(lambda: b"a=t,i=1,c=60,r=40," in buffer and acked > 3, 2)
            self.assertEqual(lines()[-1], ["size", 120, 160])

            send(b"q", 2)
            until(lambda: core.EXIT_ALT_SCREEN in buffer, 2)
            self.assertIn(b"a=o,m=auto", buffer)
            self.assertIn(b"\x1b[?1016l\x1b[?1002l", buffer)
            self.assertEqual(vtd.wait_file(status), "0")
            ui.close()


class ProtocolV10Test(unittest.TestCase):
    def test_caps_parse_v10_and_legacy(self):
        full = (
            b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,"
            b"b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1\x1b\\\x1b[?62c"
        )
        c = lumadots.parse_probe_reply(full)
        self.assertTrue(c.ok)
        self.assertEqual(c.layouts, frozenset(("2x4", "1x2")))
        self.assertTrue(c.text_ink and c.raw_touch and c.haptics and c.audio)
        self.assertTrue(c.round_dots and c.halftone and c.hdr and c.effects)

        legacy = b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,z=1\x1b\\\x1b[?62c"
        c2 = lumadots.parse_probe_reply(legacy)
        self.assertTrue(c2.ok and c2.frame_update and c2.zlib)
        self.assertFalse(c2.text_ink or c2.raw_touch or c2.haptics or c2.audio)


        after_da1 = b"\x1b[?62c" + full
        self.assertFalse(lumadots.parse_probe_reply(after_da1).ok)

    def test_raw_touch_apc_parsing_and_rejection(self):
        self.assertEqual(lumadots.raw_touch_seq(True), b"\x1b_Lv=1,a=m,e=1\x1b\\")
        self.assertEqual(lumadots.raw_touch_seq(False), b"\x1b_Lv=1,a=m,e=0\x1b\\")

        ev = lumadots.parse_touch_apc(b"Lv=1,a=u,p=3,s=d,x=120.5,y=240.25,w=1080,h=1920")
        self.assertEqual(ev, lumadots.TouchEvent(3, "d", 120.5, 240.25, 1080.0, 1920.0))


        ev2 = lumadots.parse_touch_apc(b"La=u,v=1,h=500,w=400,y=10,x=20,s=c,p=0,z=9")
        self.assertEqual(ev2, lumadots.TouchEvent(0, "c", 20.0, 10.0, 400.0, 500.0))


        for bad in (
            b"Lv=1,a=k,i=1",
            b"Lv=2,a=u,p=0,s=d,x=1,y=1,w=10,h=10",
            b"Lv=1,a=u,p=-1,s=d,x=1,y=1,w=10,h=10",
            b"Lv=1,a=u,p=0,s=x,x=1,y=1,w=10,h=10",
            b"Lv=1,a=u,p=0,s=d,x=1,y=1,w=0,h=10",
            b"Lv=1,a=u,p=0,s=d,x=1,y=1,w=10,h=-5",
            b"Lv=1,a=u,p=0,s=d,x=nan,y=1,w=10,h=10",
            b"Lv=1,a=u,p=0,p=1,s=d,x=1,y=1,w=10,h=10",
            b"Lv=1,a=u,p=0,s=d,x=1,y=1,w=10",
        ):
            self.assertIsNone(lumadots.parse_touch_apc(bad), bad)

    def test_multitouch_screen_tracking_deltas_age_taps_releases_and_cancel(self):
        clock = Clock()
        terminal = Terminal(clock, size=(20, 10, 200, 200))
        caps = lumadots.Caps(
            ok=True,
            layouts=frozenset(("2x4", "1x2")),
            frame_update=True,
            zlib=True,
            ui_ack=True,
            no_cursor_move=True,
            ambient_bg=True,
            raw_touch=True,
            haptics=True,
        )


        terminal.inputs = [

            (0.04, b"\x1b_Lv=1,a=u,p=0,s=d,x=250,y=500,w=1000,h=1000\x1b\\"),

            (0.06, b"\x1b_Lv=1,a=u,p=0,s=m,x=300,y=475,w=1000,h=1000\x1b\\\x1b_Lv=1,a=u,p=1,s=d,"),
            (0.08, b"x=750,y=250,w=1000,h=1000\x1b\\\x1b_Lv=1,a=u,p=0,s=m,x=350,y=450,w=1000,h=1000\x1b\\"),

            (0.12, b"\x1b_Lv=1,a=u,p=0,s=u,x=400,y=450,w=1000,h=1000\x1b\\"
                   b"\x1b_Lv=1,a=u,p=1,s=c,x=750,y=250,w=1000,h=1000\x1b\\"),

            (0.17, b"\x1b_Lv=1,a=u,p=2,s=d,x=500,y=500,w=1000,h=1000\x1b\\"
                   b"\x1b_Lv=1,a=u,p=2,s=u,x=500,y=500,w=1000,h=1000\x1b\\"),

            (0.27, b"q"),
        ]

        snapshots = []

        def draw(s, t):
            snapshots.append(
                {
                    "frame": s.frame,
                    "fingers": [
                        (f.id, round(f.x, 2), round(f.y, 2), round(f.dx, 2), round(f.dy, 2), f.down, f.up, f.cancelled, round(f.age, 3))
                        for f in s.fingers
                    ],
                    "taps": [f.id for f in s.taps],
                    "releases": [(f.id, f.cancelled) for f in s.releases],
                }
            )

        app = lumadots._App(draw, terminal, caps, 20, 0.10, 0.42, 1.0, ("q",), clock=clock)
        self.assertIn(b"\x1b_Lv=1,a=m,e=1\x1b\\", app.mouse_on())
        self.assertIn(b"\x1b_Lv=1,a=m,e=0\x1b\\", app.mouse_off())
        app.play()


        by_ids = [snap for snap in snapshots if snap["fingers"]]

        s1 = by_ids[0]
        self.assertEqual(s1["taps"], [0])
        self.assertEqual(s1["releases"], [])
        self.assertEqual(s1["fingers"][0][:8], (0, 10.0, 20.0, 0.0, 0.0, True, False, False))


        s2 = by_ids[1]
        self.assertEqual(s2["taps"], [1])
        self.assertEqual(s2["releases"], [])
        f0, f1 = s2["fingers"]
        self.assertEqual(f0[:8], (0, 14.0, 18.0, 4.0, -2.0, False, False, False))
        self.assertGreater(f0[8], 0.0)
        self.assertEqual(f1[:8], (1, 30.0, 10.0, 0.0, 0.0, True, False, False))


        s3 = by_ids[2]
        self.assertEqual(s3["taps"], [])
        self.assertEqual(s3["releases"], [(0, False), (1, True)])
        self.assertEqual(s3["fingers"][0][:8], (0, 16.0, 18.0, 2.0, 0.0, False, True, False))
        self.assertEqual(s3["fingers"][1][:8], (1, 30.0, 10.0, 0.0, 0.0, False, True, True))


        s4 = by_ids[3]
        self.assertEqual(s4["taps"], [2])
        self.assertEqual(s4["releases"], [(2, False)])
        self.assertEqual(s4["fingers"][0][:8], (2, 20.0, 20.0, 0.0, 0.0, True, True, False))


        self.assertEqual(snapshots[-1]["fingers"], [])

    def test_raw_touch_always_disables_on_quit_signal_and_crash(self):
        script_tpl = """
import sys
sys.path.insert(0, {here!r})
from lumadots import run
def draw(s, t):
    if s.taps:
        s.haptic(20, 180, 1)
    {body}
run(draw, fps=30)
"""
        caps_reply = (
            b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,"
            b"b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1\x1b\\\x1b[?62c"
        )
        with tempfile.TemporaryDirectory() as temp:
            for mode in ("quit", "sigterm", "crash"):
                script = f"{temp}/toy_{mode}.py"
                body = "if s.frame >= 3: raise RuntimeError('boom')" if mode == "crash" else "pass"
                Path(script).write_text(script_tpl.format(here=str(HERE), body=body))
                master, slave = pty.openpty()
                ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 10, 20, 200, 200))
                proc = subprocess.Popen(
                    [sys.executable, "-B", script],
                    stdin=slave, stdout=slave, stderr=subprocess.PIPE,
                    start_new_session=True,
                    preexec_fn=lambda: ioctl(0, termios.TIOCSCTTY, 0),
                )
                output, replied, acted = bytearray(), False, False
                acked = 0
                deadline = time.monotonic() + 8.0
                while proc.poll() is None and time.monotonic() < deadline:
                    if select.select([master], [], [], 0.05)[0]:
                        chunk = os.read(master, 65536)
                        output.extend(chunk)
                        if not replied and core.APC_QUERY in output:
                            os.write(master, caps_reply)
                            replied = True
                        fences = list(FENCE.finditer(output))
                        for fence in fences[acked:]:
                            os.write(master, fence[0])
                        acked = len(fences)
                    if not acted and b"\x1b_Lv=1,a=m,e=1\x1b\\" in output:
                        os.write(master, b"\x1b_Lv=1,a=u,p=0,s=d,x=100,y=100,w=200,h=200\x1b\\")
                        if mode == "quit":
                            os.write(master, b"q")
                        elif mode == "sigterm":
                            proc.terminate()
                        acted = True
                self.assertIsNotNone(proc.poll(), (mode, bytes(output[-200:])))
                proc.wait()
                while select.select([master], [], [], 0)[0]:
                    output.extend(os.read(master, 65536))
                proc.stderr.close()
                os.close(master)
                os.close(slave)
                self.assertIn(b"\x1b_Lv=1,a=m,e=1\x1b\\", output, mode)
                self.assertIn(b"\x1b_Lv=1,a=m,e=0\x1b\\", output, mode)
                self.assertGreater(
                    output.rfind(b"\x1b_Lv=1,a=m,e=0\x1b\\"),
                    output.find(b"\x1b_Lv=1,a=m,e=1\x1b\\"),
                    mode,
                )

    def test_haptics_clamping_capability_and_rate_limit(self):
        self.assertEqual(lumadots.haptic_seq(25, 128, 1), b"\x1b_Lv=1,a=v,d=25,s=128,k=1\x1b\\")
        self.assertEqual(lumadots.haptic_seq(500, 999, 9), b"\x1b_Lv=1,a=v,d=200,s=255,k=4\x1b\\")
        self.assertEqual(lumadots.haptic_seq(-10, 0, -2), b"\x1b_Lv=1,a=v,d=0,s=1,k=0\x1b\\")

        clock = Clock()
        sent = []

        s_off = lumadots.Screen(20, 10, 0.1, 0.42, caps=lumadots.Caps(haptics=False), _haptic_sink=sent.append, _clock=clock)
        self.assertFalse(s_off.haptic(20, 200, 1))
        self.assertEqual(sent, [])


        s_on = lumadots.Screen(20, 10, 0.1, 0.42, caps=lumadots.Caps(haptics=True), _haptic_sink=sent.append, _clock=clock)
        clock.now = 1.000
        self.assertTrue(s_on.haptic(20, 200, lumadots.HAPTIC_CLICK))
        clock.now = 1.005
        self.assertFalse(s_on.haptic(20, 200, lumadots.HAPTIC_CLICK))

        self.assertTrue(s_on.haptic(0, 128, lumadots.HAPTIC_CUSTOM))
        clock.now = 1.017
        self.assertTrue(s_on.haptic(30, 90, lumadots.HAPTIC_PURR))
        self.assertEqual(
            sent,
            [
                b"\x1b_Lv=1,a=v,d=20,s=200,k=1\x1b\\",
                b"\x1b_Lv=1,a=v,d=0,s=128,k=0\x1b\\",
                b"\x1b_Lv=1,a=v,d=30,s=90,k=4\x1b\\",
            ],
        )

    def test_audio_packet_formatting_compression_and_chunking(self):
        self.assertEqual(
            lumadots.audio_open_seq(1, 48000, 2, 150),
            b"\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=100\x1b\\",
        )
        self.assertEqual(
            lumadots.audio_open_seq(2, 8000, 1, -5),
            b"\x1b_Lv=1,a=a,o=open,i=2,r=8000,c=1,f=s16le,v=0\x1b\\",
        )
        with self.assertRaises(ValueError):
            lumadots.audio_open_seq(0, 48000, 2)
        with self.assertRaises(ValueError):
            lumadots.audio_open_seq(1, 4000, 2)
        with self.assertRaises(ValueError):
            lumadots.audio_open_seq(1, 48000, 3)

        self.assertEqual(lumadots.audio_data_seq(1, b""), b"")
        raw = b"\x01\x02\x03\x04" * 8
        pkt = lumadots.audio_data_seq(1, raw, compress=False)
        self.assertEqual(
            pkt,
            b"\x1b_Lv=1,a=a,o=data,i=1;" + base64.b64encode(raw) + b"\x1b\\",
        )


        silence = b"\x00" * 4096
        zpkt = lumadots.audio_data_seq(3, silence, compress=True)
        m = re.fullmatch(rb"\x1b_Lv=1,a=a,o=data,i=3,z=1;([A-Za-z0-9+/=]+)\x1b\\", zpkt)
        self.assertIsNotNone(m)
        self.assertEqual(zlib.decompress(base64.b64decode(m[1])), silence)


        big = bytes(i & 0xFF for i in range(49152 * 2 + 1200))
        chunks = re.findall(rb"\x1b_Lv=1,a=a,o=data,i=1;([A-Za-z0-9+/=]+)\x1b\\", lumadots.audio_data_seq(1, big, compress=False))
        self.assertEqual(len(chunks), 3)
        decoded = [base64.b64decode(c) for c in chunks]
        self.assertEqual([len(d) for d in decoded], [49152, 49152, 1200])
        self.assertEqual(b"".join(decoded), big)


        self.assertEqual(lumadots.audio_ctrl_seq(1, "pause"), b"\x1b_Lv=1,a=a,o=pause,i=1\x1b\\")
        self.assertEqual(lumadots.audio_ctrl_seq(1, "resume"), b"\x1b_Lv=1,a=a,o=resume,i=1\x1b\\")
        self.assertEqual(lumadots.audio_ctrl_seq(1, "flush"), b"\x1b_Lv=1,a=a,o=flush,i=1\x1b\\")
        self.assertEqual(lumadots.audio_ctrl_seq(0, "close"), b"\x1b_Lv=1,a=a,o=close,i=0\x1b\\")
        self.assertEqual(lumadots.audio_ctrl_seq(1, "vol", 75), b"\x1b_Lv=1,a=a,o=vol,i=1,v=75\x1b\\")
        self.assertEqual(lumadots.audio_ctrl_seq(1, "vol", 200), b"\x1b_Lv=1,a=a,o=vol,i=1,v=100\x1b\\")
        with self.assertRaises(ValueError):
            lumadots.audio_ctrl_seq(0, "pause")
        with self.assertRaises(ValueError):
            lumadots.audio_ctrl_seq(1, "bogus")


class BrailleEncoderTest(unittest.TestCase):
    def test_hysteresis_dot_bits_gap_merge_and_ink_payload(self):

        for dot_idx, bit in enumerate(lumadots.BRAILLE_BITS):
            arr = np.zeros((4, 2, 3), dtype=np.uint8)
            arr[dot_idx >> 1, dot_idx & 1] = (200, 100, 50)
            out = lumadots.encode_braille_frame(arr.tobytes(), 1, 1, ink=True, first=True, alt_screen=True)
            self.assertIn(chr(0x2800 + bit).encode("utf-8"), out)
            m = re.search(rb"\x1b_Lv=1,a=p,i=1,c=1,r=1,l=2x4,n=0,t=24,m=0;([A-Za-z0-9+/=]+)\x1b\\", out)
            self.assertIsNotNone(m)
            paint = np.frombuffer(base64.b64decode(m[1]), dtype=np.uint8).reshape(4, 2, 3)
            np.testing.assert_array_equal(paint, arr)


        cols, rows = 20, 2
        enc = lumadots.BrailleEncoder(cols, rows, ink=True, terminal_columns=24, terminal_rows=6, alt_screen=True)
        f0 = np.zeros((rows * 4, cols * 2, 3), dtype=np.uint8)
        f0[0:4, 0:2] = 20
        pkt0 = enc.encode_payload(f0.tobytes(), first=True)
        self.assertIn(b"\x1b[?2026h", pkt0)
        self.assertIn(b"\x1b[?2026l", pkt0)


        f1 = np.zeros_like(f0)
        f1[0:4, 0:2] = 10
        f1[0:4, 2:4] = 10
        pkt1 = enc.encode_payload(f1.tobytes(), first=False)
        self.assertNotIn(b"\x1b[?2026h", pkt1)
        self.assertIn(b"a=p,i=1,c=20,r=2,l=2x4", pkt1)


        f2 = np.zeros_like(f0)
        f2[0:4, 0:2] = 7
        f2[0:4, 6:8] = 200
        f2[0:4, 28:30] = 200
        pkt2 = enc.encode_payload(f2.tobytes(), first=False)
        self.assertIn(b"\x1b[?2026h", pkt2)
        self.assertIn(b"\x1b[?2026l", pkt2)


        self.assertIn(b"\x1b[3;3H", pkt2)
        self.assertNotIn(b"\x1b[3;6H", pkt2)
        self.assertIn(b"\x1b[3;17H", pkt2)

    def test_braille_ansi_lit_average_and_zlib(self):

        arr = np.zeros((4, 2, 3), dtype=np.uint8)
        arr[0, 0] = (100, 0, 0)
        arr[0, 1] = (201, 0, 0)
        out = lumadots.encode_braille_frame(arr.tobytes(), 1, 1, ink=False, first=True, alt_screen=False)
        self.assertIn(b"\x1b[38;2;151;0;0m", out)
        self.assertIn(chr(0x2800 + 1 + 8).encode("utf-8"), out)
        self.assertNotIn(b"\x1b_L", out)


        big = np.full((16, 16, 3), 120, dtype=np.uint8)
        zout = lumadots.encode_braille_frame(big.tobytes(), 8, 4, ink=True, first=True, use_zlib=True, alt_screen=False)
        self.assertIn(b",z=1,", zout)
        self.assertTrue(zout.endswith(b"\x1b[4B\r"))

    @unittest.skipUnless((HERE / "build" / "liblumadots.a").exists(), "liblumadots.a not built")
    def test_c_and_python_braille_byte_exact_parity(self):
        c_src = r'''
#include "lumadots.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
int main(int argc, char **argv) {
    int cols = atoi(argv[1]), rows = atoi(argv[2]), tc = atoi(argv[3]), tr = atoi(argv[4]);
    bool alt = atoi(argv[5]) != 0, ink = atoi(argv[6]) != 0;
    size_t fsz = (size_t)cols * (size_t)rows * 24u;
    FILE *fp = fopen(argv[7], "rb");
    fseek(fp, 0, SEEK_END); long tot = ftell(fp); fseek(fp, 0, SEEK_SET);
    int nf = (int)(tot / (long)fsz);
    uint8_t *buf = malloc((size_t)tot);
    if (fread(buf, 1, (size_t)tot, fp) != (size_t)tot) return 2;
    fclose(fp);
    ld_encoder_t *enc = ld_encoder_create();
    ld_frame_opts_t opts; memset(&opts, 0, sizeof(opts));
    opts.cols = cols; opts.rows = rows; opts.mode = LD_MODE_BRAILLE;
    opts.term_cols = tc; opts.term_rows = tr; opts.alt_screen = alt;
    for (int i = 0; i < nf; i++) {
        opts.first = (i == 0);
        const uint8_t *out = NULL; size_t olen = 0;
        if (ld_encode_braille_frame(enc, buf + (size_t)i * fsz, fsz, &opts, ink, &out, &olen) != 0) return 3;
        char p[512]; snprintf(p, sizeof(p), "%s.%d", argv[8], i);
        FILE *of = fopen(p, "wb"); fwrite(out, 1, olen, of); fclose(of);
    }
    ld_encoder_destroy(enc); free(buf);
    return 0;
}
'''
        rng = np.random.default_rng(77)
        with tempfile.TemporaryDirectory() as tmp:
            cf = os.path.join(tmp, "b.c")
            bf = os.path.join(tmp, "b")
            Path(cf).write_text(c_src)
            subprocess.check_call([
                "clang", "-std=c17", "-O2", "-flto", "-D_GNU_SOURCE",
                f"-I{HERE / 'native'}", cf, str(HERE / "build" / "liblumadots.a"),
                "-pthread", "-lz", "-lm", "-ldl", "-o", bf,
            ])
            for cols, rows, tc, tr, alt, ink in (
                (19, 4, 24, 8, True, True),
                (19, 4, 24, 8, False, True),
                (19, 4, 24, 8, True, False),
                (19, 4, 0, 0, False, False),
            ):
                f0 = rng.integers(0, 256, size=(rows * 4, cols * 2, 3), dtype=np.uint8)
                f1 = np.full_like(f0, 10)
                f2 = f1.copy()
                f2[0:4, 0:2] = 200
                f2[0:4, 8:10] = 200
                f2[0:4, 30:32] = 200
                frames = [x.tobytes() for x in (f0, f1, f2)]
                in_p = os.path.join(tmp, "in.bin")
                out_p = os.path.join(tmp, "out")
                Path(in_p).write_bytes(b"".join(frames))
                subprocess.check_call([
                    bf, str(cols), str(rows), str(tc), str(tr),
                    "1" if alt else "0", "1" if ink else "0", in_p, out_p,
                ])
                py_enc = lumadots.BrailleEncoder(
                    cols, rows, ink=ink, use_zlib=False,
                    terminal_columns=tc, terminal_rows=tr, alt_screen=alt,
                )
                for idx, raw in enumerate(frames):
                    self.assertEqual(
                        py_enc.encode_payload(raw, first=(idx == 0)),
                        Path(f"{out_p}.{idx}").read_bytes(),
                        f"mismatch for {(cols, rows, tc, tr, alt, ink)} frame {idx}",
                    )


if __name__ == "__main__":
    unittest.main()
