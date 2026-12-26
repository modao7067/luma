#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import contextlib
import dataclasses
import io
import os
import re
import subprocess
import sys
import tempfile
import unittest
import zlib
from pathlib import Path

import numpy as np

if str(Path(__file__).resolve().parent) not in sys.path:
    sys.path.insert(0, str(Path(__file__).resolve().parent))

import luma_dotplay as dot


APC_RE = re.compile(rb"\x1b_L([^\x1b\x07]*?);([A-Za-z0-9+/=]*)\x1b\\")


class FakeClock:
    def __init__(self):
        self.value = 0.0

    def __call__(self):
        return self.value

    def advance(self, seconds):
        self.value += max(0.0, seconds)


class FakeTerminal:
    def __init__(self, clock, chunks=(), auto_ack=False, ack_delay=0.0, interactive=True):
        self.clock = clock
        self.chunks = list(chunks)
        self.auto_ack = auto_ack
        self.ack_delay = ack_delay
        self.interactive = interactive
        self.output = bytearray()
        self.ack_times = []
        self.da1_written = 0
        self.da1_returned = 0
        self.high_water = 0

    def write(self, data):
        self.output.extend(data)
        if self.auto_ack:
            count = data.count(dot.DA1_QUERY)
            for _ in range(count):
                self.da1_written += 1
                self.ack_times.append(self.clock() + self.ack_delay)
                self.high_water = max(
                    self.high_water, self.da1_written - self.da1_returned
                )

    def due_acks(self):
        due = [value for value in self.ack_times if value <= self.clock() + 1e-9]
        self.ack_times = [value for value in self.ack_times if value > self.clock() + 1e-9]
        if due:
            self.da1_returned += len(due)
            return dot.DA1_QUERY * len(due)
        return b""

    def read(self, timeout, size=4096):
        if self.chunks:
            chunk = self.chunks.pop(0)
            if len(chunk) > size:
                self.chunks.insert(0, chunk[size:])
                return chunk[:size]
            return chunk
        due = self.due_acks()
        if due:
            return due[:size]
        if timeout <= 0:
            return b""
        target = self.clock() + timeout
        if self.auto_ack and self.ack_times and min(self.ack_times) <= target:
            self.clock.value = min(self.ack_times)
            return self.due_acks()[:size]
        self.clock.value = target
        return b""


class FakeRawMode:
    def __init__(self):
        self.entered = False
        self.restored = False

    def enter(self):
        self.entered = True

    def restore(self):
        self.restored = True


class FakeSource:
    def __init__(self, frames, clock=None, advances=None):
        self.frames = list(frames)
        self.clock = clock
        self.advances = advances or {}
        self.index = 0
        self.closed = False

    def read_frame(self):
        if self.index >= len(self.frames):
            return None
        index = self.index
        self.index += 1
        if self.clock is not None:
            self.clock.advance(self.advances.get(index, 0.0))
        return self.frames[index]

    def close(self):
        self.closed = True


class InterruptSource:
    def __init__(self):
        self.closed = False

    def read_frame(self):
        raise KeyboardInterrupt

    def close(self):
        self.closed = True


class CountingEncoder:
    def __init__(self):
        self.calls = []

    def encode(self, raw, first):
        self.calls.append((raw, first))
        return b"frame:" + raw


class FakeProcess:
    def __init__(self, stdout=b"", status=None, hang_after_terminate=False):
        self.stdout = io.BytesIO(stdout)
        self.stderr = io.BytesIO()
        self.status = status
        self.hang_after_terminate = hang_after_terminate
        self.terminated = False
        self.killed = False

    def poll(self):
        return self.status

    def terminate(self):
        self.terminated = True
        if not self.hang_after_terminate:
            self.status = -15

    def kill(self):
        self.killed = True
        self.status = -9

    def wait(self, timeout=None):
        if self.status is None:
            raise subprocess.TimeoutExpired("fake", timeout or 0)
        return self.status


def parse_apcs(data):
    result = []
    for match in APC_RE.finditer(data):
        values = []
        for item in match.group(1).split(b","):
            key, value = item.split(b"=", 1)
            values.append((key.decode(), value.decode()))
        result.append((dict(values), [key for key, _ in values], match.group(2)))
    return result


def decode_all(command, frame_size, limit=None):
    source = dot.FFmpegSource(command, frame_size)
    frames = []
    try:
        while limit is None or len(frames) < limit:
            frame = source.read_frame()
            if frame is None:
                break
            frames.append(frame)
        return frames
    finally:
        source.close()


