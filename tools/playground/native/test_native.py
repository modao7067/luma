#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import json
import os
import pty
import re
import select
import shlex
import statistics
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
from PIL import Image

NATIVE_DIR = Path(__file__).resolve().parent
SOURCE_DIR = NATIVE_DIR.parent
OUT_DIR = SOURCE_DIR / "build"
sys.path.insert(0, str(SOURCE_DIR))

import luma_dotplay as py_dotplay
import lumadots as py_lumadots
import test_dotplay_vtd as vtd
from dots_life import Life as PyLife
from dots_ripple import Ripple as PyRipple

BIN_PLAYER = OUT_DIR / "luma-dotplay"
BIN_RIPPLE = OUT_DIR / "dots-ripple"
BIN_LIFE = OUT_DIR / "dots-life"
BIN_SAND = OUT_DIR / "dots-sand"
BIN_KNEAD = OUT_DIR / "dots-knead"
BIN_PET = OUT_DIR / "dots-pet"
BIN_PET_NEXT = OUT_DIR / "dots-pet-next"
BIN_POCKET = OUT_DIR / "luma-pocket"
BIN_DOTART = OUT_DIR / "neon-dotart"

PY_PLAYER = SOURCE_DIR / "luma_dotplay.py"
PY_RIPPLE = SOURCE_DIR / "dots_ripple.py"
PY_LIFE = SOURCE_DIR / "dots_life.py"
PY_DOTART = SOURCE_DIR / "neon_dotart.py"

E2E_VIDEO = vtd.VIDEO

APC_BLOCK_RE = re.compile(rb"\x1b_L(v=1,a=[tf][^;]*);([^\x1b]*)\x1b\\")
APC_QUERY_RE = re.compile(rb"\x1b_Lv=1,a=q\x1b\\")
FENCE_RE = re.compile(rb"\x1b_Lv=1,a=k,i=(\d+)\x1b\\")
HAPTIC_RE = re.compile(rb"\x1b_Lv=1,a=v,([^\\\x1b]+)\x1b\\")
RAW_TOUCH_MODE_RE = re.compile(rb"\x1b_Lv=1,a=m,e=([01])\x1b\\")
AUDIO_APC_RE = re.compile(rb"\x1b_Lv=1,a=a,([^\\\x1b]+)\x1b\\")
BRAILLE_INK_RE = re.compile(rb"\x1b_L(v=1,a=p,[^;]*);([^\x1b]*)\x1b\\")
ANSI_FG_RE = re.compile(r"\x1b\[38;2;(\d+);(\d+);(\d+)m")

FULL_CAPS_REPLY = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,h=1,e=1\x1b\\\x1b[?62c"
ROUND_CAPS_REPLY = FULL_CAPS_REPLY.replace(b"e=1", b"e=1,r=1")
STYLE_CAPS_REPLY = FULL_CAPS_REPLY.replace(b"e=1", b"e=1,r=1,y=1")
V10_CAPS_REPLY = (
    b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1\x1b\\"
    b"\x1b[?62c"
)
NO_HDR_NO_FX_CAPS_REPLY = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1\x1b\\\x1b[?62c"
LEGACY_CAPS_REPLY = b"\x1b[?62c"


def touch_apc(pid: int, state: str, x: int, y: int, w: int, h: int) -> bytes:
    return f"\x1b_Lv=1,a=u,p={pid},s={state},x={x},y={y},w={w},h={h}\x1b\\".encode("ascii")


def run_pipe_with_tty(
    cmd: list[str],
    pipe_bytes: bytes,
    *,
    winsize=(40, 12, 400, 240),
    caps_reply: bytes = V10_CAPS_REPLY,
    events: list[tuple[float, bytes]] = (),
    timeout: float = 8.0,
):
    master, slave = pty.openpty()
    cols, rows, xpx, ypx = winsize
    ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, xpx, ypx))
    env = os.environ.copy()
    for k in ("TMUX", "STY", "ZELLIJ", "ZELLIJ_SESSION_NAME"):
        env.pop(k, None)
    env["TERM"] = "xterm-256color"

    def _setup_ctty():
        os.setsid()
        ioctl(slave, termios.TIOCSCTTY, 0)

    proc = subprocess.Popen(
        cmd,
        stdin=subprocess.PIPE,
        stdout=slave,
        stderr=subprocess.PIPE,
        env=env,
        preexec_fn=_setup_ctty,
        pass_fds=(slave,),
    )
    os.close(slave)

    output = bytearray()
    started = time.monotonic()
    deadline = started + timeout
    replied_probe = False
    acked_fences = 0
    da1_cursor = 0
    pending_events = sorted(events, key=lambda x: x[0])
    pipe_sent = False

    try:
        while proc.poll() is None and time.monotonic() < deadline:
            elapsed = time.monotonic() - started
            while pending_events and elapsed >= pending_events[0][0]:
                _, payload = pending_events.pop(0)
                os.write(master, payload)
            if select.select([master], [], [], 0.02)[0]:
                try:
                    chunk = os.read(master, 65536)
                except OSError:
                    break
                if not chunk:
                    break
                output.extend(chunk)
                if not replied_probe:
                    m_probe = APC_QUERY_RE.search(output)
                    if m_probe and b"\x1b[c" in output[m_probe.end():]:
                        os.write(master, caps_reply)
                        replied_probe = True
                        da1_cursor = len(output)
                        if not pipe_sent:
                            proc.stdin.write(pipe_bytes)
                            proc.stdin.flush()
                            proc.stdin.close()
                            pipe_sent = True
                        continue
                fences = list(FENCE_RE.finditer(output))
                for f in fences[acked_fences:]:
                    os.write(master, f.group(0))
                acked_fences = len(fences)
                tail = bytes(output[da1_cursor:])
                n_da1 = tail.count(b"\x1b[c")
                if n_da1 and replied_probe:
                    os.write(master, b"\x1b[?62c" * n_da1)
                    da1_cursor = len(output)
            elif not pipe_sent and elapsed > 0.35:
                proc.stdin.write(pipe_bytes)
                proc.stdin.flush()
                proc.stdin.close()
                pipe_sent = True

        if not pipe_sent and proc.stdin and not proc.stdin.closed:
            proc.stdin.close()
        if proc.poll() is None:
            proc.kill()
        code = proc.wait(timeout=3)
        while select.select([master], [], [], 0.02)[0]:
            try:
                chunk = os.read(master, 65536)
            except OSError:
                break
            if not chunk:
                break
            output.extend(chunk)
        stderr = proc.stderr.read()
        proc.stderr.close()
    finally:
        os.close(master)

    return code, bytes(output), stderr


def decode_apc_frames(stream: bytes):
    frames = []
    for m in APC_BLOCK_RE.finditer(stream):
        hdr = dict(item.split("=", 1) for item in m.group(1).decode("ascii").split(","))
        chunk_b64 = m.group(2)
        chunk_raw = base64.b64decode(chunk_b64)
        if hdr.get("n") == "0":
            frames.append((hdr, bytearray(), []))
        frames[-1][1].extend(chunk_raw)
        frames[-1][2].append((int(hdr["n"]), int(hdr["m"]), len(chunk_raw), len(chunk_b64)))
    out = []
    for hdr, data, chunks in frames:
        raw = zlib.decompress(bytes(data)) if hdr.get("z") == "1" else bytes(data)
        out.append((hdr, raw, chunks))
    return out


def run_in_pty(
    cmd: list[str],
    *,
    winsize=(40, 12, 400, 240),
    caps_reply: bytes = FULL_CAPS_REPLY,
    ack_fences: bool = True,
    events: list[tuple[float, bytes]] = (),
    fence_events: list[tuple[int, bytes]] = (),
    resize_at: tuple[float, tuple[int, int, int, int]] | None = None,
    timeout: float = 8.0,
    env_extra: dict[str, str] | None = None,
):
    master, slave = pty.openpty()
    cols, rows, xpx, ypx = winsize
    ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rows, cols, xpx, ypx))
    before_termios = termios.tcgetattr(slave)

    env = os.environ.copy()
    for k in ("TMUX", "STY", "ZELLIJ", "ZELLIJ_SESSION_NAME"):
        env.pop(k, None)
    env["TERM"] = "xterm-256color"
    if env_extra:
        env.update(env_extra)

    proc = subprocess.Popen(
        cmd,
        stdin=slave,
        stdout=slave,
        stderr=subprocess.PIPE,
        env=env,
        start_new_session=True,
        preexec_fn=lambda: ioctl(0, termios.TIOCSCTTY, 0),
    )

    output = bytearray()
    started = time.monotonic()
    deadline = started + timeout
    replied_probe = False
    acked_fences = 0
    da1_cursor = 0
    pending_events = sorted(events, key=lambda x: x[0])
    pending_fence_events = sorted(fence_events, key=lambda x: x[0])
    did_resize = False

    try:
        while proc.poll() is None and time.monotonic() < deadline:
            elapsed = time.monotonic() - started
            while pending_events and elapsed >= pending_events[0][0]:
                _, payload = pending_events.pop(0)
                os.write(master, payload)
            while pending_fence_events and acked_fences >= pending_fence_events[0][0]:
                _, payload = pending_fence_events.pop(0)
                os.write(master, payload)
            if resize_at is not None and not did_resize and elapsed >= resize_at[0]:
                rc, rr, rx, ry = resize_at[1]
                ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", rr, rc, rx, ry))
                did_resize = True

            if select.select([master], [], [], 0.02)[0]:
                try:
                    chunk = os.read(master, 65536)
                except OSError:
                    break
                if not chunk:
                    break
                output.extend(chunk)
                if not replied_probe:
                    m_probe = APC_QUERY_RE.search(output)
                    if m_probe and b"\x1b[c" in output[m_probe.end():]:
                        os.write(master, caps_reply)
                        replied_probe = True
                        da1_cursor = len(output)
                        continue
                if ack_fences:
                    fences = list(FENCE_RE.finditer(output))
                    for f in fences[acked_fences:]:
                        os.write(master, f.group(0))
                    acked_fences = len(fences)
                    tail = bytes(output[da1_cursor:])
                    n_da1 = tail.count(b"\x1b[c")
                    if n_da1 and not (not replied_probe and APC_QUERY_RE.search(output)):
                        os.write(master, b"\x1b[?62c" * n_da1)
                        da1_cursor = len(output)

        if proc.poll() is None:
            proc.kill()
        code = proc.wait(timeout=3)
        while select.select([master], [], [], 0.02)[0]:
            try:
                chunk = os.read(master, 65536)
                if not chunk:
                    break
                output.extend(chunk)
            except OSError:
                break
        stderr = proc.stderr.read()
        proc.stderr.close()
        after_termios = termios.tcgetattr(slave)
    finally:
        os.close(master)
        os.close(slave)

    return code, bytes(output), stderr, before_termios, after_termios


