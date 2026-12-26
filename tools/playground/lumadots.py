from __future__ import annotations

import base64
import math
import re
import signal
import sys
import threading
import time
import zlib
from dataclasses import dataclass
from typing import Callable, Sequence

import numpy as np

import luma_dotplay as core

VTD_PROTO_REV = 10
DOTS_X = 2
DOTS_Y = 4
AUDIO_CHUNK_BYTES = 49152
RESIZE_SETTLE_SECONDS = 0.12
ESCAPE_KEY_SECONDS = 0.1
MAX_STEP_SECONDS = 0.1

HAPTIC_CUSTOM = 0
HAPTIC_CLICK = 1
HAPTIC_HEAVY = 2
HAPTIC_DOUBLE = 3
HAPTIC_PURR = 4

BRAILLE_ON = 12 * 256
BRAILLE_OFF = 8 * 256
BRAILLE_BITS = (1, 8, 2, 16, 4, 32, 64, 128)
_BRAILLE_BIT_GRID = np.array(
    [[1, 8], [2, 16], [4, 32], [64, 128]], dtype=np.uint8
)[None, :, None, :]
_BRAILLE_STR = tuple(chr(0x2800 + mask) for mask in range(256))

_TOKEN = re.compile(
    rb"\x1b_(?P<apc>[^\x1b\x07]*)\x1b\\"
    rb"|\x1b\[(?P<params>[0-?]*)[ -/]*(?P<final>[@-~])"
    rb"|\x1bO(?P<ss3>[@-~])"
    rb"|(?P<text>[^\x1b]+)"
)
_PARTIAL = re.compile(rb"\x1b(?:_[^\x1b\x07]*\x1b?|\[[0-?]*[ -/]*|O)?")
_NAMED_KEYS = {"\r": "enter", "\n": "enter", "\t": "tab", "\x7f": "backspace"}


@dataclass(frozen=True)
class Caps:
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