class ProtocolTests(unittest.TestCase):
    def test_grid_uses_cell_aspect_and_height(self):
        self.assertEqual(dot.calculate_grid(1920, 1080, 80, 24), (80, 23))
        self.assertEqual(dot.calculate_grid(1920, 1080, 200, 30), (103, 29))
        self.assertEqual(dot.calculate_grid(1920, 1080, 80, 24, 160), (160, 45))
        self.assertEqual(dot.calculate_grid(9, 16, 80, 24), (25, 22))

    def test_symbol_packing_ids_colors_and_size(self):
        colors = np.array(
            [[0, 0, 0], [12, 12, 12], [25, 25, 25], [60, 60, 60],
             [180, 180, 180], [250, 250, 250], [255, 0, 0]],
            dtype=np.uint8,
        )
        for mode, expected in (
            ("heart", [0, 1, 2, 3, 4, 5, 4]),
            ("star", [0, 1, 1, 2, 6, 7, 2]),
        ):
            with self.subTest(mode=mode):
                packed = dot.pack_symbols(colors.tobytes(), mode)
                cells = np.frombuffer(packed, dtype=np.uint8).reshape(-1, 4)
                self.assertEqual(cells.shape, (7, 4))
                self.assertEqual(cells[:, 0].tolist(), expected)
                np.testing.assert_array_equal(cells[:, 1:], colors)
                self.assertLessEqual(int(cells[:, 0].max()), 7)

    def test_compressed_chunks_retain_raw_length(self):
        columns, rows = 32, 16
        raw = np.random.default_rng(123).integers(
            0, 256, size=12 * columns * rows, dtype=np.uint8
        ).tobytes() * 2
        encoded = dot.encode_luma_frame(raw, columns, rows, "2x4", False, True)
        chunks = parse_apcs(encoded)
        self.assertGreater(len(chunks), 1)
        first = chunks[0][0]
        self.assertEqual(first["a"], "f")
        self.assertEqual(first["i"], "1")
        self.assertEqual(first["t"], str(len(raw)))
        self.assertEqual(first["z"], "1")
        self.assertEqual(first["m"], "1")
        self.assertEqual(chunks[-1][0]["m"], "0")
        for index, (_, keys, _) in enumerate(chunks[1:], 1):
            self.assertEqual(keys, ["v", "a", "i", "n", "m"])
            self.assertEqual(chunks[index][0]["n"], str(index))
        compressed = b"".join(base64.b64decode(chunk[2]) for chunk in chunks)
        self.assertEqual(zlib.decompress(compressed), raw)
        self.assertNotEqual(len(compressed), int(first["t"]))

    def test_incompressible_frame(self):
        raw = np.random.default_rng(123).bytes(24 * 16 * 16)
        chunks = parse_apcs(dot.encode_luma_frame(raw, 16, 16, "2x4", False, True))
        self.assertEqual(chunks[0][0]["z"], "0")
        self.assertEqual(b"".join(base64.b64decode(c[2]) for c in chunks), raw)

    def test_uncompressed_chunk_boundaries(self):
        columns, rows = 16, 16
        raw = bytes(range(256)) * (24 * columns * rows // 256)
        encoded = dot.encode_luma_frame(raw, columns, rows, "2x4", True, False)
        chunks = parse_apcs(encoded)
        self.assertEqual(len(chunks), 2)
        self.assertEqual(chunks[0][0]["a"], "t")
        self.assertNotIn("z", chunks[0][0])
        self.assertEqual(chunks[0][0]["t"], str(len(raw)))
        self.assertNotIn(b"=", chunks[0][2])
        joined = b"".join(base64.b64decode(chunk[2]) for chunk in chunks)
        self.assertEqual(joined, raw)

    def test_fragmented_handshake(self):
        clock = FakeClock()
        terminal = FakeTerminal(
            clock,
            chunks=[
                b"\x1b_Lv=1,a=q,ok=1,l=2",
                b"x4:1x2,f=1,z=1\x1b\\\x1b[?",
                b"62;1c",
            ],
        )
        capabilities = dot.probe_luma(terminal, clock=clock)
        self.assertTrue(capabilities.ok)
        self.assertTrue(capabilities.frame_update)
        self.assertTrue(capabilities.zlib)
        self.assertEqual(capabilities.layouts, frozenset(("2x4", "1x2")))
        self.assertEqual(bytes(terminal.output), dot.APC_QUERY)
        old = dot.parse_probe_reply(b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2\x1b\\\x1b[c")
        self.assertTrue(old.ok)
        self.assertFalse(old.frame_update)

    def test_handshake_requires_da1_sentinel(self):
        clock = FakeClock()
        terminal = FakeTerminal(
            clock,
            chunks=[b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,z=1\x1b\\"],
        )
        capabilities = dot.probe_luma(terminal, timeout=0.01, clock=clock)
        self.assertFalse(capabilities.ok)
        self.assertAlmostEqual(clock(), 0.01)

    def test_da1_parser_across_fragments_and_input(self):
        parser = dot.DA1Parser()
        self.assertEqual(parser.feed(b"keys\x1b["), 0)
        self.assertEqual(parser.feed(b"?62;1c-more\x9b"), 1)
        self.assertEqual(parser.feed(b"1;2ctrailing"), 1)
        self.assertEqual(parser.buffer, bytearray())
        self.assertEqual(parser.feed(b"unrelated-user-input"), 0)
        self.assertEqual(parser.buffer, bytearray())

    def test_ansi_first_and_update_frames(self):
        encoder = dot.AnsiEncoder(1, 1, "2x4")
        raw = bytes((255, 0, 0)) * 8
        first = encoder.encode(raw, True)
        second = encoder.encode(raw, False)
        self.assertIn("⣿".encode(), first)
        self.assertIn(b"\x1b[38;2;255;0;0m", first)
        self.assertNotIn(b"\x1b[1A", first)
        self.assertTrue(first.endswith(b"\n"))
        self.assertTrue(second.startswith(b"\x1b[1A\r"))
        self.assertNotIn(b"\x1b_L", first + second)


class PlayerTests(unittest.TestCase):
    def test_native_actions_and_two_frame_window(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock, auto_ack=True, ack_delay=0.25)
        raw = bytes(range(48))
        source = FakeSource([raw] * 5)
        encoder = dot.NativeEncoder(2, 1, "2x4", True)
        player = dot.VideoPlayer(source, encoder, terminal, 10, True, clock=clock)
        player.play()
        actions = re.findall(rb",a=([tf]),", bytes(terminal.output))
        self.assertEqual(actions, [b"t", b"f", b"f", b"f", b"f"])
        self.assertEqual(terminal.high_water, 2)
        self.assertEqual(player.frames_sent, 5)
        self.assertEqual(player.frames_dropped, 0)
        self.assertTrue(source.closed)

    def test_late_frame_dropped_before_encoding(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock, interactive=False)
        frames = [bytes((index,)) * 3 for index in range(4)]
        source = FakeSource(frames, clock, advances={1: 0.25})
        encoder = CountingEncoder()
        player = dot.VideoPlayer(source, encoder, terminal, 10, False, clock=clock)
        player.play()
        self.assertEqual([call[0] for call in encoder.calls], [frames[0], frames[2], frames[3]])
        self.assertEqual([call[1] for call in encoder.calls], [True, False, False])
        self.assertEqual(player.frames_dropped, 1)
        self.assertEqual(player.frames_sent, 3)
        self.assertNotIn(dot.DA1_QUERY, terminal.output)

    def test_first_frame_is_never_dropped(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock, interactive=False)
        source = FakeSource([b"abc"], clock, advances={0: 10.0})
        encoder = CountingEncoder()
        player = dot.VideoPlayer(source, encoder, terminal, 10, False, clock=clock)
        player.play()
        self.assertEqual(player.frames_sent, 1)
        self.assertEqual(player.frames_dropped, 0)

    def test_decode_latency_and_overload_reanchor(self):
        clock = FakeClock()
        frames = [b"abc"] * 20
        source = FakeSource(frames, clock, {0: 5, **{i: 0.09 for i in range(2,20)}})
        player = dot.VideoPlayer(source, CountingEncoder(), FakeTerminal(clock), 30, False, clock)
        player.play()
        self.assertGreaterEqual(player.frames_sent, 5)
        self.assertGreater(player.frames_dropped, 0)

    def test_fragmented_ui_fences(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock)
        player = dot.VideoPlayer(FakeSource([b"abc"] * 2), CountingEncoder(), terminal, 30, True, clock, ui_ack=True)
        player.play()
        self.assertNotIn(dot.DA1_QUERY, terminal.output)
        player.consume(dot.DA1_QUERY + dot.apc(f"a=k,i={player.base+3}"))
        self.assertEqual(player.in_flight, 2)
        for index in [1, 1, 2]:
            ack = dot.apc(f"a=k,i={player.base+index}")
            self.assertIn(ack, terminal.output)
            player.consume(ack[:-1])
            player.consume(ack[-1:])
            self.assertEqual(player.in_flight, 2-index)

    def test_slow_da1_and_final_drain(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock, auto_ack=True, ack_delay=0.42)
        with dot.TerminalSession(terminal, FakeRawMode(), clock) as session:
            session.player = dot.VideoPlayer(FakeSource([b"abc"] * 5), CountingEncoder(), terminal, 30, True, clock, ack_timeout=0.1)
            session.player.play()
        self.assertEqual(terminal.high_water, 2)
        self.assertEqual(terminal.da1_returned, 5)
        self.assertEqual(session.player.in_flight, 0)

    def test_stderr_beyond_pipe_capacity(self):
        source = dot.FFmpegSource([sys_executable(), "-c", "import os;os.write(2,b'e'*262144+b'end');os.write(1,b'abc')"], 3)
        try:
            self.assertEqual(source.read_frame(), b"abc")
            self.assertIsNone(source.read_frame())
            self.assertEqual(source.error_text(), "e"*8189+"end")
        finally:
            source.close()

    def test_sigint_closes_active_source(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock, interactive=False)
        source = InterruptSource()
        player = dot.VideoPlayer(source, CountingEncoder(), terminal, 10, False, clock=clock)
        with self.assertRaises(KeyboardInterrupt):
            player.play()
        self.assertTrue(source.closed)

    def test_session_cleanup_on_natural_end_and_sigint(self):
        for interrupt in (False, True):
            with self.subTest(interrupt=interrupt):
                clock = FakeClock()
                terminal = FakeTerminal(clock, chunks=[b"leftover", b"\x1b[?62;1c"])
                raw_mode = FakeRawMode()
                session = dot.TerminalSession(terminal, raw_mode, clock=clock)
                try:
                    with session:
                        if interrupt:
                            raise KeyboardInterrupt
                except KeyboardInterrupt:
                    pass
                self.assertTrue(raw_mode.entered)
                self.assertTrue(raw_mode.restored)
                self.assertTrue(terminal.output.startswith(dot.HIDE_CURSOR))
                self.assertTrue(terminal.output.endswith(dot.SHOW_CURSOR))
                self.assertEqual(terminal.chunks, [])
                self.assertGreaterEqual(clock(), dot.DRAIN_SECONDS)

    def test_ffmpeg_process_terminate_and_kill(self):
        for hang in (False, True):
            with self.subTest(hang=hang):
                process = FakeProcess(hang_after_terminate=hang)
                source = dot.FFmpegSource(["fake"], 3, process=process)
                source.close()
                self.assertTrue(process.terminated)
                self.assertEqual(process.killed, hang)
                self.assertTrue(process.stdout.closed)
                self.assertTrue(process.stderr.closed)

    def test_truncated_ffmpeg_frame_closes_process(self):
        process = FakeProcess(stdout=b"xx")
        source = dot.FFmpegSource(["fake"], 3, process=process)
        with self.assertRaisesRegex(RuntimeError, "truncated"):
            source.read_frame()
        self.assertTrue(process.terminated)
        self.assertTrue(process.stdout.closed)


class CommandTests(unittest.TestCase):
    def test_ffmpeg_start_duration_and_filter(self):
        command = dot.build_ffmpeg_command("sample.mkv", 320, 180, 29.97, 1.25, 2.5)
        self.assertEqual(command[:3], ["/usr/bin/ffmpeg", "-nostdin", "-v"])
        self.assertNotIn("-stream_loop", command)
        self.assertLess(command.index("-ss"), command.index("-i"))
        self.assertEqual(command[command.index("-ss") + 1], "1.25")
        self.assertEqual(command[command.index("-t") + 1], "2.5")
        chain = command[command.index("-vf") + 1]
        self.assertTrue(chain.startswith("fps=29.97,scale=320:180:"))
        self.assertIn("full_chroma_int", chain)
        self.assertEqual(command[-3:], ["-f", "rawvideo", "pipe:1"])

    def test_argument_validation(self):
        parser = dot.build_parser()
        args = parser.parse_args(["video", "-m", "star", "--start", "0", "--duration", "2"])
        self.assertEqual(args.mode, "star")
        self.assertEqual(args.start, 0)
        for value in ("0", "-1", "nan", "inf"):
            with self.subTest(value=value):
                with self.assertRaises(argparse.ArgumentTypeError):
                    dot.positive(value)


class SyntheticVideoTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.temporary = tempfile.TemporaryDirectory()
        cls.video = str(Path(cls.temporary.name) / "four_frames.mkv")
        subprocess.run(
            [
                "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi",
                "-i", "testsrc2=size=64x48:rate=10:duration=0.4",
                "-frames:v", "4", "-c:v", "ffv1", "-y", cls.video,
            ],
            check=True,
            capture_output=True,
        )

    @classmethod
    def tearDownClass(cls):
        cls.temporary.cleanup()

    def test_probe_and_actual_start_duration(self):
        info = dot.probe_video(self.video)
        self.assertEqual((info.width, info.height), (64, 48))
        self.assertAlmostEqual(info.fps, 10)
        self.assertAlmostEqual(info.aspect, 4 / 3)
        full_command = dot.build_ffmpeg_command(self.video, 8, 8, 10, 0, None)
        full = decode_all(full_command, 8 * 8 * 3)
        clip_command = dot.build_ffmpeg_command(self.video, 8, 8, 10, 0.2, 0.2)
        clip = decode_all(clip_command, 8 * 8 * 3)
        self.assertEqual(len(full), 4)
        self.assertEqual(len(clip), 2)
        self.assertEqual(clip[0], full[2])
        self.assertEqual(clip[1], full[3])

    def test_actual_loop_extends_selected_segment(self):
        command = dot.build_ffmpeg_command(self.video, 8, 8, 10, 0.2, None)
        source = dot.LoopingFFmpegSource(command, 8 * 8 * 3, 6)
        frames = []
        try:
            while True:
                frame = source.read_frame()
                if frame is None:
                    break
                frames.append(frame)
        finally:
            source.close()
        self.assertEqual(len(frames), 6)
        full = decode_all(
            dot.build_ffmpeg_command(self.video, 8, 8, 10, 0, None),
            8 * 8 * 3,
        )
        self.assertEqual(frames, [full[2], full[3], full[2], full[3], full[2], full[3]])
        self.assertTrue(source.closed)

    def test_cli_ansi_pipe_without_tty(self):
        result = subprocess.run(
            [
                sys_executable(), str(Path(dot.__file__)), self.video,
                "--ansi", "-m", "heart", "-w", "4", "--fps", "10",
                "--duration", "0.2",
            ],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            timeout=10,
            check=False,
        )
        self.assertEqual(result.returncode, 0, result.stderr.decode("utf-8", "replace"))
        self.assertIn("⣿".encode(), result.stdout)
        self.assertTrue(result.stdout.startswith(dot.HIDE_CURSOR))
        self.assertTrue(result.stdout.endswith(dot.SHOW_CURSOR))
        self.assertNotIn(b"\x1b_Lv=1,a=t", result.stdout)


class ScheduledTerminal(FakeTerminal):
    def __init__(
        self,
        clock,
        events=(),
        size=(80, 24),
        auto_ack=False,
        ack_delay=0.0,
        interactive=True,
    ):
        super().__init__(
            clock,
            chunks=(),
            auto_ack=auto_ack,
            ack_delay=ack_delay,
            interactive=interactive,
        )

        self.events = sorted(list(events), key=lambda item: item[0])
        self._size = size

    def size(self):
        return self._size

    def set_size(self, size):
        self._size = size

    def _pop_due_events(self):
        out = bytearray()
        while self.events and self.events[0][0] <= self.clock() + 1e-9:
            _, item = self.events.pop(0)
            if callable(item):
                result = item()
                if result:
                    out.extend(result)
            elif item:
                out.extend(item)
        return bytes(out)

    def read(self, timeout, size=4096):
        if self.chunks:
            chunk = self.chunks.pop(0)
            if len(chunk) > size:
                self.chunks.insert(0, chunk[size:])
                return chunk[:size]
            return chunk
        due = self._pop_due_events()
        if due:
            if len(due) > size:
                self.chunks.insert(0, due[size:])
                return due[:size]
            return due
        ack = self.due_acks()
        if ack:
            return ack[:size]
        if timeout <= 0:
            return b""
        target = self.clock() + timeout
        candidates = [target]
        if self.events:
            candidates.append(self.events[0][0])
        if self.auto_ack and self.ack_times:
            candidates.append(min(self.ack_times))
        next_t = min(candidates)
        if next_t > self.clock():
            self.clock.value = next_t
        due = self._pop_due_events()
        if due:
            if len(due) > size:
                self.chunks.insert(0, due[size:])
                return due[:size]
            return due
        ack = self.due_acks()
        if ack:
            return ack[:size]
        return b""


def decode_apc_payload(chunk):
    headers, _, b64 = chunk
    raw = base64.b64decode(b64)
    if headers.get("z") == "1":
        raw = zlib.decompress(raw)
    return headers, raw


class UpgradeAndAuditTests(unittest.TestCase):
    def test_landscape_size_waits_for_real_change_from_keyboard_portrait(self):
        clock = FakeClock()

        timeline = [
            (0.00, (60, 20)),
            (0.18, (60, 48)),
            (0.24, (120, 30)),
        ]

        class RotatingTerminal:
            def __init__(self):
                self.written = bytearray()

            def write(self, data):
                self.written.extend(data)

            def size(self):
                current = timeline[0][1]
                for ts, sz in timeline:
                    if clock() >= ts - 1e-9:
                        current = sz
                return current

        term = RotatingTerminal()
        result = dot.landscape_size(
            term,
            timeout=0.75,
            clock=clock,
            sleep=clock.advance,
        )
        self.assertEqual(result, (120, 30))
        self.assertIn(dot.apc("a=o,m=landscape"), term.written)

        self.assertGreaterEqual(clock(), 0.29)
        self.assertLess(clock(), 0.50)

    def test_landscape_size_pixel_aspect_and_noop_timeout(self):
        clock = FakeClock()

        class PixelTerminal:
            def __init__(self):
                self.written = bytearray()

            def write(self, data):
                self.written.extend(data)

            def winsize(self):
                if clock() < 0.10:
                    return (60, 50, 1080, 2200)

                return (100, 55, 2200, 1080)

        term = PixelTerminal()
        result = dot.landscape_size(
            term, timeout=0.75, clock=clock, sleep=clock.advance
        )
        self.assertEqual(result, (100, 55))
        self.assertLess(clock(), 0.40)


        clock2 = FakeClock()

        class StaticTerminal:
            def write(self, data):
                pass

            def size(self):
                return (120, 30)

        result2 = dot.landscape_size(
            StaticTerminal(), timeout=0.55, clock=clock2, sleep=clock2.advance
        )
        self.assertEqual(result2, (120, 30))
        self.assertAlmostEqual(clock2(), 0.55, places=2)

    def test_drain_input_survives_ctrl_c_and_partial_ui_ack(self):
        clock = FakeClock()
        raw_mode = FakeRawMode()
        terminal = ScheduledTerminal(clock, interactive=True)
        session = dot.TerminalSession(terminal, raw_mode, clock=clock, drain_seconds=0.1)
        source = FakeSource([b"abc"])
        player = dot.VideoPlayer(
            source, CountingEncoder(), terminal, 30, True, clock=clock, ui_ack=True
        )
        player.frames_sent = 1
        player.in_flight = 1
        ack = dot.apc(f"a=k,i={player.base + 1}")

        terminal.events = [
            (0.02, b"\x03" + ack[:10]),
            (0.22, ack[10:] + b"\x1b[<0;10;5M\x03"),
        ]
        session.player = player
        with session:
            pass
        self.assertEqual(player.in_flight, 0)
        self.assertFalse(player.has_partial_reply())
        self.assertEqual(terminal.events, [])
        self.assertGreaterEqual(clock(), 0.22)
        self.assertTrue(raw_mode.restored)
        self.assertTrue(terminal.output.endswith(dot.SHOW_CURSOR))

    def test_drain_input_waits_on_partial_escape_even_when_in_flight_zero(self):
        clock = FakeClock()
        terminal = ScheduledTerminal(clock, interactive=True)
        session = dot.TerminalSession(terminal, FakeRawMode(), clock=clock, drain_seconds=0.05)
        player = dot.VideoPlayer(
            FakeSource([]), CountingEncoder(), terminal, 30, True, clock=clock, ui_ack=True
        )
        player.in_flight = 0

        terminal.events = [
            (0.01, b"\x1b_Lv=1,a=k,i=9"),
            (0.18, b"99\x1b\\"),
        ]
        session.player = player
        session.drain_input()
        self.assertFalse(player.has_partial_reply())
        self.assertEqual(terminal.events, [])
        self.assertGreaterEqual(clock(), 0.18)

    def test_capability_c_flag_and_encode_no_cursor_move(self):
        reply = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1\x1b\\\x1b[?62;1c"
        caps = dot.parse_probe_reply(reply)
        self.assertTrue(caps.ok)
        self.assertTrue(caps.orient)
        self.assertTrue(caps.ui_ack)
        self.assertTrue(caps.no_cursor_move)
        old = dot.parse_probe_reply(
            b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1\x1b\\\x1b[c"
        )
        self.assertFalse(old.no_cursor_move)


        raw = bytes(range(256)) * (24 * 16 * 16 // 256)
        first_chunks = parse_apcs(
            dot.encode_luma_frame(raw, 16, 16, "2x4", True, False, no_cursor_move=True)
        )
        self.assertGreater(len(first_chunks), 1)
        self.assertEqual(first_chunks[0][0]["a"], "t")
        self.assertEqual(first_chunks[0][0]["C"], "1")
        for headers, _, _ in first_chunks[1:]:
            self.assertNotIn("C", headers)

        update_chunks = parse_apcs(
            dot.encode_luma_frame(raw, 16, 16, "2x4", False, False, no_cursor_move=True)
        )
        for headers, _, _ in update_chunks:
            self.assertEqual(headers["a"], "f")
            self.assertNotIn("C", headers)

    def test_calculate_grid_ultra_dense_clamp_and_full_height(self):

        self.assertEqual(
            dot.calculate_grid(1920, 1080, 200, 30, full_height=False), (103, 29)
        )
        self.assertEqual(
            dot.calculate_grid(1920, 1080, 200, 30, full_height=True), (106, 30)
        )

        for mode in ("2x4", "heart"):
            for tc, tr in ((1200, 600), (5000, 3000)):
                cols, rows = dot.calculate_grid(
                    16, 9, tc, tr, full_height=True, mode=mode
                )
                dot.validate_grid(cols, rows, mode)
                self.assertGreaterEqual(cols, 1)
                self.assertGreaterEqual(rows, 1)
                ratio = (cols / rows) / (2.0 * 16 / 9)
                self.assertAlmostEqual(ratio, 1.0, delta=0.05)

    def test_primary_screen_black_curtains_native_and_ansi(self):

        enc = dot.NativeEncoder(
            4, 2, "2x4", False, terminal_columns=12, terminal_rows=10, alt_screen=False, no_cursor_move=True
        )
        raw = bytes((10, 20, 30)) * (8 * 4 * 2)
        first = enc.encode(raw, True)
        second = enc.encode(raw, False)
        expected_prefix = (
            b"\r"
            + (b"\x1b[48;2;0;0;0m" + b" " * 12 + b"\x1b[0m\r\n") * 2
            + b"\x1b[2A\x1b[5G"
        )
        self.assertTrue(first.startswith(expected_prefix + b"\x1b_L"))
        self.assertNotIn(b",C=1", first)
        self.assertTrue(second.startswith(b"\x1b_L"))
        self.assertIn(b",a=f,", second)
        self.assertNotIn(b"\x1b[48;2;0;0;0m", second)


        ansi = dot.AnsiEncoder(3, 2, "2x4", terminal_columns=10, terminal_rows=8)
        raw_ansi = bytes((255, 0, 0)) * (8 * 3 * 2)
        a_first = ansi.encode(raw_ansi, True).decode("utf-8")
        a_second = ansi.encode(raw_ansi, False).decode("utf-8")
        self.assertTrue(a_first.startswith("\r"))
        self.assertTrue(a_second.startswith("\x1b[2A\r"))
        lines = a_first[1:].splitlines()
        self.assertEqual(len(lines), 2)
        for line in lines:
            self.assertTrue(line.startswith("\x1b[48;2;0;0;0m   "))
            self.assertTrue(line.endswith("    \x1b[0m"))
            self.assertEqual(line.count("⣿"), 3)

    def test_alt_screen_session_and_centering(self):
        clock = FakeClock()
        terminal = FakeTerminal(clock, interactive=True)
        raw_mode = FakeRawMode()
        with dot.TerminalSession(terminal, raw_mode, clock=clock, alt_screen=True):
            pass
        out = bytes(terminal.output)
        self.assertTrue(out.startswith(dot.ENTER_ALT_SCREEN + dot.HIDE_CURSOR + dot.ENABLE_MOUSE))
        self.assertIn(dot.DISABLE_MOUSE + dot.EXIT_ALT_SCREEN + dot.SHOW_CURSOR, out)
        self.assertLess(out.index(dot.EXIT_ALT_SCREEN), out.index(dot.SHOW_CURSOR))


        enc_c = dot.NativeEncoder(
            10, 6, "2x4", False, terminal_columns=20, terminal_rows=10, alt_screen=True, no_cursor_move=True
        )
        raw = bytes((1, 2, 3)) * (8 * 10 * 6)
        pkt0 = enc_c.encode(raw, True)
        pkt1 = enc_c.encode(raw, False)

        self.assertTrue(pkt0.startswith(dot.STAGE_CLEAR + b"\x1b[3;6H\x1b_L"))
        self.assertIn(b",C=1,", pkt0)
        self.assertTrue(pkt1.startswith(b"\x1b_L"))
        self.assertNotIn(b",C=1", pkt1)


        enc_noc = dot.NativeEncoder(
            10, 6, "2x4", False, terminal_columns=20, terminal_rows=10, alt_screen=True, no_cursor_move=False
        )
        pkt0_noc = enc_noc.encode(raw, True)
        self.assertTrue(pkt0_noc.startswith(dot.STAGE_CLEAR + b"\x1b[3;6H\x1b_L"))
        self.assertNotIn(b",C=1", pkt0_noc)


        parser = dot.build_parser()
        self.assertTrue(parser.parse_args(["v.mkv", "--alt"]).alt)
        self.assertTrue(parser.parse_args(["v.mkv", "--alt-screen"]).alt)
        self.assertFalse(parser.parse_args(["v.mkv"]).alt)

    def test_input_parser_streaming_splits_no_leak(self):
        stream = (
            b"\x1b_Lv=1,a=k,i=42\x1b\\"
            b"\x1b_Lv=1,a=q,ok=1,l=2x4\x1b\\"
            b"\x1b[?62;1c"
            b"\x1b[<0;10;5M"
            b"\x1b[<0;10;5m"
            b"\x1b[<64;10;5M"
            b"\x1b[A\x1b[B\x1b[C\x1b[D"
            b"\x1bOA\x1bOB\x1bOC\x1bOD"
            b" qQjJlLpPkKwWaAsSdD\x03"
        )
        expected = [
            dot.InputEvent("ui_ack", 42),
            dot.InputEvent("da1"),
            dot.InputEvent("mouse", (0, 10, 5, "M")),
            dot.InputEvent("mouse", (0, 10, 5, "m")),
            dot.InputEvent("mouse", (64, 10, 5, "M")),
            dot.InputEvent("key", "up"),
            dot.InputEvent("key", "down"),
            dot.InputEvent("key", "right"),
            dot.InputEvent("key", "left"),
            dot.InputEvent("key", "up"),
            dot.InputEvent("key", "down"),
            dot.InputEvent("key", "right"),
            dot.InputEvent("key", "left"),
            dot.InputEvent("key", " "),
            dot.InputEvent("key", "q"),
            dot.InputEvent("key", "q"),
            dot.InputEvent("key", "j"),
            dot.InputEvent("key", "j"),
            dot.InputEvent("key", "l"),
            dot.InputEvent("key", "l"),
            dot.InputEvent("key", "p"),
            dot.InputEvent("key", "p"),
            dot.InputEvent("key", "k"),
            dot.InputEvent("key", "k"),
            dot.InputEvent("key", "w"),
            dot.InputEvent("key", "w"),
            dot.InputEvent("key", "a"),
            dot.InputEvent("key", "a"),
            dot.InputEvent("key", "s"),
            dot.InputEvent("key", "s"),
            dot.InputEvent("key", "d"),
            dot.InputEvent("key", "d"),
            dot.InputEvent("key", "\x03"),
        ]

        parser = dot.InputParser()
        got = []
        for idx in range(len(stream)):
            got.extend(parser.feed(stream[idx : idx + 1]))
        self.assertEqual(got, expected)
        self.assertFalse(parser.has_partial())


        for partial in (b"\x1b", b"\x1b[", b"\x1b[<0;10;", b"\x1b_Lv=1,a=k,i=5", b"\x1b_Lv=1,a=k,i=5\x1b", b"\x1bO"):
            p = dot.InputParser()
            self.assertEqual(p.feed(partial), [])
            self.assertTrue(p.has_partial(), f"expected partial for {partial!r}")

    def test_pause_resume_clock_shift_and_quit(self):
        clock = FakeClock()
        frames = [bytes((i,)) * 24 for i in range(5)]
        source = FakeSource(frames)
        reads_during_pause = []

        def check_reads():
            reads_during_pause.append(source.index)
            return b""


        terminal = ScheduledTerminal(
            clock,
            events=[
                (0.05, b" "),
                (1.00, check_reads),
                (2.00, check_reads),
                (2.55, b" "),
            ],
            interactive=True,
        )
        encoder = CountingEncoder()
        player = dot.VideoPlayer(source, encoder, terminal, 10, False, clock=clock)
        player.play()
        self.assertEqual(player.frames_sent, 5)
        self.assertEqual(player.frames_dropped, 0)

        self.assertEqual(reads_during_pause[0], reads_during_pause[1])
        self.assertEqual([c[0] for c in encoder.calls], frames)


        clock2 = FakeClock()
        source2 = FakeSource(frames * 10)
        term2 = ScheduledTerminal(clock2, events=[(0.15, b"q")], interactive=True)
        player2 = dot.VideoPlayer(source2, CountingEncoder(), term2, 10, False, clock=clock2)
        player2.play()
        self.assertTrue(source2.closed)
        self.assertLess(player2.frames_sent, 5)

    def test_accelerating_seek_debounce_reversal_and_touch_zones(self):
        clock = FakeClock()
        seek_calls = []

        def make_source(start_pts, cols, rows, remaining):
            seek_calls.append(round(start_pts, 3))

            return FakeSource([bytes((int(start_pts) & 0xFF,)) * 24] * 30)


        terminal = ScheduledTerminal(
            clock,
            size=(90, 24),
            events=[

                (0.02, b"l"),
                (0.04, b"l"),
                (0.06, b"l"),
                (0.08, b"l"),
                (0.10, b"\x1b[<0;75;12M\x1b[<0;75;12m"),


                (0.40, b"\x1b[<0;15;12M\x1b[<0;15;12m"),

                (0.70, b"\x1b[<0;45;12M\x1b[<0;45;12m"),
                (0.90, b"\x1b[<0;45;12M"),
                (1.00, b"q"),
            ],
            interactive=True,
        )
        encoder = dot.NativeEncoder(1, 1, "2x4", False)
        initial = FakeSource([bytes((1,)) * 24] * 30)
        player = dot.VideoPlayer(
            initial,
            encoder,
            terminal,
            10,
            False,
            clock=clock,
            source_factory=make_source,
            video_duration=200.0,
            seek_debounce=0.18,
            terminal_size=(90, 24),
        )
        player.play()
        self.assertEqual(len(seek_calls), 2)
        self.assertAlmostEqual(seek_calls[0], 70.0, places=2)
        self.assertAlmostEqual(seek_calls[1], 65.1, places=1)

        actions = [h["a"] for h, _, _ in parse_apcs(bytes(terminal.output))]
        self.assertEqual(actions[0], "t")
        self.assertTrue(all(a == "f" for a in actions[1:]))


        p_clamp = dot.VideoPlayer(
            FakeSource([]), encoder, FakeTerminal(clock), 10, False, clock=clock,
            source_factory=make_source, video_duration=50.0, loop=False,
        )
        self.assertEqual(p_clamp._clamp_seek_target(-5.0), 0.0)
        self.assertAlmostEqual(p_clamp._clamp_seek_target(55.0), 49.95)
        p_loop = dot.VideoPlayer(
            FakeSource([]), encoder, FakeTerminal(clock), 10, False, clock=clock,
            source_factory=make_source, video_duration=50.0, loop=True,
        )
        self.assertAlmostEqual(p_loop._clamp_seek_target(55.0), 5.0)
        self.assertAlmostEqual(p_loop._clamp_seek_target(-5.0), 45.0)

    def test_loop_seek_uses_position_inside_repeated_segment(self):
        duration, loop_start, fps = 60.0, 10.0, 10
        shown = []
        seeks = []

        def frames(first):
            position = first
            while True:
                while position < duration - 1e-9:
                    yield round(position, 1)
                    position += 1 / fps
                position = loop_start

        class Source:
            def __init__(self, first):
                self.positions = frames(first)

            def read_frame(self):
                return next(self.positions)

            def close(self):
                pass

        class Encoder:
            columns = rows = 1

            def encode(self, position, first):
                shown.append(position)
                return b""

        def make_source(start_pts, cols, rows, remaining):
            seeks.append((shown[-1], start_pts))
            return Source(start_pts)

        clock = FakeClock()
        terminal = ScheduledTerminal(
            clock,
            size=(90, 24),
            events=[(52.0, b"l"), (105.0, b"l"), (150.0, b"j"), (151.0, b"q")],
            interactive=True,
        )
        dot.VideoPlayer(
            Source(loop_start),
            Encoder(),
            terminal,
            fps,
            False,
            clock=clock,
            source_factory=make_source,
            start_pts=loop_start,
            video_duration=duration,
            loop=True,
        ).play()
        self.assertEqual(len(seeks), 3)
        for (before, target), step in zip(seeks, (5.0, 5.0, -5.0)):
            self.assertAlmostEqual(target - before, step, delta=0.35)

        player = dot.VideoPlayer(
            None, Encoder(), terminal, fps, False, clock=clock,
            start_pts=loop_start, video_duration=duration, loop=True,
        )
        self.assertAlmostEqual(player._clamp_seek_target(65.0), 15.0)
        self.assertAlmostEqual(player._clamp_seek_target(-5.0), 55.0)
        self.assertAlmostEqual(player._clamp_seek_target(4.0), 4.0)

    def test_frozen_cell_pack_and_crop_bit_exact_2x4_and_1x2(self):

        cols, rows = 8, 6
        rng = np.random.default_rng(7)
        img24 = rng.integers(0, 256, size=(rows * 4, cols * 2, 3), dtype=np.uint8)
        packed24 = dot.pack_frozen_cells(img24.tobytes(), cols, rows, "2x4")
        self.assertEqual(packed24.shape, (rows, cols, 24))

        self.assertEqual(
            dot.crop_frozen_cells(packed24, 0, 0, rows, cols, "2x4"),
            img24.tobytes(),
        )

        r0, c0, vr, vc = 2, 3, 3, 4
        expected24 = img24[r0 * 4 : (r0 + vr) * 4, c0 * 2 : (c0 + vc) * 2, :].tobytes()
        self.assertEqual(
            dot.crop_frozen_cells(packed24, r0, c0, vr, vc, "2x4"),
            expected24,
        )


        rgb12 = rng.integers(0, 256, size=(rows * 2, cols, 3), dtype=np.uint8)
        sym_payload = dot.pack_symbols(rgb12.tobytes(), "heart")
        grid12 = np.frombuffer(sym_payload, dtype=np.uint8).reshape(rows * 2, cols, 4)
        packed12 = dot.pack_frozen_cells(sym_payload, cols, rows, "1x2")
        self.assertEqual(packed12.shape, (rows, cols, 8))
        expected12 = grid12[r0 * 2 : (r0 + vr) * 2, c0 : c0 + vc, :].tobytes()
        self.assertEqual(
            dot.crop_frozen_cells(packed12, r0, c0, vr, vc, "1x2"),
            expected12,
        )

    def test_alt_live_resize_while_playing(self):
        clock = FakeClock()
        reopens = []

        def grid_calc(tc, tr):
            return dot.calculate_grid(16, 9, tc, tr, full_height=True, mode="2x4")

        def enc_factory(c, r, tc, tr):
            return dot.NativeEncoder(
                c, r, "2x4", False, terminal_columns=tc, terminal_rows=tr,
                alt_screen=True, no_cursor_move=True,
            )

        def src_factory(pts, c, r, rem):
            reopens.append((round(pts, 2), c, r))
            return FakeSource([bytes((7,)) * (24 * c * r)] * 10)

        player_ref = []

        def trigger_resize():
            terminal.set_size((120, 30))
            player_ref[0].notify_resize()
            return b""

        terminal = ScheduledTerminal(
            clock,
            size=(80, 24),
            events=[
                (0.15, trigger_resize),
                (0.50, b"q"),
            ],
            interactive=True,
        )
        c0, r0 = grid_calc(80, 24)
        init_src = FakeSource([bytes((1,)) * (24 * c0 * r0)] * 20)
        player = dot.VideoPlayer(
            init_src,
            enc_factory(c0, r0, 80, 24),
            terminal,
            10,
            False,
            clock=clock,
            source_factory=src_factory,
            encoder_factory=enc_factory,
            grid_calculator=grid_calc,
            mode="2x4",
            alt_screen=True,
            no_cursor_move=True,
            native=True,
            video_duration=60.0,
            resize_debounce=0.10,
            terminal_size=(80, 24),
        )
        player_ref.append(player)
        player.play()


        self.assertEqual(len(reopens), 1)
        self.assertEqual(reopens[0][1:], (106, 30))
        self.assertTrue(init_src.closed)
        apcs = parse_apcs(bytes(terminal.output))
        resized_t = [
            h for h, _, _ in apcs
            if h["a"] == "t" and h.get("c") == "106" and h.get("r") == "30"
        ]
        self.assertEqual(len(resized_t), 1)
        self.assertEqual(resized_t[0].get("C"), "1")

    def test_alt_paused_vector_dot_magnifier_pan_and_center_resume(self):
        clock = FakeClock()
        rng = np.random.default_rng(99)
        frozen_cols, frozen_rows = 20, 10
        full_img = rng.integers(
            0, 256, size=(frozen_rows * 4, frozen_cols * 2, 3), dtype=np.uint8
        )
        full_raw = full_img.tobytes()
        reopens = []

        def grid_calc(tc, tr):

            return tc, tr

        def enc_factory(c, r, tc, tr):
            return dot.NativeEncoder(
                c, r, "2x4", False, terminal_columns=tc, terminal_rows=tr,
                alt_screen=True, no_cursor_move=True,
            )

        def src_factory(pts, c, r, rem):
            reopens.append((round(pts, 2), c, r))
            return FakeSource([bytes((42,)) * (24 * c * r)] * 5)

        player_ref = []

        def resize_to(tc, tr):
            def _do():
                terminal.set_size((tc, tr))
                player_ref[0].notify_resize()
                return b""
            return _do

        terminal = ScheduledTerminal(
            clock,
            size=(20, 10),
            events=[
                (0.05, b" "),
                (0.15, resize_to(10, 6)),
                (0.40, b"\x1b[<64;5;3M"),
                (0.50, b"\x1b[C"),
                (0.60, b"\x1b[<0;1;3M"),
                (0.70, resize_to(20, 10)),
                (0.95, resize_to(10, 6)),
                (1.20, b"\x1b[<0;5;3M"),
                (1.35, b"q"),
            ],
            interactive=True,
        )
        init_src = FakeSource([full_raw] * 5)
        player = dot.VideoPlayer(
            init_src,
            enc_factory(20, 10, 20, 10),
            terminal,
            10,
            False,
            clock=clock,
            source_factory=src_factory,
            encoder_factory=enc_factory,
            grid_calculator=grid_calc,
            mode="2x4",
            alt_screen=True,
            no_cursor_move=True,
            native=True,
            video_duration=60.0,
            resize_debounce=0.10,
            terminal_size=(20, 10),
        )
        player_ref.append(player)
        player.play()


        frames = []
        cur_headers = None
        cur_chunks = []
        for headers, _, b64 in parse_apcs(bytes(terminal.output)):
            if headers["n"] == "0":
                cur_headers = headers
                cur_chunks = [base64.b64decode(b64)]
            else:
                cur_chunks.append(base64.b64decode(b64))
            if headers["m"] == "0":
                frames.append((cur_headers, b"".join(cur_chunks)))


        self.assertEqual((frames[0][0]["a"], frames[0][0]["c"], frames[0][0]["r"]), ("t", "20", "10"))

        self.assertEqual((frames[1][0]["a"], frames[1][0]["c"], frames[1][0]["r"], frames[1][0].get("C")), ("t", "10", "6", "1"))
        self.assertEqual(frames[1][1], full_img[2 * 4 : 8 * 4, 5 * 2 : 15 * 2, :].tobytes())

        self.assertEqual((frames[2][0]["a"], frames[2][0]["c"], frames[2][0]["r"]), ("f", "10", "6"))
        self.assertEqual(frames[2][1], full_img[1 * 4 : 7 * 4, 5 * 2 : 15 * 2, :].tobytes())

        self.assertEqual((frames[3][0]["a"], frames[3][0]["c"], frames[3][0]["r"]), ("f", "10", "6"))
        self.assertEqual(frames[3][1], full_img[1 * 4 : 7 * 4, 7 * 2 : 17 * 2, :].tobytes())

        self.assertEqual((frames[4][0]["a"], frames[4][0]["c"], frames[4][0]["r"]), ("f", "10", "6"))
        self.assertEqual(frames[4][1], full_img[1 * 4 : 7 * 4, 5 * 2 : 15 * 2, :].tobytes())

        self.assertEqual((frames[5][0]["a"], frames[5][0]["c"], frames[5][0]["r"]), ("t", "20", "10"))
        self.assertEqual(frames[5][1], full_raw)

        self.assertEqual((frames[6][0]["a"], frames[6][0]["c"], frames[6][0]["r"]), ("t", "10", "6"))

        self.assertEqual(len(reopens), 1)
        self.assertEqual(reopens[0][1:], (10, 6))
        self.assertEqual((frames[7][0]["a"], frames[7][0]["c"], frames[7][0]["r"]), ("t", "10", "6"))
        self.assertEqual(frames[7][1], bytes((42,)) * (24 * 10 * 6))
        self.assertFalse(player.paused)
        self.assertFalse(player.magnifier_active)

    def test_alt_paused_pinch_smaller_upgrades_frozen_density(self):
        clock = FakeClock()
        reopens = []

        def grid_calc(tc, tr):
            return tc, tr

        def enc_factory(c, r, tc, tr):
            return dot.NativeEncoder(
                c, r, "2x4", False, terminal_columns=tc, terminal_rows=tr,
                alt_screen=True, no_cursor_move=True,
            )

        def src_factory(pts, c, r, rem):
            reopens.append((round(pts, 2), c, r))
            return FakeSource([bytes((99,)) * (24 * c * r)] * 5)

        player_ref = []

        def zoom_smaller():
            terminal.set_size((30, 15))
            player_ref[0].notify_resize()
            return b""

        terminal = ScheduledTerminal(
            clock,
            size=(20, 10),
            events=[
                (0.05, b" "),
                (0.15, zoom_smaller),
                (0.45, b"q"),
            ],
            interactive=True,
        )
        player = dot.VideoPlayer(
            FakeSource([bytes((1,)) * (24 * 20 * 10)] * 5),
            enc_factory(20, 10, 20, 10),
            terminal,
            10,
            False,
            clock=clock,
            source_factory=src_factory,
            encoder_factory=enc_factory,
            grid_calculator=grid_calc,
            mode="2x4",
            alt_screen=True,
            no_cursor_move=True,
            native=True,
            resize_debounce=0.10,
            terminal_size=(20, 10),
        )
        player_ref.append(player)
        player.play()
        self.assertEqual(len(reopens), 1)
        self.assertEqual(reopens[0][1:], (30, 15))
        self.assertEqual((player.frozen_cols, player.frozen_rows), (30, 15))
        self.assertFalse(player.magnifier_active)

    def test_alt_sigwinch_handler_installed_and_restored(self):
        import signal

        clock = FakeClock()
        sentinel_calls = []

        def original_handler(signum, frame):
            sentinel_calls.append(signum)

        prev = signal.getsignal(signal.SIGWINCH)
        signal.signal(signal.SIGWINCH, original_handler)
        try:
            terminal = ScheduledTerminal(
                clock,
                size=(20, 10),
                events=[
                    (0.05, lambda: (terminal.set_size((30, 15)), os.kill(os.getpid(), signal.SIGWINCH), b"")[2]),
                    (0.30, b"q"),
                ],
                interactive=True,
            )
            reopens = []

            def grid_calc(tc, tr):
                return tc, tr

            def enc_factory(c, r, tc, tr):
                return dot.NativeEncoder(
                    c, r, "2x4", False, terminal_columns=tc, terminal_rows=tr,
                    alt_screen=True, no_cursor_move=True,
                )

            def src_factory(pts, c, r, rem):
                reopens.append((c, r))
                return FakeSource([bytes((5,)) * (24 * c * r)] * 5)

            player = dot.VideoPlayer(
                FakeSource([bytes((1,)) * (24 * 20 * 10)] * 10),
                enc_factory(20, 10, 20, 10),
                terminal,
                10,
                False,
                clock=clock,
                source_factory=src_factory,
                encoder_factory=enc_factory,
                grid_calculator=grid_calc,
                mode="2x4",
                alt_screen=True,
                no_cursor_move=True,
                native=True,
                resize_debounce=0.10,
                terminal_size=(20, 10),
            )
            player.play()
            self.assertEqual(signal.getsignal(signal.SIGWINCH), original_handler)
            self.assertEqual(reopens, [(30, 15)])
            self.assertEqual(sentinel_calls, [])
        finally:
            signal.signal(signal.SIGWINCH, prev)

    def test_alt_magnifier_1x2_heart_and_noc_row_budget_and_seek_exit(self):
        clock = FakeClock()
        rng = np.random.default_rng(12)
        frozen_cols, frozen_rows = 16, 8
        rgb = rng.integers(0, 256, size=(frozen_rows * 2, frozen_cols, 3), dtype=np.uint8)
        raw = rgb.tobytes()
        full_sym = np.frombuffer(dot.pack_symbols(raw, "heart"), dtype=np.uint8).reshape(
            frozen_rows * 2, frozen_cols, 4
        )
        reopens = []

        def grid_calc(tc, tr):
            return tc, max(1, tr - 1)

        def enc_factory(c, r, tc, tr):
            return dot.NativeEncoder(
                c, r, "heart", False, terminal_columns=tc, terminal_rows=tr,
                alt_screen=True, no_cursor_move=False,
            )

        def src_factory(pts, c, r, rem):
            reopens.append((round(pts, 2), c, r))
            return FakeSource([bytes((80,)) * (6 * c * r)] * 5)

        player_ref = []

        def shrink():

            terminal.set_size((10, 6))
            player_ref[0].notify_resize()
            return b""

        terminal = ScheduledTerminal(
            clock,
            size=(16, 9),
            events=[
                (0.05, b" "),
                (0.15, shrink),
                (0.40, b"s"),
                (0.50, b"l"),
                (0.80, b"q"),
            ],
            interactive=True,
        )
        player = dot.VideoPlayer(
            FakeSource([raw] * 5),
            enc_factory(16, 8, 16, 9),
            terminal,
            10,
            False,
            clock=clock,
            source_factory=src_factory,
            encoder_factory=enc_factory,
            grid_calculator=grid_calc,
            mode="heart",
            alt_screen=True,
            no_cursor_move=False,
            native=True,
            video_duration=60.0,
            resize_debounce=0.10,
            seek_debounce=0.10,
            terminal_size=(16, 9),
        )
        player_ref.append(player)
        player.play()

        frames = []
        cur_h = None
        cur_b = []
        for headers, _, b64 in parse_apcs(bytes(terminal.output)):
            if headers["n"] == "0":
                cur_h = headers
                cur_b = [base64.b64decode(b64)]
            else:
                cur_b.append(base64.b64decode(b64))
            if headers["m"] == "0":
                frames.append((cur_h, b"".join(cur_b)))


        self.assertEqual((frames[1][0]["a"], frames[1][0]["c"], frames[1][0]["r"], frames[1][0]["l"]), ("t", "10", "5", "1x2"))
        self.assertNotIn("C", frames[1][0])
        self.assertEqual(frames[1][1], full_sym[2 * 2 : 7 * 2, 3 : 13, :].tobytes())

        self.assertEqual((frames[2][0]["a"], frames[2][0]["c"], frames[2][0]["r"]), ("f", "10", "5"))
        self.assertEqual(frames[2][1], full_sym[3 * 2 : 8 * 2, 3 : 13, :].tobytes())

        self.assertEqual(reopens, [(5.0, 10, 5)])
        self.assertFalse(player.magnifier_active)

    def test_capability_ambient_bg_and_optical_preset_headers(self):

        clock = FakeClock()
        term = FakeTerminal(
            clock,
            chunks=[
                b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1\x1b\\\x1b[?62;1c"
            ],
        )
        caps = dot.probe_luma(term, clock=clock)
        self.assertTrue(caps.ok)
        self.assertTrue(caps.no_cursor_move)
        self.assertTrue(caps.ambient_bg)

        without_b = dot.parse_probe_reply(
            b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1\x1b\\\x1b[c"
        )
        self.assertTrue(without_b.no_cursor_move)
        self.assertFalse(without_b.ambient_bg)


        parser = dot.build_parser()
        defaults = parser.parse_args(["v.mkv"])
        self.assertIsNone(defaults.gamma)
        self.assertIsNone(defaults.hdr)
        self.assertAlmostEqual(defaults.dot_radius, 0.46)
        self.assertAlmostEqual(defaults.bg_tint, 0.10)
        self.assertEqual(dot.encode_bg_scale(defaults.bg_tint), 26)
        self.assertEqual(dot.encode_dot_radius_pct(defaults.dot_radius), 46)
        self.assertEqual(dot.encode_dot_radius_pct(0.50), 50)
        self.assertEqual(dot.encode_bg_scale(0.0), 0)


        raw = bytes(range(256)) * (24 * 16 * 16 // 256)
        t_chunks = parse_apcs(
            dot.encode_luma_frame(
                raw, 16, 16, "2x4", True, False,
                no_cursor_move=True, bg_scale=26, dot_radius_pct=42,
            )
        )
        self.assertGreater(len(t_chunks), 1)
        self.assertEqual(t_chunks[0][0]["C"], "1")
        self.assertEqual(t_chunks[0][0]["b"], "26")
        self.assertEqual(t_chunks[0][0]["d"], "42")
        for h, _, _ in t_chunks[1:]:
            self.assertNotIn("b", h)
            self.assertNotIn("d", h)


        f_chunks = parse_apcs(
            dot.encode_luma_frame(
                raw, 16, 16, "2x4", False, False,
                no_cursor_move=True, bg_scale=26, dot_radius_pct=42,
            )
        )
        for h, _, _ in f_chunks:
            self.assertEqual(h["a"], "f")
            self.assertNotIn("b", h)
            self.assertNotIn("d", h)


        no_bg = parse_apcs(
            dot.encode_luma_frame(raw, 16, 16, "2x4", True, False, bg_scale=0, dot_radius_pct=42)
        )
        self.assertNotIn("b", no_bg[0][0])
        self.assertEqual(no_bg[0][0]["d"], "42")

        no_cap = parse_apcs(
            dot.encode_luma_frame(raw, 16, 16, "2x4", True, False, bg_scale=0, dot_radius_pct=0)
        )
        self.assertNotIn("b", no_cap[0][0])
        self.assertNotIn("d", no_cap[0][0])

        sym_raw = bytes(8 * 4 * 2)
        sym_t = parse_apcs(
            dot.encode_luma_frame(sym_raw, 4, 2, "heart", True, False, bg_scale=26, dot_radius_pct=42)
        )
        self.assertEqual(sym_t[0][0]["b"], "26")
        self.assertNotIn("d", sym_t[0][0])


        ok_args = parser.parse_args(
            ["v.mkv", "--gamma", "1.0", "--dot-radius", "0.35", "--bg-tint", "0"]
        )
        self.assertAlmostEqual(ok_args.gamma, 1.0)
        self.assertAlmostEqual(ok_args.dot_radius, 0.35)
        self.assertAlmostEqual(ok_args.bg_tint, 0.0)
        for bad_fn, bad_vals in (
            (dot.gamma_value, ("0.29", "2.01", "nan", "inf", "abc")),
            (dot.dot_radius_value, ("0.19", "0.51", "nan")),
            (dot.bg_tint_value, ("-0.01", "0.26", "inf")),
        ):
            for val in bad_vals:
                with self.subTest(fn=bad_fn.__name__, val=val):
                    with self.assertRaises(argparse.ArgumentTypeError):
                        bad_fn(val)

    def test_hue_preserving_gamma_lut(self):

        self.assertIsNone(dot.build_gamma_mult_lut(1.0))
        sample = bytes((0, 0, 0, 255, 255, 255, 32, 16, 8, 255, 0, 0, 0, 0, 255))
        self.assertEqual(dot.apply_gamma_lut(sample, dot.build_gamma_mult_lut(1.0)), sample)


        lut = dot.build_gamma_mult_lut(0.72)
        self.assertIsNotNone(lut)
        out = np.frombuffer(dot.apply_gamma_lut(sample, lut), dtype=np.uint8).reshape(-1, 3)
        self.assertEqual(tuple(out[0]), (0, 0, 0))
        self.assertEqual(tuple(out[1]), (255, 255, 255))
        r, g, b = (int(out[2][0]), int(out[2][1]), int(out[2][2]))
        self.assertGreater(r, 32)
        self.assertGreater(g, 16)
        self.assertGreater(b, 8)

        self.assertAlmostEqual(r / g, 2.0, delta=0.08)
        self.assertAlmostEqual(r / b, 4.0, delta=0.15)
        self.assertEqual(tuple(out[3]), (255, 0, 0))
        self.assertEqual(tuple(out[4]), (0, 0, 255))


        enc = dot.NativeEncoder(1, 1, "2x4", False, gamma=0.72, bg_scale=26, dot_radius_pct=42)
        raw_shadow = bytes((32, 16, 8)) * 8
        chunks = parse_apcs(enc.encode(raw_shadow, True))
        self.assertEqual(chunks[0][0]["b"], "26")
        self.assertEqual(chunks[0][0]["d"], "42")
        decoded = base64.b64decode(chunks[0][2])
        self.assertEqual(decoded, bytes((r, g, b)) * 8)

        ansi = dot.AnsiEncoder(1, 1, "2x4", gamma=0.72)
        ansi_out = ansi.encode(raw_shadow, True)
        self.assertIn(f"\x1b[38;2;{r};{g};{b}m".encode("ascii"), ansi_out)

        ansi_payload = ansi.encode_payload(bytes((r, g, b)) * 8, True)
        self.assertEqual(ansi_payload, ansi_out)


def sys_executable():
    import sys
    return sys.executable


class PictureQualityTests(unittest.TestCase):
    @staticmethod
    def frame(values, height=16, width=16):
        rgb = np.broadcast_to(np.asarray(values, dtype=np.float64), (height, width, 3))
        return np.rint(rgb * dot.SWSCALE_WHITE).astype("<u2").tobytes()

    @staticmethod
    def rgb(data, height=16, width=16):
        return np.frombuffer(data, np.uint8).reshape(height, width, 3)

    def test_dot_styles_are_probed(self):
        parser = dot.build_parser()
        self.assertTrue(parser.parse_args(["v"]).round)
        self.assertTrue(parser.parse_args(["v", "--round"]).round)
        self.assertFalse(parser.parse_args(["v", "--square"]).round)
        self.assertFalse(parser.parse_args(["v"]).halftone)
        self.assertTrue(parser.parse_args(["v", "--halftone"]).halftone)
        old = dot.parse_probe_reply(b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,b=1,h=1,e=1\x1b\\")
        new = dot.parse_probe_reply(b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,b=1,h=1,e=1,r=1,y=1\x1b\\")
        self.assertEqual((old.round_dots, new.round_dots), (False, True))
        self.assertEqual((old.halftone, new.halftone), (False, True))
        self.assertEqual(dot.base_gamma(old), dot.SQUIRCLE_GAMMA)
        self.assertEqual(dot.base_gamma(new), dot.ROUND_GAMMA)
        self.assertEqual(dot.base_gamma(new, False), dot.SQUIRCLE_GAMMA)

    def test_hdr_is_opt_in_and_only_sent_when_advertised(self):
        parser = dot.build_parser()
        self.assertEqual(dot.encode_hdr_peak(parser.parse_args(["v"]).hdr), 0)
        self.assertEqual(dot.encode_hdr_peak(parser.parse_args(["v", "--hdr"]).hdr), 40)
        self.assertEqual(
            dot.encode_hdr_peak(parser.parse_args(["v", "--hdr", "2.5"]).hdr), 25
        )
        with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
            parser.parse_args(["v", "--hdr", "9"])
        old = dot.parse_probe_reply(b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,b=1\x1b\\")
        new = dot.parse_probe_reply(b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,b=1,h=1,e=1\x1b\\")
        self.assertEqual((old.hdr, old.effects), (False, False))
        self.assertEqual((new.hdr, new.effects), (True, True))
        raw = bytes(24 * 16 * 16)
        fields = parse_apcs(
            dot.encode_luma_frame(
                raw, 16, 16, "2x4", True, False, hdr_peak=40, effects=3
            )
        )
        self.assertEqual((fields[0][0]["h"], fields[0][0]["e"]), ("40", "3"))
        self.assertNotIn("h", fields[1][0])
        for first, peak in ((True, 0), (False, 40)):
            plain = parse_apcs(
                dot.encode_luma_frame(
                    raw, 16, 16, "2x4", first, False, hdr_peak=peak, effects=0
                )
            )
            self.assertNotIn("h", plain[0][0])
            self.assertNotIn("e", plain[0][0])

    def test_tone_keeps_black_white_hue_and_still_frames(self):
        for adaptive in (False, True):
            tone = dot.ToneMapper(16, 16, 0.84, 24, adaptive)
            self.assertEqual(set(tone.map(self.frame((0, 0, 0)))), {0})
            tone = dot.ToneMapper(16, 16, 0.84, 24, adaptive)
            self.assertEqual(set(tone.map(self.frame((1, 1, 1)))), {255})
            tone = dot.ToneMapper(16, 16, 0.84, 24, adaptive)
            still = self.frame((0.4, 0.2, 0.1))
            first = tone.map(still)
            self.assertTrue(all(tone.map(still) == first for _ in range(20)))
            red, green, blue = self.rgb(first).mean(axis=(0, 1))
            self.assertAlmostEqual(red / green, 2.0, delta=0.03)
            self.assertAlmostEqual(red / blue, 4.0, delta=0.1)

    def test_dither_keeps_levels_eight_bits_cannot_hold(self):
        tone = dot.ToneMapper(16, 16, 1.0, 24, False)
        means = [
            self.rgb(tone.map(self.frame((level / 255,) * 3))).mean()
            for level in np.arange(20.0, 21.01, 0.25)
        ]
        np.testing.assert_allclose(means, np.arange(20.0, 21.01, 0.25), atol=0.03)
        exact = np.arange(256, dtype=np.float32).repeat(3).reshape(16, 16, 3)
        np.testing.assert_array_equal(dot.dither(exact), exact.astype(np.uint8))

    def test_tone_follows_scenes_slowly_and_cuts_at_once(self):
        rows = np.linspace(0.05, 0.3, 16)[:, None, None]
        dim, brighter = self.frame(rows), self.frame(rows * 1.25)
        flash = self.frame(np.linspace(0.5, 1.0, 16)[:, None, None])
        tone = dot.ToneMapper(16, 16, 0.84, 24, True)
        tone.map(dim)
        start = tone.curve.copy()
        tone.map(dim)
        np.testing.assert_allclose(tone.curve, start)
        tone.CUT_DISTANCE = 3.0
        tone.map(flash)
        slow = np.abs(tone.curve - start).max()
        cut = dot.ToneMapper(16, 16, 0.84, 24, True)
        cut.map(dim)
        cut.map(flash)
        self.assertGreater(np.abs(cut.curve - start).max(), slow * 5)
        self.assertLess(cut.curve[1], start[1])
        self.assertEqual(len(tone.map(brighter)), 16 * 16 * 3)

    def test_flat_blocks_share_one_color_and_do_not_flicker(self):
        merger = dot.FlatMerger()
        values = np.full((10, 10, 3), 100.0, dtype=np.float32)
        values[0:2, 0:2] += np.array([[0, 6], [3, 5]])[..., None]
        values[4:8, 4:8] = np.arange(16).reshape(4, 4, 1) * 10
        output = values.astype(np.uint8)
        merger.apply(values, output)
        self.assertEqual(len(np.unique(output[0:4, 0:4])), 1)
        np.testing.assert_array_equal(output[4:8, 4:8], values[4:8, 4:8])
        np.testing.assert_array_equal(output[8:], 100)
        values[0:2, 0:2] = 100
        values[0, 0] = 109
        output = values.astype(np.uint8)
        merger.apply(values, output)
        self.assertEqual(len(np.unique(output[0:2, 0:2])), 1)
        fresh = values.astype(np.uint8)
        dot.FlatMerger().apply(values, fresh)
        self.assertEqual(len(np.unique(fresh[0:2, 0:2])), 2)

    def test_untagged_hd_uses_bt709_and_resizes_in_linear_light(self):
        info = dot.VideoInfo(1920, 1080, 24, 1, 16 / 9, "yuv420p", "")
        self.assertIn("bt709", dot.build_video_filter(160, 90, 24, info))
        for change in (
            {"color_space": "smpte170m"},
            {"pix_fmt": "gbrp"},
            {"pix_fmt": "yuvj420p"},
            {"width": 720, "height": 576},
        ):
            other = dataclasses.replace(info, **change)
            self.assertNotIn("bt709", dot.build_video_filter(160, 90, 24, other))
        with tempfile.TemporaryDirectory() as temp:
            clip = f"{temp}/clip.mkv"
            subprocess.check_call(
                [
                    "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    "color=0x28b43c:s=1280x720:r=5:d=0.4,format=rgb24", "-vf",
                    "scale=out_color_matrix=bt709,format=yuv420p,"
                    "drawbox=x=640:w=640:h=720:color=black:t=fill,"
                    "setparams=colorspace=unknown:color_primaries=unknown:color_trc=unknown",
                    "-c:v", "ffv1", clip,
                ]
            )
            info = dot.probe_video(clip)
            self.assertTrue(dot.is_untagged_hd(info), info)
            command = dot.build_ffmpeg_command(clip, 32, 18, 5, 0, None, info=info)
            data = subprocess.check_output(command)
            image = np.frombuffer(data[: 32 * 18 * 3], np.uint8).reshape(18, 32, 3)
            np.testing.assert_allclose(image[9, 4], (40, 180, 60), atol=3)
            stripes = f"{temp}/stripes.png"
            subprocess.check_call(
                [
                    "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-f", "lavfi", "-i",
                    "color=black:s=192x96,format=gray,geq=lum=255*lt(mod(Y\\,4)\\,2)",
                    "-frames:v", "1", stripes,
                ]
            )
            info = dot.probe_video(stripes)
            data = subprocess.check_output(
                dot.build_ffmpeg_command(stripes, 32, 16, 25, 0, None, info=info)
            )
            self.assertGreater(np.frombuffer(data, np.uint8).mean(), 175)


def _run_pty_player(cmd, caps_reply, *, cols=40, rows=16, send_keys=()):
    import fcntl
    import pty
    import select
    import struct
    import termios
    import time

    master, slave = pty.openpty()
    ws = struct.pack("HHHH", rows, cols, cols * 10, rows * 20)
    fcntl.ioctl(slave, termios.TIOCSWINSZ, ws)
    proc = subprocess.Popen(
        cmd, stdin=slave, stdout=slave, stderr=subprocess.PIPE, close_fds=True
    )
    os.close(slave)
    out = bytearray()
    replied_q = False
    t0 = time.monotonic()
    pending = list(send_keys)
    try:
        deadline = t0 + 12.0
        while time.monotonic() < deadline:
            now = time.monotonic() - t0
            while pending and pending[0][0] <= now:
                os.write(master, pending.pop(0)[1])
            ready, _, _ = select.select([master], [], [], 0.02)
            if ready:
                try:
                    chunk = os.read(master, 65536)
                except OSError:
                    break
                if not chunk:
                    break
                out.extend(chunk)
                if not replied_q and b"\x1b_Lv=1,a=q\x1b\\" in out:
                    replied_q = True
                    os.write(master, caps_reply)
                for m in re.finditer(rb"\x1b_Lv=1,a=k,i=(\d+)\x1b\\", chunk):
                    os.write(master, m.group(0))
            elif proc.poll() is not None:
                break
        proc.wait(timeout=5)
    finally:
        os.close(master)
        err = proc.stderr.read().decode("utf-8", "replace")
        proc.stderr.close()
    return proc.returncode, bytes(out), err


class BrailleModeTests(unittest.TestCase):
    def test_v10_capabilities_and_cli_braille_mode(self):
        reply = (
            b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,"
            b"b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1\x1b\\\x1b[?62;1c"
        )
        caps = dot.parse_probe_reply(reply)
        self.assertTrue(caps.text_ink)
        self.assertTrue(caps.raw_touch)
        self.assertTrue(caps.haptics)
        self.assertTrue(caps.audio)
        old = dot.parse_probe_reply(b"\x1b_Lv=1,a=q,ok=1,l=2x4,f=1,z=1\x1b\\\x1b[c")
        self.assertFalse(old.text_ink)
        self.assertFalse(old.audio)

        args = dot.build_parser().parse_args(["video.mkv", "-m", "braille"])
        self.assertEqual(args.mode, "braille")
        self.assertEqual(dot.calculate_grid(1920, 1080, 80, 24, mode="braille"), (80, 23))

    def test_braille_encoder_ink_hysteresis_diff_and_gap_merge(self):
        cols, rows = 12, 2
        enc = dot.BrailleEncoder(
            cols, rows, False, ink=True, terminal_columns=16, terminal_rows=6, alt_screen=False
        )

        f0 = np.zeros((rows * 4, cols * 2, 3), dtype=np.uint8)
        f0[0:4, 0:2] = (200, 100, 50)
        pkt0 = enc.encode(f0.tobytes(), True)
        self.assertIn(b"\x1b[?2026h", pkt0)
        self.assertIn(b"\x1b[?2026l", pkt0)
        self.assertIn(b",a=p,i=1,c=12,r=2,l=2x4,", pkt0)
        self.assertNotIn(b",b=", pkt0)
        self.assertNotIn(b",d=", pkt0)
        self.assertNotIn(b",h=", pkt0)
        self.assertNotIn(b",e=", pkt0)
        self.assertTrue(pkt0.endswith(b"\x1b[2B\r"))


        f1 = np.zeros((rows * 4, cols * 2, 3), dtype=np.uint8)
        f1[0:4, 0:2] = (9, 9, 9)
        pkt1 = enc.encode(f1.tobytes(), False)

        self.assertNotIn(b"\x1b[?2026h", pkt1)
        self.assertIn(b",a=p,", pkt1)


        f2 = np.zeros((rows * 4, cols * 2, 3), dtype=np.uint8)
        f2[0:4, 6:8] = (255, 0, 0)
        pkt2 = enc.encode(f2.tobytes(), False)
        self.assertIn(b"\x1b[?2026h", pkt2)
        self.assertIn(b"\x1b[?2026l", pkt2)

        self.assertIn(
            dot._BRAILLE_UTF8[0] * 3 + dot._BRAILLE_UTF8[255],
            pkt2,
        )

    def test_braille_encoder_ansi_lit_dot_average_and_byte_exact_c_parity(self):

        enc = dot.BrailleEncoder(1, 1, False, ink=False)
        cell = np.zeros((4, 2, 3), dtype=np.uint8)
        cell[0, 0] = (200, 100, 0)
        cell[0, 1] = (100, 200, 50)
        out = enc.encode(cell.tobytes(), True)
        self.assertIn(b"\x1b[38;2;150;150;25m", out)

        self.assertIn(dot._BRAILLE_UTF8[9], out)

        c_bin = Path(dot.__file__).resolve().parent / "build" / "luma-dotplay"
        if not c_bin.exists():
            self.skipTest("native luma-dotplay binary not built")


        rng = np.random.default_rng(17)
        base = rng.integers(0, 40, size=(16, 16, 3), dtype=np.uint8)
        f1 = base.copy(); f1[0:4, 0:4] = 220; f1[8:12, 8:12] = 10
        f2 = f1.copy(); f2[0:4, 0:4] = 9; f2[4:8, 4:8] = 240
        f3 = f2.copy(); f3[0:4, 0:4] = 4
        stream = b"".join(x.tobytes() for x in (base, f1, f2, f3))
        for alt in (False, True):
            extra = ["--alt"] if alt else []
            rc_c = subprocess.run(
                [str(c_bin), "-m", "braille", "--pipe", "16x16", "-w", "8", "--fps", "200", "--no-zlib", "--ansi"] + extra + ["-"],
                input=stream, capture_output=True, check=False,
            )
            rc_p = subprocess.run(
                [sys_executable(), str(Path(dot.__file__)), "-m", "braille", "--pipe", "16x16", "-w", "8", "--fps", "200", "--no-zlib", "--ansi"] + extra + ["-"],
                input=stream, capture_output=True, check=False,
            )
            self.assertEqual(rc_c.returncode, 0, rc_c.stderr)
            self.assertEqual(rc_p.returncode, 0, rc_p.stderr)
            self.assertEqual(rc_c.stdout, rc_p.stdout, f"ANSI braille mismatch alt={alt}")


        caps_p1 = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,h=1,e=1,r=1,y=1,p=1\x1b\\\x1b[?62;1c"
        with tempfile.TemporaryDirectory() as tmp:
            vid = os.path.join(tmp, "b.mkv")
            subprocess.check_call([
                "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=s=32x32:r=10:d=0.4",
                "-frames:v", "4", "-c:v", "ffv1", vid,
            ])
            for alt in (False, True):
                extra = ["--alt"] if alt else []
                c_rc, c_out, c_err = _run_pty_player(
                    [str(c_bin), vid, "-m", "braille", "-w", "8", "--fps", "10", "--gamma", "1.0", "--no-zlib", "--hdr", "--mix", "--halftone"] + extra,
                    caps_p1, cols=20, rows=8,
                )
                p_rc, p_out, p_err = _run_pty_player(
                    [sys_executable(), str(Path(dot.__file__)), vid, "-m", "braille", "-w", "8", "--fps", "10", "--gamma", "1.0", "--no-zlib", "--hdr", "--mix", "--halftone"] + extra,
                    caps_p1, cols=20, rows=8,
                )
                self.assertEqual(c_rc, 0, c_err)
                self.assertEqual(p_rc, 0, p_err)
                sc = re.sub(rb"\x1b_Lv=1,a=k,i=\d+\x1b\\", b"", c_out)
                sp = re.sub(rb"\x1b_Lv=1,a=k,i=\d+\x1b\\", b"", p_out)
                self.assertIn(b",a=p,", sc)
                for forbidden in (b",b=", b",d=", b",h=", b",e="):
                    self.assertNotIn(forbidden, sc)
                    self.assertNotIn(forbidden, sp)
                self.assertEqual(sc, sp, f"INK braille mismatch alt={alt}")


class PipeModeTests(unittest.TestCase):
    def test_pipe_cli_parsing_and_raw_source_formats(self):
        parser = dot.build_parser()
        a1 = parser.parse_args(["--pipe", "258x144", "--fps", "30"])
        self.assertEqual(a1.pipe, (258, 144))
        self.assertIsNone(a1.video_path)
        self.assertEqual(a1.pipe_fmt, "rgb24")
        with self.assertRaises(argparse.ArgumentTypeError):
            dot.parse_pipe_size("bad")
        with self.assertRaises(argparse.ArgumentTypeError):
            dot.parse_pipe_size("0x10")


        raw_rgb = bytes((10, 20, 30)) * (4 * 4)
        src = dot.RawPipeSource(io.BytesIO(raw_rgb * 2), 4, 4, 4, 4)
        self.assertEqual(src.read_frame(), raw_rgb)
        self.assertEqual(src.read_frame(), raw_rgb)
        self.assertIsNone(src.read_frame())

        raw_rgba = bytes((10, 20, 30, 128)) * (4 * 4)
        src_rgba = dot.RawPipeSource(io.BytesIO(raw_rgba), 4, 4, 8, 8, pix_fmt="rgba")
        resized = src_rgba.read_frame()
        self.assertEqual(len(resized), 8 * 8 * 3)
        self.assertEqual(resized[:3], bytes((10, 20, 30)))

    def test_encoded_matroska_pipe_and_raw_pipe_cli(self):
        mkv = subprocess.check_output([
            "/usr/bin/ffmpeg", "-nostdin", "-v", "error",
            "-f", "lavfi", "-i", "testsrc2=s=64x36:r=10:d=0.3",
            "-frames:v", "3", "-c:v", "ffv1", "-f", "matroska", "pipe:1",
        ])
        res = subprocess.run(
            [sys_executable(), str(Path(dot.__file__)), "-w", "8", "--fps", "60", "--ansi", "-"],
            input=mkv, capture_output=True, timeout=10, check=False,
        )
        self.assertEqual(res.returncode, 0, res.stderr.decode("utf-8", "replace"))
        self.assertIn("⣿".encode(), res.stdout)


        raw = bytes((255, 0, 128)) * (16 * 16) * 2
        res2 = subprocess.run(
            [sys_executable(), str(Path(dot.__file__)), "--pipe", "16x16", "-w", "8", "--fps", "60", "--ansi"],
            input=raw, capture_output=True, timeout=10, check=False,
        )
        self.assertEqual(res2.returncode, 0, res2.stderr.decode("utf-8", "replace"))
        self.assertIn(b"\x1b[38;2;255;0;128m", res2.stdout)

    def test_pipe_mode_tty_probe_and_esc_quit(self):
        import fcntl
        import pty
        import select
        import struct
        import termios
        import time

        caps = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1\x1b\\\x1b[?62;1c"
        c_bin = Path(dot.__file__).resolve().parent / "build" / "luma-dotplay"
        targets = [[sys_executable(), str(Path(dot.__file__))]]
        if c_bin.exists():
            targets.append([str(c_bin)])

        for base_cmd in targets:
            for quit_key in (b"q", b"\x1b"):
                master, slave = pty.openpty()
                fcntl.ioctl(slave, termios.TIOCSWINSZ, struct.pack("HHHH", 12, 24, 240, 240))
                r_pipe, w_pipe = os.pipe()

                def _setup(s_fd=slave):
                    os.setsid()
                    fcntl.ioctl(s_fd, termios.TIOCSCTTY, 0)

                proc = subprocess.Popen(
                    base_cmd + ["--pipe", "16x16", "-w", "8", "--fps", "30", "-"],
                    stdin=r_pipe, stdout=slave, stderr=subprocess.PIPE,
                    preexec_fn=_setup, close_fds=True,
                )
                os.close(slave)
                os.close(r_pipe)
                out = bytearray()
                replied_q = False
                sent_q = False
                try:
                    os.write(w_pipe, bytes((180, 90, 40)) * (16 * 16) * 2)
                    t0 = time.monotonic()
                    while time.monotonic() - t0 < 5.0:
                        ready, _, _ = select.select([master], [], [], 0.02)
                        if ready:
                            try:
                                chunk = os.read(master, 65536)
                            except OSError:
                                break
                            if not chunk:
                                break
                            out.extend(chunk)
                            if not replied_q and b"\x1b_Lv=1,a=q\x1b\\" in out:
                                replied_q = True
                                os.write(master, caps)
                            for m in re.finditer(rb"\x1b_Lv=1,a=k,i=(\d+)\x1b\\", chunk):
                                os.write(master, m.group(0))
                            if not sent_q and b"a=t,i=1," in out:
                                sent_q = True
                                os.write(master, quit_key)
                        if proc.poll() is not None:
                            break
                    proc.wait(timeout=4)
                finally:
                    try:
                        os.close(w_pipe)
                    except OSError:
                        pass
                    os.close(master)
                    err = proc.stderr.read().decode("utf-8", "replace")
                    proc.stderr.close()
                self.assertEqual(proc.returncode, 0, f"{base_cmd} quit={quit_key!r}: {err}")
                self.assertTrue(replied_q)
                self.assertIn(b"a=t,i=1,", out)


class HudTests(unittest.TestCase):
    def test_hud_state_fade_curve_and_min_size_guard(self):
        hud = dot.HudState(hold_seconds=2.0, fade_seconds=0.4)
        self.assertEqual(hud.alpha(0.0), 0.0)
        hud.trigger(10.0, "seek")
        self.assertAlmostEqual(hud.alpha(10.0), 1.0)
        self.assertAlmostEqual(hud.alpha(11.6), 1.0)
        self.assertAlmostEqual(hud.alpha(11.8), 0.5, places=3)
        self.assertAlmostEqual(hud.alpha(12.0), 0.0)


        tiny = bytes((120, 120, 120)) * (46 * 24)
        self.assertEqual(
            dot.render_hud_rgb(tiny, 46, 24, alpha=1.0, pts=30.0, duration=120.0, paused=False),
            tiny,
        )
        tiny_h = bytes((120, 120, 120)) * (64 * 22)
        self.assertEqual(
            dot.render_hud_rgb(tiny_h, 64, 22, alpha=1.0, pts=30.0, duration=120.0, paused=False),
            tiny_h,
        )

    def test_hud_renders_progress_bar_text_and_fades_while_paused(self):
        w, h = 96, 48
        bright = np.full((h, w, 3), 200, dtype=np.uint8).tobytes()
        rendered = dot.render_hud_rgb(
            bright, w, h, alpha=1.0, pts=65.0, duration=130.0, paused=False, kind="seek"
        )
        self.assertNotEqual(rendered, bright)
        arr = np.frombuffer(rendered, dtype=np.uint8).reshape(h, w, 3)

        self.assertTrue((arr[:24] == 200).all())

        bottom = arr[32:]
        self.assertLess(bottom.min(), 100)
        self.assertEqual(bottom.max(), 255)


        vol_img = dot.render_hud_rgb(
            bright, w, h, alpha=1.0, pts=10.0, duration=60.0,
            paused=False, kind="vol", volume=70, muted=False, has_audio=True,
        )
        mute_img = dot.render_hud_rgb(
            bright, w, h, alpha=1.0, pts=10.0, duration=60.0,
            paused=False, kind="mute", volume=70, muted=True, has_audio=True,
        )
        self.assertNotEqual(vol_img, mute_img)


        clock = FakeClock()
        raw_frame = np.full((32, 64, 3), 180, dtype=np.uint8).tobytes()
        terminal = ScheduledTerminal(
            clock,
            events=[
                (0.05, b" "),
                (2.30, b"q"),
            ],
            interactive=True,
        )
        enc = CountingEncoder()
        enc.columns, enc.rows = 32, 8
        player = dot.VideoPlayer(
            FakeSource([raw_frame] * 5), enc, terminal, 10, False, clock=clock,
            video_duration=100.0, mode="2x4",
        )
        player.play()

        self.assertEqual(enc.calls[0][0], raw_frame)
        self.assertTrue(any(c[0] != raw_frame for c in enc.calls[1:-1]))
        self.assertEqual(enc.calls[-1][0], raw_frame)


class HdrTonemapAndRotationTests(unittest.TestCase):
    def test_hdr_source_detection_and_filtergraph(self):
        pq_info = dot.VideoInfo(1920, 1080, 24, 1.0, 16 / 9, "yuv420p10le", "bt2020nc", "smpte2084", "bt2020")
        hlg_info = dot.VideoInfo(1920, 1080, 24, 1.0, 16 / 9, "yuv420p10le", "bt2020nc", "arib-std-b67", "bt2020")
        sdr_info = dot.VideoInfo(1920, 1080, 24, 1.0, 16 / 9, "yuv420p", "bt709", "bt709", "bt709")

        self.assertEqual(dot.resolve_hdr_source(pq_info, "auto"), "pq")
        self.assertEqual(dot.resolve_hdr_source(hlg_info, "auto"), "hlg")
        self.assertEqual(dot.resolve_hdr_source(sdr_info, "auto"), "sdr")
        self.assertEqual(dot.resolve_hdr_source(pq_info, "sdr"), "sdr")
        self.assertEqual(dot.resolve_hdr_source(sdr_info, "pq"), "pq")
        self.assertEqual(dot.resolve_hdr_source(sdr_info, "hlg"), "hlg")

        vf_sdr = dot.build_video_filter(258, 144, 24, pq_info, hdr_peak=0.0)
        self.assertIn("setparams=range=tv:color_primaries=bt2020:color_trc=smpte2084:colorspace=bt2020nc", vf_sdr)
        self.assertIn("zscale=t=linear:npl=100", vf_sdr)
        self.assertIn("format=gbrpf32le", vf_sdr)
        self.assertIn("tonemap=tonemap=hable:desat=0", vf_sdr)
        self.assertIn("zscale=t=bt709:m=gbr:r=pc", vf_sdr)

        vf_hdr = dot.build_video_filter(258, 144, 24, hlg_info, hdr_peak=4.0)
        self.assertIn("color_trc=arib-std-b67", vf_hdr)
        self.assertIn("tonemap=tonemap=mobius", vf_hdr)
        self.assertIn("npl=200", vf_hdr)

        rgb_info = dot.VideoInfo(64, 36, 10, 0.2, 16 / 9, "rgb24", "")
        vf_rgb = dot.build_video_filter(32, 18, 10, rgb_info, hdr_source="pq", hdr_peak=0.0)
        self.assertIn("format=gbrpf32le,setparams=range=pc:color_primaries=bt2020:color_trc=smpte2084:colorspace=gbr", vf_rgb)
        self.assertIn("zscale=t=bt709:m=gbr:r=pc", vf_rgb)

    def test_untagged_yuv_and_rgb24_forced_hdr_source_no_zscale_3074(self):
        c_bin = Path(dot.__file__).resolve().parent / "build" / "luma-dotplay"
        with tempfile.TemporaryDirectory() as tmp:
            clips = [
                ("untagged_yuv10", "yuv420p10le", "ffv1", "mkv"),
                ("untagged_yuv8", "yuv420p", "ffv1", "mkv"),
                ("untagged_rgb24", "rgb24", "png", "png"),
            ]
            for name, pfmt, codec, ext in clips:
                path = os.path.join(tmp, f"{name}.{ext}")
                cmd = [
                    "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
                    "-f", "lavfi", "-i", "testsrc2=s=64x36:r=10:d=0.2",
                    "-frames:v", "1" if ext == "png" else "2",
                    "-pix_fmt", pfmt, "-c:v", codec, path,
                ]
                subprocess.check_call(cmd)
                info = dot.probe_video(path)
                for src_mode in ("pq", "hlg"):
                    for peak in (0.0, 4.0):
                        ff_cmd = dot.build_ffmpeg_command(
                            path, 32, 18, info.fps, 0.0, None,
                            info=info, deep=True, hdr_source=src_mode, hdr_peak=peak,
                        )
                        raw = subprocess.check_output(ff_cmd)
                        self.assertGreaterEqual(len(raw), 32 * 18 * 6)
                        arr = np.frombuffer(raw[: 32 * 18 * 6], "<u2")
                        self.assertGreater(int(arr.max()), 1000)
                    if c_bin.exists():
                        r = subprocess.run(
                            [str(c_bin), path, "--hdr-source", src_mode, "-w", "8", "--fps", "20", "--ansi"],
                            stdin=subprocess.DEVNULL, capture_output=True, check=False,
                        )
                        self.assertEqual(r.returncode, 0, f"{name} {src_mode}: {r.stderr.decode('utf-8', 'replace')}")

    def test_synthetic_pq_and_hlg_clips_tonemap_cleanly(self):
        with tempfile.TemporaryDirectory() as tmp:
            for name, trc in (("pq", "smpte2084"), ("hlg", "arib-std-b67")):
                clip = os.path.join(tmp, f"{name}.mp4")
                subprocess.check_call([
                    "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
                    "-f", "lavfi", "-i", "color=black:s=96x32:r=10:d=0.2",
                    "-vf", (
                        "drawbox=x=0:y=0:w=32:h=32:color=0x101010:t=fill,"
                        "drawbox=x=32:y=0:w=32:h=32:color=0x828282:t=fill,"
                        "drawbox=x=64:y=0:w=32:h=32:color=0xe0e0e0:t=fill,"
                        f"setparams=color_primaries=bt2020:color_trc={trc}:colorspace=bt2020nc"
                    ),
                    "-c:v", "libx265", "-x265-params", "log-level=error",
                    "-pix_fmt", "yuv420p10le",
                    "-color_primaries", "bt2020", "-color_trc", trc, "-colorspace", "bt2020nc",
                    clip,
                ])
                info = dot.probe_video(clip)
                self.assertEqual(info.color_transfer, trc)
                self.assertEqual(info.color_primaries, "bt2020")
                for peak in (0.0, 4.0):
                    cmd = dot.build_ffmpeg_command(
                        clip, 48, 16, 10, 0.0, None, info=info, deep=True, hdr_peak=peak
                    )
                    raw = subprocess.check_output(cmd)
                    frame = np.frombuffer(raw[: 48 * 16 * 6], "<u2").reshape(16, 48, 3)
                    dark = float(frame[4:12, 4:12].mean())
                    mid = float(frame[4:12, 20:28].mean())
                    bright = float(frame[4:12, 36:44].mean())
                    self.assertLess(dark, mid)
                    self.assertLess(mid, bright)
                    self.assertLess(dark, 15000.0)
                    self.assertGreater(bright, 40000.0)

    def test_phone_vertical_rotation_metadata_and_autorotate(self):

        self.assertEqual(dot._extract_rotation({"side_data_list": [{"rotation": -90}]}), 270)
        self.assertEqual(dot._extract_rotation({"side_data_list": [{"rotation": 90}]}), 90)
        self.assertEqual(dot._extract_rotation({"tags": {"rotate": "270"}}), 270)
        self.assertEqual(dot._extract_rotation({"tags": {"ROTATE": "180"}}), 180)

        with tempfile.TemporaryDirectory() as tmp:
            raw_mp4 = os.path.join(tmp, "raw.mp4")
            rot_mp4 = os.path.join(tmp, "rot90.mp4")

            subprocess.check_call([
                "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
                "-f", "lavfi", "-i", "color=red:s=64x36:r=10:d=0.2",
                "-vf", "drawbox=x=0:y=0:w=32:h=36:color=blue:t=fill",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", raw_mp4,
            ])
            subprocess.check_call([
                "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
                "-display_rotation", "90", "-i", raw_mp4, "-c", "copy", rot_mp4,
            ])
            info = dot.probe_video(rot_mp4)
            self.assertEqual(info.rotation, 90)
            self.assertEqual((info.width, info.height), (36, 64))
            self.assertAlmostEqual(info.aspect, 36 / 64, places=3)


            c_port, r_port = dot.calculate_grid(info.aspect, 1.0, 40, 20)
            c_land, r_land = dot.calculate_grid(info.aspect, 1.0, 120, 30)
            self.assertLess(c_port, 2 * r_port)
            self.assertLess(c_land, 2 * r_land)


            raw = subprocess.check_output(
                dot.build_ffmpeg_command(rot_mp4, 18, 32, 10, 0.0, None, info=info)
            )
            img = np.frombuffer(raw[: 18 * 32 * 3], np.uint8).reshape(32, 18, 3)
            self.assertGreater(img[:10, :, 0].mean(), 200)
            self.assertGreater(img[22:, :, 2].mean(), 200)


class AudioSyncTests(unittest.TestCase):
    def test_audio_wire_helpers(self):
        self.assertEqual(
            dot.audio_open_seq(1, 48000, 2, 85),
            b"\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=85\x1b\\",
        )
        pcm = b"\x01\x02\x03\x04" * 64
        pkt = dot.audio_data_seq(pcm, 1, compress=False)
        self.assertTrue(pkt.startswith(b"\x1b_Lv=1,a=a,o=data,i=1;"))
        self.assertTrue(pkt.endswith(b"\x1b\\"))
        self.assertEqual(base64.b64decode(pkt.split(b";", 1)[1][:-2]), pcm)
        zpkt = dot.audio_data_seq(b"\x00" * 4096, 1, compress=True)
        self.assertIn(b",z=1;", zpkt)
        self.assertEqual(dot.audio_ctrl_seq("pause", 1), b"\x1b_Lv=1,a=a,o=pause,i=1\x1b\\")
        self.assertEqual(dot.audio_ctrl_seq("resume", 1), b"\x1b_Lv=1,a=a,o=resume,i=1\x1b\\")
        self.assertEqual(dot.audio_ctrl_seq("flush", 1), b"\x1b_Lv=1,a=a,o=flush,i=1\x1b\\")
        self.assertEqual(dot.audio_ctrl_seq("close", 1), b"\x1b_Lv=1,a=a,o=close,i=1\x1b\\")
        self.assertEqual(dot.audio_ctrl_seq("vol", 1, 70), b"\x1b_Lv=1,a=a,o=vol,i=1,v=70\x1b\\")

    def test_audio_sync_controls_seek_loop_and_clean_close(self):
        clock = FakeClock()
        spawned_cmds = []
        spawned_procs = []

        def fake_audio_proc(cmd):
            spawned_cmds.append(cmd)

            p = FakeProcess(stdout=bytes(192000))
            spawned_procs.append(p)
            return p

        def make_source(start_pts, cols, rows, remaining):
            return FakeSource([bytes((1,)) * 24] * 30)

        terminal = ScheduledTerminal(
            clock,
            events=[
                (0.05, b"+"),
                (0.08, b"-"),
                (0.10, b"m"),
                (0.12, b"m"),
                (0.15, b" "),
                (0.25, b" "),
                (0.30, b"l"),
                (0.65, b"q"),
            ],
            interactive=True,
        )
        audio = dot.AudioPlayer(
            terminal, "movie.mp4", volume=80, process_factory=fake_audio_proc
        )
        player = dot.VideoPlayer(
            FakeSource([bytes((1,)) * 24] * 30),
            CountingEncoder(),
            terminal,
            10,
            False,
            clock=clock,
            source_factory=make_source,
            video_duration=60.0,
            seek_debounce=0.10,
            audio=audio,
        )
        player.play()
        out = bytes(terminal.output)
        self.assertIn(b"a=a,o=open,i=1,r=48000,c=2,f=s16le,v=80", out)
        self.assertIn(b"a=a,o=data,i=1;", out)
        self.assertIn(b"a=a,o=vol,i=1,v=90", out)
        self.assertIn(b"a=a,o=vol,i=1,v=0", out)
        self.assertIn(b"a=a,o=vol,i=1,v=80", out)
        self.assertIn(b"a=a,o=pause,i=1", out)
        self.assertIn(b"a=a,o=resume,i=1", out)
        self.assertIn(b"a=a,o=flush,i=1", out)
        self.assertIn(b"a=a,o=close,i=1", out)

        self.assertEqual(len(spawned_cmds), 2)
        self.assertIn("-ss", spawned_cmds[1])

        self.assertTrue(all(p.terminated for p in spawned_procs))


        player.on_loop_wrap()

        self.assertTrue(audio.closed)


        clock2 = FakeClock()
        term2 = FakeTerminal(clock2, interactive=False)
        procs2 = []
        audio2 = dot.AudioPlayer(
            term2, "m.mp4", volume=100,
            process_factory=lambda cmd: (procs2.append(FakeProcess(stdout=bytes(19200))), procs2[-1])[1],
        )
        audio2.open(0.0, None)
        p2 = dot.VideoPlayer(
            InterruptSource(), CountingEncoder(), term2, 10, False, clock=clock2, audio=audio2
        )
        with self.assertRaises(KeyboardInterrupt):
            p2.play()
        self.assertIn(b"a=a,o=close,i=1", bytes(term2.output))
        self.assertTrue(procs2[0].terminated)

    def test_real_av_clip_audio_gating_c_and_python(self):
        caps_a1 = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,A=1\x1b\\\x1b[?62;1c"
        caps_no_a = b"\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1\x1b\\\x1b[?62;1c"
        c_bin = Path(dot.__file__).resolve().parent / "build" / "luma-dotplay"
        targets = [[sys_executable(), str(Path(dot.__file__))]]
        if c_bin.exists():
            targets.append([str(c_bin)])
        with tempfile.TemporaryDirectory() as tmp:
            av = os.path.join(tmp, "av.mp4")
            subprocess.check_call([
                "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=s=64x36:r=15:d=0.4",
                "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.4",
                "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-ac", "2", av,
            ])
            info = dot.probe_video(av)
            self.assertTrue(info.has_audio)
            self.assertEqual(info.audio_rate, 48000)
            self.assertEqual(info.audio_channels, 2)
            for base_cmd in targets:
                rc, out, err = _run_pty_player(
                    base_cmd + [av, "-w", "16", "--fps", "20", "--volume", "75"], caps_a1
                )
                self.assertEqual(rc, 0, err)
                self.assertIn(b"a=a,o=open,i=1,r=48000,c=2,f=s16le,v=75", out)
                self.assertIn(b"a=a,o=data,i=1;", out)
                self.assertIn(b"a=a,o=close,i=1", out)


                rc2, out2, err2 = _run_pty_player(
                    base_cmd + [av, "-w", "16", "--fps", "20", "--no-audio"], caps_a1
                )
                self.assertEqual(rc2, 0, err2)
                self.assertNotIn(b"a=a,", out2)


                rc3, out3, err3 = _run_pty_player(
                    base_cmd + [av, "-w", "16", "--fps", "20"], caps_no_a
                )
                self.assertEqual(rc3, 0, err3)
                self.assertNotIn(b"a=a,", out3)

    def test_audio_resync_on_resize_paused_resume_stall_and_fragmented_pump(self):

        class FragmentedStdout:
            def __init__(self, chunks):
                self.chunks = list(chunks)
                self.closed = False

            def read(self, n):
                if not self.chunks:
                    return b""
                c = self.chunks.pop(0)
                if len(c) > n:
                    self.chunks.insert(0, c[n:])
                    return c[:n]
                return c

            def close(self):
                self.closed = True

        class FragmentedProc(FakeProcess):
            def __init__(self, chunks):
                super().__init__()
                self.stdout = FragmentedStdout(chunks)

        clock0 = FakeClock()
        term0 = FakeTerminal(clock0, interactive=False)

        frag_proc = FragmentedProc([b"\x11" * 2000, b"\x22" * 2000, b"\x33" * 2000, b"\x44" * 1680])
        a0 = dot.AudioPlayer(term0, "x.mp4", process_factory=lambda cmd: frag_proc)
        a0.open(0.0, None)
        sent = a0.pump(0.0)
        self.assertEqual(sent, 1)
        self.assertEqual(a0.bytes_sent, 7680)
        a0.close()


        clock = FakeClock()
        audio_cmds = []

        def spawn_audio(cmd):
            audio_cmds.append(cmd)
            return FakeProcess(stdout=bytes(192000))

        def grid_calc(tc, tr):
            return tc, tr

        def enc_factory(c, r, tc, tr):
            return dot.NativeEncoder(
                c, r, "2x4", False, terminal_columns=tc, terminal_rows=tr,
                alt_screen=True, no_cursor_move=True,
            )

        def src_factory(pts, c, r, rem):

            return FakeSource([bytes((7,)) * (24 * c * r)] * 20, clock=clock, advances={0: 0.20})

        player_ref = []

        def resize_to(tc, tr):
            def _do():
                terminal.set_size((tc, tr))
                player_ref[0].notify_resize()
                return b""
            return _do

        terminal = ScheduledTerminal(
            clock,
            size=(20, 10),
            events=[
                (0.15, resize_to(24, 12)),
                (0.65, b" "),
                (0.75, resize_to(10, 6)),
                (1.00, b" "),
                (1.40, b"q"),
            ],
            interactive=True,
        )
        audio = dot.AudioPlayer(terminal, "m.mp4", process_factory=spawn_audio)
        player = dot.VideoPlayer(
            FakeSource([bytes((1,)) * (24 * 20 * 10)] * 20),
            enc_factory(20, 10, 20, 10),
            terminal,
            10,
            False,
            clock=clock,
            source_factory=src_factory,
            encoder_factory=enc_factory,
            grid_calculator=grid_calc,
            mode="2x4",
            alt_screen=True,
            no_cursor_move=True,
            native=True,
            video_duration=60.0,
            resize_debounce=0.05,
            terminal_size=(20, 10),
            audio=audio,
        )
        player_ref.append(player)
        player.play()
        out = bytes(terminal.output)

        self.assertEqual(len(audio_cmds), 3)

        p_idx = out.index(b"a=a,o=pause,i=1")
        f_after_p = out.index(b"a=a,o=flush,i=1", p_idx)
        r_after_p = out.index(b"a=a,o=resume,i=1", p_idx)
        self.assertLess(f_after_p, r_after_p)

        player.still_holding = True
        player.pending_pause_toggle = False
        player._handle_mouse_event(0, 10, 5, "M")
        self.assertFalse(player.pending_pause_toggle)


        clock3 = FakeClock()
        term3 = FakeTerminal(clock3, interactive=False)
        cmds3 = []
        a3 = dot.AudioPlayer(
            term3, "m.mp4",
            process_factory=lambda cmd: (cmds3.append(cmd), FakeProcess(stdout=bytes(192000)))[1],
        )
        src3 = FakeSource([bytes((1,)) * 24] * 4, clock=clock3, advances={2: 0.65})
        p3 = dot.VideoPlayer(src3, CountingEncoder(), term3, 10, False, clock=clock3, audio=a3)
        p3.play()
        self.assertIn(b"a=a,o=flush,i=1", bytes(term3.output))
        self.assertEqual(len(cmds3), 2)


if __name__ == "__main__":
    unittest.main(verbosity=2)