def parse_ansi_rgb_grid(text: str):
    lines = text.splitlines()
    rows = []
    for line in lines:
        cur = (0, 0, 0)
        row_rgb = []
        i = 0
        n = len(line)
        while i < n:
            if line[i] == "\x1b":
                m = ANSI_FG_RE.match(line, i)
                if m:
                    cur = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
                    i = m.end()
                    continue
                end = line.find("m", i)
                if end != -1:
                    if line[i : end + 1] == "\x1b[0m":
                        cur = (0, 0, 0)
                    i = end + 1
                    continue
            ch = line[i]
            row_rgb.append((0, 0, 0) if ch in (" ", "\u2800") else cur)
            i += 1
        rows.append(row_rgb)
    return np.array(rows, dtype=np.float32)


class BinarySanityTest(unittest.TestCase):
    def test_all_binaries_exist_and_help(self):
        for binary in (BIN_PLAYER, BIN_RIPPLE, BIN_LIFE, BIN_SAND, BIN_KNEAD, BIN_PET, BIN_PET_NEXT, BIN_POCKET, BIN_DOTART):
            self.assertTrue(binary.exists(), f"missing {binary}")
            self.assertTrue(os.access(binary, os.X_OK), f"not executable: {binary}")
            res = subprocess.run([str(binary), "--help"], capture_output=True, text=True, timeout=5)
            self.assertEqual(res.returncode, 0, f"{binary} --help failed: {res.stderr}")

    def test_cli_error_validation(self):
        cases = [
            [str(BIN_DOTART), "--cols", "0"],
            [str(BIN_DOTART), "--mono", "--force-native"],
            [str(BIN_DOTART), "--ansi", "--force-native"],
            [str(BIN_RIPPLE), "--hdr", "0.5"],
            [str(BIN_RIPPLE), "--hdr", "9.9"],
            [str(BIN_LIFE), "--hdr", "0.2"],
            [str(BIN_KNEAD), "--hdr", "0.5"],
            [str(BIN_KNEAD), "--hdr", "9.9"],
            [str(BIN_PET), "--hdr", "0.5"],
            [str(BIN_PET), "--hdr", "9.9"],
            [str(BIN_PET_NEXT), "--hdr", "9.9"],
            [str(BIN_PET_NEXT), "--fps", "0"],
            [str(BIN_POCKET), "--hdr", "9.9"],
            [str(BIN_POCKET), "--fps", "0"],
            [str(BIN_POCKET), "/nonexistent-luma-pocket"],
            [str(BIN_POCKET), "--bench", "1", "--bench-size", "90x120"],
            [str(BIN_PLAYER), "--hdr", "99", str(E2E_VIDEO)],
        ]
        for cmd in cases:
            res = subprocess.run(cmd, capture_output=True, text=True, timeout=5)
            self.assertNotEqual(res.returncode, 0, f"expected error for {cmd}")

    def test_toy_self_tests(self):
        for binary in (BIN_RIPPLE, BIN_LIFE, BIN_SAND, BIN_KNEAD, BIN_PET, BIN_PET_NEXT, BIN_POCKET):
            res = subprocess.run([str(binary), "--self-test"], capture_output=True, text=True, timeout=25)
            self.assertEqual(res.returncode, 0, res.stderr + res.stdout)
            self.assertIn("PASS", res.stdout)


class NeonDotartParityTest(unittest.TestCase):
    def test_native_2x4_braille_parity(self):
        cols = 80
        py_out = subprocess.check_output(
            [sys.executable, str(PY_DOTART), "--force-native", "-m", "braille", "-w", str(cols)],
            timeout=15,
        )
        c_out = subprocess.check_output(
            [str(BIN_DOTART), "--force-native", "-m", "braille", "-w", str(cols)],
            timeout=15,
        )
        py_frames = decode_apc_frames(py_out)
        c_frames = decode_apc_frames(c_out)
        self.assertEqual(len(py_frames), 1)
        self.assertEqual(len(c_frames), 1)

        py_hdr, py_raw, py_chunks = py_frames[0]
        c_hdr, c_raw, c_chunks = c_frames[0]
        self.assertEqual(c_hdr["a"], "t")
        self.assertEqual(c_hdr["i"], "1")
        self.assertEqual(c_hdr["c"], py_hdr["c"])
        self.assertEqual(c_hdr["r"], py_hdr["r"])
        self.assertEqual(c_hdr["l"], "2x4")
        self.assertEqual(c_hdr["t"], py_hdr["t"])
        self.assertEqual(len(c_raw), len(py_raw))
        self.assertEqual(len(c_chunks), len(py_chunks))

        for idx, (seq, more, rlen, blen) in enumerate(c_chunks):
            self.assertEqual(seq, idx)
            if idx < len(c_chunks) - 1:
                self.assertEqual(more, 1)
                self.assertEqual(rlen, 3072)
                self.assertEqual(blen, 4096)
            else:
                self.assertEqual(more, 0)

        a = np.frombuffer(py_raw, dtype=np.uint8).astype(np.float32)
        b = np.frombuffer(c_raw, dtype=np.uint8).astype(np.float32)
        mad = float(np.mean(np.abs(a - b)))
        corr = float(np.corrcoef(a, b)[0, 1])
        self.assertLess(mad, 6.0, f"2x4 native MAD too high: {mad:.3f}")
        self.assertGreater(corr, 0.99, f"2x4 native corr too low: {corr:.4f}")

    def test_native_1x2_heart_parity(self):
        cols = 80
        py_out = subprocess.check_output(
            [sys.executable, str(PY_DOTART), "--force-native", "-m", "heart", "-w", str(cols)],
            timeout=15,
        )
        c_out = subprocess.check_output(
            [str(BIN_DOTART), "--force-native", "-m", "heart", "-w", str(cols)],
            timeout=15,
        )
        py_hdr, py_raw, _ = decode_apc_frames(py_out)[0]
        c_hdr, c_raw, _ = decode_apc_frames(c_out)[0]
        self.assertEqual(c_hdr["l"], "1x2")
        self.assertEqual((c_hdr["c"], c_hdr["r"], c_hdr["t"]), (py_hdr["c"], py_hdr["r"], py_hdr["t"]))
        py_arr = np.frombuffer(py_raw, dtype=np.uint8).reshape(-1, 4)
        c_arr = np.frombuffer(c_raw, dtype=np.uint8).reshape(-1, 4)
        self.assertTrue(np.all((c_arr[:, 0] >= 1) & (c_arr[:, 0] <= 5)))
        sym_match = float(np.mean(py_arr[:, 0] == c_arr[:, 0]))
        rgb_mad = float(np.mean(np.abs(py_arr[:, 1:].astype(np.float32) - c_arr[:, 1:].astype(np.float32))))
        self.assertGreater(sym_match, 0.90, f"heart symbol match too low: {sym_match:.3f}")
        self.assertLess(rgb_mad, 6.0, f"heart RGB MAD too high: {rgb_mad:.3f}")

    def test_ansi_and_mono_modes_parity(self):
        cols = 60
        for mode in ("braille", "heart"):
            py_txt = subprocess.check_output(
                [sys.executable, str(PY_DOTART), "--ansi", "-m", mode, "-w", str(cols)],
                text=True, timeout=15,
            )
            c_txt = subprocess.check_output(
                [str(BIN_DOTART), "--ansi", "-m", mode, "-w", str(cols)],
                text=True, timeout=15,
            )
            self.assertEqual(len(py_txt.splitlines()), len(c_txt.splitlines()))
            self.assertIn("\x1b[38;2;", c_txt)
            self.assertNotIn("\x1b_L", c_txt)
            g_py = parse_ansi_rgb_grid(py_txt)
            g_c = parse_ansi_rgb_grid(c_txt)
            self.assertEqual(g_py.shape, g_c.shape)
            mad = float(np.mean(np.abs(g_py - g_c)))
            self.assertLess(mad, 8.0, f"ANSI {mode} RGB MAD too high: {mad:.3f}")

        py_mono = subprocess.check_output(
            [sys.executable, str(PY_DOTART), "--mono", "-w", str(cols)],
            text=True, timeout=15,
        )
        c_mono = subprocess.check_output(
            [str(BIN_DOTART), "--mono", "-w", str(cols)],
            text=True, timeout=15,
        )
        self.assertEqual(len(py_mono.splitlines()), len(c_mono.splitlines()))
        self.assertNotIn("\x1b", c_mono)
        for line in c_mono.splitlines():
            self.assertEqual(len(line), cols)
            for ch in line:
                self.assertTrue(0x2800 <= ord(ch) <= 0x28FF)

    def test_auto_capability_probe_and_fallback(self):

        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_DOTART), "-w", "30"], caps_reply=FULL_CAPS_REPLY, timeout=6
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        frames = decode_apc_frames(out)
        self.assertEqual(len(frames), 1)
        self.assertEqual(frames[0][0]["c"], "30")
        self.assertEqual(frames[0][0]["l"], "2x4")


        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_DOTART), "-w", "30"], caps_reply=LEGACY_CAPS_REPLY, timeout=6
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        self.assertIn(b"\x1b[38;2;", out)
        self.assertEqual(len(decode_apc_frames(out)), 0)


        code, out, err, _, _ = run_in_pty(
            [str(BIN_DOTART), "-w", "30"],
            caps_reply=FULL_CAPS_REPLY,
            env_extra={"TMUX": "/tmp/tmux-0/default,1,0"},
            timeout=6,
        )
        self.assertEqual(code, 0, err)
        self.assertNotIn(b"a=q", out)
        self.assertIn(b"\x1b[38;2;", out)

    def test_rgba_gray_and_jpeg_inputs(self):
        with tempfile.TemporaryDirectory() as tmp:
            rgba_path = Path(tmp) / "rgba.png"
            gray_path = Path(tmp) / "gray.png"
            jpg_path = Path(tmp) / "test.jpg"
            Image.new("RGBA", (64, 64), (200, 100, 50, 128)).save(rgba_path)
            Image.new("L", (64, 64), 180).save(gray_path)
            Image.new("RGB", (64, 64), (40, 180, 220)).save(jpg_path)
            for p in (rgba_path, gray_path, jpg_path):
                out = subprocess.check_output(
                    [str(BIN_DOTART), "--force-native", "-w", "16", "-i", str(p)],
                    timeout=10,
                )
                frames = decode_apc_frames(out)
                self.assertEqual(len(frames), 1, p)
                self.assertEqual(frames[0][0]["c"], "16")