def parse_probe_reply(data: bytes) -> Caps:
    sentinel = core.DA1_RE.search(data)
    head = data[: sentinel.start()] if sentinel else data
    for match in core.LUMA_APC_RE.finditer(head):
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
            return Caps(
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
    return Caps()


def probe_luma(
    terminal,
    timeout: float = 0.15,
    clock: Callable[[], float] = time.monotonic,
) -> Caps:
    terminal.write(core.APC_QUERY)
    deadline = clock() + timeout
    data = bytearray()
    while len(data) < 65536:
        remaining = deadline - clock()
        if remaining <= 0:
            break
        chunk = terminal.read(remaining, min(4096, 65536 - len(data)))
        if chunk:
            data.extend(chunk)
            if core.DA1_RE.search(data):
                return parse_probe_reply(bytes(data))
    return Caps()


def raw_touch_seq(enable: bool) -> bytes:
    return b"\x1b_Lv=1,a=m,e=1\x1b\\" if enable else b"\x1b_Lv=1,a=m,e=0\x1b\\"


def term_scale_cols_seq(cols: int, align_pitch: bool = False) -> bytes:
    c = int(cols)
    if c <= 0:
        return b"\x1b_Lv=1,a=s,c=0\x1b\\"
    c = min(max(c, 16), 400)
    if align_pitch:
        return f"\x1b_Lv=1,a=s,c={c},p=1\x1b\\".encode("ascii")
    return f"\x1b_Lv=1,a=s,c={c}\x1b\\".encode("ascii")


def term_scale_max_seq() -> bytes:
    return b"\x1b_Lv=1,a=s,c=max\x1b\\"


def term_scale_step_seq(delta: int) -> bytes:
    d = int(delta)
    if d == 0:
        raise ValueError("term_scale_step delta must be non-zero")
    d = min(max(d, -16), 16)
    return f"\x1b_Lv=1,a=s,d={d}\x1b\\".encode("ascii")


def haptic_seq(duration_ms: int, strength: int = 128, preset: int = 0) -> bytes:
    d = min(max(int(duration_ms), 0), 200)
    s = min(max(int(strength), 1), 255)
    k = min(max(int(preset), 0), 4)
    return f"\x1b_Lv=1,a=v,d={d},s={s},k={k}\x1b\\".encode("ascii")


def audio_open_seq(
    stream_id: int, sample_rate: int, channels: int, vol: int = 100
) -> bytes:
    sid = int(stream_id)
    rate = int(sample_rate)
    ch = int(channels)
    if not (1 <= sid <= 65535):
        raise ValueError(f"invalid audio stream_id: {stream_id}")
    if not (8000 <= rate <= 48000):
        raise ValueError(f"invalid audio sample_rate: {sample_rate}")
    if ch not in (1, 2):
        raise ValueError(f"invalid audio channels: {channels}")
    v = min(max(int(vol), 0), 100)
    return (
        f"\x1b_Lv=1,a=a,o=open,i={sid},r={rate},c={ch},f=s16le,v={v}\x1b\\"
    ).encode("ascii")


def audio_data_seq(
    stream_id: int,
    pcm: bytes | bytearray | memoryview,
    compress: bool = False,
) -> bytes:
    sid = int(stream_id)
    if not (1 <= sid <= 65535):
        raise ValueError(f"invalid audio stream_id: {stream_id}")
    view = memoryview(pcm)
    if len(view) == 0:
        return b""
    packets = []
    for offset in range(0, len(view), AUDIO_CHUNK_BYTES):
        chunk = bytes(view[offset : offset + AUDIO_CHUNK_BYTES])
        send_bytes = chunk
        used_zlib = False
        if compress and len(chunk) >= 64:
            max_worth = int(math.floor(len(chunk) * core.ZLIB_WORTH_RATIO))
            if max_worth >= 24:
                comp = zlib.compress(chunk, level=1)
                if len(comp) <= max_worth:
                    send_bytes = comp
                    used_zlib = True
        z_field = ",z=1" if used_zlib else ""
        header = f"\x1b_Lv=1,a=a,o=data,i={sid}{z_field};".encode("ascii")
        packets.append(header + base64.b64encode(send_bytes) + b"\x1b\\")
    return b"".join(packets)


def audio_ctrl_seq(stream_id: int, op: str, vol: int = 100) -> bytes:
    sid = int(stream_id)
    if op in ("pause", "resume", "flush"):
        if not (1 <= sid <= 65535):
            raise ValueError(f"invalid audio stream_id: {stream_id}")
        return f"\x1b_Lv=1,a=a,o={op},i={sid}\x1b\\".encode("ascii")
    if op == "close":
        if not (0 <= sid <= 65535):
            raise ValueError(f"invalid audio stream_id: {stream_id}")
        return f"\x1b_Lv=1,a=a,o=close,i={sid}\x1b\\".encode("ascii")
    if op == "vol":
        if not (1 <= sid <= 65535):
            raise ValueError(f"invalid audio stream_id: {stream_id}")
        v = min(max(int(vol), 0), 100)
        return f"\x1b_Lv=1,a=a,o=vol,i={sid},v={v}\x1b\\".encode("ascii")
    raise ValueError(f"unsupported audio ctrl op: {op!r}")


@dataclass(frozen=True)
class TouchEvent:
    id: int
    state: str
    x: float
    y: float
    w: float
    h: float


def parse_touch_apc(body: bytes) -> TouchEvent | None:
    if len(body) < 20 or body[0] != ord("L"):
        return None
    fields: dict[bytes, bytes] = {}
    for item in body[1:].split(b","):
        if b"=" not in item:
            return None
        key, value = item.split(b"=", 1)
        if not key or not value:
            return None
        if len(key) == 1 and key in (b"v", b"a", b"p", b"s", b"x", b"y", b"w", b"h"):
            if key in fields:
                return None
            fields[key] = value
    if fields.get(b"v") != b"1" or fields.get(b"a") != b"u":
        return None
    p_raw = fields.get(b"p")
    s_raw = fields.get(b"s")
    if not p_raw or not p_raw.isdigit() or s_raw not in (b"d", b"m", b"u", b"c"):
        return None
    pid = int(p_raw)
    if pid > 0x7FFFFFFF:
        return None
    try:
        x = float(fields[b"x"].decode("ascii"))
        y = float(fields[b"y"].decode("ascii"))
        w = float(fields[b"w"].decode("ascii"))
        h = float(fields[b"h"].decode("ascii"))
    except (KeyError, UnicodeDecodeError, ValueError):
        return None
    if not (
        math.isfinite(x)
        and math.isfinite(y)
        and math.isfinite(w)
        and math.isfinite(h)
        and w > 0.0
        and h > 0.0
    ):
        return None
    return TouchEvent(pid, s_raw.decode("ascii"), x, y, w, h)


def _braille_goto(
    absolute: bool, top: int, left: int, cur_row: int, row: int, col: int
) -> tuple[str, int]:
    if absolute:
        return f"\x1b[{top + row};{left + col}H", cur_row
    if row != cur_row:
        direction = "B" if row > cur_row else "A"
        return f"\x1b[{abs(row - cur_row)}{direction}\x1b[{left + col}G", row
    return f"\x1b[{left + col}G", cur_row


class BrailleEncoder:

    def __init__(
        self,
        columns: int,
        rows: int,
        *,
        ink: bool = True,
        use_zlib: bool = False,
        terminal_columns: int = 0,
        terminal_rows: int = 0,
        alt_screen: bool = False,
        gamma: float = 1.0,
        block_id: int = 1,
    ):
        core.validate_grid(columns, rows, "2x4")
        self.columns = columns
        self.rows = rows
        self.mode = "braille"
        self.ink = bool(ink)
        self.use_zlib = bool(use_zlib)
        self.terminal_columns = terminal_columns
        self.terminal_rows = terminal_rows
        self.alt_screen = bool(alt_screen)
        self.gamma = gamma
        self.gamma_lut = core.build_gamma_mult_lut(gamma)
        self.block_id = block_id if block_id else 1
        self.decoded_size = 24 * columns * rows
        self.masks: np.ndarray | None = None

    def reset(self) -> None:
        self.masks = None

    def encode(self, raw: bytes, first: bool) -> bytes:
        if len(raw) != self.decoded_size:
            raise ValueError("decoded RGB frame has an unexpected size")
        lifted = core.apply_gamma_lut(raw, self.gamma_lut)
        return self.encode_payload(lifted, first)

    def encode_payload(self, payload: bytes, first: bool) -> bytes:
        cols, rows = self.columns, self.rows
        if len(payload) != self.decoded_size:
            raise ValueError(
                f"payload size {len(payload)} does not match {self.decoded_size}"
            )
        reset_masks = first or self.masks is None or self.masks.shape != (rows, cols)
        if reset_masks:
            self.masks = np.zeros((rows, cols), dtype=np.uint8)
        held = self.masks

        rgb = np.frombuffer(payload, dtype=np.uint8).reshape(rows, 4, cols, 2, 3)
        light = (
            rgb[..., 0].astype(np.int32) * 77
            + rgb[..., 1].astype(np.int32) * 150
            + rgb[..., 2].astype(np.int32) * 29
        )
        prev_lit = (held[:, None, :, None] & _BRAILLE_BIT_GRID) != 0
        threshold = np.where(prev_lit, BRAILLE_OFF, BRAILLE_ON)
        lit = light >= threshold
        new_masks = np.bitwise_or.reduce(
            np.bitwise_or.reduce(
                np.where(lit, _BRAILLE_BIT_GRID, np.uint8(0)), axis=3
            ),
            axis=1,
        )

        if not self.ink:
            return self._encode_ansi(rgb, lit, new_masks, first)
        return self._encode_ink(rgb, lit, new_masks, first, reset_masks)

    def _encode_ansi(
        self,
        rgb: np.ndarray,
        lit: np.ndarray,
        new_masks: np.ndarray,
        first: bool,
    ) -> bytes:
        cols, rows = self.columns, self.rows
        self.masks[:] = new_masks
        term_cols = self.terminal_columns
        curtains = term_cols > 0
        left_pad = (term_cols - cols) // 2 if term_cols > cols else 0
        right_pad = term_cols - cols - left_pad if term_cols > cols + left_pad else 0

        lit_cnt = lit.sum(axis=(1, 3), dtype=np.int32)
        safe_cnt = np.maximum(lit_cnt, 1)
        lit_rgb = np.where(lit[..., None], rgb, np.uint8(0))
        rgb_sum = lit_rgb.sum(axis=(1, 3), dtype=np.int32)
        avg = (rgb_sum + (safe_cnt // 2)[..., None]) // safe_cnt[..., None]

        parts: list[str] = []
        if self.alt_screen:
            if first:
                parts.append("\x1b[48;2;0;0;0m\x1b[2J")
            top = (
                (self.terminal_rows - rows) // 2 if self.terminal_rows > rows else 0
            ) + 1
            parts.append(f"\x1b[{top};1H")
        elif first:
            parts.append("\r")
        else:
            parts.append(f"\x1b[{rows}A\r")

        left_spaces = " " * left_pad
        right_spaces = " " * right_pad
        masks_list = new_masks.tolist()
        avg_list = avg.tolist()

        for r in range(rows):
            if curtains:
                parts.append("\x1b[48;2;0;0;0m")
                if left_pad:
                    parts.append(left_spaces)
            previous = -1
            row_masks = masks_list[r]
            row_avg = avg_list[r]
            for c in range(cols):
                mask = row_masks[c]
                if mask:
                    cr, cg, cb = row_avg[c]
                    key = (cr << 16) | (cg << 8) | cb
                    if key != previous:
                        parts.append(f"\x1b[38;2;{cr};{cg};{cb}m")
                        previous = key
                parts.append(_BRAILLE_STR[mask])
            if curtains:
                if right_pad:
                    parts.append(right_spaces)
                parts.append("\x1b[0m")
            else:
                parts.append("\x1b[39m")
            if self.alt_screen:
                if r + 1 < rows:
                    parts.append("\r\n")
            else:
                parts.append("\n")

        return "".join(parts).encode("utf-8")

    def _encode_ink(
        self,
        rgb: np.ndarray,
        lit: np.ndarray,
        new_masks: np.ndarray,
        first: bool,
        reset_masks: bool,
    ) -> bytes:
        cols, rows = self.columns, self.rows
        held = self.masks
        term_cols = self.terminal_columns if self.terminal_columns > 0 else 0
        top = (
            (self.terminal_rows - rows) // 2 if self.terminal_rows > rows else 0
        ) + 1
        left = ((term_cols - cols) // 2 if term_cols > cols else 0) + 1
        cur_row = rows

        parts: list[str] = []
        if first:
            if self.alt_screen:
                parts.append("\x1b[48;2;0;0;0m\x1b[2J")
            else:
                curtain = "\x1b[48;2;0;0;0m" + (" " * term_cols) + "\x1b[0m\r\n"
                parts.append("\r" + curtain * rows)

        printing = False
        diff = None if reset_masks else (new_masks != held)
        for r in range(rows):
            if reset_masks:
                changed_cols = range(cols)
            else:
                changed_cols = np.flatnonzero(diff[r]).tolist()
                if not changed_cols:
                    continue
            held_row = held[r]
            new_row = new_masks[r]
            next_c = 0
            open_run = False
            for c in changed_cols:
                mask = int(new_row[c])
                held_row[c] = mask
                if not printing:
                    printing = True
                    parts.append("\x1b[?2026h\x1b[48;2;0;0;0m")
                if open_run and c - next_c < 8:
                    while next_c < c:
                        parts.append(_BRAILLE_STR[int(held_row[next_c])])
                        next_c += 1
                else:
                    goto_s, cur_row = _braille_goto(
                        self.alt_screen, top, left, cur_row, r, c
                    )
                    parts.append(goto_s)
                    open_run = True
                parts.append(_BRAILLE_STR[mask])
                next_c = c + 1

        if printing:
            parts.append("\x1b[49m")
        goto_s, cur_row = _braille_goto(self.alt_screen, top, left, cur_row, 0, 0)
        parts.append(goto_s)

        paint = np.where(lit[..., None], rgb, np.uint8(0)).tobytes()
        send_bytes = paint
        used_zlib = False
        fallback_z0 = False
        if self.use_zlib:
            comp = zlib.compress(paint, level=1)
            max_worth = int(math.floor(len(paint) * core.ZLIB_WORTH_RATIO))
            if len(comp) <= max_worth:
                send_bytes = comp
                used_zlib = True
            else:
                fallback_z0 = True

        out = ["".join(parts).encode("utf-8")]
        seq = 0
        total_len = len(paint)
        send_len = len(send_bytes)
        comp_field = ",z=1" if used_zlib else (",z=0" if fallback_z0 else "")
        for offset in range(0, send_len, core.APC_CHUNK_BYTES):
            end = min(offset + core.APC_CHUNK_BYTES, send_len)
            more = 1 if end < send_len else 0
            if seq == 0:
                header = (
                    f"\x1b_Lv=1,a=p,i={self.block_id},c={cols},r={rows},"
                    f"l=2x4,n=0,t={total_len}{comp_field},m={more};"
                ).encode("ascii")
            else:
                header = (
                    f"\x1b_Lv=1,a=p,i={self.block_id},n={seq},m={more};"
                ).encode("ascii")
            out.append(header + base64.b64encode(send_bytes[offset:end]) + b"\x1b\\")
            seq += 1

        if printing:
            out.append(b"\x1b[?2026l")
        if not self.alt_screen:
            out.append(f"\x1b[{rows}B\r".encode("ascii"))
        return b"".join(out)


def encode_braille_frame(
    raw: bytes,
    columns: int,
    rows: int,
    *,
    ink: bool = True,
    first: bool = True,
    use_zlib: bool = False,
    terminal_columns: int = 0,
    terminal_rows: int = 0,
    alt_screen: bool = False,
    block_id: int = 1,
    encoder: BrailleEncoder | None = None,
) -> bytes:
    if encoder is None:
        encoder = BrailleEncoder(
            columns,
            rows,
            ink=ink,
            use_zlib=use_zlib,
            terminal_columns=terminal_columns,
            terminal_rows=terminal_rows,
            alt_screen=alt_screen,
            block_id=block_id,
        )
    return encoder.encode_payload(raw, first)


@dataclass
class Finger:
    id: int
    x: float
    y: float
    down: bool = True
    up: bool = False
    dx: float = 0.0
    dy: float = 0.0
    down_time: float = 0.0
    age: float = 0.0
    cancelled: bool = False
    _prev_x: float | None = None
    _prev_y: float | None = None

    def __post_init__(self) -> None:
        if self._prev_x is None:
            self._prev_x = self.x
        if self._prev_y is None:
            self._prev_y = self.y

    @property
    def pressed(self) -> bool:
        return self.down

    @property
    def released(self) -> bool:
        return self.up


class Screen:
    def __init__(
        self,
        width: int,
        height: int,
        glow: float,
        dot_radius: float,
        hdr: float | None = None,
        *,
        caps=None,
        _haptic_sink: Callable[[bytes], None] | None = None,
        _clock: Callable[[], float] = time.monotonic,
    ):
        self.glow = glow
        self.dot_radius = dot_radius
        self.hdr = hdr
        self.caps = caps if caps is not None else Caps()
        self.raw_touch = bool(getattr(self.caps, "raw_touch", False))
        self._haptic_sink = _haptic_sink
        self._clock = _clock
        self._last_haptic_at = -math.inf
        self.fingers: list[Finger] = []
        self.keys: list[str] = []
        self.scroll = 0
        self.frame = 0
        self.dt = 0.0
        self.running = True
        self._resize(width, height)

    def _resize(self, width: int, height: int) -> None:
        self.width = width
        self.height = height
        self.px = np.zeros((height, width, 3), dtype=np.float32)
        self.resized = True

    @property
    def taps(self) -> list[Finger]:
        return [finger for finger in self.fingers if finger.down]

    @property
    def releases(self) -> list[Finger]:
        return [finger for finger in self.fingers if finger.up]

    def haptic(
        self, duration_ms: int, strength: int = 128, preset: int = 0
    ) -> bool:
        if not getattr(self.caps, "haptics", False) or self._haptic_sink is None:
            return False
        if duration_ms > 0:
            now = self._clock()
            if now - self._last_haptic_at < 0.016:
                return False
            self._last_haptic_at = now
        self._haptic_sink(haptic_seq(duration_ms, strength, preset))
        return True

    def quit(self) -> None:
        self.running = False

    def clear(self, color: Sequence[float] = (0, 0, 0)) -> None:
        self.px[:] = color

    def fade(self, keep: float) -> None:
        self.px *= keep

    def dot(self, x: float, y: float, color: Sequence[float]) -> None:
        column, row = math.floor(x), math.floor(y)
        if 0 <= column < self.width and 0 <= row < self.height:
            self.px[row, column] = color

    def _region(self, x0: float, y0: float, x1: float, y1: float):
        left = max(0, math.floor(x0))
        right = min(self.width, math.ceil(x1))
        top = max(0, math.floor(y0))
        bottom = min(self.height, math.ceil(y1))
        if left >= right or top >= bottom:
            return None
        ys = np.arange(top, bottom, dtype=np.float32)[:, None] + 0.5
        xs = np.arange(left, right, dtype=np.float32)[None, :] + 0.5
        return self.px[top:bottom, left:right], xs, ys

    @staticmethod
    def _blend(target: np.ndarray, cover: np.ndarray, color: Sequence[float]) -> None:
        cover = np.clip(cover, 0.0, 1.0)[..., None]
        target += (np.asarray(color, dtype=np.float32) - target) * cover

    def circle(
        self, x: float, y: float, radius: float, color: Sequence[float]
    ) -> None:
        reach = radius + 1
        region = self._region(x - reach, y - reach, x + reach, y + reach)
        if region is not None:
            target, xs, ys = region
            self._blend(target, radius + 0.5 - np.hypot(xs - x, ys - y), color)

    def line(
        self,
        x0: float,
        y0: float,
        x1: float,
        y1: float,
        color: Sequence[float],
        width: float = 1.0,
    ) -> None:
        reach = width / 2 + 1
        region = self._region(
            min(x0, x1) - reach,
            min(y0, y1) - reach,
            max(x0, x1) + reach,
            max(y0, y1) + reach,
        )
        if region is None:
            return
        target, xs, ys = region
        dx, dy = x1 - x0, y1 - y0
        length = dx * dx + dy * dy
        along = (
            np.clip(((xs - x0) * dx + (ys - y0) * dy) / length, 0.0, 1.0)
            if length
            else 0.0
        )
        distance = np.hypot(xs - x0 - along * dx, ys - y0 - along * dy)
        self._blend(target, width / 2 + 0.5 - distance, color)

    def light(
        self, x: float, y: float, radius: float, color: Sequence[float]
    ) -> None:
        region = self._region(x - radius, y - radius, x + radius, y + radius)
        if region is None or radius <= 0:
            return
        target, xs, ys = region
        fall = np.clip(1.0 - np.hypot(xs - x, ys - y) / radius, 0.0, 1.0) ** 2
        target += fall[..., None] * np.asarray(color, dtype=np.float32)

    def to_bytes(self, gamma: float = 1.0) -> bytes:
        expected = (self.height, self.width, 3)
        if self.px.shape != expected:
            raise ValueError(f"s.px has shape {self.px.shape}, expected {expected}")
        values = np.clip(self.px, 0, 255)
        if gamma != 1.0:
            peak = np.maximum(values.max(axis=-1, keepdims=True), 1e-3)
            values = values * (peak / 255.0) ** (gamma - 1.0)
        return core.dither(values).tobytes()


class Movie:

    def __init__(self, path: str, fps: float = 30.0):
        self.path = core.resolve_video_path(path)
        self.fps = fps
        self.info = core.probe_video(self.path)
        self.size: tuple[int, int] | None = None
        self.source: core.FFmpegSource | None = None
        self.image: np.ndarray | None = None
        self.still = False
        self.position = 0
        self.shown = 0
        self.origin = 0.0

    def _open(self, start: float) -> None:
        self.close()
        width, height = self.size
        command = core.build_ffmpeg_command(
            self.path,
            width,
            height,
            self.fps,
            start,
            None,
            info=self.info,
            cover=True,
        )
        self.source = core.FFmpegSource(command, width * height * 3)

    def _advance(self) -> None:
        for restarted in (False, True):
            raw = self.source.read_frame()
            if raw is not None:
                self.position += 1
                self.image = np.frombuffer(raw, np.uint8).reshape(
                    self.size[1], self.size[0], 3
                )
                return
            if self.position == 1 and self.image is not None:
                self.still = True
                self.close()
                return
            if not restarted:
                self.position = 0
                self._open(0.0)
        raise RuntimeError(f"no video frames in {self.path}")

    def read(self, width: int, height: int, t: float) -> np.ndarray:
        if self.size != (width, height):
            self.size = (width, height)
            self.image = None
            start = 0 if self.still else self.position
            self.still = False
            self.position = start
            self._open(start / self.fps)
            self._advance()
            self.shown = 0
            self.origin = t
        elif not self.still:
            behind = int((t - self.origin) * self.fps + 1e-6) - self.shown
            if behind > 4:
                behind = 1
                self.shown = 0
                self.origin = t - 1 / self.fps
            for _ in range(behind):
                self._advance()
                self.shown += 1
                if self.still:
                    break
        return self.image

    def close(self) -> None:
        if self.source is not None:
            self.source.close()
            self.source = None


class _App:
    def __init__(
        self,
        draw: Callable[[Screen, float], None],
        terminal,
        capabilities: core.Capabilities,
        fps: float,
        glow: float,
        dot_radius: float,
        gamma: float | None,
        quit_keys: Sequence[str],
        clock: Callable[[], float] = time.monotonic,
        hdr: float | None = None,
        round_dots: bool = True,
        halftone: bool = False,
        no_fade: bool = False,
    ):
        self.draw = draw
        self.terminal = terminal
        self.capabilities = capabilities
        self.period = 1.0 / fps
        self.gamma = core.base_gamma(capabilities, round_dots) if gamma is None else gamma
        self.effects = (
            (core.EFFECT_ROUND if round_dots and capabilities.round_dots else 0)
            | (core.EFFECT_HALFTONE if halftone and capabilities.halftone else 0)
            | (core.EFFECT_NO_FADE if no_fade and capabilities.effects else 0)
        )
        self.quit_keys = frozenset(quit_keys)
        self.clock = clock
        self.native = (
            capabilities.ok
            and capabilities.frame_update
            and "2x4" in capabilities.layouts
        )
        self.ui_ack = self.native and capabilities.ui_ack
        self.serial = (time.monotonic_ns() & 0x3FFFFFFF) if self.ui_ack else 0
        self.sent = 0
        self.in_flight = 0
        self.buffer = b""
        self.input_at = -math.inf
        self.next_finger = 0
        self.active: Finger | None = None
        self._touch_fingers: dict[int, Finger] = {}
        self.raw_touch = bool(getattr(capabilities, "raw_touch", False))
        self.winsize = terminal.winsize()
        self.winsize_at = -math.inf
        self.style = (0, 0, 0)
        self.first = True
        columns, rows = self._grid()
        self.screen = Screen(
            columns * DOTS_X,
            rows * DOTS_Y,
            glow,
            dot_radius,
            hdr,
            caps=capabilities,
            _haptic_sink=terminal.write,
            _clock=clock,
        )
        self._make_encoder(columns, rows)
        self.pixel_mouse = (
            capabilities.ok and self.winsize[2] > 0 and self.winsize[3] > 0
        )

    def _grid(self) -> tuple[int, int]:
        columns, rows = self.winsize[:2]
        if not (self.native and self.capabilities.no_cursor_move):
            rows -= 1
        return core.calculate_grid(
            columns, max(1, rows) * 2, columns, max(1, rows), full_height=True
        )

    def _make_encoder(self, columns: int, rows: int) -> None:
        size = {
            "terminal_columns": self.winsize[0],
            "terminal_rows": self.winsize[1],
            "alt_screen": True,
        }
        self.encoder = (
            core.NativeEncoder(
                columns,
                rows,
                "2x4",
                self.capabilities.zlib,
                no_cursor_move=self.capabilities.no_cursor_move,
                **size,
            )
            if self.native
            else core.AnsiEncoder(columns, rows, "2x4", **size)
        )
        self.offset = (
            (self.winsize[0] - columns) // 2,
            (self.winsize[1] - rows) // 2,
        )
        self.first = True

    def mouse_on(self) -> bytes:
        seq = b"\x1b[?1002h" + (b"\x1b[?1016h" if self.pixel_mouse else b"")
        if self.raw_touch:
            seq += raw_touch_seq(True)
        return seq

    def mouse_off(self) -> bytes:
        seq = raw_touch_seq(False) if self.raw_touch else b""
        seq += (b"\x1b[?1016l" if self.pixel_mouse else b"") + b"\x1b[?1002l"
        return seq

    def has_partial_reply(self) -> bool:
        return bool(self.buffer)

    def consume(self, data: bytes, allow_interrupt: bool = True) -> None:
        self.buffer += data
        self.input_at = self.clock()
        position = 0
        while position < len(self.buffer):
            match = _TOKEN.match(self.buffer, position)
            if match is None:
                if _PARTIAL.fullmatch(self.buffer, position):
                    break
                position += 1
                if allow_interrupt and self.buffer[position] not in b"_[O":
                    self._key("esc")
                continue
            position = match.end()
            self._token(match, allow_interrupt)
        self.buffer = self.buffer[position:]

    def _token(self, match: re.Match, allow_interrupt: bool) -> None:
        if match["apc"] is not None:
            apc_body = match["apc"]
            ack = core.ACK_BODY_RE.match(apc_body)
            if ack:
                if self.ui_ack:
                    done = int(ack[1]) - self.serial
                    if 0 < done <= self.sent:
                        self.in_flight = min(self.in_flight, self.sent - done)
                return
            if allow_interrupt:
                touch = parse_touch_apc(apc_body)
                if touch is not None:
                    self._touch(touch)
            return
        if match["final"] == b"c":
            if not self.ui_ack:
                self.in_flight = max(0, self.in_flight - 1)
            return
        if not allow_interrupt:
            return
        if match["text"] is not None:
            for char in match["text"].decode("utf-8", "ignore"):
                if char == "\x03":
                    raise KeyboardInterrupt
                if char in _NAMED_KEYS or char.isprintable():
                    self._key(_NAMED_KEYS.get(char, char))
            return
        final = match["ss3"] or match["final"]
        if final in b"Mm" and match["params"]:
            mouse = core.SGR_MOUSE_PARAMS_RE.match(match["params"])
            if mouse:
                self._mouse(*map(int, mouse.groups()), final == b"M")
        elif final[0] in core.ARROW_MAP:
            self._key(core.ARROW_MAP[final[0]])

    def _key(self, key: str) -> None:
        if key in self.quit_keys:
            self.screen.quit()
        self.screen.keys.append(key)

    def _locate(self, column: int, row: int) -> tuple[float, float]:
        cell_width = cell_height = 1.0
        if self.pixel_mouse:
            cell_width = max(1.0, self.winsize[2] / self.winsize[0])
            cell_height = max(1.0, self.winsize[3] / self.winsize[1])
        x = ((column - 0.5) / cell_width - self.offset[0]) * DOTS_X
        y = ((row - 0.5) / cell_height - self.offset[1]) * DOTS_Y
        return (
            min(max(0.0, x), self.screen.width - 0.5),
            min(max(0.0, y), self.screen.height - 0.5),
        )

    def _locate_touch(
        self, px: float, py: float, width: float, height: float
    ) -> tuple[float, float]:
        nx = px / width if width > 0.0 else 0.0
        ny = py / height if height > 0.0 else 0.0
        x = (nx * self.winsize[0] - self.offset[0]) * DOTS_X
        y = (ny * self.winsize[1] - self.offset[1]) * DOTS_Y
        return (
            min(max(0.0, x), self.screen.width - 0.5),
            min(max(0.0, y), self.screen.height - 0.5),
        )

    def _touch(self, event: TouchEvent) -> None:
        now = self.clock()
        x, y = self._locate_touch(event.x, event.y, event.w, event.h)
        if event.state == "d":
            prev = self._touch_fingers.pop(event.id, None)
            if prev is not None:
                prev.up = True
            finger = Finger(event.id, x, y, down=True, up=False, down_time=now)
            self._touch_fingers[event.id] = finger
            self.screen.fingers.append(finger)
        elif event.state == "m":
            finger = self._touch_fingers.get(event.id)
            if finger is not None:
                finger.x, finger.y = x, y
            else:
                finger = Finger(event.id, x, y, down=True, up=False, down_time=now)
                self._touch_fingers[event.id] = finger
                self.screen.fingers.append(finger)
        elif event.state in ("u", "c"):
            finger = self._touch_fingers.pop(event.id, None)
            if finger is not None:
                finger.x, finger.y = x, y
                finger.up = True
                finger.cancelled = event.state == "c"

    def _mouse(self, button: int, column: int, row: int, pressed: bool) -> None:
        if button & 64:
            if button & 3 < 2:
                self.screen.scroll += 1 if button & 1 else -1
            return
        x, y = self._locate(column, row)
        if not pressed:
            if self.active is not None:
                self.active.x, self.active.y = x, y
                self.active.up = True
                self.active = None
        elif button & 32:
            if self.active is not None:
                self.active.x, self.active.y = x, y
        elif button & 3 == 0:
            if self.active is not None:
                self.active.up = True
            self.active = Finger(
                self.next_finger, x, y, down=True, up=False, down_time=self.clock()
            )
            self.next_finger += 1
            self.screen.fingers.append(self.active)

    def pump(self, timeout: float) -> None:
        for _ in range(64):
            data = self.terminal.read(timeout)
            if not data:
                break
            self.consume(data)
            timeout = 0.0
        if getattr(self.terminal, "input_eof", False):
            raise EOFError("terminal input closed")
        if (
            self.buffer == b"\x1b"
            and self.clock() - self.input_at >= ESCAPE_KEY_SECONDS
        ):
            self.buffer = b""
            self._key("esc")

    def _follow_size(self) -> None:
        now = self.clock()
        winsize = self.terminal.winsize()
        if winsize != self.winsize:
            self.winsize = winsize
            self.winsize_at = now
        elif self.winsize_at > -math.inf and now - self.winsize_at >= RESIZE_SETTLE_SECONDS:
            self.winsize_at = -math.inf
            columns, rows = self._grid()
            self.screen._resize(columns * DOTS_X, rows * DOTS_Y)
            for finger in self.screen.fingers:
                finger.up = True
            self.active = None
            self._touch_fingers.clear()
            self._make_encoder(columns, rows)

    def _packet(self) -> bytes:
        screen = self.screen
        raw = screen.to_bytes(self.gamma)
        if not self.native:
            packet = self.encoder.encode(raw, self.first)
        else:
            style = (0, 0, 0)
            if self.capabilities.ambient_bg:
                style = (
                    core.encode_bg_scale(screen.glow),
                    core.encode_dot_radius_pct(screen.dot_radius),
                    core.encode_hdr_peak(screen.hdr) if self.capabilities.hdr else 0,
                )
            encoder = self.encoder
            encoder.bg_scale, encoder.dot_radius_pct, encoder.hdr_peak = style
            encoder.effects = self.effects
            packet = encoder.encode(raw, self.first)
            if not self.first and style != self.style:
                fields = b",b=%d,d=%d" % style[:2]
                if self.capabilities.hdr:
                    fields += b",h=%d" % style[2]
                packet = packet.replace(b",m=", fields + b",m=", 1)
            self.style = style
        self.first = False
        return packet

    def _fence(self) -> bytes:
        if self.ui_ack:
            return core.apc(f"a=k,i={self.serial + self.sent}")
        return core.DA1_QUERY

    def _send(self, packet: bytes) -> None:
        self.sent += 1
        self.in_flight += 1
        self.terminal.write(packet + self._fence())

    def play(self) -> None:
        screen = self.screen
        previous = self.clock() - self.period
        due = self.clock()
        stalled_at = None
        t = 0.0
        while screen.running:
            now = self.clock()
            if self.in_flight >= core.MAX_IN_FLIGHT:
                if stalled_at is None:
                    stalled_at = now
                elif now - stalled_at >= core.ACK_TIMEOUT_SECONDS:
                    stalled_at = now
                    self.terminal.write(self._fence())
                self.pump(0.05)
                continue
            stalled_at = None
            self.pump(min(max(0.0, due - now), 0.05))
            now = self.clock()
            if now < due or not screen.running:
                continue
            due = due + self.period if now - due < self.period else now + self.period
            self._follow_size()
            screen.dt = min(max(now - previous, 1e-3), MAX_STEP_SECONDS)
            previous = now
            t += screen.dt
            for finger in screen.fingers:
                finger.dx = finger.x - finger._prev_x
                finger.dy = finger.y - finger._prev_y
                finger.age = max(0.0, now - finger.down_time)
            self.draw(screen, t)
            self._send(self._packet())
            screen.frame += 1
            screen.resized = False
            screen.keys.clear()
            screen.scroll = 0
            screen.fingers[:] = [f for f in screen.fingers if not f.up]
            for finger in screen.fingers:
                finger.down = False
                finger._prev_x = finger.x
                finger._prev_y = finger.y
                finger.dx = 0.0
                finger.dy = 0.0


def run(
    draw: Callable[[Screen, float], None],
    fps: float = 30.0,
    *,
    landscape: bool = False,
    glow: float = core.DEFAULT_BG_TINT,
    dot_radius: float = core.DEFAULT_DOT_RADIUS,
    gamma: float | None = 1.0,
    hdr: float | None = None,
    round_dots: bool = True,
    halftone: bool = False,
    no_fade: bool = False,
    quit_keys: Sequence[str] = ("q", "esc"),
) -> None:
    terminal = core.FdTerminal(sys.stdin.fileno(), sys.stdout.fileno())
    if not terminal.interactive:
        raise RuntimeError("lumadots needs an interactive terminal")

    def interrupt(signum, frame):
        raise KeyboardInterrupt

    previous = {}
    if threading.current_thread() is threading.main_thread():
        for sig in (signal.SIGTERM, signal.SIGHUP):
            previous[sig] = signal.signal(sig, interrupt)
    try:
        with core.TerminalSession(
            terminal, core.RawTermios(terminal.input_fd), alt_screen=True
        ) as session:
            capabilities = probe_luma(terminal)
            if landscape and (capabilities.orient or not capabilities.ok):
                session.auto_restore = True
                core.landscape_size(terminal)
            app = _App(
                draw,
                terminal,
                capabilities,
                fps,
                glow,
                dot_radius,
                gamma,
                quit_keys,
                hdr=hdr,
                round_dots=round_dots,
                halftone=halftone,
                no_fade=no_fade,
            )
            session.player = app
            try:
                terminal.write(app.mouse_on())
                app.play()
            finally:
                terminal.write(app.mouse_off())
    except KeyboardInterrupt:
        pass
    finally:
        for sig, handler in previous.items():
            signal.signal(sig, handler)
