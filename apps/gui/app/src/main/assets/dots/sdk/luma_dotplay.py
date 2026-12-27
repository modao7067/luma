#!/usr/bin/env python3
from __future__ import annotations

import argparse
import base64
import fcntl
import io
import json
import math
import os
import re
import select
import shutil
import signal
import struct
import subprocess
import sys
import termios
import threading
import time
import zlib
from dataclasses import dataclass
from fractions import Fraction
from typing import Any, BinaryIO, Callable

try:
    import numpy as np
except ImportError:
    np = None

APC_QUERY = b"\x1b_Lv=1,a=q\x1b\\\x1b[c"
DA1_QUERY = b"\x1b[c"
HIDE_CURSOR = b"\x1b[?25l"
SHOW_CURSOR = b"\x1b[39m\x1b[?25h"
STAGE_CLEAR = b"\x1b[48;2;0;0;0m\x1b[2J"
ENTER_ALT_SCREEN = b"\x1b[?1049h\x1b[48;2;0;0;0m\x1b[2J\x1b[H"
EXIT_ALT_SCREEN = b"\x1b[0m\x1b[?1049l"
ENABLE_MOUSE = b"\x1b[?1000h\x1b[?1006h"
DISABLE_MOUSE = b"\x1b[?1006l\x1b[?1000l"
APC_CHUNK_BYTES = 3072
ZLIB_WORTH_RATIO = 0.85
MAX_DIMENSION = 4096
MAX_RAW_BYTES = 4 * 1024 * 1024
MAX_IN_FLIGHT = 2
DRAIN_SECONDS = 0.1
ACK_TIMEOUT_SECONDS = 0.5
DEFAULT_LANDSCAPE_TIMEOUT = 0.75
DEFAULT_SEEK_DEBOUNCE = 0.18
DEFAULT_RESIZE_DEBOUNCE = 0.12
CIRCLE_GAMMA = 0.72
SQUIRCLE_GAMMA = 0.84
ROUND_GAMMA = 0.78
DEFAULT_DOT_RADIUS = 0.46
DEFAULT_BG_TINT = 0.10
DEFAULT_HDR_PEAK = 4.0
EFFECT_MIX = 1
EFFECT_NO_FADE = 2
EFFECT_ROUND = 4
EFFECT_HALFTONE = 8
SWSCALE_WHITE = 0xFF00
LUMA_WEIGHTS = (
    np.array([0.2126, 0.7152, 0.0722], dtype=np.float32)
    if np is not None
    else (0.2126, 0.7152, 0.0722)
)
DA1_RE = re.compile(rb"(?:\x1b\[|\x9b)\??[0-9;]*c")
DA1_PARTIAL_RE = re.compile(
    rb"(?:\x1b|\x1b\[\??[0-9;]*|\x9b\??[0-9;]*)\Z"
)
LUMA_APC_RE = re.compile(rb"\x1b_L([^\x1b\x07]*)\x1b\\")
ACK_RE = re.compile(rb"\x1b_Lv=1,a=k,i=(\d{1,10})\x1b\\")
ACK_BODY_RE = re.compile(rb"^Lv=1,a=k,i=(\d{1,10})$")
SGR_MOUSE_PARAMS_RE = re.compile(rb"^<(\d+);(\d+);(\d+)$")
DA1_PARAMS_RE = re.compile(rb"^\??[0-9;]*$")
ARROW_MAP = {
    ord("A"): "up",
    ord("B"): "down",
    ord("C"): "right",
    ord("D"): "left",
}
SINGLE_KEYS = frozenset(
    ("q", " ", "p", "k", "j", "l", "w", "a", "s", "d", "+", "=", "-", "[", "]", "m", "i")
)
ESCAPE_KEY_SECONDS = 0.10
HUD_HOLD_SECONDS = 2.0
HUD_FADE_SECONDS = 0.4
AUDIO_SAMPLE_RATE = 48000
AUDIO_CHANNELS = 2
AUDIO_BYTES_PER_SEC = AUDIO_SAMPLE_RATE * AUDIO_CHANNELS * 2
AUDIO_CHUNK_BYTES = 7680
AUDIO_LEAD_SECONDS = 0.10
BRAILLE_BITS = (1, 8, 2, 16, 4, 32, 64, 128)
_BRAILLE_BITS_ARR = np.array(BRAILLE_BITS, dtype=np.uint8) if np is not None else None
BRAILLE_ON = 12 * 256
BRAILLE_OFF = 8 * 256
_BRAILLE_UTF8 = tuple(
    bytes((0xE2, 0xA0 | (mask >> 6), 0x80 | (mask & 0x3F))) for mask in range(256)
)


@dataclass(frozen=True)
class Capabilities:
    ok: bool = False
    layouts: frozenset[str] = frozenset()
    frame_update: bool = False
    zlib: bool = False
    orient: bool = False
    ui_ack: bool = False
    no_cursor_move: bool = False
    ambient_bg: bool = False
    hdr: bool = False
    effects: bool = False
    round_dots: bool = False
    halftone: bool = False
    text_ink: bool = False
    raw_touch: bool = False
    haptics: bool = False
    audio: bool = False
    term_scale: bool = False


@dataclass(frozen=True)
class VideoInfo:
    width: int
    height: int
    fps: float
    duration: float | None
    aspect: float
    pix_fmt: str = ""
    color_space: str = ""
    color_transfer: str = ""
    color_primaries: str = ""
    rotation: int = 0
    has_audio: bool = False
    audio_rate: int = 0
    audio_channels: int = 0
    color_range: str = ""


@dataclass(frozen=True)
class InputEvent:
    kind: str
    value: Any = None


class FdTerminal:
    def __init__(self, input_fd: int, output_fd: int):
        self.input_fd = input_fd
        self.output_fd = output_fd
        self.input_eof = input_fd < 0
        self.interactive = (
            input_fd >= 0
            and output_fd >= 0
            and os.isatty(input_fd)
            and os.isatty(output_fd)
        )

    def write(self, data: bytes) -> None:
        view = memoryview(data)
        offset = 0
        while offset < len(view):
            try:
                written = os.write(self.output_fd, view[offset:])
            except InterruptedError:
                continue
            except BlockingIOError:
                select.select([], [self.output_fd], [], 0.1)
                continue
            if written <= 0:
                raise BrokenPipeError("terminal output closed")
            offset += written

    def read(self, timeout: float, size: int = 4096) -> bytes:
        if self.input_eof:
            if timeout > 0:
                time.sleep(timeout)
            return b""
        deadline = time.monotonic() + max(0.0, timeout)
        while True:
            remaining = max(0.0, deadline - time.monotonic())
            try:
                ready, _, _ = select.select([self.input_fd], [], [], remaining)
            except InterruptedError:
                if time.monotonic() >= deadline:
                    return b""
                continue
            if not ready:
                return b""
            try:
                data = os.read(self.input_fd, size)
            except InterruptedError:
                continue
            except BlockingIOError:
                return b""
            if not data:
                self.input_eof = True
            return data

    def winsize(self) -> tuple[int, int, int, int]:
        for fd in (self.output_fd, self.input_fd):
            try:
                if not os.isatty(fd):
                    continue
                value = fcntl.ioctl(fd, termios.TIOCGWINSZ, b"\x00" * 8)
                rows, columns, xpixel, ypixel = struct.unpack("HHHH", value)
                if columns > 0 and rows > 0:
                    return columns, rows, xpixel, ypixel
            except OSError:
                continue
        fallback = shutil.get_terminal_size((80, 24))
        return max(1, fallback.columns), max(1, fallback.lines), 0, 0

    def size(self) -> tuple[int, int]:
        columns, rows, _, _ = self.winsize()
        return columns, rows


class RawTermios:
    def __init__(self, fd: int | None):
        self.fd = fd
        self.original = None

    def enter(self) -> None:
        if self.fd is None or not os.isatty(self.fd):
            return
        original = termios.tcgetattr(self.fd)
        updated = list(original)
        updated[0] &= ~(termios.IXON | termios.IXOFF)
        updated[3] &= ~(termios.ECHO | termios.ECHONL | termios.ICANON | termios.IEXTEN)
        control = list(original[6])
        control[termios.VMIN] = 0
        control[termios.VTIME] = 0
        updated[6] = control
        termios.tcsetattr(self.fd, termios.TCSANOW, updated)
        self.original = original

    def restore(self) -> None:
        if self.original is None or self.fd is None:
            return
        original = self.original
        self.original = None
        try:
            termios.tcsetattr(self.fd, termios.TCSANOW, original)
        except termios.error:
            pass


class DA1Parser:
    def __init__(self):
        self.buffer = bytearray()

    def feed(self, data: bytes) -> int:
        self.buffer.extend(data)
        count = 0
        consumed = 0
        while True:
            match = DA1_RE.search(self.buffer, consumed)
            if match is None:
                break
            count += 1
            consumed = match.end()
        if consumed:
            del self.buffer[:consumed]
        partial = DA1_PARTIAL_RE.search(self.buffer)
        if partial is None:
            self.buffer.clear()
        elif partial.start() > 0:
            del self.buffer[:partial.start()]
        return count


class InputParser:
    def __init__(self):
        self.buffer = bytearray()
        self.last_input_at: float = -1e18

    def has_partial(self) -> bool:
        return len(self.buffer) > 0

    def flush_esc(
        self, now: float, timeout: float = ESCAPE_KEY_SECONDS
    ) -> list[InputEvent]:
        if (
            len(self.buffer) == 1
            and self.buffer[0] == 0x1B
            and (now - self.last_input_at) >= timeout - 1e-9
        ):
            self.buffer.clear()
            return [InputEvent("key", "esc")]
        return []

    def feed(self, data: bytes, now: float | None = None) -> list[InputEvent]:
        if data:
            self.buffer.extend(data)
            if now is not None:
                self.last_input_at = now
        buf = self.buffer
        n = len(buf)
        i = 0
        events: list[InputEvent] = []
        while i < n:
            b = buf[i]
            if b == 0x1B:
                if i + 1 >= n:
                    break
                nxt = buf[i + 1]
                if nxt == ord("_"):
                    esc = buf.find(b"\x1b", i + 2)
                    if esc == -1:
                        if n - i > 4096:
                            i += 2
                            continue
                        break
                    if esc + 1 >= n:
                        break
                    if buf[esc + 1] == ord("\\"):
                        body = bytes(buf[i + 2 : esc])
                        match = ACK_BODY_RE.match(body)
                        if match is not None:
                            events.append(InputEvent("ui_ack", int(match.group(1))))
                        i = esc + 2
                        continue
                    i = esc
                    continue
                if nxt == ord("["):
                    next_i, complete = self._parse_csi(buf, i + 2, n, events)
                    if not complete:
                        if n - i > 256:
                            i += 2
                            continue
                        break
                    i = next_i
                    continue
                if nxt == ord("O"):
                    if i + 2 >= n:
                        break
                    final = buf[i + 2]
                    if final in ARROW_MAP:
                        events.append(InputEvent("key", ARROW_MAP[final]))
                    i += 3
                    continue
                if nxt in (0x03, 0x1B):
                    events.append(InputEvent("key", "esc"))
                    i += 1
                else:
                    i += 2
                continue
            if b == 0x9B:
                next_i, complete = self._parse_csi(buf, i + 1, n, events)
                if not complete:
                    if n - i > 256:
                        i += 1
                        continue
                    break
                i = next_i
                continue
            if b == 0x03:
                events.append(InputEvent("key", "\x03"))
                i += 1
                continue
            if 0x20 <= b <= 0x7E:
                ch = chr(b).lower()
                if ch in SINGLE_KEYS:
                    events.append(InputEvent("key", ch))
            i += 1
        if i:
            del self.buffer[:i]
        return events

    @staticmethod
    def _parse_csi(
        buf: bytearray,
        start: int,
        n: int,
        events: list[InputEvent],
    ) -> tuple[int, bool]:
        j = start
        while j < n and 0x30 <= buf[j] <= 0x3F:
            j += 1
        while j < n and 0x20 <= buf[j] <= 0x2F:
            j += 1
        if j >= n:
            return start, False
        final = buf[j]
        if not (0x40 <= final <= 0x7E):
            return j, True
        params = bytes(buf[start:j])
        if final in (ord("M"), ord("m")) and params.startswith(b"<"):
            match = SGR_MOUSE_PARAMS_RE.match(params)
            if match is not None:
                events.append(
                    InputEvent(
                        "mouse",
                        (
                            int(match.group(1)),
                            int(match.group(2)),
                            int(match.group(3)),
                            chr(final),
                        ),
                    )
                )
        elif final == ord("c") and DA1_PARAMS_RE.match(params):
            events.append(InputEvent("da1"))
        elif params == b"" and final in ARROW_MAP:
            events.append(InputEvent("key", ARROW_MAP[final]))
        return j + 1, True


def parse_probe_reply(data: bytes) -> Capabilities:
    sentinel = DA1_RE.search(data)
    head = data[: sentinel.start()] if sentinel else data
    for match in LUMA_APC_RE.finditer(head):
        values = {}
        for item in match.group(1).split(b","):
            if b"=" in item:
                key, value = item.split(b"=", 1)
                values[key] = value
        if (
            values.get(b"v") == b"1"
            and values.get(b"a") == b"q"
            and values.get(b"ok") == b"1"
        ):
            layouts = frozenset(
                token.decode("ascii", "ignore")
                for token in values.get(b"l", b"").split(b":")
                if token
            )
            return Capabilities(
                ok=True,
                layouts=layouts,
                frame_update=values.get(b"f") == b"1",
                zlib=values.get(b"z") == b"1",
                orient=values.get(b"o") == b"1",
                ui_ack=values.get(b"k") == b"1",
                no_cursor_move=values.get(b"C") == b"1",
                ambient_bg=values.get(b"b") == b"1",
                hdr=values.get(b"h") == b"1",
                effects=values.get(b"e") == b"1",
                round_dots=values.get(b"r") == b"1",
                halftone=values.get(b"y") == b"1",
                text_ink=values.get(b"p") == b"1",
                raw_touch=values.get(b"T") == b"1",
                haptics=values.get(b"H") == b"1",
                audio=values.get(b"A") == b"1",
                term_scale=values.get(b"S") == b"1",
            )
    return Capabilities()


def probe_luma(
    terminal,
    timeout: float = 0.15,
    clock: Callable[[], float] = time.monotonic,
) -> Capabilities:
    terminal.write(APC_QUERY)
    deadline = clock() + timeout
    data = bytearray()
    while len(data) < 65536:
        remaining = deadline - clock()
        if remaining <= 0:
            break
        chunk = terminal.read(remaining, min(4096, 65536 - len(data)))
        if chunk:
            data.extend(chunk)
            if DA1_RE.search(data):
                return parse_probe_reply(bytes(data))
    return Capabilities()


def calculate_grid(
    video_width: float,
    video_height: float,
    terminal_columns: int,
    terminal_rows: int,
    requested_columns: int | None = None,
    *,
    full_height: bool = False,
    mode: str = "2x4",
) -> tuple[int, int]:
    if video_width <= 0 or video_height <= 0:
        raise ValueError("invalid video dimensions")
    if requested_columns is not None:
        if requested_columns < 1:
            raise ValueError("columns must be positive")
        columns = requested_columns
        rows = max(
            1,
            int(columns * video_height / (2.0 * video_width) + 0.5),
        )
    else:
        columns = max(1, terminal_columns)
        available_rows = (
            max(1, terminal_rows) if full_height else max(1, terminal_rows - 1)
        )
        rows = max(1, int(columns * video_height / (2.0 * video_width) + 0.5))
        if rows > available_rows:
            columns = max(
                1,
                min(columns, int(2.0 * available_rows * video_width / video_height)),
            )
            rows = max(
                1,
                min(
                    available_rows,
                    int(columns * video_height / (2.0 * video_width) + 0.5),
                ),
            )
    if columns > MAX_DIMENSION or rows > MAX_DIMENSION:
        scale = min(MAX_DIMENSION / columns, MAX_DIMENSION / rows)
        columns = max(1, min(MAX_DIMENSION, int(columns * scale)))
        rows = max(1, min(MAX_DIMENSION, int(rows * scale)))
    bytes_per_cell = 24 if mode in ("2x4", "braille") else 8
    if bytes_per_cell * columns * rows > MAX_RAW_BYTES:
        scale = math.sqrt(MAX_RAW_BYTES / (bytes_per_cell * columns * rows))
        columns = max(1, int(columns * scale))
        rows = max(1, int(rows * scale))
        while bytes_per_cell * columns * rows > MAX_RAW_BYTES:
            if columns >= rows and columns > 1:
                columns -= 1
            elif rows > 1:
                rows -= 1
            else:
                break
    return columns, rows


def validate_grid(columns: int, rows: int, mode: str) -> None:
    if not (1 <= columns <= MAX_DIMENSION and 1 <= rows <= MAX_DIMENSION):
        raise ValueError(f"grid {columns}x{rows} exceeds dimension limits")
    raw_size = (24 if mode in ("2x4", "braille") else 8) * columns * rows
    if raw_size > MAX_RAW_BYTES:
        raise ValueError(f"grid payload exceeds {MAX_RAW_BYTES} bytes")


def encode_bg_scale(bg_tint: float) -> int:
    clamped = min(max(bg_tint, 0.0), 0.25)
    return int(round(clamped * 256.0))


def encode_dot_radius_pct(dot_radius: float) -> int:
    clamped = min(max(dot_radius, 0.20), 0.50)
    return int(round(clamped * 100.0))


def encode_hdr_peak(peak: float | None) -> int:
    if peak is None:
        return 0
    return int(round(min(max(peak, 1.2), 8.0) * 10.0))