class NativeProtocolAndPtyTest(unittest.TestCase):
    def test_player_protocol_flags_hdr_mix_nofade_gamma_ansi(self):
        vtd.make_video()

        code, out, err, b_t, a_t = run_in_pty(
            [
                str(BIN_PLAYER), str(E2E_VIDEO),
                "-w", "16", "--fps", "20", "--duration", "0.25",
                "--hdr", "3.5", "--mix", "--no-fade", "--gamma", "0.85", "--alt",
            ],
            caps_reply=FULL_CAPS_REPLY,
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        frames = decode_apc_frames(out)
        self.assertGreaterEqual(len(frames), 2)
        h0 = frames[0][0]
        self.assertEqual(h0["a"], "t")
        self.assertEqual(h0["c"], "16")
        self.assertEqual(h0.get("h"), "35")
        self.assertEqual(h0.get("e"), "3")
        self.assertEqual(frames[1][0]["a"], "f")
        expected_len = 24 * int(h0["c"]) * int(h0["r"])
        self.assertEqual(len(frames[0][1]), expected_len)


        code, out, err, _, _ = run_in_pty(
            [
                str(BIN_PLAYER), str(E2E_VIDEO),
                "-w", "16", "--fps", "20", "--duration", "0.2",
                "--hdr", "3.5", "--mix", "--no-fade", "--no-zlib",
            ],
            caps_reply=NO_HDR_NO_FX_CAPS_REPLY,
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        frames = decode_apc_frames(out)
        self.assertGreaterEqual(len(frames), 1)
        self.assertIsNone(frames[0][0].get("h"))
        self.assertIsNone(frames[0][0].get("e"))
        self.assertIsNone(frames[0][0].get("z"))


        code, out, err, _, _ = run_in_pty(
            [str(BIN_PLAYER), str(E2E_VIDEO), "-w", "12", "--fps", "20", "--duration", "0.2", "--ansi"],
            caps_reply=FULL_CAPS_REPLY,
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(len(decode_apc_frames(out)), 0)
        self.assertIn("⣿".encode("utf-8"), out)

    def test_dot_styles_need_terminal_support(self):
        vtd.make_video()
        commands = (
            [str(BIN_PLAYER), str(E2E_VIDEO), "-w", "16", "--duration", "0.2"],
            [str(BIN_RIPPLE)], [str(BIN_LIFE)], [str(BIN_SAND)],
            [str(BIN_KNEAD)], [str(BIN_PET)],
        )
        for command in commands:
            for flag, caps, want in (
                ([], ROUND_CAPS_REPLY, "4"),
                (["--square"], STYLE_CAPS_REPLY, None),
                (["--round", "--halftone"], STYLE_CAPS_REPLY, "12"),
                (["--halftone"], FULL_CAPS_REPLY, None),
            ):
                with self.subTest(command=command[0], flag=flag, want=want):
                    code, out, err, _, _ = run_in_pty(
                        command + flag, caps_reply=caps, events=[(0.4, b"q")]
                    )
                    self.assertEqual(code, 0, err)
                    self.assertEqual(decode_apc_frames(out)[0][0].get("e"), want)

    def test_dots_sand_shapes_scatter_and_return(self):
        for mode, shapes in (("heart", {4, 5, 3}), ("star", {7, 6, 5})):
            with self.subTest(mode=mode):
                code, out, err, before, after = run_in_pty(
                    [str(BIN_SAND), "-m", mode, "--hdr", "--round"],
                    caps_reply=ROUND_CAPS_REPLY,
                    events=[
                        (0.4, b"\x1b[<0;200;120M\x1b[<0;200;120m"),
                        (2.6, b"\x1b[<65;1;1M"),
                        (3.2, b" "),
                        (6.0, b"q"),
                    ],
                    resize_at=(5.6, (30, 8, 300, 160)),
                    timeout=10,
                )
                self.assertEqual((code, before), (0, after), err)
                frames = decode_apc_frames(out)
                self.assertEqual(frames[0][0]["l"], "1x2")
                self.assertFalse({"d", "h", "e"} & frames[0][0].keys())
                filled = [
                    np.count_nonzero(np.frombuffer(bytes(raw), np.uint8)[::4]) / (len(raw) / 4)
                    for _, raw, _ in frames
                ]
                self.assertGreater(filled[0], 0.8)
                self.assertLess(min(filled), 0.45)
                self.assertGreater(filled[-1], 0.8)
                sparse = frames[int(np.argmin(filled))][1]
                seen = set(np.frombuffer(bytes(sparse), np.uint8)[::4].tolist())
                self.assertTrue(seen & shapes, seen)
                self.assertEqual(sum(h["a"] == "t" for h, _, _ in frames), 2)

        code, out, err, _, _ = run_in_pty(
            [str(BIN_SAND), "-m", "heart"], caps_reply=b"\x1b[?62c", events=[(0.4, b"q")]
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(decode_apc_frames(out), [])

    def test_dots_ripple_pty_native_and_fallback(self):

        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_RIPPLE), "--seed", "7", "--hdr", "3.0"],
            winsize=(24, 10, 240, 200),
            caps_reply=FULL_CAPS_REPLY,
            events=[
                (0.15, b"\x1b[<0;120;100M\x1b[<32;140;110M\x1b[<0;140;110m"),
                (0.55, b"q"),
            ],
            resize_at=(0.25, (30, 8, 300, 160)),
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        self.assertIn(b"\x1b[?1002h\x1b[?1016h", out)
        self.assertIn(b"\x1b[?1016l\x1b[?1002l", out)
        self.assertIn(py_dotplay.EXIT_ALT_SCREEN, out)
        frames = decode_apc_frames(out)
        self.assertGreaterEqual(len(frames), 3)
        self.assertEqual(frames[0][0]["a"], "t")
        self.assertEqual(frames[0][0].get("h"), "30")
        self.assertIn("f", [h["a"] for h, _, _ in frames])

        t_frames = [h for h, _, _ in frames if h["a"] == "t"]
        self.assertGreaterEqual(len(t_frames), 2)
        self.assertEqual((t_frames[-1]["c"], t_frames[-1]["r"]), ("30", "8"))


        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_RIPPLE), "--seed", "7"],
            winsize=(24, 10, 0, 0),
            caps_reply=LEGACY_CAPS_REPLY,
            events=[(0.30, b"\x03")],
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        self.assertNotIn(b"a=t,", out)
        self.assertIn("⣿".encode("utf-8"), out)
        self.assertIn(py_dotplay.EXIT_ALT_SCREEN, out)

    def test_dots_life_pty_with_video_freeze_and_space(self):
        vtd.make_video()
        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_LIFE), "--seed", "3", str(E2E_VIDEO)],
            winsize=(20, 10, 200, 200),
            caps_reply=FULL_CAPS_REPLY,
            fence_events=[
                (2, b"\x1b[<0;100;100M\x1b[<0;100;100m"),
                (5, b" "),
                (8, b"q"),
            ],
            timeout=10,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        frames = decode_apc_frames(out)
        self.assertGreaterEqual(len(frames), 6)
        self.assertEqual(frames[0][0]["a"], "t")
        self.assertIn(py_dotplay.EXIT_ALT_SCREEN, out)

    def test_dots_knead_pty_raw_touch_clay_haptics_and_fallback(self):

        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_KNEAD), "--hdr", "3.0"],
            winsize=(40, 12, 400, 240),
            caps_reply=V10_CAPS_REPLY,
            events=[
                (0.18, touch_apc(1, "d", 150, 120, 400, 240) + touch_apc(2, "d", 250, 120, 400, 240)),
                (0.28, touch_apc(1, "m", 100, 80, 400, 240) + touch_apc(2, "m", 300, 160, 400, 240)),
                (0.38, touch_apc(1, "m", 80, 60, 400, 240) + touch_apc(2, "m", 320, 180, 400, 240)),
                (0.46, touch_apc(1, "u", 80, 60, 400, 240) + touch_apc(2, "u", 320, 180, 400, 240)),
                (0.55, b" "),
                (0.65, b"r"),
                (0.95, b"q"),
            ],
            resize_at=(0.75, (30, 8, 300, 160)),
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        modes = RAW_TOUCH_MODE_RE.findall(out)
        self.assertGreaterEqual(len(modes), 2)
        self.assertEqual(modes[0], b"1")
        self.assertEqual(modes[-1], b"0")
        haptics = HAPTIC_RE.findall(out)
        self.assertTrue(any(b"k=1" in h for h in haptics), f"expected poke click haptic, got {haptics}")
        self.assertGreaterEqual(len(haptics), 2, f"expected >=2 haptics, got {haptics}")
        frames = decode_apc_frames(out)
        self.assertGreaterEqual(len(frames), 4)
        self.assertEqual(frames[0][0].get("h"), "30")
        t_frames = [h for h, _, _ in frames if h["a"] == "t"]
        self.assertGreaterEqual(len(t_frames), 2)
        self.assertEqual((t_frames[-1]["c"], t_frames[-1]["r"]), ("30", "8"))
        self.assertIn(py_dotplay.EXIT_ALT_SCREEN, out)


        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_KNEAD)],
            winsize=(24, 10, 0, 0),
            caps_reply=LEGACY_CAPS_REPLY,
            events=[(0.30, b"\x03")],
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        self.assertEqual(RAW_TOUCH_MODE_RE.findall(out), [])
        self.assertEqual(HAPTIC_RE.findall(out), [])
        self.assertIn("⣿".encode("utf-8"), out)

    def test_dots_pet_pty_petting_purr_feed_ball_and_fallback(self):

        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_PET), "--seed", "7", "--hdr", "3.0"],
            winsize=(60, 18, 600, 360),
            caps_reply=V10_CAPS_REPLY,
            events=[
                (0.20, touch_apc(1, "d", 300, 248, 600, 360)),
                (0.30, touch_apc(1, "m", 312, 246, 600, 360)),
                (0.45, touch_apc(1, "m", 290, 250, 600, 360)),
                (0.55, touch_apc(1, "u", 296, 248, 600, 360)),
                (0.65, b"f"),
                (0.78, b"b"),
                (1.05, b"q"),
            ],
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        modes = RAW_TOUCH_MODE_RE.findall(out)
        self.assertGreaterEqual(len(modes), 2)
        self.assertEqual(modes[0], b"1")
        self.assertEqual(modes[-1], b"0")
        haptics = HAPTIC_RE.findall(out)
        self.assertTrue(any(b"k=4" in h for h in haptics), f"expected purr haptic k=4, got {haptics}")
        self.assertTrue(any(b"k=1" in h for h in haptics), f"expected click haptic k=1, got {haptics}")
        frames = decode_apc_frames(out)
        self.assertGreaterEqual(len(frames), 6)
        self.assertEqual(frames[0][0].get("h"), "30")
        self.assertIn(py_dotplay.EXIT_ALT_SCREEN, out)


        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_PET), "--seed", "7"],
            winsize=(40, 12, 400, 240),
            caps_reply=NO_HDR_NO_FX_CAPS_REPLY,
            events=[(0.25, b"f"), (0.45, b"q")],
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        self.assertEqual(RAW_TOUCH_MODE_RE.findall(out), [])
        self.assertEqual(HAPTIC_RE.findall(out), [])

    def test_dots_pet_next_pty_rub_burst_pipe_and_fallback(self):
        size = (60, 18, 600, 360)
        rub = [(0.30, touch_apc(1, "d", 300, 250, 600, 360))]
        rub += [(0.34 + 0.04 * i, touch_apc(1, "m", 300 + (40 if i % 2 else -40), 250, 600, 360)) for i in range(16)]
        rub += [(1.00, touch_apc(1, "u", 300, 250, 600, 360))]
        pokes = []
        for i in range(5):
            pokes += [(1.10 + 0.12 * i, touch_apc(2, "d", 300, 250, 600, 360)), (1.15 + 0.12 * i, touch_apc(2, "u", 300, 250, 600, 360))]
        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_PET_NEXT), "--seed", "7", "--hdr", "3.0"],
            winsize=size, caps_reply=V10_CAPS_REPLY,
            events=rub + pokes + [(0.10, b"q"), (2.20, b"\x1b")], timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        self.assertEqual(RAW_TOUCH_MODE_RE.findall(out)[0], b"1")
        self.assertEqual(RAW_TOUCH_MODE_RE.findall(out)[-1], b"0")
        haptics = HAPTIC_RE.findall(out)
        self.assertTrue(any(b"k=4" in h for h in haptics), haptics)
        self.assertTrue(any(b"d=45," in h for h in haptics), haptics)
        self.assertGreaterEqual(len(decode_apc_frames(out)), 30)
        self.assertIn(py_dotplay.EXIT_ALT_SCREEN, out)

        code, out, err = run_pipe_with_tty(
            [str(BIN_PET_NEXT), "--seed", "7"], b"\x1b[31mint main(void) { return 0; }\x1b[0m\n" * 40,
            winsize=size, events=[(3.0, b"\x1b")], timeout=8,
        )
        self.assertEqual(code, 0, err)
        shell = out[out.rfind(py_dotplay.EXIT_ALT_SCREEN):]
        self.assertRegex(shell, rb"ate [0-9.]+ (B|KB|bytes)")

        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_PET_NEXT), "--seed", "7"], caps_reply=NO_HDR_NO_FX_CAPS_REPLY,
            events=[(0.25, b"f"), (0.60, b"\x03")], timeout=8,
        )
        self.assertEqual(b_t, a_t)
        self.assertEqual(RAW_TOUCH_MODE_RE.findall(out), [])
        self.assertEqual(HAPTIC_RE.findall(out), [])

    def test_luma_pocket_directory_level(self):
        size = (90, 77, 1260, 2156)
        pad, red, yellow, blue, green = (37, 229), (163, 229), (143, 249), (143, 209), (123, 229)
        select, start, switch = (70, 286), (110, 286), (22, 174)

        def touch(pid, state, at, dx=0, dy=0):
            return touch_apc(pid, state, int((at[0] + dx) * 7), int((at[1] + dy) * 7), 1260, 2156)

        def tap(when, pid, at):
            return [(when, touch(pid, "d", at)), (when + 0.08, touch(pid, "u", at))]

        with tempfile.TemporaryDirectory(prefix="pocket-") as tmp, tempfile.TemporaryDirectory(prefix="pocket-state-") as state:
            env = {"XDG_STATE_HOME": state}
            choice = Path(state) / "luma-pocket"
            for i, length in enumerate((40, 900, 5000, 20000, 90000, 400000)):
                with open(Path(tmp) / f"part-{i}.c", "wb") as f:
                    f.truncate(length)
            before = {p.name: (p.stat().st_size, p.stat().st_mtime_ns) for p in Path(tmp).iterdir()}
            code, out, err, b_t, a_t = run_in_pty(
                [str(BIN_POCKET), tmp, "--stats"],
                winsize=size,
                caps_reply=V10_CAPS_REPLY,
                env_extra=env,
                events=tap(0.30, 1, start)
                + [
                    (0.50, touch(2, "d", pad, 18)),
                    (0.55, touch(3, "d", red) + touch(2, "m", pad, 14, -14)),
                    (1.00, touch(3, "u", red) + touch(4, "d", blue)),
                    (1.20, touch(4, "u", blue)),
                ]
                + tap(1.25, 5, green)
                + tap(1.40, 6, yellow)
                + [(1.50, touch(2, "u", pad, 14, -14))]
                + tap(1.60, 7, switch)
                + tap(1.80, 8, select)
                + [(2.00, touch(9, "d", pad, 0, -17)), (2.10, touch(9, "u", pad, 0, -17))]
                + tap(2.25, 10, red),
                timeout=8,
            )
            after = {p.name: (p.stat().st_size, p.stat().st_mtime_ns) for p in Path(tmp).iterdir()}
            self.assertEqual(code, 0, err)
            self.assertEqual(b_t, a_t)
            self.assertEqual(before, after)
            self.assertEqual(choice.read_text().strip(), "stick")
            self.assertEqual(RAW_TOUCH_MODE_RE.findall(out), [b"1", b"0"])
            haptics = HAPTIC_RE.findall(out)
            self.assertTrue(any(b"k=1" in h for h in haptics), haptics)
            self.assertTrue(any(b"k=2" in h for h in haptics), haptics)
            frames = decode_apc_frames(out)
            self.assertEqual(frames[0][0].get("e"), "6")
            self.assertEqual((frames[0][0]["c"], frames[0][0]["r"]), ("90", "77"))
            summary = out[out.rfind(b"\x1b[?1049l"):].decode()
            self.assertIn("/6 files down", summary)
            self.assertIn("Your files were not touched", summary)
            self.assertIn("press to draw", summary)

            code, out, err, b_t, a_t = run_in_pty(
                [str(BIN_POCKET), tmp],
                winsize=(66, 31, 1254, 1271),
                caps_reply=V10_CAPS_REPLY,
                env_extra=env,
                resize_at=(0.40, (62, 53, 1271, 2173)),
                events=[(1.60, b"t"), (1.70, b"q")],
                timeout=8,
            )
            self.assertEqual(code, 0, err)
            self.assertEqual(b_t, a_t)
            self.assertIn(b"now 66x31", out)
            self.assertLess(out.index(b"now 66x31"), out.index(b"\x1b[?1049h"))
            self.assertEqual(decode_apc_frames(out)[0][0]["c"], "62")
            self.assertEqual(choice.read_text().strip(), "dpad")

            code, out, err, b_t, a_t = run_in_pty(
                [str(BIN_POCKET), tmp],
                winsize=(90, 78, 0, 0),
                caps_reply=LEGACY_CAPS_REPLY,
                env_extra=env,
                events=[(0.40, b" "), (0.60, b"\x1b[C"), (0.70, b"k"), (0.80, b"i"), (0.90, b"j"), (1.10, b"\x03")],
                timeout=8,
            )
            self.assertEqual(code, 0, err)
            self.assertEqual(b_t, a_t)
            self.assertEqual(RAW_TOUCH_MODE_RE.findall(out), [])
            self.assertEqual(HAPTIC_RE.findall(out), [])
            self.assertIn("files down", out.decode("utf-8", "replace"))

        with tempfile.TemporaryDirectory(prefix="pocket-") as tmp:
            res = subprocess.run([str(BIN_POCKET), tmp], capture_output=True, text=True, timeout=5)
            self.assertEqual(res.returncode, 1)
            self.assertIn("no files", res.stderr)

    def test_dots_ripple_and_sand_raw_touch_haptics(self):

        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_RIPPLE), "--seed", "7"],
            winsize=(40, 12, 400, 240),
            caps_reply=V10_CAPS_REPLY,
            events=[
                (0.18, touch_apc(1, "d", 80, 100, 400, 240) + touch_apc(2, "d", 320, 140, 400, 240)),
                (0.28, touch_apc(1, "m", 160, 100, 400, 240) + touch_apc(2, "m", 240, 140, 400, 240)),
                (0.38, touch_apc(1, "m", 240, 100, 400, 240) + touch_apc(2, "m", 160, 140, 400, 240)),
                (0.46, touch_apc(1, "u", 240, 100, 400, 240) + touch_apc(2, "u", 160, 140, 400, 240)),
                (0.65, b"q"),
            ],
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        modes = RAW_TOUCH_MODE_RE.findall(out)
        self.assertEqual((modes[0], modes[-1]), (b"1", b"0"))
        haptics = HAPTIC_RE.findall(out)
        self.assertTrue(any(b"k=1" in h for h in haptics), f"expected water-drop haptic, got {haptics}")


        code, out, err, b_t, a_t = run_in_pty(
            [str(BIN_SAND)],
            winsize=(40, 12, 400, 240),
            caps_reply=V10_CAPS_REPLY,
            events=[
                (0.25, touch_apc(1, "d", 200, 120, 400, 240) + touch_apc(1, "u", 200, 120, 400, 240)),
                (1.60, touch_apc(2, "d", 80, 220, 400, 240)),
                (1.72, touch_apc(2, "m", 180, 210, 400, 240)),
                (1.84, touch_apc(2, "m", 300, 200, 400, 240)),
                (1.94, touch_apc(2, "u", 300, 200, 400, 240)),
                (2.25, b" "),
                (2.65, b"q"),
            ],
            timeout=8,
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(b_t, a_t)
        modes = RAW_TOUCH_MODE_RE.findall(out)
        self.assertEqual((modes[0], modes[-1]), (b"1", b"0"))
        haptics = HAPTIC_RE.findall(out)
        self.assertTrue(any(b"k=2" in h for h in haptics), f"expected shatter blast k=2, got {haptics}")

    def test_player_braille_byte_exact_and_fallback(self):
        vtd.make_video()

        for label, caps, extra in (
            ("ink_a=p", V10_CAPS_REPLY, ["--no-zlib", "--no-audio", "--alt"]),
            ("ansi_fallback", FULL_CAPS_REPLY, ["--no-zlib", "--no-audio", "--alt"]),
        ):
            with self.subTest(mode=label):
                common = [
                    str(E2E_VIDEO), "-m", "braille", "-w", "24",
                    "--fps", "10", "--duration", "0.3",
                ] + extra
                c_code, c_out, c_err, _, _ = run_in_pty(
                    [str(BIN_PLAYER)] + common, winsize=(40, 16, 400, 320), caps_reply=caps, timeout=10
                )
                p_code, p_out, p_err, _, _ = run_in_pty(
                    [sys.executable, str(PY_PLAYER)] + common, winsize=(40, 16, 400, 320), caps_reply=caps, timeout=10
                )
                self.assertEqual(c_code, 0, c_err)
                self.assertEqual(p_code, 0, p_err)

                def normalize(stream: bytes) -> bytes:
                    s = FENCE_RE.sub(b"", stream)
                    s = re.sub(rb"\x1b\[c", b"", s)
                    s = APC_QUERY_RE.sub(b"", s)
                    return s

                c_norm = normalize(c_out)
                p_norm = normalize(p_out)
                if label == "ink_a=p":
                    self.assertGreater(len(BRAILLE_INK_RE.findall(c_norm)), 0, "expected a=p ink packets")
                else:
                    self.assertEqual(len(BRAILLE_INK_RE.findall(c_norm)), 0)
                    self.assertIn(b"\x1b[38;2;", c_norm)
                self.assertEqual(c_norm, p_norm, f"C vs Python -m braille ({label}) byte mismatch")

    def test_player_pipe_hud_hdr_rotation_and_audio(self):
        with tempfile.TemporaryDirectory(prefix="dotplay-v10-") as tmp:
            tmp_dir = Path(tmp)


            w, h = 32, 16
            frame_red = bytes([240, 20, 20]) * (w * h)
            frame_grn = bytes([20, 230, 20]) * (w * h)
            frame_blu = bytes([20, 20, 240]) * (w * h)
            code, out, err = run_pipe_with_tty(
                [str(BIN_PLAYER), "--pipe", f"{w}x{h}", "-w", "16", "--fps", "8", "--no-audio", "-"],
                frame_red + frame_grn + frame_blu,
                winsize=(40, 12, 400, 240),
                caps_reply=V10_CAPS_REPLY,
                timeout=8,
            )
            self.assertEqual(code, 0, err)
            p_frames = decode_apc_frames(out)
            self.assertEqual(len(p_frames), 3, f"expected 3 piped frames, got {len(p_frames)}")
            self.assertEqual((p_frames[0][0]["c"], p_frames[0][0]["r"]), ("16", "4"))
            for idx, dominant in enumerate((0, 1, 2)):
                arr = np.frombuffer(p_frames[idx][1], dtype=np.uint8).reshape(-1, 3)
                means = arr.mean(axis=0)
                self.assertEqual(int(np.argmax(means)), dominant, f"pipe frame {idx} wrong color {means}")


            vtd.make_video()
            code, out, err, b_t, a_t = run_in_pty(
                [str(BIN_PLAYER), str(E2E_VIDEO), "-w", "32", "--fps", "15", "--duration", "2.0", "--no-audio", "--alt"],
                winsize=(40, 16, 400, 320),
                caps_reply=V10_CAPS_REPLY,
                events=[(0.25, b"\x1b[C"), (0.45, b"i"), (0.65, b"q")],
                timeout=8,
            )
            self.assertEqual(code, 0, err)
            self.assertEqual(b_t, a_t)
            self.assertGreaterEqual(len(decode_apc_frames(out)), 3)


            for trc, fname in (("smpte2084", "pq.mkv"), ("arib-std-b67", "hlg.mkv")):
                clip = tmp_dir / fname
                subprocess.run([
                    "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                    "-f", "lavfi", "-i", "testsrc2=size=128x64:rate=15:duration=0.35",
                    "-pix_fmt", "yuv420p10le",
                    "-color_primaries", "bt2020", "-color_trc", trc, "-colorspace", "bt2020nc",
                    "-c:v", "libx264", "-preset", "ultrafast", str(clip),
                ], check=True, timeout=15)
                for extra in ([], ["--hdr", "3.0"]):
                    code, out, err, _, _ = run_in_pty(
                        [str(BIN_PLAYER), str(clip), "-w", "20", "--fps", "15", "--duration", "0.25", "--no-audio"] + extra,
                        winsize=(40, 14, 400, 280),
                        caps_reply=V10_CAPS_REPLY,
                        timeout=10,
                    )
                    self.assertEqual(code, 0, f"{trc} {extra} failed: {err}")
                    frames = decode_apc_frames(out)
                    self.assertGreaterEqual(len(frames), 2, f"{trc} {extra} emitted too few frames")
                    arr = np.frombuffer(frames[0][1], dtype=np.uint8)
                    self.assertGreater(float(arr.mean()), 5.0, f"{trc} {extra} rendered all-black")


            raw_mp4 = tmp_dir / "raw90.mp4"
            rot_mp4 = tmp_dir / "rot90.mp4"
            subprocess.run([
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "color=c=0x20a0ff:s=160x80:r=15:d=0.3",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", str(raw_mp4),
            ], check=True, timeout=15)
            subprocess.run([
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-display_rotation", "90", "-i", str(raw_mp4),
                "-c", "copy", str(rot_mp4),
            ], check=True, timeout=15)
            code, out, err, _, _ = run_in_pty(
                [str(BIN_PLAYER), str(rot_mp4), "-w", "16", "--fps", "15", "--duration", "0.25", "--no-audio"],
                winsize=(40, 30, 400, 600),
                caps_reply=V10_CAPS_REPLY,
                timeout=10,
            )
            self.assertEqual(code, 0, err)
            r_frames = decode_apc_frames(out)
            self.assertGreaterEqual(len(r_frames), 1)
            rc, rr = int(r_frames[0][0]["c"]), int(r_frames[0][0]["r"])

            self.assertGreater(rr * 2, rc, f"rotated 90deg clip expected portrait grid, got {rc}x{rr}")


            av_mp4 = tmp_dir / "av.mp4"
            subprocess.run([
                "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=96x64:rate=15:duration=0.9",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.9",
                "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-shortest", str(av_mp4),
            ], check=True, timeout=15)
            code, out, err, _, _ = run_in_pty(
                [str(BIN_PLAYER), str(av_mp4), "-w", "16", "--fps", "15", "--volume", "80"],
                winsize=(40, 14, 400, 280),
                caps_reply=V10_CAPS_REPLY,
                events=[(0.25, b"-"), (0.35, b" "), (0.48, b" "), (0.62, b"q")],
                timeout=10,
            )
            self.assertEqual(code, 0, err)
            audio_pkts = AUDIO_APC_RE.findall(out)
            self.assertTrue(any(p.startswith(b"o=open,") for p in audio_pkts), f"missing o=open in {audio_pkts[:5]}")
            self.assertTrue(any(p.startswith(b"o=data,") for p in audio_pkts), "missing o=data audio chunks")
            self.assertTrue(any(p.startswith(b"o=vol,") for p in audio_pkts), "missing o=vol packet")
            self.assertTrue(any(p.startswith(b"o=pause,") for p in audio_pkts), "missing o=pause packet")
            self.assertTrue(any(p.startswith(b"o=close,") for p in audio_pkts), "missing o=close packet")


            for extra, caps in ((["--no-audio"], V10_CAPS_REPLY), ([], FULL_CAPS_REPLY)):
                code, out, err, _, _ = run_in_pty(
                    [str(BIN_PLAYER), str(av_mp4), "-w", "16", "--fps", "15", "--duration", "0.25"] + extra,
                    winsize=(40, 14, 400, 280),
                    caps_reply=caps,
                    timeout=10,
                )
                self.assertEqual(code, 0, err)
                self.assertEqual(AUDIO_APC_RE.findall(out), [], f"unexpected a=a for {extra}")


@unittest.skipUnless(vtd.DAEMON.exists(), "libluma_vtd.so not present")
class RealLumaVtdTest(unittest.TestCase):
    def setUp(self):
        vtd.make_video()

    def test_vtd_luma_dotplay_natural_alt_and_sigint(self):

        with vtd.daemon() as (root, name, token, abi, control):
            status = root / "status"
            script = (
                f"{shlex.quote(str(BIN_PLAYER))} {shlex.quote(str(E2E_VIDEO))} "
                f"-w 4 --fps 30 --duration 3; rc=$?; "
                f"printf 'NATIVE_RC=%s\\n' \"$rc\"; printf '%s' \"$rc\" > {shlex.quote(str(status))}"
            )
            win = uuid.uuid4().hex
            vtd.create_window(control, win, script)
            self.assertEqual(vtd.wait_file(status, timeout=12.0), "0")
            att, snap = vtd.attach(name, token, abi, win, 2)
            att.close()
            self.assertIsNotNone(
                re.search(rb"(?:[\x00-\x03]{2}\xff){32}", snap),
                "final blue native RGB frame absent from GHOSTSNP",
            )
            self.assertIn(b"NATIVE_RC=0", snap)


        with vtd.daemon() as (root, name, token, abi, control):
            status = root / "status"
            termios_path = root / "termios"
            script = (
                f"{shlex.quote(str(BIN_PLAYER))} {shlex.quote(str(E2E_VIDEO))} "
                f"-w 4 --fps 30 --duration 30 --loop; rc=$?; "
                f"stty -a > {shlex.quote(str(termios_path))}; "
                f"printf '%s' \"$rc\" > {shlex.quote(str(status))}"
            )
            win = uuid.uuid4().hex
            vtd.create_window(control, win, script)
            time.sleep(0.6)
            att, _ = vtd.attach(name, token, abi, win, 1)
            att.sendall(vtd.pack(9, struct.pack("<I", 1) + b"\x03"))
            att.close()
            self.assertEqual(vtd.wait_file(status, timeout=8.0), "130")
            flags = set(re.split(r"[\s;]+", termios_path.read_text()))
            self.assertIn("echo", flags)
            self.assertIn("icanon", flags)
            self.assertNotIn("-echo", flags)

    def test_vtd_dots_ripple_interactive_landscape_reattach_and_quit(self):
        with vtd.daemon() as (root, name, token, abi, control):
            status, go = root / "status", root / "go"
            win = uuid.uuid4().hex
            vtd.create_window(
                control,
                win,
                f"while [ ! -f {go} ]; do sleep 0.02; done; "
                f"{shlex.quote(str(BIN_RIPPLE))} -L --hdr 3.0 --seed 1; printf '%s' \"$?\" > {status}",
            )
            ui, _ = vtd.attach(name, token, abi, win, 1, True)
            buf, acked = bytearray(), 0

            def send(data, gen):
                ui.sendall(vtd.pack(9, struct.pack("<I", gen) + data))

            def resize(c, r, gen):
                ui.sendall(vtd.pack(10, struct.pack("<IHHHHH", gen, c, r, 10, 20, c * 10)))

            def until(pred, gen, limit=8.0):
                nonlocal acked
                deadline = time.monotonic() + limit
                while not pred():
                    self.assertLess(time.monotonic(), deadline, bytes(buf[-300:]))
                    kind, _, payload = vtd.receive_frame(ui)
                    self.assertEqual(kind, 8)
                    if payload[12] != 1:
                        continue
                    buf.extend(payload[13:])
                    fences = list(FENCE_RE.finditer(buf))
                    for f in fences[acked:]:
                        send(f.group(0), gen)
                    acked = len(fences)

            go.touch()
            until(lambda: b"a=o,m=landscape" in buf, 1)
            resize(100, 30, 1)
            until(lambda: acked > 3, 1)
            self.assertIn(b"\x1b[?1002h\x1b[?1016h", buf)
            self.assertIn(b"a=t,i=1,c=100,r=30,", buf)
            self.assertIn(b",h=30,", buf)

            send(b"\x1b[<0;505;301M\x1b[<0;505;301m", 1)
            target = acked + 3
            until(lambda: acked > target, 1)

            ui.close()
            ui, snap = vtd.attach(name, token, abi, win, 2, True)
            self.assertGreater(len(snap), 10000)
            buf.clear()
            acked = 0
            resize(60, 40, 2)
            until(lambda: b"a=t,i=1,c=60,r=40," in buf and acked > 2, 2)

            send(b"q", 2)
            until(lambda: py_dotplay.EXIT_ALT_SCREEN in buf, 2)
            self.assertIn(b"a=o,m=auto", buf)
            self.assertIn(b"\x1b[?1016l\x1b[?1002l", buf)
            self.assertEqual(vtd.wait_file(status), "0")
            ui.close()

    def test_vtd_dots_life_and_neon_dotart(self):

        with vtd.daemon() as (root, name, token, abi, control):
            status, go = root / "status", root / "go"
            win = uuid.uuid4().hex
            vtd.create_window(
                control,
                win,
                f"while [ ! -f {go} ]; do sleep 0.02; done; "
                f"{shlex.quote(str(BIN_LIFE))} --seed 1 {shlex.quote(str(E2E_VIDEO))}; "
                f"printf '%s' \"$?\" > {status}",
            )
            ui, _ = vtd.attach(name, token, abi, win, 1, True)
            buf, acked = bytearray(), 0

            def send(data):
                ui.sendall(vtd.pack(9, struct.pack("<I", 1) + data))

            def until(pred):
                nonlocal acked
                deadline = time.monotonic() + 8.0
                while not pred():
                    self.assertLess(time.monotonic(), deadline, bytes(buf[-300:]))
                    kind, _, payload = vtd.receive_frame(ui)
                    self.assertEqual(kind, 8)
                    if payload[12] != 1:
                        continue
                    buf.extend(payload[13:])
                    fences = list(FENCE_RE.finditer(buf))
                    for f in fences[acked:]:
                        send(f.group(0))
                    acked = len(fences)

            go.touch()
            until(lambda: acked > 2)
            send(b"\x1b[<0;200;120M\x1b[<0;200;120m")
            target = acked + 3
            until(lambda: acked > target)
            send(b" ")
            target = acked + 2
            until(lambda: acked > target)
            send(b"q")
            until(lambda: py_dotplay.EXIT_ALT_SCREEN in buf)
            self.assertEqual(vtd.wait_file(status), "0")
            ui.close()


        with vtd.daemon() as (root, name, token, abi, control):
            status = root / "status"
            win = uuid.uuid4().hex
            vtd.create_window(
                control,
                win,
                f"{shlex.quote(str(BIN_DOTART))} -w 40; printf '%s' \"$?\" > {status}",
            )
            self.assertEqual(vtd.wait_file(status, timeout=8.0), "0")
            att, snap = vtd.attach(name, token, abi, win, 2)
            att.close()

            frame = subprocess.check_output(
                [str(BIN_DOTART), "-w", "40", "--cell-aspect", str(8 / 15), "--force-native"],
                timeout=8,
            )
            header, rgb, _ = decode_apc_frames(frame)[0]
            self.assertEqual(header["l"], "2x4")
            self.assertEqual(len(rgb), 40 * 14 * 24)
            self.assertTrue(rgb in snap, "full RGB frame missing from the restored terminal")

    def test_vtd_dots_knead_and_pet_v10(self):
        for label, cmd, touch_seq, want_haptic in (
            (
                "dots-knead",
                f"{shlex.quote(str(BIN_KNEAD))} --hdr 3.0",
                touch_apc(1, "d", 250, 180, 640, 360)
                + touch_apc(2, "d", 390, 180, 640, 360)
                + touch_apc(1, "m", 200, 130, 640, 360)
                + touch_apc(2, "m", 440, 230, 640, 360),
                b"k=1",
            ),
            (
                "dots-pet",
                f"{shlex.quote(str(BIN_PET))} --seed 7 --hdr 3.0",
                touch_apc(1, "d", 320, 250, 640, 360)
                + touch_apc(1, "m", 332, 248, 640, 360),
                b"k=4",
            ),
        ):
            with self.subTest(toy=label):
                with vtd.daemon() as (root, name, token, abi, control):
                    status, go = root / "status", root / "go"
                    win = uuid.uuid4().hex
                    vtd.create_window(
                        control,
                        win,
                        f"while [ ! -f {go} ]; do sleep 0.02; done; "
                        f"{cmd}; printf '%s' \"$?\" > {status}.tmp && mv {status}.tmp {status}",
                    )
                    ui, _ = vtd.attach(name, token, abi, win, 1, True)
                    buf, acked = bytearray(), 0

                    def send(data):
                        ui.sendall(vtd.pack(9, struct.pack("<I", 1) + data))

                    def until(pred, limit=8.0):
                        nonlocal acked
                        deadline = time.monotonic() + limit
                        while not pred():
                            self.assertLess(time.monotonic(), deadline, bytes(buf[-300:]))
                            kind, _, payload = vtd.receive_frame(ui)
                            self.assertEqual(kind, 8)
                            if payload[12] != 1:
                                continue
                            buf.extend(payload[13:])
                            fences = list(FENCE_RE.finditer(buf))
                            for f in fences[acked:]:
                                send(f.group(0))
                            acked = len(fences)

                    try:
                        go.touch()
                        until(lambda: b"a=m,e=1" in buf and acked > 2)
                        send(touch_seq)
                        target = acked + 3
                        until(lambda: acked > target)
                        self.assertTrue(
                            any(want_haptic in h for h in HAPTIC_RE.findall(buf)),
                            f"{label}: expected haptic {want_haptic!r}, got {HAPTIC_RE.findall(buf)}",
                        )
                        send(b"q")
                        until(lambda: py_dotplay.EXIT_ALT_SCREEN in buf)
                        self.assertIn(b"a=m,e=0", buf)
                        self.assertEqual(vtd.wait_file(status), "0")
                    finally:
                        ui.close()

    def test_vtd_luma_pocket_waits_for_room_and_plays(self):
        def touch(pid, state, x, y):
            return touch_apc(pid, state, int(x * 7), int(y * 7), 1260, 2156)

        with tempfile.TemporaryDirectory(prefix="pocket-") as tmp, tempfile.TemporaryDirectory(prefix="pocket-state-") as state:
            for i in range(6):
                with open(Path(tmp) / f"part-{i}.c", "wb") as f:
                    f.truncate(300 << i)
            with vtd.daemon() as (root, name, token, abi, control):
                status, go = root / "status", root / "go"
                win = uuid.uuid4().hex
                vtd.create_window(
                    control,
                    win,
                    f"while [ ! -f {go} ]; do sleep 0.02; done; "
                    f"XDG_STATE_HOME={shlex.quote(state)} {shlex.quote(str(BIN_POCKET))} {shlex.quote(tmp)}; "
                    f"printf '%s' \"$?\" > {status}.tmp && mv {status}.tmp {status}",
                )
                ui, _ = vtd.attach(name, token, abi, win, 1, True)
                buf, acked = bytearray(), 0

                def send(data):
                    ui.sendall(vtd.pack(9, struct.pack("<I", 1) + data))

                def until(pred, limit=8.0):
                    nonlocal acked
                    deadline = time.monotonic() + limit
                    while not pred():
                        self.assertLess(time.monotonic(), deadline, bytes(buf[-300:]))
                        kind, _, payload = vtd.receive_frame(ui)
                        self.assertEqual(kind, 8)
                        if payload[12] != 1:
                            continue
                        buf.extend(payload[13:])
                        fences = list(FENCE_RE.finditer(buf))
                        for f in fences[acked:]:
                            send(f.group(0))
                        acked = len(fences)

                try:
                    go.touch()
                    until(lambda: b"now 80x24" in buf)
                    self.assertNotIn(b"a=t", buf)
                    ui.sendall(vtd.pack(10, struct.pack("<IHHHHH", 1, 90, 77, 14, 28, 1260)))
                    until(lambda: b"a=m,e=1" in buf and acked > 2)
                    send(touch(1, "d", 110, 286) + touch(1, "u", 110, 286) + touch(2, "d", 55, 229) + touch(3, "d", 163, 229))
                    target = acked + 20
                    until(lambda: acked > target)
                    self.assertTrue(any(b"k=1" in h for h in HAPTIC_RE.findall(buf)))
                    send(b"q")
                    until(lambda: b"files down" in buf)
                    self.assertIn(b"a=m,e=0", buf)
                    self.assertEqual(vtd.wait_file(status), "0")
                finally:
                    ui.close()


def bench_python_ripple(w: int, h: int, frames: int = 80) -> dict:
    r = PyRipple(seed=1)
    s = py_lumadots.Screen(w, h, 0.1, 0.42)
    s.dt = 1.0 / 30.0
    r.draw(s, 0.0)
    s.to_bytes()
    s.resized = False
    times = []
    for i in range(frames):
        s.fingers = [py_lumadots.Finger(0, w * 0.5, h * 0.5)] if i == 2 else []
        t0 = time.perf_counter()
        r.draw(s, (i + 1) / 30.0)
        _ = s.to_bytes()
        times.append((time.perf_counter() - t0) * 1000.0)
    return {
        "median_ms": statistics.median(times),
        "p95_ms": sorted(times)[int(0.95 * (len(times) - 1))],
    }


def bench_python_life(w: int, h: int, frames: int = 80) -> dict:
    lf = PyLife(seed=1)
    s = py_lumadots.Screen(w, h, 0.1, 0.42)
    s.dt = 1.0 / 30.0
    lf.soup(w, h)
    lf.step()
    s.px[:] = np.where(lf.alive[..., None], lf.color + 25, lf.trail)
    s.to_bytes()
    times = []
    for _ in range(frames):
        t0 = time.perf_counter()
        lf.step()
        s.px[:] = np.where(lf.alive[..., None], lf.color + 25, lf.trail)
        _ = s.to_bytes()
        times.append((time.perf_counter() - t0) * 1000.0)
    return {
        "median_ms": statistics.median(times),
        "p95_ms": sorted(times)[int(0.95 * (len(times) - 1))],
    }


def bench_cmd_wall(cmd: list[str], runs: int = 5) -> float:

    subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
    times = []
    for _ in range(runs):
        t0 = time.perf_counter()
        subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
        times.append((time.perf_counter() - t0) * 1000.0)
    return statistics.median(times)


_DOTPLAY_BENCH_C = r"""
#include "lumadots.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int cmp_d(const void *a, const void *b) {
    double da = *(const double *)a, db = *(const double *)b;
    return (da > db) - (da < db);
}

int main(int argc, char **argv) {
    if (argc < 5) return 2;
    const char *raw_path = argv[1];
    int cols = atoi(argv[2]);
    int rows = atoi(argv[3]);
    int frames = atoi(argv[4]);
    int w = cols * 2, h = rows * 4;
    size_t fbytes = (size_t)w * (size_t)h * 6u;
    size_t rgb24_bytes = (size_t)w * (size_t)h * 3u;

    FILE *fp = fopen(raw_path, "rb");
    if (!fp) return 1;
    uint8_t *all = malloc(fbytes * (size_t)frames);
    if (!all || fread(all, 1, fbytes * (size_t)frames, fp) != fbytes * (size_t)frames) {
        fclose(fp); free(all); return 1;
    }
    fclose(fp);

    ld_tone_mapper_t *tm = ld_tone_mapper_create(w, h, 0.84f, 30.0, true, true);
    ld_encoder_t *enc = ld_encoder_create();
    uint8_t *rgb24 = malloc(rgb24_bytes);
    double *tm_ms = malloc((size_t)frames * sizeof(double));
    double *enc_ms = malloc((size_t)frames * sizeof(double));
    double *tot_ms = malloc((size_t)frames * sizeof(double));

    ld_frame_opts_t opts;
    memset(&opts, 0, sizeof(opts));
    opts.cols = cols;
    opts.rows = rows;
    opts.mode = LD_MODE_2X4;
    opts.use_zlib = true;
    opts.block_id = 1;
    opts.bg_scale = 26;
    opts.dot_radius_pct = 46;
    opts.effects = LD_EFFECT_MIX;

    opts.first = true;
    const uint8_t *pkt = NULL;
    size_t pkt_len = 0;
    ld_tone_mapper_map(tm, (const uint16_t *)all, rgb24);
    ld_encode_luma_frame(enc, rgb24, rgb24_bytes, &opts, &pkt, &pkt_len);
    ld_tone_mapper_reset(tm);

    size_t total_pkt_bytes = 0;
    for (int i = 0; i < frames; i++) {
        opts.first = (i == 0);
        const uint16_t *src = (const uint16_t *)(all + (size_t)i * fbytes);
        double t0 = ld_monotonic_sec();
        ld_tone_mapper_map(tm, src, rgb24);
        double t1 = ld_monotonic_sec();
        ld_encode_luma_frame(enc, rgb24, rgb24_bytes, &opts, &pkt, &pkt_len);
        double t2 = ld_monotonic_sec();
        tm_ms[i] = (t1 - t0) * 1000.0;
        enc_ms[i] = (t2 - t1) * 1000.0;
        tot_ms[i] = (t2 - t0) * 1000.0;
        total_pkt_bytes += pkt_len;
    }

    qsort(tm_ms, (size_t)frames, sizeof(double), cmp_d);
    qsort(enc_ms, (size_t)frames, sizeof(double), cmp_d);
    qsort(tot_ms, (size_t)frames, sizeof(double), cmp_d);

    printf("{\"tone_median_ms\":%.4f,\"encode_median_ms\":%.4f,\"total_median_ms\":%.4f,"
           "\"total_p95_ms\":%.4f,\"libdeflate\":%s,\"avg_pkt_bytes\":%zu}\n",
           tm_ms[frames / 2], enc_ms[frames / 2], tot_ms[frames / 2],
           tot_ms[(int)((double)(frames - 1) * 0.95)],
           ld_encoder_has_libdeflate(enc) ? "true" : "false",
           total_pkt_bytes / (size_t)frames);

    free(tm_ms); free(enc_ms); free(tot_ms); free(rgb24); free(all);
    ld_encoder_destroy(enc);
    ld_tone_mapper_destroy(tm);
    return 0;
}
"""


def bench_dotplay_pipeline(video: Path, cols: int, rows: int, frames: int = 60, pin: bool = False) -> dict:
    prefix = ["taskset", "80"] if pin else []
    width, height = cols * 2, rows * 4
    ff_cmd = py_dotplay.build_ffmpeg_command(str(video), width, height, 30.0, 0.0, frames / 30.0, deep=True)
    src = py_dotplay.FFmpegSource(ff_cmd, width * height * 6)
    raw_frames = []
    try:
        while len(raw_frames) < frames:
            f = src.read_frame()
            if f is None:
                break
            raw_frames.append(f)
    finally:
        src.close()


    tm = py_dotplay.ToneMapper(width, height, 0.84, 30.0, adaptive=True, merge=True)
    enc = py_dotplay.NativeEncoder(cols, rows, "2x4", True, bg_scale=26, dot_radius_pct=46, effects=py_dotplay.EFFECT_MIX)
    _ = enc.encode(tm.map(raw_frames[0]), True)
    tm = py_dotplay.ToneMapper(width, height, 0.84, 30.0, adaptive=True, merge=True)
    py_tm, py_enc, py_tot = [], [], []
    for idx, f in enumerate(raw_frames):
        t0 = time.perf_counter()
        toned = tm.map(f)
        t1 = time.perf_counter()
        _ = enc.encode(toned, idx == 0)
        t2 = time.perf_counter()
        py_tm.append((t1 - t0) * 1000.0)
        py_enc.append((t2 - t1) * 1000.0)
        py_tot.append((t2 - t0) * 1000.0)


    c_stats = {}
    with tempfile.TemporaryDirectory(prefix="dotplay-bench-") as tmp:
        raw_bin = Path(tmp) / "frames.rgb48"
        c_src = Path(tmp) / "bench.c"
        c_bin = Path(tmp) / "bench"
        with open(raw_bin, "wb") as fp:
            for f in raw_frames:
                fp.write(f)
        c_src.write_text(_DOTPLAY_BENCH_C)
        subprocess.check_call([
            "clang", "-std=c17", "-O3", "-mcpu=native", "-flto", "-pthread",
            f"-I{NATIVE_DIR}", str(c_src), str(OUT_DIR / "liblumadots.a"),
            "-lz", "-lm", "-ldl", "-o", str(c_bin),
        ])
        out = subprocess.check_output(
            prefix + [str(c_bin), str(raw_bin), str(cols), str(rows), str(len(raw_frames))],
            text=True,
        )
        c_stats = json.loads(out.strip().splitlines()[-1])

    py_med = statistics.median(py_tot)
    c_med = c_stats["total_median_ms"]
    return {
        "video": video.name,
        "grid": f"{cols}x{rows} ({width}x{height} dots)",
        "frames": len(raw_frames),
        "py_tone_median_ms": statistics.median(py_tm),
        "py_encode_median_ms": statistics.median(py_enc),
        "py_frame_median_ms": py_med,
        "c_tone_median_ms": c_stats["tone_median_ms"],
        "c_encode_median_ms": c_stats["encode_median_ms"],
        "c_frame_median_ms": c_med,
        "c_frame_p95_ms": c_stats["total_p95_ms"],
        "libdeflate": c_stats["libdeflate"],
        "speedup": py_med / c_med if c_med > 0 else 0.0,
    }


_BRAILLE_BENCH_C = r"""
#include "lumadots.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int cmp_d(const void *a, const void *b) {
    double da = *(const double *)a, db = *(const double *)b;
    return (da > db) - (da < db);
}

int main(int argc, char **argv) {
    if (argc < 6) return 2;
    const char *raw_path = argv[1];
    int cols = atoi(argv[2]);
    int rows = atoi(argv[3]);
    int frames = atoi(argv[4]);
    int ink = atoi(argv[5]);
    size_t fbytes = (size_t)cols * (size_t)rows * 24u;

    FILE *fp = fopen(raw_path, "rb");
    if (!fp) return 1;
    uint8_t *all = malloc(fbytes * (size_t)frames);
    if (!all || fread(all, 1, fbytes * (size_t)frames, fp) != fbytes * (size_t)frames) {
        fclose(fp); free(all); return 1;
    }
    fclose(fp);

    ld_encoder_t *enc = ld_encoder_create();
    double *ms = malloc((size_t)frames * sizeof(double));
    ld_frame_opts_t opts;
    memset(&opts, 0, sizeof(opts));
    opts.cols = cols;
    opts.rows = rows;
    opts.mode = LD_MODE_BRAILLE;
    opts.use_zlib = true;
    opts.block_id = 1;
    opts.term_cols = cols;
    opts.term_rows = rows;
    opts.alt_screen = true;

    const uint8_t *pkt = NULL;
    size_t pkt_len = 0;
    opts.first = true;
    ld_encode_braille_frame(enc, all, fbytes, &opts, ink != 0, &pkt, &pkt_len);

    size_t total_bytes = 0;
    for (int i = 0; i < frames; i++) {
        opts.first = (i == 0);
        const uint8_t *src = all + (size_t)i * fbytes;
        double t0 = ld_monotonic_sec();
        ld_encode_braille_frame(enc, src, fbytes, &opts, ink != 0, &pkt, &pkt_len);
        double t1 = ld_monotonic_sec();
        ms[i] = (t1 - t0) * 1000.0;
        total_bytes += pkt_len;
    }

    qsort(ms, (size_t)frames, sizeof(double), cmp_d);
    printf("{\"median_ms\":%.4f,\"p95_ms\":%.4f,\"avg_pkt_bytes\":%zu}\n",
           ms[frames / 2], ms[(int)((double)(frames - 1) * 0.95)], total_bytes / (size_t)frames);

    free(ms); free(all);
    ld_encoder_destroy(enc);
    return 0;
}
"""


def bench_braille_pipeline(video: Path, cols: int, rows: int, frames: int = 60, ink: bool = True, pin: bool = False) -> dict:
    prefix = ["taskset", "80"] if pin else []
    width, height = cols * 2, rows * 4
    ff_cmd = py_dotplay.build_ffmpeg_command(str(video), width, height, 30.0, 0.0, frames / 30.0, deep=False)
    src = py_dotplay.FFmpegSource(ff_cmd, width * height * 3)
    raw_frames = []
    try:
        while len(raw_frames) < frames:
            f = src.read_frame()
            if f is None:
                break
            raw_frames.append(f)
    finally:
        src.close()

    py_enc = py_dotplay.BrailleEncoder(
        cols, rows, True, ink=ink, terminal_columns=cols, terminal_rows=rows, alt_screen=True, gamma=1.0
    )
    _ = py_enc.encode(raw_frames[0], True)
    py_times = []
    for idx, f in enumerate(raw_frames):
        t0 = time.perf_counter()
        _ = py_enc.encode(f, idx == 0)
        py_times.append((time.perf_counter() - t0) * 1000.0)

    with tempfile.TemporaryDirectory(prefix="braille-bench-") as tmp:
        raw_bin = Path(tmp) / "frames.rgb24"
        c_src = Path(tmp) / "bench_braille.c"
        c_bin = Path(tmp) / "bench_braille"
        with open(raw_bin, "wb") as fp:
            for f in raw_frames:
                fp.write(f)
        c_src.write_text(_BRAILLE_BENCH_C)
        subprocess.check_call([
            "clang", "-std=c17", "-O3", "-mcpu=native", "-flto", "-pthread",
            f"-I{NATIVE_DIR}", str(c_src), str(OUT_DIR / "liblumadots.a"),
            "-lz", "-lm", "-ldl", "-o", str(c_bin),
        ])
        out = subprocess.check_output(
            prefix + [str(c_bin), str(raw_bin), str(cols), str(rows), str(len(raw_frames)), "1" if ink else "0"],
            text=True,
        )
        c_stats = json.loads(out.strip().splitlines()[-1])

    py_med = statistics.median(py_times)
    c_med = c_stats["median_ms"]
    return {
        "grid": f"{cols}x{rows} ({width}x{height} dots)",
        "ink": ink,
        "frames": len(raw_frames),
        "py_median_ms": py_med,
        "c_median_ms": c_med,
        "c_p95_ms": c_stats["p95_ms"],
        "avg_pkt_bytes": c_stats["avg_pkt_bytes"],
        "speedup": py_med / c_med if c_med > 0 else 0.0,
    }


def run_benchmarks(pin: bool = False) -> dict:
    vtd.make_video()
    prefix = ["taskset", "80"] if pin else []
    results = {
        "pinned": pin,
        "ripple": {},
        "life": {},
        "knead": {},
        "pet": {},
        "neon_dotart": {},
        "dotplay": {},
        "braille": {},
    }

    print("\n=== Quantitative Benchmarks: Python vs Native C17 + ARM64 NEON ===")
    if pin:
        print("(Pinned to C1-Ultra big core via `taskset 80`)")


    for w, h in ((258, 144), (320, 180)):
        key = f"{w}x{h}"
        py_r = bench_python_ripple(w, h, frames=80)
        out = subprocess.check_output(
            prefix + [str(BIN_RIPPLE), "--seed", "1", "--bench", "120", "--bench-size", key],
            text=True,
        )
        c_r = json.loads(out.strip().splitlines()[-1])
        sp = py_r["median_ms"] / c_r["total_median_ms"]
        results["ripple"][key] = {"python_ms": py_r["median_ms"], "native_ms": c_r["total_median_ms"], "speedup": sp}
        print(f"dots-ripple {key:7s}: Python {py_r['median_ms']:6.3f} ms -> Native {c_r['total_median_ms']:6.4f} ms "
              f"(draw {c_r['draw_median_ms']:.4f} ms, {c_r['fps_cap']:.0f} FPS cap, {sp:5.1f}x faster)")


    for w, h in ((258, 144), (320, 180)):
        key = f"{w}x{h}"
        py_l = bench_python_life(w, h, frames=80)
        out = subprocess.check_output(
            prefix + [str(BIN_LIFE), "--seed", "1", "--bench", "120", "--bench-size", key],
            text=True,
        )
        c_l = json.loads(out.strip().splitlines()[-1])
        sp = py_l["median_ms"] / c_l["total_median_ms"]
        results["life"][key] = {"python_ms": py_l["median_ms"], "native_ms": c_l["total_median_ms"], "speedup": sp}
        print(f"dots-life   {key:7s}: Python {py_l['median_ms']:6.3f} ms -> Native {c_l['total_median_ms']:6.4f} ms "
              f"(step {c_l['step_median_ms']:.4f} ms, {c_l['fps_cap']:.0f} FPS cap, {sp:5.1f}x faster)")


    for w, h in ((258, 144), (516, 288)):
        key = f"{w}x{h}"
        out = subprocess.check_output(
            prefix + [str(BIN_KNEAD), "--bench", "120", "--bench-size", key],
            text=True,
        )
        c_k = json.loads(out.strip().splitlines()[-1])
        results["knead"][key] = c_k
        print(f"dots-knead  {key:7s}: Native {c_k['total_median_ms']:6.4f} ms "
              f"(draw {c_k['draw_median_ms']:.4f} ms, p95 {c_k['total_p95_ms']:.4f} ms, {c_k['fps_cap']:.0f} FPS cap)")


    for w, h in ((258, 144), (516, 288)):
        key = f"{w}x{h}"
        out = subprocess.check_output(
            prefix + [str(BIN_PET), "--seed", "1", "--bench", "120", "--bench-size", key],
            text=True,
        )
        c_p = json.loads(out.strip().splitlines()[-1])
        results["pet"][key] = c_p
        print(f"dots-pet    {key:7s}: Native {c_p['total_median_ms']:6.4f} ms "
              f"(draw {c_p['draw_median_ms']:.4f} ms, p95 {c_p['total_p95_ms']:.4f} ms, {c_p['fps_cap']:.0f} FPS cap)")


    for label, flags in (
        ("native-2x4", ["--force-native", "-m", "braille", "-n"]),
        ("native-1x2", ["--force-native", "-m", "heart", "-n"]),
        ("ansi-braille", ["--ansi", "-m", "braille", "-n"]),
        ("ansi-heart", ["--ansi", "-m", "heart", "-n"]),
        ("mono", ["--mono", "-n"]),
    ):
        py_ms = bench_cmd_wall(prefix + [sys.executable, str(PY_DOTART)] + flags, runs=3)
        c_ms = bench_cmd_wall(prefix + [str(BIN_DOTART)] + flags, runs=5)
        sp = py_ms / c_ms
        results["neon_dotart"][label] = {"python_ms": py_ms, "native_ms": c_ms, "speedup": sp}
        print(f"neon-dotart {label:12s}: Python {py_ms:6.1f} ms -> Native {c_ms:5.1f} ms ({sp:5.1f}x faster)")


    vid = E2E_VIDEO
    for cols, rows in ((129, 36), (160, 45)):
        key = f"{cols}x{rows}"
        dp = bench_dotplay_pipeline(vid, cols, rows, frames=60, pin=pin)
        results["dotplay"][key] = dp
        print(
            f"luma-dotplay {dp['grid']:20s}: Python {dp['py_frame_median_ms']:6.3f} ms "
            f"(tone {dp['py_tone_median_ms']:.2f} + enc {dp['py_encode_median_ms']:.2f}) -> "
            f"Native {dp['c_frame_median_ms']:6.4f} ms "
            f"(tone {dp['c_tone_median_ms']:.4f} + enc {dp['c_encode_median_ms']:.4f}, "
            f"p95 {dp['c_frame_p95_ms']:.4f} ms, libdeflate={dp['libdeflate']}, {dp['speedup']:5.1f}x faster)"
        )


    for cols, rows, ink in ((159, 40, True), (159, 40, False), (129, 36, True)):
        key = f"{cols}x{rows}_{'ink' if ink else 'ansi'}"
        br = bench_braille_pipeline(vid, cols, rows, frames=60, ink=ink, pin=pin)
        results["braille"][key] = br
        print(
            f"braille      {br['grid']:20s} ({'a=p' if ink else 'ansi':4s}): "
            f"Python {br['py_median_ms']:6.3f} ms -> Native {br['c_median_ms']:6.4f} ms "
            f"(p95 {br['c_p95_ms']:.4f} ms, {br['avg_pkt_bytes']} B/f, {br['speedup']:5.1f}x faster)"
        )

    return results


def main():
    ap = argparse.ArgumentParser(description="Native dot-matrix parity, VTD, and benchmark suite")
    ap.add_argument("--bench-only", action="store_true", help="Run benchmarks only")
    ap.add_argument("--no-bench", action="store_true", help="Skip benchmarks")
    ap.add_argument("--pin", action="store_true", help="Pin benchmarks to core 7 via taskset 80")
    ap.add_argument("--json", dest="json_out", help="Write benchmark JSON to path")
    args, unittest_args = ap.parse_known_args()

    if not args.bench_only:
        suite = unittest.defaultTestLoader.loadTestsFromModule(sys.modules[__name__])
        runner = unittest.TextTestRunner(verbosity=2)
        res = runner.run(suite)
        if not res.wasSuccessful():
            return 1

    if not args.no_bench:
        bench = run_benchmarks(pin=args.pin)
        if args.json_out:
            Path(args.json_out).write_text(json.dumps(bench, indent=2) + "\n")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