def base_gamma(capabilities: Capabilities, round_dots: bool = True) -> float:
    if round_dots and capabilities.effects and capabilities.round_dots:
        return ROUND_GAMMA
    return SQUIRCLE_GAMMA if capabilities.effects else CIRCLE_GAMMA


def _bayer(order: int) -> np.ndarray:
    matrix = np.zeros((1, 1), dtype=np.float32)
    for _ in range(order):
        matrix = np.block(
            [[4 * matrix, 4 * matrix + 2], [4 * matrix + 3, 4 * matrix + 1]]
        )
    return (matrix + 0.5) / matrix.size


_BAYER = (
    np.stack([_bayer(3), _bayer(3)[::-1], _bayer(3)[:, ::-1]], axis=-1)
    if np is not None
    else None
)
_dither_cache: dict[tuple[int, int], Any] = {}


def dither(values: np.ndarray) -> np.ndarray:
    height, width = values.shape[:2]
    pattern = _dither_cache.get((height, width))
    if pattern is None:
        _dither_cache.clear()
        pattern = np.tile(_BAYER, (height // 8 + 1, width // 8 + 1, 1))[
            :height, :width
        ].astype(np.float32)
        _dither_cache[height, width] = pattern
    return np.clip(np.floor(values + pattern), 0, 255).astype(np.uint8)


def _pair(combine, values: np.ndarray) -> np.ndarray:
    rows = combine(values[0::2], values[1::2])
    return combine(rows[:, 0::2], rows[:, 1::2])


class FlatMerger:

    ENTER = 7.0
    LEAVE = 11.0

    def __init__(self):
        self.merged: dict[int, np.ndarray] = {}

    def apply(self, values: np.ndarray, output: np.ndarray) -> None:
        high = low = mean = values
        for size in (2, 4):
            rows, columns = high.shape[0] // 2 * 2, high.shape[1] // 2 * 2
            if not rows or not columns:
                return
            high = _pair(np.maximum, high[:rows, :columns])
            low = _pair(np.minimum, low[:rows, :columns])
            mean = _pair(np.add, mean[:rows, :columns]) * 0.25
            spread = (high - low).max(axis=-1)
            before = self.merged.get(size)
            limit = self.ENTER
            if before is not None and before.shape == spread.shape:
                limit = np.where(before, self.LEAVE, self.ENTER)
            flat = self.merged[size] = spread <= limit
            block_rows, block_columns = np.nonzero(flat)
            colors = np.rint(mean[block_rows, block_columns]).astype(np.uint8)
            for y in range(size):
                for x in range(size):
                    output[block_rows * size + y, block_columns * size + x] = colors


class ToneMapper:

    SETTLE_SECONDS = 0.7
    CUT_DISTANCE = 0.6

    def __init__(
        self,
        width: int,
        height: int,
        gamma: float,
        fps: float,
        adaptive: bool,
        merge: bool = False,
        white_level: float = SWSCALE_WHITE,
    ):
        self.shape = (height, width, 3)
        self.gamma = gamma
        self.adaptive = adaptive
        self.white_level = float(white_level)
        self.follow = 1.0 - math.exp(-1.0 / (fps * self.SETTLE_SECONDS))
        self.curve: np.ndarray | None = None
        self.histogram: np.ndarray | None = None
        self.merger = FlatMerger() if merge else None

    def _measure(self, rgb: np.ndarray) -> np.ndarray:
        luma = rgb @ LUMA_WEIGHTS
        histogram = np.bincount(
            np.minimum(luma * 64, 63).astype(np.intp).ravel(), minlength=64
        ) / luma.size
        low, high = np.percentile(luma, (0.5, 99.7))
        black = 0.7 * min(low, 0.05)
        gain = max(
            1.0 / (1.0 - black), min(1.35, 0.97 / max(high - black, 1e-3))
        )
        middle = float(np.clip((luma.mean() - black) * gain, 0.0, 1.0))
        dark = float(np.clip((0.32 - middle) / 0.24, 0.0, 1.0))
        bright = float(np.clip((middle - 0.55) / 0.25, 0.0, 1.0))
        target = np.array(
            [black, gain, self.gamma * (1.0 - 0.18 * dark + 0.10 * bright)]
        )
        cut = (
            self.histogram is None
            or np.abs(histogram - self.histogram).sum() > self.CUT_DISTANCE
        )
        self.histogram = histogram
        if cut or self.curve is None:
            self.curve = target
        else:
            self.curve = self.curve + (target - self.curve) * self.follow
        return self.curve

    def map(self, raw: bytes) -> bytes:
        rgb = np.frombuffer(raw, dtype="<u2").reshape(self.shape).astype(np.float32)
        rgb = np.minimum(rgb / self.white_level, 1.0)
        black, gain, gamma = (
            self._measure(rgb) if self.adaptive else (0.0, 1.0, self.gamma)
        )
        if (black, gain, gamma) != (0.0, 1.0, 1.0):
            peak = np.maximum(rgb.max(axis=-1), 1e-6)
            toned = np.minimum(np.maximum(peak - black, 0.0) * gain, 1.0) ** gamma
            rgb *= (toned / peak)[..., None]
        rgb *= 255.0
        output = dither(rgb)
        if self.merger is not None:
            self.merger.apply(rgb, output)
        return output.tobytes()


class TonedSource:
    def __init__(self, source, tone: ToneMapper):
        self.source = source
        self.tone = tone

    def read_frame(self) -> bytes | None:
        raw = self.source.read_frame()
        return None if raw is None else self.tone.map(raw)

    def close(self) -> None:
        self.source.close()


def build_gamma_mult_lut(gamma: float):
    if abs(gamma - 1.0) <= 1e-4:
        return None
    values = [0] * 256
    for m in range(1, 256):
        m_out = 255.0 * ((m / 255.0) ** gamma)
        values[m] = int(round((m_out / m) * 4096.0))
    if np is not None:
        return np.array(values, dtype=np.int32)
    return tuple(values)


def apply_gamma_lut(raw: bytes, mult_lut) -> bytes:
    if mult_lut is None or not raw:
        return raw
    if len(raw) % 3:
        raise ValueError("RGB frame is truncated")
    if np is not None:
        rgb = np.frombuffer(raw, dtype=np.uint8).reshape(-1, 3)
        max_channel = rgb.max(axis=1)
        lifted = np.clip(
            (rgb.astype(np.int32) * mult_lut[max_channel][:, None] + 2048) >> 12,
            0,
            255,
        ).astype(np.uint8)
        return lifted.tobytes()
    out = bytearray(len(raw))
    mv = memoryview(raw)
    for i in range(0, len(raw), 3):
        r, g, b = mv[i], mv[i + 1], mv[i + 2]
        m = r if r >= g and r >= b else (g if g >= b else b)
        k = mult_lut[m]
        nr = (r * k + 2048) >> 12
        ng = (g * k + 2048) >> 12
        nb = (b * k + 2048) >> 12
        out[i] = 255 if nr > 255 else (0 if nr < 0 else nr)
        out[i + 1] = 255 if ng > 255 else (0 if ng < 0 else ng)
        out[i + 2] = 255 if nb > 255 else (0 if nb < 0 else nb)
    return bytes(out)


def pack_symbols(raw: bytes, mode: str) -> bytes:
    if mode not in ("heart", "star"):
        raise ValueError("symbol mode must be heart or star")
    if len(raw) % 3:
        raise ValueError("RGB frame is truncated")
    rgb = np.frombuffer(raw, dtype=np.uint8).reshape(-1, 3)
    values = rgb.astype(np.float32)
    luminance = (
        values[:, 0] * np.float32(0.299)
        + values[:, 1] * np.float32(0.587)
        + values[:, 2] * np.float32(0.114)
    )
    if mode == "heart":
        symbols = np.full(luminance.shape, 5, dtype=np.uint8)
        symbols[luminance < 217.0] = 4
        symbols[luminance < 75.0] = 3
        symbols[luminance < 42.0] = 2
        symbols[luminance < 17.0] = 1
        symbols[luminance < 10.0] = 0
    else:
        symbols = np.full(luminance.shape, 7, dtype=np.uint8)
        symbols[luminance < 224.0] = 6
        symbols[luminance < 128.0] = 2
        symbols[luminance < 48.0] = 1
        symbols[luminance < 10.0] = 0
    output = np.empty((len(rgb), 4), dtype=np.uint8)
    output[:, 0] = symbols
    output[:, 1:] = rgb
    return output.tobytes()


def pack_frozen_cells(
    payload: bytes,
    columns: int,
    rows: int,
    layout: str,
) -> np.ndarray:
    buf = np.frombuffer(payload, dtype=np.uint8)
    if layout == "2x4":
        expected = 24 * rows * columns
        if len(buf) != expected:
            raise ValueError(f"2x4 payload size {len(buf)} does not match {expected}")
        return np.ascontiguousarray(
            buf.reshape(rows, 4, columns, 2, 3).transpose(0, 2, 1, 3, 4)
        ).reshape(rows, columns, 24)
    if layout == "1x2":
        expected = 8 * rows * columns
        if len(buf) != expected:
            raise ValueError(f"1x2 payload size {len(buf)} does not match {expected}")
        return np.ascontiguousarray(
            buf.reshape(rows, 2, columns, 4).transpose(0, 2, 1, 3)
        ).reshape(rows, columns, 8)
    if layout == "1x2_rgb":
        expected = 6 * rows * columns
        if len(buf) != expected:
            raise ValueError(f"1x2_rgb payload size {len(buf)} does not match {expected}")
        return np.ascontiguousarray(
            buf.reshape(rows, 2, columns, 3).transpose(0, 2, 1, 3)
        ).reshape(rows, columns, 6)
    raise ValueError(f"unsupported frozen cell layout: {layout}")


def crop_frozen_cells(
    frozen_cells: np.ndarray,
    r0: int,
    c0: int,
    view_rows: int,
    view_cols: int,
    layout: str,
) -> bytes:
    sub = frozen_cells[r0 : r0 + view_rows, c0 : c0 + view_cols]
    if layout == "2x4":
        return (
            sub.reshape(view_rows, view_cols, 4, 2, 3)
            .transpose(0, 2, 1, 3, 4)
            .tobytes()
        )
    if layout == "1x2":
        return (
            sub.reshape(view_rows, view_cols, 2, 4)
            .transpose(0, 2, 1, 3)
            .tobytes()
        )
    if layout == "1x2_rgb":
        return (
            sub.reshape(view_rows, view_cols, 2, 3)
            .transpose(0, 2, 1, 3)
            .tobytes()
        )
    raise ValueError(f"unsupported frozen cell layout: {layout}")


def encode_luma_frame(
    raw: bytes,
    columns: int,
    rows: int,
    mode: str,
    first: bool,
    use_zlib: bool,
    block_id: int = 1,
    no_cursor_move: bool = False,
    bg_scale: int = 0,
    dot_radius_pct: int = 0,
    hdr_peak: int = 0,
    effects: int = 0,
    action: str | None = None,
) -> bytes:
    validate_grid(columns, rows, mode)
    is_2x4 = mode in ("2x4", "braille")
    layout = "2x4" if is_2x4 else "1x2"
    expected = (24 if is_2x4 else 8) * columns * rows
    if len(raw) != expected:
        raise ValueError(f"payload size {len(raw)} does not match {expected}")
    compressed = zlib.compress(raw, level=1) if use_zlib else raw
    fallback = use_zlib and len(compressed) > len(raw) * ZLIB_WORTH_RATIO
    if fallback:
        compressed, use_zlib = raw, False
    if action is None:
        action = "t" if first else "f"
    allow_style = first and action != "p"
    chunks = []
    sequence = 0
    for offset in range(0, len(compressed), APC_CHUNK_BYTES):
        end = min(offset + APC_CHUNK_BYTES, len(compressed))
        more = 1 if end < len(compressed) else 0
        encoded = base64.b64encode(compressed[offset:end])
        if sequence == 0:
            compression = ",z=1" if use_zlib else (",z=0" if fallback else "")
            cursor_mode = ",C=1" if (allow_style and no_cursor_move) else ""
            bg_field = (
                f",b={min(64, bg_scale)}" if (allow_style and bg_scale > 0) else ""
            )
            dot_field = (
                f",d={min(50, max(20, dot_radius_pct))}"
                if (allow_style and mode == "2x4" and dot_radius_pct > 0)
                else ""
            )
            hdr_field = f",h={hdr_peak}" if (allow_style and hdr_peak > 0) else ""
            effects_field = (
                f",e={effects}" if (allow_style and effects > 0) else ""
            )
            header = (
                f"\x1b_Lv=1,a={action},i={block_id},c={columns},r={rows},"
                f"l={layout},n=0,t={len(raw)}{compression}{cursor_mode}"
                f"{bg_field}{dot_field}{hdr_field}{effects_field},m={more};"
            ).encode("ascii")
        else:
            header = (
                f"\x1b_Lv=1,a={action},i={block_id},n={sequence},m={more};"
            ).encode("ascii")
        chunks.append(header + encoded + b"\x1b\\")
        sequence += 1
    return b"".join(chunks)


class NativeEncoder:
    def __init__(
        self,
        columns: int,
        rows: int,
        mode: str,
        use_zlib: bool,
        terminal_columns: int = 0,
        terminal_rows: int = 0,
        alt_screen: bool = False,
        no_cursor_move: bool = False,
        gamma: float = 1.0,
        bg_scale: int = 0,
        dot_radius_pct: int = 0,
        hdr_peak: int = 0,
        effects: int = 0,
    ):
        self.columns = columns
        self.rows = rows
        self.mode = mode
        self.use_zlib = use_zlib
        self.terminal_columns = terminal_columns
        self.terminal_rows = terminal_rows
        self.alt_screen = alt_screen
        self.no_cursor_move = no_cursor_move
        self.gamma = gamma
        self.gamma_lut = build_gamma_mult_lut(gamma)
        self.bg_scale = bg_scale
        self.dot_radius_pct = dot_radius_pct
        self.hdr_peak = hdr_peak
        self.effects = effects
        self.decoded_size = (24 if mode == "2x4" else 6) * columns * rows

    def _first_prefix(self) -> bytes:
        if self.alt_screen:
            left_col = max(0, (self.terminal_columns - self.columns) // 2) + 1
            top_row = max(0, (self.terminal_rows - self.rows) // 2) + 1
            return STAGE_CLEAR + f"\x1b[{top_row};{left_col}H".encode("ascii")
        if self.terminal_columns > 0:
            left_pad = max(0, (self.terminal_columns - self.columns) // 2)
            curtain_row = (
                b"\x1b[48;2;0;0;0m"
                + b" " * self.terminal_columns
                + b"\x1b[0m\r\n"
            )
            return (
                b"\r"
                + curtain_row * self.rows
                + f"\x1b[{self.rows}A\x1b[{left_pad + 1}G".encode("ascii")
            )
        return b""

    def encode_payload(self, payload: bytes, first: bool) -> bytes:
        prefix = self._first_prefix() if first else b""
        frame = encode_luma_frame(
            payload,
            self.columns,
            self.rows,
            self.mode,
            first,
            self.use_zlib,
            no_cursor_move=bool(self.alt_screen and self.no_cursor_move),
            bg_scale=self.bg_scale,
            dot_radius_pct=self.dot_radius_pct,
            hdr_peak=self.hdr_peak,
            effects=self.effects,
        )
        return prefix + frame

    def encode(self, raw: bytes, first: bool) -> bytes:
        if len(raw) != self.decoded_size:
            raise ValueError("decoded RGB frame has an unexpected size")
        lifted = apply_gamma_lut(raw, self.gamma_lut)
        payload = lifted if self.mode == "2x4" else pack_symbols(lifted, self.mode)
        return self.encode_payload(payload, first)


class AnsiEncoder:
    def __init__(
        self,
        columns: int,
        rows: int,
        mode: str,
        terminal_columns: int = 0,
        terminal_rows: int = 0,
        alt_screen: bool = False,
        gamma: float = 1.0,
    ):
        self.columns = columns
        self.rows = rows
        self.mode = mode
        self.terminal_columns = terminal_columns
        self.terminal_rows = terminal_rows
        self.alt_screen = alt_screen
        self.gamma = gamma
        self.gamma_lut = build_gamma_mult_lut(gamma)
        self.decoded_size = (24 if mode == "2x4" else 6) * columns * rows

    def colors(self, raw: bytes):
        if len(raw) != self.decoded_size:
            raise ValueError("decoded RGB frame has an unexpected size")
        if np is not None:
            pixels = np.frombuffer(raw, dtype=np.uint8)
            if self.mode == "2x4":
                cells = pixels.reshape(self.rows, 4, self.columns, 2, 3)
                return np.rint(cells.mean(axis=(1, 3))).astype(np.uint8)
            cells = pixels.reshape(self.rows, 2, self.columns, 3)
            return np.rint(cells.mean(axis=1)).astype(np.uint8)
        mv = memoryview(raw)
        out_rows = []
        if self.mode == "2x4":
            stride = self.columns * 2 * 3
            for r in range(self.rows):
                row_colors = []
                base_y = r * 4
                for c in range(self.columns):
                    sr = sg = sb = 0
                    cx = c * 6
                    for dy in range(4):
                        off = (base_y + dy) * stride + cx
                        sr += mv[off] + mv[off + 3]
                        sg += mv[off + 1] + mv[off + 4]
                        sb += mv[off + 2] + mv[off + 5]
                    row_colors.append(((sr + 4) >> 3, (sg + 4) >> 3, (sb + 4) >> 3))
                out_rows.append(row_colors)
            return out_rows
        stride = self.columns * 3
        for r in range(self.rows):
            row_colors = []
            off0 = (r * 2) * stride
            off1 = off0 + stride
            for c in range(self.columns):
                o0 = off0 + c * 3
                o1 = off1 + c * 3
                row_colors.append(
                    (
                        (mv[o0] + mv[o1] + 1) >> 1,
                        (mv[o0 + 1] + mv[o1 + 1] + 1) >> 1,
                        (mv[o0 + 2] + mv[o1 + 2] + 1) >> 1,
                    )
                )
            out_rows.append(row_colors)
        return out_rows

    def encode_payload(self, payload: bytes, first: bool) -> bytes:
        return self._encode_lifted(payload, first)

    def encode(self, raw: bytes, first: bool) -> bytes:
        if len(raw) != self.decoded_size:
            raise ValueError("decoded RGB frame has an unexpected size")
        lifted = apply_gamma_lut(raw, self.gamma_lut)
        return self._encode_lifted(lifted, first)

    def _encode_lifted(self, raw: bytes, first: bool) -> bytes:
        colors = self.colors(raw)
        use_curtains = self.terminal_columns > 0
        left_pad = (
            max(0, (self.terminal_columns - self.columns) // 2)
            if use_curtains
            else 0
        )
        right_pad = (
            max(0, self.terminal_columns - self.columns - left_pad)
            if use_curtains
            else 0
        )
        lines = []
        for row in colors:
            parts = []
            if use_curtains:
                parts.append("\x1b[48;2;0;0;0m")
                if left_pad:
                    parts.append(" " * left_pad)
            previous = None
            for value in row:
                color = tuple(int(component) for component in value)
                if color != previous:
                    parts.append("\x1b[38;2;%d;%d;%dm" % color)
                    previous = color
                parts.append("⣿")
            if use_curtains:
                if right_pad:
                    parts.append(" " * right_pad)
                parts.append("\x1b[0m")
            else:
                parts.append("\x1b[39m")
            lines.append("".join(parts))
        if self.alt_screen:
            top_row = max(0, (self.terminal_rows - self.rows) // 2) + 1
            prefix = (
                "\x1b[48;2;0;0;0m\x1b[2J" if first else ""
            ) + f"\x1b[{top_row};1H"
            return (prefix + "\r\n".join(lines)).encode("utf-8")
        prefix = "\r" if first else f"\x1b[{self.rows}A\r"
        return (prefix + "\n".join(lines) + "\n").encode("utf-8")


class BrailleEncoder:

    def __init__(
        self,
        columns: int,
        rows: int,
        use_zlib: bool,
        *,
        ink: bool = True,
        terminal_columns: int = 0,
        terminal_rows: int = 0,
        alt_screen: bool = False,
        gamma: float = 1.0,
    ):
        validate_grid(columns, rows, "braille")
        self.columns = columns
        self.rows = rows
        self.mode = "braille"
        self.use_zlib = use_zlib
        self.ink = ink
        self.terminal_columns = terminal_columns
        self.terminal_rows = terminal_rows
        self.alt_screen = alt_screen
        self.gamma = gamma
        self.gamma_lut = build_gamma_mult_lut(gamma)
        self.decoded_size = 24 * columns * rows
        self.masks = np.zeros((rows, columns), dtype=np.uint8)
        self._has_state = False

    def encode_payload(self, payload: bytes, first: bool) -> bytes:
        return self._encode_lifted(payload, first)

    def encode(self, raw: bytes, first: bool) -> bytes:
        if len(raw) != self.decoded_size:
            raise ValueError("decoded RGB frame has an unexpected size")
        lifted = apply_gamma_lut(raw, self.gamma_lut)
        return self._encode_lifted(lifted, first)

    def _encode_lifted(self, raw: bytes, first: bool) -> bytes:
        if len(raw) != self.decoded_size:
            raise ValueError("decoded RGB frame has an unexpected size")
        cols, rows = self.columns, self.rows
        reset = first or not self._has_state
        if reset:
            self.masks.fill(0)
            self._has_state = True

        pixels = np.frombuffer(raw, dtype=np.uint8).reshape(rows, 4, cols, 2, 3)
        dots = pixels.transpose(0, 2, 1, 3, 4).reshape(rows, cols, 8, 3)
        light = (
            77 * dots[..., 0].astype(np.int32)
            + 150 * dots[..., 1].astype(np.int32)
            + 29 * dots[..., 2].astype(np.int32)
        )
        prev_lit = (self.masks[..., None] & _BRAILLE_BITS_ARR) != 0
        thresh = np.where(prev_lit, BRAILLE_OFF, BRAILLE_ON)
        lit = light >= thresh
        new_masks = (lit * _BRAILLE_BITS_ARR).sum(axis=-1, dtype=np.uint8)

        if not self.ink:
            self.masks[:, :] = new_masks
            return self._encode_ansi(dots, lit, new_masks, first)
        return self._encode_ink(dots, lit, new_masks, first, reset)

    def _encode_ansi(
        self,
        dots: np.ndarray,
        lit: np.ndarray,
        masks: np.ndarray,
        first: bool,
    ) -> bytes:
        cols, rows = self.columns, self.rows
        term_cols = self.terminal_columns
        term_rows = self.terminal_rows
        curtains = term_cols > 0
        left_pad = (term_cols - cols) // 2 if term_cols > cols else 0
        right_pad = term_cols - cols - left_pad if term_cols > cols + left_pad else 0

        cnt = lit.sum(axis=-1, dtype=np.int32)
        sums = (dots.astype(np.int32) * lit[..., None]).sum(axis=-2)
        safe_cnt = np.maximum(cnt, 1)[..., None]
        avgs = (sums + (cnt // 2)[..., None]) // safe_cnt
        avg_list = avgs.tolist()
        mask_list = masks.tolist()

        out = bytearray()
        if self.alt_screen:
            if first:
                out.extend(b"\x1b[48;2;0;0;0m\x1b[2J")
            top = ((term_rows - rows) // 2 if term_rows > rows else 0) + 1
            out.extend(f"\x1b[{top};1H".encode("ascii"))
        elif first:
            out.append(0x0D)
        else:
            out.extend(f"\x1b[{rows}A\r".encode("ascii"))

        left_spaces = b"\x1b[48;2;0;0;0m" + (b" " * left_pad) if curtains else b""
        right_tail = (b" " * right_pad) + b"\x1b[0m" if curtains else b"\x1b[39m"

        for r in range(rows):
            if curtains:
                out.extend(left_spaces)
            previous = -1
            row_masks = mask_list[r]
            row_avgs = avg_list[r]
            for c in range(cols):
                m = row_masks[c]
                if m:
                    rr, gg, bb = row_avgs[c]
                    key = (rr << 16) | (gg << 8) | bb
                    if key != previous:
                        out.extend(f"\x1b[38;2;{rr};{gg};{bb}m".encode("ascii"))
                        previous = key
                out.extend(_BRAILLE_UTF8[m])
            out.extend(right_tail)
            if self.alt_screen:
                if r + 1 < rows:
                    out.extend(b"\r\n")
            else:
                out.append(0x0A)
        return bytes(out)

    def _encode_ink(
        self,
        dots: np.ndarray,
        lit: np.ndarray,
        new_masks: np.ndarray,
        first: bool,
        reset: bool,
    ) -> bytes:
        cols, rows = self.columns, self.rows
        term_cols = self.terminal_columns
        term_rows = self.terminal_rows
        top = ((term_rows - rows) // 2 if term_rows > rows else 0) + 1
        left = ((term_cols - cols) // 2 if term_cols > cols else 0) + 1
        cur_row = rows

        def goto(row: int, col: int) -> bytes:
            nonlocal cur_row
            if self.alt_screen:
                return f"\x1b[{top + row};{left + col}H".encode("ascii")
            parts = bytearray(b"\x1b[")
            if row != cur_row:
                parts.extend(str(abs(row - cur_row)).encode("ascii"))
                parts.append(ord("B") if row > cur_row else ord("A"))
                parts.extend(b"\x1b[")
                cur_row = row
            parts.extend(f"{left + col}G".encode("ascii"))
            return bytes(parts)

        paint = np.where(lit[..., None], dots, np.uint8(0))
        ink_bytes = (
            paint.reshape(rows, cols, 4, 2, 3).transpose(0, 2, 1, 3, 4).tobytes()
        )

        out = bytearray()
        if first:
            if self.alt_screen:
                out.extend(b"\x1b[48;2;0;0;0m\x1b[2J")
            else:
                out.append(0x0D)
                curtain = b"\x1b[48;2;0;0;0m" + (b" " * term_cols) + b"\x1b[0m\r\n"
                out.extend(curtain * rows)

        old_list = self.masks.tolist()
        new_list = new_masks.tolist()
        printing = False

        for r in range(rows):
            old_row = old_list[r]
            new_row = new_list[r]
            next_col = 0
            open_run = False
            for c in range(cols):
                m = new_row[c]
                if m == old_row[c] and not reset:
                    continue
                old_row[c] = m
                if not printing:
                    printing = True
                    out.extend(b"\x1b[?2026h\x1b[48;2;0;0;0m")
                if open_run and (c - next_col) < 8:
                    while next_col < c:
                        out.extend(_BRAILLE_UTF8[old_row[next_col]])
                        next_col += 1
                else:
                    out.extend(goto(r, c))
                    open_run = True
                out.extend(_BRAILLE_UTF8[m])
                next_col = c + 1

        self.masks[:, :] = new_masks
        if printing:
            out.extend(b"\x1b[49m")
        out.extend(goto(0, 0))
        out.extend(
            encode_luma_frame(
                ink_bytes,
                cols,
                rows,
                "2x4",
                False,
                self.use_zlib,
                block_id=1,
                action="p",
            )
        )
        if printing:
            out.extend(b"\x1b[?2026l")
        if not self.alt_screen:
            out.extend(f"\x1b[{rows}B\r".encode("ascii"))
        return bytes(out)


_FONT_3X5: dict[str, int] = {
    "0": 0b111_101_101_101_111,
    "1": 0b010_110_010_010_111,
    "2": 0b111_001_111_100_111,
    "3": 0b111_001_111_001_111,
    "4": 0b101_101_111_001_001,
    "5": 0b111_100_111_001_111,
    "6": 0b111_100_111_101_111,
    "7": 0b111_001_001_010_010,
    "8": 0b111_101_111_101_111,
    "9": 0b111_101_111_001_111,
    ":": 0b000_010_000_010_000,
    "/": 0b001_001_010_100_100,
    "%": 0b101_001_010_100_101,
    "-": 0b000_000_111_000_000,
    "+": 0b000_010_111_010_000,
    ">": 0b100_110_111_110_100,
    "<": 0b001_011_111_011_001,
    "|": 0b101_101_101_101_101,
    "V": 0b101_101_101_101_010,
    "O": 0b111_101_101_101_111,
    "L": 0b100_100_100_100_111,
    "M": 0b101_111_111_101_101,
    "U": 0b101_101_101_101_111,
    "T": 0b111_010_010_010_010,
    "E": 0b111_100_110_100_111,
    "X": 0b101_101_010_101_101,
    " ": 0,
}


class HudState:
    def __init__(
        self,
        hold_seconds: float = HUD_HOLD_SECONDS,
        fade_seconds: float = HUD_FADE_SECONDS,
    ):
        self.hold_seconds = hold_seconds
        self.fade_seconds = fade_seconds
        self.active_until: float = -1e18
        self.kind: str = "info"

    def trigger(self, now: float, kind: str = "info") -> None:
        self.active_until = now + self.hold_seconds
        self.kind = kind

    def alpha(self, now: float) -> float:
        remaining = self.active_until - now
        if remaining <= 0.0:
            return 0.0
        if self.fade_seconds <= 0.0 or remaining >= self.fade_seconds:
            return 1.0
        return remaining / self.fade_seconds


def _format_mmss(seconds: float) -> str:
    total = max(0, int(seconds + 0.001))
    mins = min(999, total // 60)
    secs = total % 60
    return f"{mins:02d}:{secs:02d}"


def _blend_rect(
    img: np.ndarray,
    x0: int,
    y0: int,
    x1: int,
    y1: int,
    color: tuple[int, int, int],
    alpha: float,
) -> None:
    h, w = img.shape[:2]
    x0 = max(0, min(w, x0))
    x1 = max(0, min(w, x1))
    y0 = max(0, min(h, y0))
    y1 = max(0, min(h, y1))
    if x0 >= x1 or y0 >= y1 or alpha <= 0.0:
        return
    a = min(1.0, max(0.0, alpha))
    region = img[y0:y1, x0:x1].astype(np.float32)
    dst = region * (1.0 - a) + np.array(color, dtype=np.float32) * a
    img[y0:y1, x0:x1] = np.clip(np.rint(dst), 0, 255).astype(np.uint8)


def _draw_text_3x5(
    img: np.ndarray,
    x: int,
    y: int,
    text: str,
    color: tuple[int, int, int],
    alpha: float,
    max_x: int,
) -> None:
    h, w = img.shape[:2]
    limit_x = min(w, max_x)
    a = min(1.0, max(0.0, alpha))
    inv_a = 1.0 - a
    cr, cg, cb = color
    cursor = x
    for ch in text:
        if cursor + 3 > limit_x:
            break
        bits = _FONT_3X5.get(ch.upper(), 0)
        if bits:
            for gy in range(5):
                py = y + gy
                if py < 0 or py >= h:
                    continue
                row_bits = (bits >> ((4 - gy) * 3)) & 7
                for gx in range(3):
                    if row_bits & (4 >> gx):
                        px = cursor + gx
                        if 0 <= px < limit_x:
                            cur = img[py, px]
                            img[py, px, 0] = int(cur[0] * inv_a + cr * a + 0.5)
                            img[py, px, 1] = int(cur[1] * inv_a + cg * a + 0.5)
                            img[py, px, 2] = int(cur[2] * inv_a + cb * a + 0.5)
        cursor += 4


def render_hud_rgb(
    raw: bytes,
    width: int,
    height: int,
    *,
    alpha: float,
    pts: float,
    duration: float | None,
    paused: bool,
    kind: str = "info",
    volume: int = 100,
    muted: bool = False,
    has_audio: bool = False,
) -> bytes:
    if alpha <= 0.0 or width < 48 or height < 24:
        return raw
    if len(raw) != width * height * 3:
        return raw
    img = np.frombuffer(raw, dtype=np.uint8).reshape(height, width, 3).copy()

    pad_x = max(2, width // 24)
    pad_y = max(1, height // 24)
    hud_h = 13 if height >= 40 else 11
    y1 = height - pad_y
    y0 = max(0, y1 - hud_h)
    x0 = pad_x
    x1 = width - pad_x
    if x1 - x0 < 36 or y1 - y0 < 10:
        return raw

    _blend_rect(img, x0, y0, x1, y1, (10, 12, 18), 0.74 * alpha)
    _blend_rect(img, x0, y0, x1, y0 + 1, (65, 78, 102), 0.65 * alpha)

    inner_x0 = x0 + 2
    inner_x1 = x1 - 2
    text_y = y0 + 2
    bar_h = 2
    bar_y = y1 - 3 if (y1 - y0) >= 12 else y1 - 2

    is_vol_mode = kind in ("vol", "mute")
    time_text = (
        f"{_format_mmss(pts)}/{_format_mmss(duration)}"
        if (duration is not None and duration > 0.0)
        else _format_mmss(pts)
    )
    vol_text = "MUTE" if muted else f"VOL {volume}%"
    status_icon = "X" if (is_vol_mode and muted) else (
        "V" if is_vol_mode else ("|" if paused else ">")
    )

    if is_vol_mode:
        left_label = f"{status_icon} {vol_text}"
        right_label = time_text if (inner_x1 - inner_x0) >= 92 else ""
    else:
        left_label = f"{status_icon} {time_text}"
        right_label = (
            ("MUTE" if muted else f"V{volume}%")
            if (has_audio and (inner_x1 - inner_x0) >= 88)
            else ""
        )

    text_color = (242, 246, 255)
    _draw_text_3x5(img, inner_x0, text_y, left_label, text_color, alpha, inner_x1)
    if right_label:
        rw = len(right_label) * 4 - 1
        rx = inner_x1 - rw
        if rx > inner_x0 + len(left_label) * 4 + 2:
            rcolor = (255, 110, 110) if muted else (175, 225, 200)
            _draw_text_3x5(img, rx, text_y, right_label, rcolor, alpha, inner_x1)

    bar_w = inner_x1 - inner_x0
    if bar_w >= 8:
        _blend_rect(img, inner_x0, bar_y, inner_x1, bar_y + bar_h, (54, 62, 78), 0.85 * alpha)
        if is_vol_mode:
            frac = 0.0 if muted else min(max(volume / 100.0, 0.0), 1.0)
            fill_color = (255, 95, 95) if muted else (90, 235, 150)
        elif duration is not None and duration > 0.0:
            frac = min(max(pts / duration, 0.0), 1.0)
            fill_color = (255, 195, 70) if paused else (80, 212, 255)
        else:
            frac = 0.0
            fill_color = (80, 212, 255)
        fill_w = int(round(bar_w * frac))
        if fill_w > 0:
            _blend_rect(
                img, inner_x0, bar_y, inner_x0 + fill_w, bar_y + bar_h, fill_color, 0.95 * alpha
            )
        if is_vol_mode or (duration is not None and duration > 0.0):
            kx = min(max(inner_x0, inner_x0 + fill_w - 1), inner_x1 - 2)
            _blend_rect(img, kx, bar_y - 1, kx + 2, bar_y + bar_h + 1, (255, 255, 255), alpha)

    return img.tobytes()


def audio_open_seq(
    stream_id: int = 1,
    sample_rate: int = AUDIO_SAMPLE_RATE,
    channels: int = AUDIO_CHANNELS,
    volume: int = 100,
) -> bytes:
    vol = min(max(int(volume), 0), 100)
    return (
        f"\x1b_Lv=1,a=a,o=open,i={stream_id},r={sample_rate},"
        f"c={channels},f=s16le,v={vol}\x1b\\"
    ).encode("ascii")


def audio_data_seq(
    pcm: bytes,
    stream_id: int = 1,
    compress: bool = False,
) -> bytes:
    if not pcm:
        return b""
    payload = pcm
    use_z = False
    if compress:
        comp = zlib.compress(pcm, level=1)
        if len(comp) <= len(pcm) * ZLIB_WORTH_RATIO:
            payload = comp
            use_z = True
    z_field = ",z=1" if use_z else ""
    encoded = base64.b64encode(payload)
    return (
        f"\x1b_Lv=1,a=a,o=data,i={stream_id}{z_field};".encode("ascii")
        + encoded
        + b"\x1b\\"
    )


def audio_ctrl_seq(
    op: str,
    stream_id: int = 1,
    volume: int | None = None,
) -> bytes:
    if op == "vol":
        vol = min(max(int(0 if volume is None else volume), 0), 100)
        return f"\x1b_Lv=1,a=a,o=vol,i={stream_id},v={vol}\x1b\\".encode("ascii")
    return f"\x1b_Lv=1,a=a,o={op},i={stream_id}\x1b\\".encode("ascii")


def build_audio_ffmpeg_command(
    path: str,
    start: float = 0.0,
    duration: float | None = None,
    sample_rate: int = AUDIO_SAMPLE_RATE,
    channels: int = AUDIO_CHANNELS,
) -> list[str]:
    command = ["/usr/bin/ffmpeg", "-nostdin", "-v", "error"]
    if start > 0:
        command += ["-ss", number(start)]
    command += ["-i", path]
    if duration is not None:
        command += ["-t", number(duration)]
    command += [
        "-map",
        "0:a:0",
        "-vn",
        "-sn",
        "-dn",
        "-f",
        "s16le",
        "-ac",
        str(channels),
        "-ar",
        str(sample_rate),
        "pipe:1",
    ]
    return command


class AudioPlayer:

    def __init__(
        self,
        terminal,
        path: str,
        *,
        volume: int = 100,
        stream_id: int = 1,
        sample_rate: int = AUDIO_SAMPLE_RATE,
        channels: int = AUDIO_CHANNELS,
        chunk_bytes: int = AUDIO_CHUNK_BYTES,
        lead_seconds: float = AUDIO_LEAD_SECONDS,
        process_factory: Callable[[list[str]], Any] | None = None,
    ):
        self.terminal = terminal
        self.path = path
        self.volume = min(max(int(volume), 0), 100)
        self.muted = False
        self.stream_id = stream_id
        self.sample_rate = sample_rate
        self.channels = channels
        self.frame_align = channels * 2
        self.bytes_per_sec = sample_rate * self.frame_align
        self.chunk_bytes = max(self.frame_align, (chunk_bytes // self.frame_align) * self.frame_align)
        self.lead_seconds = lead_seconds
        self.process_factory = process_factory

        self.opened = False
        self.closed = False
        self.paused = False
        self.eof = False
        self.process = None
        self._fd: int | None = None
        self._buf = bytearray()
        self.bytes_sent = 0

    def effective_volume(self) -> int:
        return 0 if self.muted else self.volume

    def _spawn(self, start_pts: float, duration: float | None) -> None:
        self._stop_process()
        cmd = build_audio_ffmpeg_command(
            self.path, start_pts, duration, self.sample_rate, self.channels
        )
        if self.process_factory is not None:
            proc = self.process_factory(cmd)
        else:
            proc = subprocess.Popen(
                cmd,
                stdin=subprocess.DEVNULL,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
            )
        self.process = proc
        self.eof = False
        self._buf.clear()
        self.bytes_sent = 0
        self._fd = None
        if proc.stdout is not None:
            try:
                fd = proc.stdout.fileno()
                os.set_blocking(fd, False)
                self._fd = fd
            except (AttributeError, OSError, io.UnsupportedOperation):
                self._fd = None

    def _stop_process(self) -> None:
        proc = self.process
        self.process = None
        self._fd = None
        if proc is None:
            return
        try:
            if proc.poll() is None:
                try:
                    proc.terminate()
                    proc.wait(timeout=0.25)
                except (subprocess.TimeoutExpired, ProcessLookupError, OSError):
                    pass
                finally:
                    if proc.poll() is None:
                        try:
                            proc.kill()
                        finally:
                            try:
                                proc.wait(timeout=1.0)
                            except (subprocess.TimeoutExpired, OSError):
                                pass
        finally:
            if proc.stdout is not None:
                try:
                    proc.stdout.close()
                except OSError:
                    pass
            if getattr(proc, "stderr", None) is not None:
                try:
                    proc.stderr.close()
                except OSError:
                    pass

    def open(self, start_pts: float = 0.0, duration: float | None = None) -> None:
        if self.closed:
            return
        if not self.opened:
            self.terminal.write(
                audio_open_seq(
                    self.stream_id,
                    self.sample_rate,
                    self.channels,
                    self.effective_volume(),
                )
            )
            self.opened = True
        self._spawn(start_pts, duration)

    def _read_nonblocking(self, need: int) -> bytes | None:
        if self.process is None or self.process.stdout is None:
            return None
        if self._fd is not None:
            try:
                chunk = os.read(self._fd, need)
            except BlockingIOError:
                return b""
            except OSError:
                return None
            return None if chunk == b"" else chunk

        chunk = self.process.stdout.read(need)
        if not chunk:
            return None
        return chunk

    def pump(self, play_elapsed_sec: float) -> int:
        if not self.opened or self.closed or self.paused or self.eof:
            return 0
        sent_chunks = 0
        target_sec = max(0.0, play_elapsed_sec) + self.lead_seconds
        while sent_chunks < 4:
            sent_sec = self.bytes_sent / self.bytes_per_sec
            if sent_sec >= target_sec:
                break
            while len(self._buf) < self.chunk_bytes:
                need = self.chunk_bytes - len(self._buf)
                chunk = self._read_nonblocking(need)
                if chunk is None:
                    self.eof = True
                    break
                if not chunk:
                    break
                self._buf.extend(chunk)
            if len(self._buf) >= self.chunk_bytes:
                payload = bytes(self._buf[: self.chunk_bytes])
                del self._buf[: self.chunk_bytes]
                self.terminal.write(audio_data_seq(payload, self.stream_id))
                self.bytes_sent += len(payload)
                sent_chunks += 1
            elif self.eof:
                aligned = (len(self._buf) // self.frame_align) * self.frame_align
                if aligned > 0:
                    pkt = audio_data_seq(bytes(self._buf[:aligned]), self.stream_id)
                    self._buf.clear()
                    self.terminal.write(pkt)
                    self.bytes_sent += aligned
                    sent_chunks += 1
                break
            else:
                break
        return sent_chunks

    def pause(self) -> None:
        if self.opened and not self.closed and not self.paused:
            self.paused = True
            self.terminal.write(audio_ctrl_seq("pause", self.stream_id))

    def resume(self) -> None:
        if self.opened and not self.closed and self.paused:
            self.paused = False
            self.terminal.write(audio_ctrl_seq("resume", self.stream_id))

    def flush_stop(self) -> None:
        if not self.opened or self.closed:
            return
        self.terminal.write(audio_ctrl_seq("flush", self.stream_id))
        self._stop_process()

    def restart_at(self, target_pts: float, duration: float | None = None) -> None:
        if not self.opened or self.closed:
            return
        self._spawn(target_pts, duration)

    def seek(self, target_pts: float, duration: float | None = None) -> None:
        if not self.opened or self.closed:
            return
        self.terminal.write(audio_ctrl_seq("flush", self.stream_id))
        self._spawn(target_pts, duration)

    def loop_restart(self, start_pts: float, duration: float | None = None) -> None:
        if not self.opened or self.closed:
            return
        self.terminal.write(audio_ctrl_seq("flush", self.stream_id))
        self._spawn(start_pts, duration)

    def adjust_volume(self, delta: int) -> int:
        self.muted = False
        self.volume = min(max(self.volume + delta, 0), 100)
        if self.opened and not self.closed:
            self.terminal.write(
                audio_ctrl_seq("vol", self.stream_id, self.effective_volume())
            )
        return self.volume

    def toggle_mute(self) -> bool:
        self.muted = not self.muted
        if self.opened and not self.closed:
            self.terminal.write(
                audio_ctrl_seq("vol", self.stream_id, self.effective_volume())
            )
        return self.muted

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            if self.opened:
                try:
                    self.terminal.write(audio_ctrl_seq("close", self.stream_id))
                except OSError:
                    pass
        finally:
            self._stop_process()


def parse_pipe_size(value: str) -> tuple[int, int]:
    match = re.fullmatch(r"(\d+)[xX](\d+)", value.strip())
    if match is None:
        raise argparse.ArgumentTypeError("must be WxH (e.g. 258x144)")
    w, h = int(match.group(1)), int(match.group(2))
    if w < 1 or h < 1 or w > MAX_DIMENSION * 2 or h > MAX_DIMENSION * 4:
        raise argparse.ArgumentTypeError("pipe dimensions out of range")
    return w, h


def resize_rgb24(raw: bytes, src_w: int, src_h: int, dst_w: int, dst_h: int) -> bytes:
    if src_w == dst_w and src_h == dst_h:
        return raw
    arr = np.frombuffer(raw, dtype=np.uint8).reshape(src_h, src_w, 3)
    ys = np.clip(
        ((np.arange(dst_h, dtype=np.float32) + 0.5) * (src_h / dst_h) - 0.5),
        0.0,
        max(0, src_h - 1),
    )
    xs = np.clip(
        ((np.arange(dst_w, dtype=np.float32) + 0.5) * (src_w / dst_w) - 0.5),
        0.0,
        max(0, src_w - 1),
    )
    y0 = np.floor(ys).astype(np.int32)
    x0 = np.floor(xs).astype(np.int32)
    y1 = np.minimum(y0 + 1, src_h - 1)
    x1 = np.minimum(x0 + 1, src_w - 1)
    wy = (ys - y0)[:, None, None]
    wx = (xs - x0)[None, :, None]
    top = arr[y0][:, x0] * (1.0 - wx) + arr[y0][:, x1] * wx
    bot = arr[y1][:, x0] * (1.0 - wx) + arr[y1][:, x1] * wx
    out = top * (1.0 - wy) + bot * wy
    return np.clip(np.rint(out), 0, 255).astype(np.uint8).tobytes()


class RawPipeSource:

    def __init__(
        self,
        stream: BinaryIO,
        src_width: int,
        src_height: int,
        dst_width: int,
        dst_height: int,
        *,
        pix_fmt: str = "rgb24",
        max_frames: int | None = None,
        gamma: float = 1.0,
        poll_abort: Callable[[], bool] | None = None,
    ):
        self.stream = stream
        self.src_width = src_width
        self.src_height = src_height
        self.dst_width = dst_width
        self.dst_height = dst_height
        self.pix_fmt = pix_fmt
        self.bpp = {"rgb24": 3, "rgba": 4, "rgb48le": 6}[pix_fmt]
        self.frame_size = src_width * src_height * self.bpp
        self.max_frames = max_frames
        self.frames_read = 0
        self.gamma_lut = build_gamma_mult_lut(gamma)
        self.poll_abort = poll_abort
        self.closed = False
        try:
            self._fd: int | None = stream.fileno()
        except (AttributeError, OSError, io.UnsupportedOperation):
            self._fd = None

    def _read_frame_bytes(self) -> bytes | None:
        if self._fd is None or self.poll_abort is None:
            return read_exact(self.stream, self.frame_size)
        output = bytearray(self.frame_size)
        view = memoryview(output)
        offset = 0
        while offset < self.frame_size:
            if self.poll_abort():
                return None
            try:
                ready, _, _ = select.select([self._fd], [], [], 0.02)
            except InterruptedError:
                continue
            if not ready:
                continue
            try:
                chunk = os.read(self._fd, self.frame_size - offset)
            except InterruptedError:
                continue
            if not chunk:
                if offset == 0:
                    return None
                raise RuntimeError("pipe ended with a truncated raw frame")
            view[offset : offset + len(chunk)] = chunk
            offset += len(chunk)
        return bytes(output)

    def read_frame(self) -> bytes | None:
        if self.closed:
            return None
        if self.max_frames is not None and self.frames_read >= self.max_frames:
            return None
        raw = self._read_frame_bytes()
        if raw is None:
            return None
        self.frames_read += 1
        if self.pix_fmt == "rgba":
            arr = np.frombuffer(raw, dtype=np.uint8).reshape(
                self.src_height, self.src_width, 4
            )
            rgb = np.ascontiguousarray(arr[..., :3]).tobytes()
        elif self.pix_fmt == "rgb48le":
            arr16 = np.frombuffer(raw, dtype="<u2").reshape(
                self.src_height, self.src_width, 3
            )
            rgb = (arr16 >> 8).astype(np.uint8).tobytes()
        else:
            rgb = raw
        if self.src_width != self.dst_width or self.src_height != self.dst_height:
            rgb = resize_rgb24(
                rgb, self.src_width, self.src_height, self.dst_width, self.dst_height
            )
        if self.gamma_lut is not None:
            rgb = apply_gamma_lut(rgb, self.gamma_lut)
        return rgb

    def close(self) -> None:
        self.closed = True


def read_pipe_peek(fd: int, max_bytes: int = 131072) -> bytes:
    buf = bytearray()
    while len(buf) < max_bytes:
        try:
            chunk = os.read(fd, min(16384, max_bytes - len(buf)))
        except InterruptedError:
            continue
        if not chunk:
            break
        buf.extend(chunk)

        if len(buf) >= 65536:
            ready, _, _ = select.select([fd], [], [], 0.01)
            if not ready:
                break
    return bytes(buf)


class EncodedPipeSource:

    def __init__(
        self,
        command: list[str],
        frame_size: int,
        peek_data: bytes,
        pipe_fd: int,
        poll_abort: Callable[[], bool] | None = None,
    ):
        self.command = command
        self.frame_size = frame_size
        self.poll_abort = poll_abort
        self.process = subprocess.Popen(
            command,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self._stop = threading.Event()
        self.closed = False
        self.errors = bytearray()
        self._err_thread = threading.Thread(target=self._read_errors, daemon=True)
        self._feed_thread = threading.Thread(
            target=self._feed_stdin, args=(peek_data, pipe_fd), daemon=True
        )
        self._err_thread.start()
        self._feed_thread.start()

    def _read_errors(self) -> None:
        stream = self.process.stderr
        if stream is not None:
            while chunk := stream.read(8192):
                self.errors.extend(chunk)
                del self.errors[:-8192]

    def _feed_stdin(self, peek_data: bytes, pipe_fd: int) -> None:
        sink = self.process.stdin
        if sink is None:
            return
        try:
            if peek_data and not self._stop.is_set():
                sink.write(peek_data)
                sink.flush()
            while not self._stop.is_set():
                try:
                    ready, _, _ = select.select([pipe_fd], [], [], 0.05)
                except (InterruptedError, ValueError, OSError):
                    break
                if not ready:
                    if self.process.poll() is not None:
                        break
                    continue
                try:
                    chunk = os.read(pipe_fd, 32768)
                except InterruptedError:
                    continue
                except OSError:
                    break
                if not chunk:
                    break
                sink.write(chunk)
        except (BrokenPipeError, OSError, ValueError):
            pass
        finally:
            try:
                sink.close()
            except OSError:
                pass

    def error_text(self) -> str:
        self._err_thread.join(timeout=1.0)
        return self.errors.decode("utf-8", "replace").strip()

    def read_frame(self) -> bytes | None:
        if self.process.stdout is None:
            raise RuntimeError("ffmpeg stdout is unavailable")
        try:
            if self.poll_abort is not None:
                fd = self.process.stdout.fileno()
                output = bytearray(self.frame_size)
                view = memoryview(output)
                offset = 0
                while offset < self.frame_size:
                    if self.poll_abort():
                        return None
                    try:
                        ready, _, _ = select.select([fd], [], [], 0.02)
                    except InterruptedError:
                        continue
                    if not ready:
                        continue
                    chunk = os.read(fd, self.frame_size - offset)
                    if not chunk:
                        if offset == 0:
                            frame = None
                            break
                        raise RuntimeError("ffmpeg ended with a truncated RGB frame")
                    view[offset : offset + len(chunk)] = chunk
                    offset += len(chunk)
                else:
                    frame = bytes(output)
            else:
                frame = read_exact(self.process.stdout, self.frame_size)
        except Exception:
            self.close()
            raise
        if frame is not None:
            return frame
        try:
            status = self.process.wait(timeout=2.0)
        except subprocess.TimeoutExpired:
            self.close()
            raise RuntimeError("ffmpeg did not exit after closing its video stream")
        if status != 0:
            detail = self.error_text()
            raise RuntimeError(detail or f"ffmpeg exited with status {status}")
        return None

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        self._stop.set()
        try:
            if self.process.poll() is None:
                try:
                    self.process.terminate()
                    self.process.wait(timeout=0.25)
                except (subprocess.TimeoutExpired, ProcessLookupError):
                    pass
                finally:
                    if self.process.poll() is None:
                        try:
                            self.process.kill()
                        finally:
                            self.process.wait()
        finally:
            self._err_thread.join(timeout=1.0)
            self._feed_thread.join(timeout=0.5)
            if self.process.stdout is not None:
                self.process.stdout.close()
            if self.process.stderr is not None:
                self.process.stderr.close()


def read_exact(stream: BinaryIO, size: int) -> bytes | None:
    output = bytearray(size)
    view = memoryview(output)
    offset = 0
    while offset < size:
        count = stream.readinto(view[offset:])
        if count is None:
            raise RuntimeError("nonblocking ffmpeg reads are unsupported")
        if count == 0:
            if offset == 0:
                return None
            raise RuntimeError("ffmpeg ended with a truncated RGB frame")
        offset += count
    return bytes(output)


class FFmpegSource:
    def __init__(self, command: list[str], frame_size: int, process=None):
        self.command = command
        self.frame_size = frame_size
        self.poll_abort = None
        self.process = process or subprocess.Popen(
            command,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )
        self.closed = False
        self.errors = bytearray()
        self.reader = threading.Thread(target=self._read_errors, daemon=True)
        try:
            self.reader.start()
        except BaseException:
            self.process.kill()
            self.process.wait()
            raise

    def _read_errors(self):
        stream = self.process.stderr
        if stream is not None:
            while chunk := stream.read(8192):
                self.errors.extend(chunk)
                del self.errors[:-8192]

    def error_text(self) -> str:
        self.reader.join()
        return self.errors.decode("utf-8", "replace").strip()

    def read_frame(self) -> bytes | None:
        if self.process.stdout is None:
            raise RuntimeError("ffmpeg stdout is unavailable")
        try:
            if self.poll_abort is not None:
                fd = self.process.stdout.fileno()
                output = bytearray(self.frame_size)
                view = memoryview(output)
                offset = 0
                while offset < self.frame_size:
                    if self.poll_abort():
                        return None
                    try:
                        ready, _, _ = select.select([fd], [], [], 0.02)
                    except InterruptedError:
                        continue
                    if not ready:
                        continue
                    chunk = os.read(fd, self.frame_size - offset)
                    if not chunk:
                        if offset == 0:
                            frame = None
                            break
                        raise RuntimeError("ffmpeg ended with a truncated RGB frame")
                    view[offset : offset + len(chunk)] = chunk
                    offset += len(chunk)
                else:
                    frame = bytes(output)
            else:
                frame = read_exact(self.process.stdout, self.frame_size)
        except Exception:
            self.close()
            raise
        if frame is not None:
            return frame
        try:
            status = self.process.wait(timeout=2.0)
        except subprocess.TimeoutExpired:
            self.close()
            raise RuntimeError("ffmpeg did not exit after closing its video stream")
        if status != 0:
            detail = self.error_text()
            raise RuntimeError(detail or f"ffmpeg exited with status {status}")
        return None

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            if self.process.poll() is None:
                try:
                    self.process.terminate()
                    self.process.wait(timeout=0.25)
                except (subprocess.TimeoutExpired, ProcessLookupError):
                    pass
                finally:
                    if self.process.poll() is None:
                        try:
                            self.process.kill()
                        finally:
                            self.process.wait()
        finally:
            self.reader.join()
            if self.process.stdout is not None:
                self.process.stdout.close()
            if self.process.stderr is not None:
                self.process.stderr.close()


class LoopingFFmpegSource:
    def __init__(
        self,
        command: list[str],
        frame_size: int,
        max_frames: int | None,
        loop_command: list[str] | None = None,
        on_wrap: Callable[[], None] | None = None,
    ):
        self.command = command
        self.loop_command = loop_command
        self.frame_size = frame_size
        self.max_frames = max_frames
        self.on_wrap = on_wrap
        self.frames_read = 0
        self.pass_start_frames = 0
        self.pass_index = 0
        self.current: FFmpegSource | None = None
        self.closed = False

    def read_frame(self) -> bytes | None:
        if self.closed:
            return None
        if self.max_frames is not None and self.frames_read >= self.max_frames:
            self.close()
            return None
        while True:
            pending_wrap = False
            if self.current is None:
                self.pass_start_frames = self.frames_read
                pending_wrap = self.pass_index > 0
                cmd = (
                    self.command
                    if not pending_wrap or self.loop_command is None
                    else self.loop_command
                )
                self.pass_index += 1
                self.current = FFmpegSource(cmd, self.frame_size)
            frame = self.current.read_frame()
            if frame is not None:
                self.frames_read += 1
                if pending_wrap and self.on_wrap is not None:
                    self.on_wrap()
                return frame
            self.current.close()
            self.current = None
            if self.frames_read == self.pass_start_frames:
                return None

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        if self.current is not None:
            self.current.close()
            self.current = None


def apc(fields: str) -> bytes:
    return b"\x1b_Lv=1," + fields.encode("ascii") + b"\x1b\\"


def orient(terminal, mode: str) -> None:
    terminal.write(apc("a=o,m=" + mode))


def _read_terminal_winsize(terminal) -> tuple[int, ...]:
    if hasattr(terminal, "winsize"):
        return terminal.winsize()
    return terminal.size()


def landscape_size(
    terminal,
    timeout: float = DEFAULT_LANDSCAPE_TIMEOUT,
    clock: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
    stable_seconds: float = 0.06,
    poll_interval: float = 0.015,
) -> tuple[int, int]:
    before = _read_terminal_winsize(terminal)
    orient(terminal, "landscape")
    now = clock()
    until = now + max(0.0, timeout)
    last = before
    since = now
    while True:
        now = clock()
        if now >= until:
            break
        sleep(min(poll_interval, max(0.0, until - now)))
        now = clock()
        size = _read_terminal_winsize(terminal)
        if size != last:
            last = size
            since = now
        is_landscape = (size[0] > 2 * size[1]) or (
            len(size) >= 4
            and size[2] > 0
            and size[3] > 0
            and size[2] > size[3]
        )
        if size != before and is_landscape and (now - since) >= stable_seconds - 1e-9:
            break
    return last[0], last[1]


class VideoPlayer:
    def __init__(
        self,
        source,
        encoder,
        terminal,
        fps: float,
        flow_control: bool,
        clock: Callable[[], float] = time.monotonic,
        max_in_flight: int = MAX_IN_FLIGHT,
        ack_timeout: float = ACK_TIMEOUT_SECONDS,
        ui_ack: bool = False,
        *,
        source_factory: Callable[[float, int, int, float | None], Any] | None = None,
        encoder_factory: Callable[[int, int, int, int], Any] | None = None,
        grid_calculator: Callable[[int, int], tuple[int, int]] | None = None,
        mode: str = "2x4",
        alt_screen: bool = False,
        no_cursor_move: bool = False,
        native: bool = True,
        start_pts: float = 0.0,
        video_duration: float | None = None,
        play_duration: float | None = None,
        loop: bool = False,
        seek_debounce: float = DEFAULT_SEEK_DEBOUNCE,
        resize_debounce: float = DEFAULT_RESIZE_DEBOUNCE,
        terminal_size: tuple[int, int] | None = None,
        audio: AudioPlayer | None = None,
        hud_enabled: bool = True,
        pipe_mode: bool = False,
        still_hold: bool = False,
        initial_volume: int = 100,
    ):
        self.source = source
        self.encoder = encoder
        self.terminal = terminal
        self.fps = fps
        self.period = 1.0 / fps
        self.flow_control = flow_control
        self.clock = clock
        self.max_in_flight = max_in_flight
        self.ack_timeout = ack_timeout
        self.ui_ack = ui_ack
        self.source_factory = source_factory
        self.encoder_factory = encoder_factory
        self.grid_calculator = grid_calculator
        self.mode = mode
        self.alt_screen = alt_screen
        self.no_cursor_move = no_cursor_move
        self.native = native
        self.video_duration = video_duration
        self.play_duration = play_duration
        self.loop = loop
        self.seek_debounce = seek_debounce
        self.resize_debounce = resize_debounce
        self.audio = audio
        self.hud_enabled = hud_enabled
        self.hud = HudState()
        self.pipe_mode = pipe_mode
        self.still_hold = still_hold
        self.still_holding = False
        self.volume = (
            audio.volume
            if audio is not None
            else min(max(int(initial_volume), 0), 100)
        )
        self.muted = audio.muted if audio is not None else False
        self.audio_segment_started: float | None = None
        self._hud_last_draw: float = -1e18
        self._hud_was_visible: bool = False

        if terminal_size is not None:
            self.term_cols, self.term_rows = terminal_size[0], terminal_size[1]
        elif hasattr(terminal, "size"):
            sz = terminal.size()
            self.term_cols, self.term_rows = sz[0], sz[1]
        else:
            self.term_cols, self.term_rows = 80, 24

        self.columns = getattr(encoder, "columns", 1)
        self.rows = getattr(encoder, "rows", 1)
        self.base = (time.monotonic_ns() & 0x3FFFFFFF) if ui_ack else 0
        self.parser = InputParser()
        self.replies = DA1Parser()
        self.in_flight = 0
        self.frames_read = 0
        self.frames_sent = 0
        self.frames_dropped = 0

        self.quit_requested = False
        self.paused = False
        self.paused_at: float | None = None
        self.pending_pause_toggle = False
        self.pending_resume = False

        self.started: float | None = None
        self.segment_start_pts = start_pts
        self.loop_start_pts = start_pts
        self.segment_frame_index = 0
        self.total_frames_played = 0
        self.last_raw: bytes | None = None

        self.pending_seek_target: float | None = None
        self.last_seek_input_at: float = -1e9
        self.last_seek_direction: int = 0
        self.seek_streak: int = 0

        self.resize_pending = False
        self.last_resize_at: float = -1e9
        self.magnifier_active = False
        self.frozen_cells: np.ndarray | None = None
        self.frozen_cols: int = 0
        self.frozen_rows: int = 0
        self.view_cols: int = 0
        self.view_rows: int = 0
        self.pan_cx: float = 0.0
        self.pan_cy: float = 0.0
        self.last_crop_origin: tuple[int, int] | None = None
        self.pending_pan_dx: float = 0.0
        self.pending_pan_dy: float = 0.0

    @property
    def _frozen_layout(self) -> str:
        if self.mode in ("2x4", "braille"):
            return "2x4"
        return "1x2" if self.native else "1x2_rgb"

    def _frame_dimensions(self, cols: int, rows: int) -> tuple[int, int]:
        if self.mode in ("2x4", "braille"):
            return 2 * cols, 4 * rows
        return cols, 2 * rows

    def _apply_hud(self, raw: bytes, cols: int, rows: int, now: float) -> bytes:
        if not self.hud_enabled or self.magnifier_active:
            return raw
        alpha = self.hud.alpha(now)
        if alpha <= 0.0:
            return raw
        w, h = self._frame_dimensions(cols, rows)
        pts = (
            self.pending_seek_target
            if self.pending_seek_target is not None
            else self.current_pts()
        )
        return render_hud_rgb(
            raw,
            w,
            h,
            alpha=alpha,
            pts=pts,
            duration=self.video_duration,
            paused=self.paused,
            kind=self.hud.kind,
            volume=self.volume,
            muted=self.muted,
            has_audio=(self.audio is not None),
        )

    def _pump_audio(self) -> None:
        if self.audio is None or self.paused or self.started is None:
            return
        if self.audio_segment_started is None:
            self.audio_segment_started = self.started
        elapsed = max(0.0, self.clock() - self.audio_segment_started)
        self.audio.pump(elapsed)

    def on_loop_wrap(self) -> None:
        self.audio_segment_started = self.clock()
        if self.audio is not None:
            self.audio.loop_restart(
                self.loop_start_pts, self._remaining_play_duration()
            )

    def close_source(self) -> None:
        try:
            if self.audio is not None:
                self.audio.close()
        finally:
            if self.source is not None:
                self.source.close()

    def has_partial_reply(self) -> bool:
        return self.parser.has_partial() or bool(self.replies.buffer)

    def notify_resize(self) -> None:
        self.resize_pending = True
        self.last_resize_at = self.clock()

    def current_pts(self) -> float:
        elapsed = max(0, self.segment_frame_index - 1) * self.period
        pts = self.segment_start_pts + elapsed
        if self.video_duration is not None and self.video_duration > 0:
            if self.loop:
                return self._wrap_loop_pts(pts)
            return min(max(0.0, pts), max(0.0, self.video_duration - 0.05))
        return max(0.0, pts)

    def _wrap_loop_pts(self, pts: float) -> float:
        if pts < self.video_duration:
            return pts % self.video_duration
        span = self.video_duration - self.loop_start_pts
        if span <= 0:
            return pts % self.video_duration
        return self.loop_start_pts + (pts - self.video_duration) % span

    def _remaining_play_duration(self) -> float | None:
        if self.play_duration is None:
            return None
        played = self.total_frames_played * self.period
        return max(self.period, self.play_duration - played)

    def _clamp_seek_target(self, target: float) -> float:
        if self.video_duration is not None and self.video_duration > 0:
            if self.loop:
                return self._wrap_loop_pts(target)
            return min(max(0.0, target), max(0.0, self.video_duration - 0.05))
        return max(0.0, target)

    def _fit_grid(self, term_cols: int, term_rows: int) -> tuple[int, int]:
        if self.grid_calculator is not None:
            return self.grid_calculator(term_cols, term_rows)
        return self.columns, self.rows

    def _make_encoder(self, cols: int, rows: int, term_cols: int, term_rows: int):
        if self.encoder_factory is not None:
            return self.encoder_factory(cols, rows, term_cols, term_rows)
        return self.encoder

    def _pack_frozen(self, raw: bytes, cols: int, rows: int) -> np.ndarray | None:
        layout = self._frozen_layout
        expected_raw = (24 if self.mode in ("2x4", "braille") else 6) * cols * rows
        if len(raw) != expected_raw:
            return None
        lifted = apply_gamma_lut(raw, getattr(self.encoder, "gamma_lut", None))
        if layout == "1x2":
            payload = pack_symbols(lifted, self.mode)
        else:
            payload = lifted
        return pack_frozen_cells(payload, cols, rows, layout)

    def _queue_seek(self, direction: int) -> None:
        if self.source_factory is None or self.pipe_mode or self.still_holding:
            return
        now = self.clock()
        if (
            direction == self.last_seek_direction
            and (now - self.last_seek_input_at) <= 0.85 + 1e-9
        ):
            self.seek_streak += 1
        else:
            self.seek_streak = 1
            self.last_seek_direction = direction
        self.last_seek_input_at = now
        if self.seek_streak <= 2:
            step = 5.0
        elif self.seek_streak <= 4:
            step = 15.0
        else:
            step = 30.0
        base_pts = (
            self.pending_seek_target
            if self.pending_seek_target is not None
            else self.current_pts()
        )
        self.pending_seek_target = self._clamp_seek_target(base_pts + direction * step)
        if self.hud_enabled:
            self.hud.trigger(now, "seek")
            self._hud_last_draw = -1e18

    def _in_magnifier(self) -> bool:
        return bool(
            self.paused
            and self.magnifier_active
            and not self.pending_pause_toggle
            and not self.pending_resume
        )

    def _adjust_volume(self, delta: int) -> None:
        now = self.clock()
        if self.audio is not None:
            self.volume = self.audio.adjust_volume(delta)
            self.muted = self.audio.muted
        else:
            self.muted = False
            self.volume = min(max(self.volume + delta, 0), 100)
        if self.hud_enabled:
            self.hud.trigger(now, "vol")
            self._hud_last_draw = -1e18

    def _toggle_mute(self) -> None:
        now = self.clock()
        if self.audio is not None:
            self.muted = self.audio.toggle_mute()
        else:
            self.muted = not self.muted
        if self.hud_enabled:
            self.hud.trigger(now, "mute" if self.muted else "vol")
            self._hud_last_draw = -1e18

    def _handle_key_event(self, key: str) -> None:
        if key == "\x03":
            raise KeyboardInterrupt
        if key == "q" or (key == "esc" and (self.still_holding or self.pipe_mode)):
            self.quit_requested = True
            return
        if key in ("+", "=", "]"):
            self._adjust_volume(+10)
            return
        if key in ("-", "["):
            self._adjust_volume(-10)
            return
        if key == "m":
            self._toggle_mute()
            return
        if key == "i":
            if self.hud_enabled:
                self.hud.trigger(self.clock(), "info")
                self._hud_last_draw = -1e18
            return
        if key in (" ", "p", "k"):
            if self.still_holding:
                if self.magnifier_active:
                    self.pending_resume = True
                return
            self.pending_pause_toggle = not self.pending_pause_toggle
            return
        if key == "j":
            self._queue_seek(-1)
            return
        if key == "l":
            self._queue_seek(+1)
            return
        if self._in_magnifier():
            step_x = max(1, self.view_cols // 4)
            step_y = max(1, self.view_rows // 4)
            if key in ("left", "a"):
                self.pending_pan_dx -= step_x
            elif key in ("right", "d"):
                self.pending_pan_dx += step_x
            elif key in ("up", "w"):
                self.pending_pan_dy -= step_y
            elif key in ("down", "s"):
                self.pending_pan_dy += step_y
            return
        if key in ("left", "a"):
            self._queue_seek(-1)
        elif key in ("right", "d"):
            self._queue_seek(+1)

    def _handle_mouse_event(self, btn: int, col: int, row: int, action: str) -> None:
        if action != "M":
            return
        if self._in_magnifier():
            if btn == 64:
                self.pending_pan_dy -= max(1, self.view_rows // 5)
                return
            if btn == 65:
                self.pending_pan_dy += max(1, self.view_rows // 5)
                return
            if btn == 0:
                border_x = max(1, int(self.term_cols * 0.22))
                border_y = max(1, int(self.term_rows * 0.22))
                step_x = max(1, self.view_cols // 4)
                step_y = max(1, self.view_rows // 4)
                if col <= border_x:
                    self.pending_pan_dx -= step_x
                elif col > self.term_cols - border_x:
                    self.pending_pan_dx += step_x
                elif row <= border_y:
                    self.pending_pan_dy -= step_y
                elif row > self.term_rows - border_y:
                    self.pending_pan_dy += step_y
                else:
                    self.pending_resume = True
            return
        if btn == 0 and not self.still_holding:
            left_edge = self.term_cols // 3
            right_edge = (self.term_cols * 2) // 3
            if not self.pipe_mode and col <= left_edge:
                self._queue_seek(-1)
            elif not self.pipe_mode and col > right_edge:
                self._queue_seek(+1)
            else:
                self.pending_pause_toggle = not self.pending_pause_toggle

    def _dispatch_events(
        self, events: list[InputEvent], allow_interrupt: bool = True
    ) -> None:
        for event in events:
            if event.kind == "ui_ack":
                if self.ui_ack:
                    serial = int(event.value) - self.base
                    if 0 < serial <= self.frames_sent:
                        self.in_flight = min(
                            self.in_flight, self.frames_sent - serial
                        )
                continue
            if event.kind == "da1":
                if not self.ui_ack:
                    self.in_flight = max(0, self.in_flight - 1)
                continue
            if not allow_interrupt:
                continue
            if event.kind == "key":
                self._handle_key_event(event.value)
            elif event.kind == "mouse":
                self._handle_mouse_event(*event.value)

    def consume(self, data: bytes, allow_interrupt: bool = True) -> None:
        events = self.parser.feed(data, now=self.clock())
        self._dispatch_events(events, allow_interrupt=allow_interrupt)

    def poll(self) -> None:
        if not self.flow_control and not getattr(self.terminal, "interactive", False):
            return
        for _ in range(64):
            data = self.terminal.read(0)
            if not data:
                break
            self.consume(data)
        esc_events = self.parser.flush_esc(self.clock())
        if esc_events:
            self._dispatch_events(esc_events, allow_interrupt=True)

    def _seek_due(self, now: float) -> bool:
        return (
            self.pending_seek_target is not None
            and (now - self.last_seek_input_at) >= self.seek_debounce - 1e-9
        )

    def _resize_due(self, now: float) -> bool:
        return (
            self.alt_screen
            and self.resize_pending
            and (now - self.last_resize_at) >= self.resize_debounce - 1e-9
        )

    def _has_immediate_action(self) -> bool:
        now = self.clock()
        return bool(
            self.quit_requested
            or (self.frames_sent > 0 and (self.pending_pause_toggle or self.pending_resume))
            or self.pending_pan_dx
            or self.pending_pan_dy
            or self._seek_due(now)
            or self._resize_due(now)
        )

    def _next_debounce_wait(self, max_wait: float) -> float:
        now = self.clock()
        wait = max_wait
        if self.pending_seek_target is not None:
            wait = min(
                wait,
                max(0.0, self.last_seek_input_at + self.seek_debounce - now),
            )
        if self.alt_screen and self.resize_pending:
            wait = min(
                wait,
                max(0.0, self.last_resize_at + self.resize_debounce - now),
            )
        return wait

    def wait_until(self, target: float) -> None:
        while True:
            self._pump_audio()
            if self._has_immediate_action():
                return
            remaining = target - self.clock()
            if remaining <= 0:
                return
            step = self._next_debounce_wait(min(remaining, 0.02))
            if step <= 0:
                return
            data = self.terminal.read(step)
            if data:
                self.consume(data)
            esc_events = self.parser.flush_esc(self.clock())
            if esc_events:
                self._dispatch_events(esc_events, allow_interrupt=True)

    def wait_for_slot(self) -> None:
        if not self.flow_control:
            return
        deadline = self.clock() + self.ack_timeout
        while self.in_flight >= self.max_in_flight:
            self._pump_audio()
            if self.quit_requested:
                return
            remaining = deadline - self.clock()
            if remaining <= 0:
                if self.ui_ack:
                    self.terminal.write(apc(f"a=k,i={self.base + self.frames_sent}"))
                deadline = self.clock() + self.ack_timeout
                remaining = self.ack_timeout
            if getattr(self.terminal, "input_eof", False):
                raise EOFError("terminal input closed")
            data = self.terminal.read(min(remaining, 0.02))
            if data:
                self.consume(data)
            esc_events = self.parser.flush_esc(self.clock())
            if esc_events:
                self._dispatch_events(esc_events, allow_interrupt=True)

    def _send_packet(self, packet: bytes) -> bool:
        self.wait_for_slot()
        if self.quit_requested:
            return False
        if self.flow_control:
            packet += (
                apc(f"a=k,i={self.base + self.frames_sent + 1}")
                if self.ui_ack
                else DA1_QUERY
            )
        self.terminal.write(packet)
        if self.flow_control:
            self.in_flight += 1
        self.frames_sent += 1
        return True

    def _send_frozen_crop(self, first: bool) -> None:
        if self.frozen_cells is None:
            return
        half_w = self.view_cols / 2.0
        half_h = self.view_rows / 2.0
        self.pan_cx = min(max(self.pan_cx, half_w), self.frozen_cols - half_w)
        self.pan_cy = min(max(self.pan_cy, half_h), self.frozen_rows - half_h)
        c0 = min(
            max(0, int(math.floor(self.pan_cx - half_w + 0.5))),
            self.frozen_cols - self.view_cols,
        )
        r0 = min(
            max(0, int(math.floor(self.pan_cy - half_h + 0.5))),
            self.frozen_rows - self.view_rows,
        )
        if not first and self.last_crop_origin == (r0, c0):
            return
        self.last_crop_origin = (r0, c0)
        payload = crop_frozen_cells(
            self.frozen_cells,
            r0,
            c0,
            self.view_rows,
            self.view_cols,
            self._frozen_layout,
        )
        if hasattr(self.encoder, "encode_payload"):
            packet = self.encoder.encode_payload(payload, first)
        else:
            packet = self.encoder.encode(payload, first)
        self._send_packet(packet)

    def _enter_pause(self) -> None:
        now = self.clock()
        self.paused = True
        self.paused_at = now
        self.magnifier_active = False
        self.last_crop_origin = None
        if self.audio is not None:
            self.audio.pause()
        if self.hud_enabled:
            self.hud.trigger(now, "pause")
            self._hud_last_draw = -1e18
        if self.last_raw is not None:
            self.frozen_cells = self._pack_frozen(
                self.last_raw, self.columns, self.rows
            )
            self.frozen_cols = self.columns
            self.frozen_rows = self.rows
            self.view_cols = self.columns
            self.view_rows = self.rows
            self.pan_cx = self.frozen_cols / 2.0
            self.pan_cy = self.frozen_rows / 2.0

    def _redraw_paused_hud(self) -> None:
        if (
            not self.paused
            or self.magnifier_active
            or self.last_raw is None
            or not self.hud_enabled
        ):
            return
        w, h = self._frame_dimensions(self.columns, self.rows)
        if w < 48 or h < 24:
            return
        now = self.clock()
        alpha = self.hud.alpha(now)
        if alpha > 0.0:
            if (now - self._hud_last_draw) < 0.05 - 1e-9:
                return
            composited = self._apply_hud(self.last_raw, self.columns, self.rows, now)
            packet = self.encoder.encode(composited, False)
            self._send_packet(packet)
            self._hud_last_draw = now
            self._hud_was_visible = True
        elif self._hud_was_visible:
            packet = self.encoder.encode(self.last_raw, False)
            self._send_packet(packet)
            self._hud_was_visible = False

    def _reopen_stream_at(
        self,
        target_pts: float,
        cols: int,
        rows: int,
        *,
        first_frame: bool,
    ) -> bool:
        if self.source_factory is None:
            return False
        self.source.close()
        self.source = self.source_factory(
            target_pts, cols, rows, self._remaining_play_duration()
        )
        raw = self.source.read_frame()
        if raw is None:
            return True
        self.frames_read += 1
        self.columns = cols
        self.rows = rows
        self.segment_start_pts = target_pts
        self.segment_frame_index = 1
        now = self.clock()
        self.started = now
        if self.paused:
            self.paused_at = now
        self.last_raw = raw
        composited = self._apply_hud(raw, cols, rows, now)
        if composited is not raw:
            self._hud_last_draw = now
            self._hud_was_visible = True
        packet = self.encoder.encode(composited, first_frame)
        self._send_packet(packet)
        return False

    def _resume(self) -> tuple[bool, bool]:
        if self.still_holding:
            self.pending_pan_dx = 0.0
            self.pending_pan_dy = 0.0
            if self.magnifier_active:
                fit_cols, fit_rows = self._fit_grid(self.term_cols, self.term_rows)
                self.magnifier_active = False
                self.last_crop_origin = None
                if (fit_cols, fit_rows) != (self.frozen_cols, self.frozen_rows) and self.source_factory is not None:
                    self.encoder = self._make_encoder(
                        fit_cols, fit_rows, self.term_cols, self.term_rows
                    )
                    eof = self._reopen_stream_at(0.0, fit_cols, fit_rows, first_frame=True)
                    if not eof and self.last_raw is not None:
                        self.frozen_cells = self._pack_frozen(self.last_raw, fit_cols, fit_rows)
                        self.frozen_cols, self.frozen_rows = fit_cols, fit_rows
                        self.view_cols, self.view_rows = fit_cols, fit_rows
                        self.pan_cx, self.pan_cy = fit_cols / 2.0, fit_rows / 2.0
                    return eof, True
                self.view_cols, self.view_rows = self.frozen_cols, self.frozen_rows
                self.columns, self.rows = self.frozen_cols, self.frozen_rows
                self.encoder = self._make_encoder(
                    self.frozen_cols, self.frozen_rows, self.term_cols, self.term_rows
                )
                self._send_frozen_crop(first=True)
            return False, False
        now = self.clock()
        self.paused = False
        pause_dur = (now - self.paused_at) if self.paused_at is not None else 0.0
        if self.started is not None and self.paused_at is not None:
            self.started += pause_dur
            if self.audio_segment_started is not None:
                self.audio_segment_started += pause_dur
        self.paused_at = None
        self.pending_pan_dx = 0.0
        self.pending_pan_dy = 0.0
        if self.hud_enabled:
            self.hud.trigger(now, "play")
        if self.alt_screen and self.source_factory is not None:
            fit_cols, fit_rows = self._fit_grid(self.term_cols, self.term_rows)
            needs_refit = (
                self.magnifier_active
                or (self.columns, self.rows) != (fit_cols, fit_rows)
            )
            self.magnifier_active = False
            self.last_crop_origin = None
            if needs_refit:
                pts = self.current_pts()
                self.encoder = self._make_encoder(
                    fit_cols, fit_rows, self.term_cols, self.term_rows
                )
                eof = self._reopen_stream_at(
                    pts, fit_cols, fit_rows, first_frame=True
                )
                if not eof and self.audio is not None:
                    self.audio.seek(pts, self._remaining_play_duration())
                    self.audio_segment_started = self.started
                    self.audio.resume()
                return eof, True
        else:
            self.magnifier_active = False
            self.last_crop_origin = None
        if self.audio is not None:
            self.audio.resume()
        return False, False

    def _execute_seek(self, target_pts: float) -> bool:
        if self.source_factory is None:
            return False
        if self.hud_enabled:
            self.hud.trigger(self.clock(), "seek")
        if self.audio is not None:
            self.audio.flush_stop()
        if self.paused and self.magnifier_active:
            self.magnifier_active = False
            self.last_crop_origin = None
            fit_cols, fit_rows = self._fit_grid(self.term_cols, self.term_rows)
            self.encoder = self._make_encoder(
                fit_cols, fit_rows, self.term_cols, self.term_rows
            )
            eof = self._reopen_stream_at(
                target_pts, fit_cols, fit_rows, first_frame=True
            )
            if not eof and self.audio is not None:
                self.audio.restart_at(target_pts, self._remaining_play_duration())
                self.audio_segment_started = self.started
            if not eof and self.last_raw is not None:
                self.frozen_cells = self._pack_frozen(
                    self.last_raw, fit_cols, fit_rows
                )
                self.frozen_cols = fit_cols
                self.frozen_rows = fit_rows
                self.view_cols = fit_cols
                self.view_rows = fit_rows
                self.pan_cx = fit_cols / 2.0
                self.pan_cy = fit_rows / 2.0
            return eof
        eof = self._reopen_stream_at(
            target_pts,
            self.columns,
            self.rows,
            first_frame=(self.frames_sent == 0),
        )
        if not eof and self.audio is not None:
            self.audio.restart_at(target_pts, self._remaining_play_duration())
            self.audio_segment_started = self.started
        if not eof and self.paused and self.last_raw is not None:
            self.frozen_cells = self._pack_frozen(
                self.last_raw, self.columns, self.rows
            )
            self.frozen_cols = self.columns
            self.frozen_rows = self.rows
            self.view_cols = self.columns
            self.view_rows = self.rows
            self.pan_cx = self.columns / 2.0
            self.pan_cy = self.rows / 2.0
        return eof

    def _handle_resize(self) -> tuple[bool, bool]:
        self.resize_pending = False
        if not self.alt_screen or not hasattr(self.terminal, "size"):
            return False, False
        sz = self.terminal.size()
        new_cols, new_rows = sz[0], sz[1]
        if (new_cols, new_rows) == (self.term_cols, self.term_rows):
            return False, False
        self.term_cols, self.term_rows = new_cols, new_rows
        fit_cols, fit_rows = self._fit_grid(new_cols, new_rows)
        if not self.paused:
            if (fit_cols, fit_rows) != (self.columns, self.rows):
                if self.source_factory is not None:
                    pts = self.current_pts()
                    if self.audio is not None:
                        self.audio.flush_stop()
                    self.encoder = self._make_encoder(
                        fit_cols, fit_rows, new_cols, new_rows
                    )
                    eof = self._reopen_stream_at(
                        pts, fit_cols, fit_rows, first_frame=True
                    )
                    if not eof and self.audio is not None:
                        self.audio.restart_at(pts, self._remaining_play_duration())
                        self.audio_segment_started = self.started
                    return eof, True
                return False, False
            self.encoder = self._make_encoder(
                self.columns, self.rows, new_cols, new_rows
            )
            if self.last_raw is not None:
                packet = self.encoder.encode(self.last_raw, True)
                self._send_packet(packet)
            return False, False


        if self.frozen_cells is None and self.last_raw is not None:
            self.frozen_cells = self._pack_frozen(
                self.last_raw, self.columns, self.rows
            )
            self.frozen_cols = self.columns
            self.frozen_rows = self.rows
            self.pan_cx = self.frozen_cols / 2.0
            self.pan_cy = self.frozen_rows / 2.0
        if self.frozen_cells is None:
            return False, False

        max_view_rows = (
            new_rows
            if (self.native and self.no_cursor_move)
            else max(1, new_rows - 1)
        )
        if new_cols < self.frozen_cols or new_rows < self.frozen_rows or max_view_rows < self.frozen_rows:
            self.magnifier_active = True
            self.view_cols = min(self.frozen_cols, max(1, new_cols))
            self.view_rows = min(self.frozen_rows, max_view_rows)
            self.columns = self.view_cols
            self.rows = self.view_rows
            self.last_crop_origin = None
            self.encoder = self._make_encoder(
                self.view_cols, self.view_rows, new_cols, new_rows
            )
            self._send_frozen_crop(first=True)
            return False, False
        if (fit_cols > self.frozen_cols or fit_rows > self.frozen_rows) and self.source_factory is not None:
            self.magnifier_active = False
            self.last_crop_origin = None
            pts = self.current_pts()
            self.encoder = self._make_encoder(
                fit_cols, fit_rows, new_cols, new_rows
            )
            eof = self._reopen_stream_at(
                pts, fit_cols, fit_rows, first_frame=True
            )
            if not eof and self.audio is not None:
                self.audio.seek(pts, self._remaining_play_duration())
                self.audio_segment_started = self.started
            if not eof and self.last_raw is not None:
                self.frozen_cells = self._pack_frozen(
                    self.last_raw, fit_cols, fit_rows
                )
                self.frozen_cols = fit_cols
                self.frozen_rows = fit_rows
                self.view_cols = fit_cols
                self.view_rows = fit_rows
                self.pan_cx = fit_cols / 2.0
                self.pan_cy = fit_rows / 2.0
            return eof, True
        self.magnifier_active = False
        self.view_cols = self.frozen_cols
        self.view_rows = self.frozen_rows
        self.columns = self.frozen_cols
        self.rows = self.frozen_rows
        self.last_crop_origin = None
        self.encoder = self._make_encoder(
            self.frozen_cols, self.frozen_rows, new_cols, new_rows
        )
        self._send_frozen_crop(first=True)
        return False, False

    def _apply_magnifier_pan(self, dx: float, dy: float) -> None:
        if not (self.paused and self.magnifier_active and self.frozen_cells is not None):
            return
        self.pan_cx += dx
        self.pan_cy += dy
        self._send_frozen_crop(first=False)

    def _process_pending_actions(self, *, allow_pause: bool = True) -> tuple[bool, bool]:
        if self.quit_requested:
            return True, False
        reopened = False
        if self.pending_resume:
            self.pending_resume = False
            self.pending_pause_toggle = False
            if self.paused:
                eof, did_reopen = self._resume()
                if eof or self.quit_requested:
                    return True, reopened or did_reopen
                reopened = reopened or did_reopen
        if allow_pause and self.pending_pause_toggle:
            self.pending_pause_toggle = False
            if self.paused:
                eof, did_reopen = self._resume()
                if eof or self.quit_requested:
                    return True, reopened or did_reopen
                reopened = reopened or did_reopen
            else:
                self._enter_pause()
        now = self.clock()
        if self._seek_due(now):
            target = self.pending_seek_target
            self.pending_seek_target = None
            if target is not None:
                eof = self._execute_seek(target)
                reopened = True
                if eof or self.quit_requested:
                    return True, reopened
        if self._resize_due(self.clock()):
            eof, did_reopen = self._handle_resize()
            reopened = reopened or did_reopen
            if eof or self.quit_requested:
                return True, reopened
        if self.paused and self.magnifier_active and (self.pending_pan_dx or self.pending_pan_dy):
            dx, dy = self.pending_pan_dx, self.pending_pan_dy
            self.pending_pan_dx = 0.0
            self.pending_pan_dy = 0.0
            self._apply_magnifier_pan(dx, dy)
            if self.quit_requested:
                return True, reopened
        return False, reopened

    def play(self) -> None:
        dropped = 0
        pending_raw: bytes | None = None
        previous_sigwinch = None
        installed_sigwinch = False
        if (
            self.alt_screen
            and getattr(self.terminal, "interactive", False)
            and threading.current_thread() is threading.main_thread()
        ):
            def _on_sigwinch(signum, frame):
                self.notify_resize()

            previous_sigwinch = signal.getsignal(signal.SIGWINCH)
            signal.signal(signal.SIGWINCH, _on_sigwinch)
            installed_sigwinch = True
        try:
            while True:
                self.poll()
                stop, reopened = self._process_pending_actions(
                    allow_pause=(self.frames_sent > 0)
                )
                if stop:
                    return
                if reopened:
                    pending_raw = None
                    dropped = 0
                    continue
                if self.paused:
                    self._redraw_paused_hud()
                    wait = self._next_debounce_wait(0.05)
                    if wait > 0:
                        if getattr(self.terminal, "input_eof", False):
                            return
                        data = self.terminal.read(wait)
                        if data:
                            self.consume(data)
                        esc_events = self.parser.flush_esc(self.clock())
                        if esc_events:
                            self._dispatch_events(esc_events, allow_interrupt=True)
                    continue
                if pending_raw is not None:
                    raw = pending_raw
                    pending_raw = None
                else:
                    raw = self.source.read_frame()
                    if raw is None:
                        if self.pending_seek_target is not None:
                            target = self.pending_seek_target
                            self.pending_seek_target = None
                            if self._execute_seek(target):
                                return
                            dropped = 0
                            continue
                        if self.audio is not None and self.audio.opened and self.started is not None and self.segment_frame_index:
                            span = self.segment_frame_index * self.period
                            if not self.loop and self.video_duration is not None and self.video_duration > 0:
                                span = min(span, self.video_duration - self.segment_start_pts)
                            if self.play_duration is not None:
                                earlier = max(0, self.total_frames_played - self.segment_frame_index)
                                span = min(span, self.play_duration - earlier * self.period)
                            self.wait_until(self.started + span)
                            if self._has_immediate_action() or self.pending_seek_target is not None:
                                continue
                        if (
                            self.still_hold
                            and self.alt_screen
                            and getattr(self.terminal, "interactive", False)
                            and self.frames_sent == 1
                            and not self.loop
                            and self.play_duration is None
                            and self.last_raw is not None
                            and not self.still_holding
                        ):
                            self.still_holding = True
                            self.paused = True
                            self.paused_at = self.clock()
                            self.magnifier_active = False
                            self.last_crop_origin = None
                            self.frozen_cells = self._pack_frozen(
                                self.last_raw, self.columns, self.rows
                            )
                            self.frozen_cols = self.columns
                            self.frozen_rows = self.rows
                            self.view_cols = self.columns
                            self.view_rows = self.rows
                            self.pan_cx = self.columns / 2.0
                            self.pan_cy = self.rows / 2.0
                            continue
                        return
                    self.frames_read += 1
                if self.started is None:
                    self.started = self.clock()
                    if self.audio is not None and not self.audio.opened:
                        self.audio.open(
                            self.segment_start_pts, self._remaining_play_duration()
                        )
                        self.audio_segment_started = self.started
                self._pump_audio()
                target = self.started + self.segment_frame_index * self.period
                first_in_segment = self.segment_frame_index == 0
                self.poll()
                self.wait_until(target)
                stop, reopened = self._process_pending_actions(
                    allow_pause=(self.frames_sent > 0)
                )
                if stop:
                    return
                if reopened:
                    dropped = 0
                    continue
                if self.paused:
                    pending_raw = raw
                    continue
                self.wait_for_slot()
                stop, reopened = self._process_pending_actions(
                    allow_pause=(self.frames_sent > 0)
                )
                if stop:
                    return
                if reopened:
                    dropped = 0
                    continue
                if self.paused:
                    pending_raw = raw
                    continue
                self.segment_frame_index += 1
                now = self.clock()
                audio_active = self.audio is not None and self.audio.opened
                if audio_active:
                    if now - target > 0.50:
                        self.started = now - (self.segment_frame_index - 1) * self.period
                        self.audio.seek(self.current_pts(), self._remaining_play_duration())
                        self.audio_segment_started = now
                    elif dropped >= 4 or now - target > 0.25:
                        pass
                    elif not first_in_segment and now - target > self.period:
                        self.frames_dropped += 1
                        dropped += 1
                        continue
                else:
                    if dropped >= 4 or now - target > 0.25:
                        self.started = now - (self.segment_frame_index - 1) * self.period
                    elif not first_in_segment and now - target > self.period:
                        self.frames_dropped += 1
                        dropped += 1
                        continue
                dropped = 0
                composited = self._apply_hud(raw, self.columns, self.rows, now)
                if composited is not raw:
                    self._hud_last_draw = now
                    self._hud_was_visible = True
                else:
                    self._hud_was_visible = False
                packet = self.encoder.encode(composited, self.frames_sent == 0)
                if self.flow_control:
                    packet += (
                        apc(f"a=k,i={self.base + self.frames_sent + 1}")
                        if self.ui_ack
                        else DA1_QUERY
                    )
                self.terminal.write(packet)
                if self.flow_control:
                    self.in_flight += 1
                self.frames_sent += 1
                self.total_frames_played += 1
                self.last_raw = raw
                self._pump_audio()
        finally:
            if installed_sigwinch:
                signal.signal(signal.SIGWINCH, previous_sigwinch)
            self.close_source()


class TerminalSession:
    def __init__(
        self,
        terminal,
        raw_mode,
        clock: Callable[[], float] = time.monotonic,
        drain_seconds: float = DRAIN_SECONDS,
        alt_screen: bool = False,
    ):
        self.terminal = terminal
        self.raw_mode = raw_mode
        self.clock = clock
        self.drain_seconds = drain_seconds
        self.alt_screen = alt_screen
        self.mouse_enabled = False
        self.player = None
        self.auto_restore = False

    def __enter__(self):
        self.raw_mode.enter()
        try:
            prefix = (ENTER_ALT_SCREEN + HIDE_CURSOR) if self.alt_screen else HIDE_CURSOR
            if self.terminal.interactive:
                prefix += ENABLE_MOUSE
                self.mouse_enabled = True
            self.terminal.write(prefix)
        except BaseException:
            self.mouse_enabled = False
            self.raw_mode.restore()
            raise
        return self

    def drain_input(self):
        if not self.terminal.interactive:
            return
        p = self.player
        start = self.clock()
        while True:
            pending = bool(p and (p.in_flight > 0 or p.has_partial_reply()))
            left = (0.5 if pending else self.drain_seconds) - (self.clock() - start)
            if left <= 0 or getattr(self.terminal, "input_eof", False):
                break
            data = self.terminal.read(min(0.05, left))
            if data and p:
                p.consume(data, allow_interrupt=False)

    def __exit__(self, exc_type, exc_value, traceback):
        try:
            self.drain_input()
        finally:
            try:
                if self.auto_restore:
                    orient(self.terminal, "auto")
                suffix = b""
                if self.mouse_enabled:
                    suffix += DISABLE_MOUSE
                if self.alt_screen:
                    suffix += EXIT_ALT_SCREEN
                suffix += SHOW_CURSOR
                self.terminal.write(suffix)
            finally:
                self.raw_mode.restore()
        return False


def parse_rate(value: str | None) -> float | None:
    if not value or value in ("0/0", "N/A"):
        return None
    try:
        result = float(Fraction(value))
    except (ValueError, ZeroDivisionError):
        return None
    return result if math.isfinite(result) and result > 0 else None


def parse_ratio(value: str | None) -> float | None:
    if not value or value == "N/A":
        return None
    try:
        if ":" in value:
            numerator, denominator = value.split(":", 1)
            result = float(numerator) / float(denominator)
        else:
            result = float(value)
    except (ValueError, ZeroDivisionError):
        return None
    return result if math.isfinite(result) and result > 0 else None


def _extract_rotation(stream: dict[str, Any]) -> int:
    angle: float | None = None
    for side in stream.get("side_data_list") or ():
        if isinstance(side, dict) and side.get("rotation") is not None:
            try:
                angle = float(side["rotation"])
                break
            except (TypeError, ValueError):
                pass
    if angle is None:
        tags = stream.get("tags") or {}
        if isinstance(tags, dict):
            for k, v in tags.items():
                if str(k).lower() == "rotate" and v is not None:
                    try:
                        angle = float(v)
                        break
                    except (TypeError, ValueError):
                        pass
    if angle is None or not math.isfinite(angle):
        return 0
    norm = int(round(angle)) % 360
    if norm < 0:
        norm += 360
    for cardinal in (0, 90, 180, 270):
        if abs(norm - cardinal) <= 1 or abs(norm - cardinal) >= 359:
            return cardinal
    return norm


def probe_video(path: str, *, input_bytes: bytes | None = None) -> VideoInfo:
    command = [
        "/usr/bin/ffprobe",
        "-v",
        "error",
        "-show_streams",
        "-show_format",
        "-of",
        "json",
        "-i",
        "pipe:0" if input_bytes is not None else path,
    ]
    result = subprocess.run(
        command,
        input=input_bytes,
        capture_output=True,
        check=False,
    )
    if result.returncode != 0:
        detail = result.stderr.decode("utf-8", "replace").strip()
        raise RuntimeError(detail or "ffprobe failed")
    document = json.loads(result.stdout)
    streams = document.get("streams") or []
    video_streams = [s for s in streams if s.get("codec_type") == "video"]
    if not video_streams:
        raise RuntimeError("video stream not found")
    stream = next(
        (
            s
            for s in video_streams
            if not (s.get("disposition") or {}).get("attached_pic")
        ),
        video_streams[0],
    )
    width = int(stream.get("width") or 0)
    height = int(stream.get("height") or 0)
    if width <= 0 or height <= 0:
        raise RuntimeError("invalid video dimensions")
    fps = parse_rate(stream.get("avg_frame_rate")) or parse_rate(
        stream.get("r_frame_rate")
    )
    if fps is None:
        fps = 30.0
    aspect = parse_ratio(stream.get("display_aspect_ratio"))
    if aspect is None:
        sample_aspect = parse_ratio(stream.get("sample_aspect_ratio")) or 1.0
        aspect = width * sample_aspect / height

    rotation = _extract_rotation(stream)
    if rotation in (90, 270):
        width, height = height, width
        aspect = 1.0 / aspect

    duration_value = stream.get("duration") or document.get("format", {}).get("duration")
    try:
        duration = float(duration_value) if duration_value is not None else None
    except (TypeError, ValueError):
        duration = None
    if duration is not None and (not math.isfinite(duration) or duration < 0):
        duration = None

    audio_streams = [s for s in streams if s.get("codec_type") == "audio"]
    has_audio = bool(audio_streams)
    audio_rate = 0
    audio_channels = 0
    if audio_streams:
        astream = audio_streams[0]
        try:
            audio_rate = int(astream.get("sample_rate") or 0)
        except (TypeError, ValueError):
            audio_rate = 0
        try:
            audio_channels = int(astream.get("channels") or 0)
        except (TypeError, ValueError):
            audio_channels = 0

    return VideoInfo(
        width,
        height,
        fps,
        duration,
        aspect,
        stream.get("pix_fmt") or "",
        stream.get("color_space") or "",
        stream.get("color_transfer") or "",
        stream.get("color_primaries") or "",
        rotation,
        has_audio,
        audio_rate,
        audio_channels,
        stream.get("color_range") or "",
    )


def number(value: float) -> str:
    return format(value, ".12g")


_TO_LINEAR = (
    r"if(lte(val/65535\,0.04045)\,val/12.92\,"
    r"65535*pow((val/65535+0.055)/1.055\,2.4))"
)
_FROM_LINEAR = (
    r"if(lte(val/65535\,0.0031308)\,val*12.92\,"
    r"65535*(1.055*pow(val/65535\,1/2.4)-0.055))"
)
_FULL_CHROMA = "+full_chroma_int+full_chroma_inp+accurate_rnd"
_ZSCALE_PRIMARIES = frozenset(("bt709", "bt2020", "smpte432", "smpte431", "bt470bg", "smpte170m"))
_ZSCALE_MATRICES = frozenset(("bt709", "bt2020nc", "bt2020c", "bt470bg", "smpte170m", "gbr"))


def _lut(expression: str) -> str:
    return f"lutrgb=r='{expression}':g='{expression}':b='{expression}'"


def _is_rgb(info: VideoInfo) -> bool:
    return info.pix_fmt.startswith(
        ("rgb", "bgr", "0rgb", "0bgr", "gbr", "argb", "abgr", "pal")
    )


def is_untagged_hd(info: VideoInfo) -> bool:
    return (
        info.color_space in ("", "unknown", "unspecified", "reserved")
        and not _is_rgb(info)
        and not info.pix_fmt.startswith(("gray", "yuvj"))
        and (info.width >= 1280 or info.height >= 720)
    )


def resolve_hdr_source(info: VideoInfo | None, override: str = "auto") -> str:
    mode = (override or "auto").lower()
    if mode in ("sdr", "pq", "hlg"):
        return mode
    if info is not None:
        trc = (info.color_transfer or "").lower()
        if trc == "smpte2084":
            return "pq"
        if trc == "arib-std-b67":
            return "hlg"
    return "sdr"


def build_video_filter(
    width: int,
    height: int,
    fps: float,
    info: VideoInfo | None = None,
    cover: bool = False,
    *,
    hdr_source: str = "auto",
    hdr_peak: float = 0.0,
    deep: bool = True,
) -> str:
    resolved_hdr = resolve_hdr_source(info, hdr_source)
    if resolved_hdr in ("pq", "hlg"):
        tin = "smpte2084" if resolved_hdr == "pq" else "arib-std-b67"
        pin = (
            info.color_primaries
            if (info is not None and info.color_primaries in _ZSCALE_PRIMARIES)
            else "bt2020"
        )
        is_rgb_in = info is not None and _is_rgb(info)
        if is_rgb_in:
            min_m = "gbr"
            in_range = "pc"
        else:
            min_m = (
                info.color_space
                if (info is not None and info.color_space in _ZSCALE_MATRICES)
                else "bt2020nc"
            )
            in_range = (
                "pc"
                if (
                    info is not None
                    and (
                        info.color_range == "pc"
                        or info.pix_fmt.startswith("yuvj")
                    )
                )
                else "tv"
            )
        shrinking = True
        if info is not None and info.width > 0 and info.height > 0:
            shrinking = min(info.width / width, info.height / height) >= 1.0
        zfilt = "bilinear" if shrinking else "bicubic"
        if hdr_peak > 0.0:
            npl = int(round(min(max(100.0 + 25.0 * hdr_peak, 120.0), 300.0)))
            tm = "tonemap=tonemap=mobius:param=0.3:desat=0"
        else:
            npl = 100
            tm = "tonemap=tonemap=hable:desat=0"
        if is_rgb_in:
            steps = [
                f"fps={number(fps)}",
                "format=gbrpf32le",
                f"setparams=range=pc:color_primaries={pin}:color_trc={tin}:colorspace=gbr",
                f"zscale=t=linear:npl={npl}",
            ]
        else:
            steps = [
                f"fps={number(fps)}",
                f"setparams=range={in_range}:color_primaries={pin}:color_trc={tin}:colorspace={min_m}",
                f"zscale=t=linear:npl={npl}",
                "format=gbrpf32le",
            ]
        steps += [
            (
                "zscale=p=bt709"
                if cover
                else f"zscale=w={width}:h={height}:p=bt709:f={zfilt}"
            ),
            tm,
            "zscale=t=bt709:m=gbr:r=pc",
        ]
        if deep:
            steps.append("format=rgb48le")
        if cover:
            kernel = "area" if shrinking else "bicubic"
            steps.append(
                f"scale={width}:{height}:force_original_aspect_ratio=increase:flags={kernel}{_FULL_CHROMA}"
            )
            steps.append(f"crop={width}:{height}")
        return ",".join(steps)

    factor = 1
    shrinking = False
    matrix = ""
    if info is not None:
        ratio = min(info.width / width, info.height / height)
        shrinking = ratio >= 1.0
        factor = max(1, min(3 if width * height <= 60000 else 2, int(ratio)))
        if is_untagged_hd(info):
            matrix = ":in_color_matrix=bt709"
    inner_width, inner_height = width * factor, height * factor
    kernel = "area" if shrinking else "bicubic"
    first = f"scale={inner_width}:{inner_height}"
    if cover:
        first += ":force_original_aspect_ratio=increase"
    steps = [f"fps={number(fps)}"]
    if info is not None and _is_rgb(info):
        steps.append("format=gbrp16le")
    steps.append(f"{first}{matrix}:flags={kernel}{_FULL_CHROMA}")
    if cover:
        steps.append(f"crop={inner_width}:{inner_height}")
    if factor > 1:
        steps += [
            "format=gbrp16le",
            _lut(_TO_LINEAR),
            f"scale={width}:{height}:flags=area",
            "format=gbrp16le",
            _lut(_FROM_LINEAR),
        ]
    return ",".join(steps)


def build_ffmpeg_command(
    path: str,
    width: int,
    height: int,
    fps: float,
    start: float,
    duration: float | None,
    *,
    info: VideoInfo | None = None,
    cover: bool = False,
    deep: bool = False,
    hdr_source: str = "auto",
    hdr_peak: float = 0.0,
) -> list[str]:
    command = ["/usr/bin/ffmpeg", "-nostdin", "-v", "error"]
    if start > 0 and path != "pipe:0":
        command += ["-ss", number(start)]
    command += ["-i", path]
    if duration is not None:
        command += ["-t", number(duration)]
    command += [
        "-map",
        "0:v:0",
        "-an",
        "-sn",
        "-dn",
        "-vf",
        build_video_filter(
            width,
            height,
            fps,
            info,
            cover,
            hdr_source=hdr_source,
            hdr_peak=hdr_peak,
            deep=deep,
        ),
        "-pix_fmt",
        "rgb48le" if deep else "rgb24",
        "-f",
        "rawvideo",
        "pipe:1",
    ]
    return command


def positive(value: str) -> float:
    try:
        result = float(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("must be a number") from error
    if not math.isfinite(result) or result <= 0:
        raise argparse.ArgumentTypeError("must be greater than zero")
    return result


def nonnegative(value: str) -> float:
    try:
        result = float(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("must be a number") from error
    if not math.isfinite(result) or result < 0:
        raise argparse.ArgumentTypeError("must be zero or greater")
    return result


def column_count(value: str) -> int:
    try:
        result = int(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("must be an integer") from error
    if result < 1:
        raise argparse.ArgumentTypeError("must be greater than zero")
    return result


def bounded_float(low: float, high: float) -> Callable[[str], float]:
    def _parse(value: str) -> float:
        try:
            result = float(value)
        except ValueError as error:
            raise argparse.ArgumentTypeError("must be a number") from error
        if not math.isfinite(result) or not (low <= result <= high):
            raise argparse.ArgumentTypeError(
                f"must be between {low:g} and {high:g}"
            )
        return result

    return _parse


gamma_value = bounded_float(0.30, 2.00)
dot_radius_value = bounded_float(0.20, 0.50)
bg_tint_value = bounded_float(0.0, 0.25)
hdr_peak_value = bounded_float(1.2, 8.0)


def add_hdr_argument(parser: argparse.ArgumentParser) -> None:
    parser.add_argument(
        "--hdr",
        nargs="?",
        type=hdr_peak_value,
        const=DEFAULT_HDR_PEAK,
        metavar="PEAK",
        help="Let highlights exceed normal white, up to PEAK times (1.2..8, default 4)",
    )


def add_dot_arguments(parser: argparse.ArgumentParser) -> None:
    parser.add_argument("--round", action="store_true", default=True, help=argparse.SUPPRESS)
    parser.add_argument(
        "--square",
        dest="round",
        action="store_false",
        help="Draw rounded squares instead of circles",
    )
    parser.add_argument(
        "--halftone",
        action="store_true",
        help="Shrink darker dots like printed halftone",
    )


def volume_value(value: str) -> int:
    try:
        result = int(value)
    except ValueError as error:
        raise argparse.ArgumentTypeError("must be an integer") from error
    if not (0 <= result <= 100):
        raise argparse.ArgumentTypeError("must be between 0 and 100")
    return result


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="Play video as Luma native RGB dots or ANSI truecolor cells."
    )
    parser.add_argument("video_path", nargs="?")
    parser.add_argument(
        "-m",
        "--mode",
        choices=("2x4", "heart", "star", "braille"),
        default="2x4",
        help="Render layout (default: 2x4); braille prints real characters",
    )
    parser.add_argument("-w", "--columns", type=column_count)
    parser.add_argument("--fps", type=positive)
    parser.add_argument("--duration", type=positive)
    parser.add_argument("--start", type=nonnegative, default=0.0)
    parser.add_argument(
        "--pipe",
        type=parse_pipe_size,
        metavar="WxH",
        help="Read raw pixel frames of size WxH directly from stdin",
    )
    parser.add_argument(
        "--pipe-fmt",
        choices=("rgb24", "rgba", "rgb48le"),
        default="rgb24",
        help="Pixel format for --pipe raw frames (default: rgb24)",
    )
    parser.add_argument(
        "--hdr-source",
        choices=("auto", "sdr", "pq", "hlg"),
        default="auto",
        help="Input transfer mode for tone mapping (default: auto)",
    )
    parser.add_argument(
        "--no-audio",
        action="store_true",
        help="Disable native terminal audio playback",
    )
    parser.add_argument(
        "--volume",
        type=volume_value,
        default=100,
        help="Initial audio volume 0..100 (default: 100)",
    )
    parser.add_argument(
        "--gamma",
        type=gamma_value,
        help="Fixed hue-preserving gamma (0.30..2.00; default adapts to each scene)",
    )
    parser.add_argument(
        "--dot-radius",
        type=dot_radius_value,
        default=DEFAULT_DOT_RADIUS,
        help="2x4 dot radius fraction (0.20..0.50, default 0.46; 0.50=seamless)",
    )
    parser.add_argument(
        "--bg-tint",
        type=bg_tint_value,
        default=DEFAULT_BG_TINT,
        help="Per-cell ambient background tint (0.0..0.25, default 0.10)",
    )
    add_hdr_argument(parser)
    add_dot_arguments(parser)
    parser.add_argument(
        "--mix",
        action="store_true",
        help="Draw flat areas with bigger dots, details with small ones",
    )
    parser.add_argument(
        "--no-fade",
        action="store_true",
        help="Switch frames instantly instead of blending each dot",
    )
    parser.add_argument(
        "-L",
        "--landscape",
        action="store_true",
        help="Request immersive phone landscape before sizing",
    )
    parser.add_argument(
        "--keep-landscape",
        action="store_true",
        help="Keep the requested orientation after exit",
    )
    parser.add_argument(
        "--alt",
        "--alt-screen",
        action="store_true",
        help="Play in centered black-curtain alternate screen buffer",
    )
    parser.add_argument("--loop", action="store_true")
    parser.add_argument("--no-zlib", action="store_true")
    parser.add_argument("--ansi", action="store_true")
    return parser


def resolve_video_path(path: str) -> str:
    if os.path.exists(path):
        return path
    if path.startswith("/sdcard/"):
        candidate = "/proc/1/root/storage/emulated/0/" + path[len("/sdcard/"):]
        if os.path.exists(candidate):
            return candidate
    if path.startswith("/storage/"):
        candidate = "/proc/1/root" + path
        if os.path.exists(candidate):
            return candidate
    return path


def run(args: argparse.Namespace) -> int:
    raw_pipe_size: tuple[int, int] | None = getattr(args, "pipe", None)
    if args.video_path is None:
        if raw_pipe_size is not None:
            args.video_path = "-"
        else:
            raise ValueError("missing VIDEO_PATH (or pass --pipe WxH)")

    is_raw_pipe = raw_pipe_size is not None
    is_encoded_pipe = (not is_raw_pipe) and args.video_path == "-"
    is_pipe = is_raw_pipe or is_encoded_pipe

    pipe_fd = sys.stdin.fileno()
    output_fd = sys.stdout.fileno()
    tty_fd: int | None = None
    peek_data = b""

    if is_raw_pipe:
        pw, ph = raw_pipe_size
        info = VideoInfo(pw, ph, args.fps or 30.0, None, pw / ph, args.pipe_fmt, "")
        video_path = "-"
    elif is_encoded_pipe:
        peek_data = read_pipe_peek(pipe_fd)
        if not peek_data:
            raise RuntimeError("stdin pipe is empty")
        try:
            info = probe_video("-", input_bytes=peek_data)
        except Exception:
            info = VideoInfo(16, 9, args.fps or 30.0, None, 16.0 / 9.0)
        video_path = "pipe:0"
    else:
        video_path = resolve_video_path(args.video_path)
        info = probe_video(video_path)

    if is_pipe:
        if os.isatty(output_fd):
            try:
                tty_fd = os.open("/dev/tty", os.O_RDONLY)
            except OSError:
                tty_fd = None
        term_in_fd = tty_fd if tty_fd is not None else -1
    else:
        term_in_fd = pipe_fd

    terminal = FdTerminal(term_in_fd, output_fd)
    if is_pipe and tty_fd is None:
        terminal.interactive = False
        terminal.input_eof = True
    fps = args.fps or min(info.fps, 30.0)
    raw_mode = RawTermios(term_in_fd if terminal.interactive else None)
    braille = args.mode == "braille"
    hdr_source_opt = getattr(args, "hdr_source", "auto")
    no_audio_opt = getattr(args, "no_audio", False)
    init_vol = getattr(args, "volume", 100)
    try:
        with TerminalSession(
            terminal, raw_mode, alt_screen=args.alt
        ) as session:
            if args.ansi or not terminal.interactive:
                capabilities = Capabilities()
            else:
                capabilities = probe_luma(terminal)
            if (
                args.landscape
                and terminal.interactive
                and (capabilities.orient or not capabilities.ok)
            ):
                session.auto_restore = not args.keep_landscape
                size = landscape_size(terminal)
            else:
                size = terminal.size()
            layout = "2x4" if args.mode in ("2x4", "braille") else "1x2"
            if braille:
                native = bool(capabilities.ok and capabilities.text_ink)
            else:
                native = (
                    capabilities.ok
                    and capabilities.frame_update
                    and layout in capabilities.layouts
                )
            use_zlib = native and capabilities.zlib and not args.no_zlib
            no_cursor_move = bool(native and capabilities.no_cursor_move)
            full_height = bool(args.alt and no_cursor_move)
            if braille:
                bg_scale = 0
                dot_radius_pct = 0
                hdr_peak = 0
                merge = False
                effects = 0
                gamma = args.gamma or (
                    base_gamma(capabilities, True) if native else CIRCLE_GAMMA
                )
            else:
                ambient_bg = bool(native and capabilities.ambient_bg)
                bg_scale = encode_bg_scale(args.bg_tint) if ambient_bg else 0
                dot_radius_pct = (
                    encode_dot_radius_pct(args.dot_radius)
                    if (ambient_bg and args.mode == "2x4")
                    else 0
                )
                styled = native and args.mode == "2x4"
                hdr_peak = (
                    encode_hdr_peak(args.hdr) if styled and capabilities.hdr else 0
                )
                merge = bool(args.mix and styled and capabilities.effects)
                effects = 0
                if styled and capabilities.effects:
                    effects = (EFFECT_MIX if args.mix else 0) | (
                        EFFECT_NO_FADE if args.no_fade else 0
                    )
                    if args.round and capabilities.round_dots:
                        effects |= EFFECT_ROUND
                    if args.halftone and capabilities.halftone:
                        effects |= EFFECT_HALFTONE
                gamma = args.gamma or base_gamma(
                    capabilities if styled else Capabilities(), args.round
                )

            tone_hdr_peak = (
                float(args.hdr)
                if (not braille and args.hdr is not None and hdr_peak > 0)
                else 0.0
            )
            resolved_hdr_src = resolve_hdr_source(info, hdr_source_opt)
            white_level = (
                65535.0 if resolved_hdr_src in ("pq", "hlg") else SWSCALE_WHITE
            )

            def grid_for_size(term_cols: int, term_rows: int) -> tuple[int, int]:
                cols, rws = calculate_grid(
                    info.aspect,
                    1.0,
                    term_cols,
                    term_rows,
                    args.columns,
                    full_height=full_height,
                    mode=args.mode,
                )
                validate_grid(cols, rws, args.mode)
                return cols, rws

            def make_encoder(
                cols: int, rws: int, term_cols: int, term_rows: int
            ):
                if braille:
                    return BrailleEncoder(
                        cols,
                        rws,
                        use_zlib,
                        ink=native,
                        terminal_columns=term_cols,
                        terminal_rows=term_rows,
                        alt_screen=args.alt,
                    )
                if native:
                    return NativeEncoder(
                        cols,
                        rws,
                        args.mode,
                        use_zlib,
                        terminal_columns=term_cols,
                        terminal_rows=term_rows,
                        alt_screen=args.alt,
                        no_cursor_move=no_cursor_move,
                        bg_scale=bg_scale,
                        dot_radius_pct=dot_radius_pct,
                        hdr_peak=hdr_peak,
                        effects=effects,
                    )
                return AnsiEncoder(
                    cols,
                    rws,
                    args.mode,
                    terminal_columns=term_cols,
                    terminal_rows=term_rows,
                    alt_screen=args.alt,
                )

            player_holder: list[VideoPlayer | None] = [None]

            def on_loop_wrap() -> None:
                p = player_holder[0]
                if p is not None:
                    p.on_loop_wrap()

            def make_source(
                start_pts: float,
                cols: int,
                rws: int,
                remaining_duration: float | None,
            ):
                width = 2 * cols if args.mode in ("2x4", "braille") else cols
                height = 4 * rws if args.mode in ("2x4", "braille") else 2 * rws
                frame_size = width * height * 6
                tone = ToneMapper(
                    width,
                    height,
                    gamma,
                    fps,
                    adaptive=args.gamma is None,
                    merge=merge,
                    white_level=white_level,
                )

                def command_at(start: float, duration: float | None) -> list[str]:
                    return build_ffmpeg_command(
                        video_path,
                        width,
                        height,
                        fps,
                        start,
                        duration,
                        info=info,
                        deep=True,
                        hdr_source=hdr_source_opt,
                        hdr_peak=tone_hdr_peak,
                    )

                if args.loop:
                    max_frames = None
                    if remaining_duration is not None:
                        max_frames = max(
                            1, math.ceil(remaining_duration * fps - 1e-9)
                        )
                    return TonedSource(
                        LoopingFFmpegSource(
                            command_at(start_pts, None),
                            frame_size,
                            max_frames,
                            loop_command=(
                                command_at(args.start, None)
                                if start_pts != args.start
                                else None
                            ),
                            on_wrap=on_loop_wrap,
                        ),
                        tone,
                    )
                return TonedSource(
                    FFmpegSource(
                        command_at(start_pts, remaining_duration), frame_size
                    ),
                    tone,
                )

            columns, rows = grid_for_size(*size)
            encoder = make_encoder(columns, rows, *size)
            if is_raw_pipe:
                dst_w = 2 * columns if args.mode in ("2x4", "braille") else columns
                dst_h = 4 * rows if args.mode in ("2x4", "braille") else 2 * rows
                max_frames = (
                    max(1, math.ceil(args.duration * fps - 1e-9))
                    if args.duration is not None
                    else None
                )
                pipe_stream = os.fdopen(os.dup(pipe_fd), "rb", buffering=0)

                def _poll_pipe_abort() -> bool:
                    p = player_holder[0]
                    if p is None:
                        return False
                    p.poll()
                    return bool(p.quit_requested)

                source = RawPipeSource(
                    pipe_stream,
                    raw_pipe_size[0],
                    raw_pipe_size[1],
                    dst_w,
                    dst_h,
                    pix_fmt=args.pipe_fmt,
                    max_frames=max_frames,
                    gamma=args.gamma if args.gamma is not None else 1.0,
                    poll_abort=_poll_pipe_abort if terminal.interactive else None,
                )
                orig_close = source.close

                def _close_raw():
                    orig_close()
                    try:
                        pipe_stream.close()
                    except OSError:
                        pass

                source.close = _close_raw
            elif is_encoded_pipe:
                dst_w = 2 * columns if args.mode in ("2x4", "braille") else columns
                dst_h = 4 * rows if args.mode in ("2x4", "braille") else 2 * rows
                tone = ToneMapper(
                    dst_w,
                    dst_h,
                    gamma,
                    fps,
                    adaptive=args.gamma is None,
                    merge=merge,
                    white_level=white_level,
                )
                cmd = build_ffmpeg_command(
                    "pipe:0",
                    dst_w,
                    dst_h,
                    fps,
                    0.0,
                    args.duration,
                    info=info,
                    deep=True,
                    hdr_source=hdr_source_opt,
                    hdr_peak=tone_hdr_peak,
                )
                def _poll_enc_abort() -> bool:
                    p = player_holder[0]
                    if p is None:
                        return False
                    p.poll()
                    return bool(p.quit_requested)

                source = TonedSource(
                    EncodedPipeSource(
                        cmd,
                        dst_w * dst_h * 6,
                        peek_data,
                        pipe_fd,
                        poll_abort=_poll_enc_abort if terminal.interactive else None,
                    ),
                    tone,
                )
            else:
                source = make_source(args.start, columns, rows, args.duration)

            audio_player: AudioPlayer | None = None
            if (
                not is_pipe
                and not no_audio_opt
                and capabilities.audio
                and info.has_audio
            ):
                audio_player = AudioPlayer(
                    terminal,
                    video_path,
                    volume=init_vol,
                )

            try:
                player = VideoPlayer(
                    source,
                    encoder,
                    terminal,
                    fps,
                    flow_control=terminal.interactive,
                    ui_ack=native and capabilities.ui_ack,
                    source_factory=None if is_pipe else make_source,
                    encoder_factory=make_encoder,
                    grid_calculator=grid_for_size,
                    mode=args.mode,
                    alt_screen=args.alt,
                    no_cursor_move=no_cursor_move,
                    native=native,
                    start_pts=args.start,
                    video_duration=info.duration,
                    play_duration=args.duration,
                    loop=args.loop and not is_pipe,
                    terminal_size=size,
                    audio=audio_player,
                    pipe_mode=is_pipe,
                    still_hold=bool(args.alt and terminal.interactive),
                    initial_volume=init_vol,
                )
                player_holder[0] = player
                session.player = player
                player.play()
            finally:
                if session.player is not None:
                    session.player.close_source()
                else:
                    if audio_player is not None:
                        audio_player.close()
                    source.close()
        return 0
    except KeyboardInterrupt:
        return 130
    finally:
        if tty_fd is not None:
            try:
                os.close(tty_fd)
            except OSError:
                pass


def main(argv: list[str] | None = None) -> int:
    args = build_parser().parse_args(argv)

    def interrupt(signum, frame):
        raise KeyboardInterrupt

    for sig in (signal.SIGTERM, signal.SIGHUP):
        signal.signal(sig, interrupt)
    try:
        return run(args)
    except KeyboardInterrupt:
        return 130
    except (
        EOFError,
        OSError,
        RuntimeError,
        ValueError,
        json.JSONDecodeError,
    ) as error:
        print(f"luma_dotplay: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
