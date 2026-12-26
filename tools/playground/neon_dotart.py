#!/usr/bin/env python3
import argparse
import base64
import fcntl
import os
import re
import select
import shutil
import struct
import sys
import termios
import time
import numpy as np
from PIL import Image, ImageFilter

HERE = os.path.dirname(os.path.abspath(__file__))
DEFAULT_IMG = os.path.join(HERE, "neon_clean.png")
NATIVE_LATTICE_COLS = 171
DEFAULT_CELL_WH_RATIO = 0.5

LUMA_APC_QUERY = b"\x1b_Lv=1,a=q\x1b\\\x1b[c"
LUMA_APC_CHUNK_RAW = 3072
LUMA_MAX_DIM = 4096
LUMA_MAX_BYTES = 4 * 1024 * 1024
_DA1_RE = re.compile(rb"(?:\x1b\[|\x9b)\??[0-9;]*c")
_LUMA_APC_RE = re.compile(rb"\x1b_L([^\x1b\x07]*)\x1b\\")

BRAILLE_BITS = (
    (0x01, 0x08),
    (0x02, 0x10),
    (0x04, 0x20),
    (0x40, 0x80),
)

CELL_HALFTONE = np.array([
    [0.10, 0.56],
    [0.68, 0.28],
    [0.20, 0.78],
    [0.88, 0.42],
], dtype=np.float32)


def _write_all(fd: int, data: bytes) -> None:
    view = memoryview(data)
    written = 0
    while written < len(view):
        try:
            n = os.write(fd, view[written:])
        except InterruptedError:
            continue
        if n <= 0:
            break
        written += n


def _parse_luma_probe_reply(buf: bytes) -> set:
    da1 = _DA1_RE.search(buf)
    head = buf[:da1.start()] if da1 else buf
    for match in _LUMA_APC_RE.finditer(head):
        kv = {}
        for item in match.group(1).split(b","):
            if b"=" in item:
                k, v = item.split(b"=", 1)
                kv[k] = v
        if kv.get(b"v") == b"1" and kv.get(b"a") == b"q" and kv.get(b"ok") == b"1":
            return {
                tok.decode("ascii", "ignore")
                for tok in kv.get(b"l", b"").split(b":")
                if tok
            }
    return set()


def probe_luma_capabilities(timeout: float = 0.15) -> set:
    if not (sys.stdout.isatty() and sys.stdin.isatty()):
        return set()
    if (
        os.environ.get("TMUX")
        or os.environ.get("STY")
        or os.environ.get("ZELLIJ")
        or os.environ.get("ZELLIJ_SESSION_NAME")
    ):
        return set()
    term = os.environ.get("TERM", "")
    if term == "dumb" or term.startswith(("tmux", "screen")):
        return set()

    try:
        fd_in = sys.stdin.fileno()
        fd_out = sys.stdout.fileno()
    except (OSError, ValueError):
        return set()

    try:
        pgrp = os.tcgetpgrp(fd_in)
        if pgrp > 0 and pgrp != os.getpgrp():
            return set()
    except OSError:
        pass

    try:
        old_attr = termios.tcgetattr(fd_in)
    except termios.error:
        return set()

    new_attr = list(old_attr)
    new_attr[3] &= ~(termios.ECHO | termios.ECHONL | termios.ICANON | termios.IEXTEN)
    cc = list(old_attr[6])
    cc[termios.VMIN] = 0
    cc[termios.VTIME] = 0
    new_attr[6] = cc

    buf = bytearray()
    try:
        sys.stdout.flush()
        termios.tcsetattr(fd_in, termios.TCSANOW, new_attr)
        _write_all(fd_out, LUMA_APC_QUERY)
        deadline = time.monotonic() + timeout
        while len(buf) < 4096:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            try:
                ready, _, _ = select.select([fd_in], [], [], remaining)
            except InterruptedError:
                continue
            if not ready:
                break
            try:
                chunk = os.read(fd_in, 4096 - len(buf))
            except (InterruptedError, BlockingIOError):
                continue
            if not chunk:
                break
            buf.extend(chunk)
            if _DA1_RE.search(buf):
                break
    except OSError:
        return set()
    finally:
        try:
            termios.tcsetattr(fd_in, termios.TCSANOW, old_attr)
        except termios.error:
            pass

    return _parse_luma_probe_reply(bytes(buf))


def encode_luma_apc(payload: bytes, cols: int, rows: int, layout: str, block_id: int = 1) -> bytes:
    if not (1 <= cols <= LUMA_MAX_DIM and 1 <= rows <= LUMA_MAX_DIM):
        raise ValueError(f"Grid dimensions out of range: {cols}x{rows} (max {LUMA_MAX_DIM})")
    if layout == "2x4":
        expected = 24 * cols * rows
    elif layout == "1x2":
        expected = 8 * cols * rows
    else:
        raise ValueError(f"Unsupported layout: {layout}")

    total = len(payload)
    if total != expected:
        raise ValueError(f"Payload size mismatch: {total} != {expected}")
    if total > LUMA_MAX_BYTES:
        raise ValueError(f"Payload exceeds single-block limit: {total} > {LUMA_MAX_BYTES}")

    chunks = []
    seq = 0
    for off in range(0, total, LUMA_APC_CHUNK_RAW):
        end = off + LUMA_APC_CHUNK_RAW
        more = 1 if end < total else 0
        b64 = base64.b64encode(payload[off:end])
        if seq == 0:
            header = (
                f"\x1b_Lv=1,a=t,i={block_id},c={cols},r={rows},"
                f"l={layout},n=0,t={total},m={more};"
            ).encode("ascii")
        else:
            header = f"\x1b_Lv=1,a=t,i={block_id},n={seq},m={more};".encode("ascii")
        chunks.append(header + b64 + b"\x1b\\")
        seq += 1
    return b"".join(chunks)


def atkinson_dither(lum_2d: np.ndarray) -> np.ndarray:
    h, w = lum_2d.shape
    buf = lum_2d.astype(np.float32).copy()
    out = np.zeros((h, w), dtype=bool)
    for y in range(h):
        for x in range(w):
            old = buf[y, x]
            new = 1.0 if old >= 0.5 else 0.0
            out[y, x] = new > 0.5
            err = (old - new) * 0.125
            if x + 1 < w:
                buf[y, x + 1] += err
            if x + 2 < w:
                buf[y, x + 2] += err
            if y + 1 < h:
                if x - 1 >= 0:
                    buf[y + 1, x - 1] += err
                buf[y + 1, x] += err
                if x + 1 < w:
                    buf[y + 1, x + 1] += err
            if y + 2 < h:
                buf[y + 2, x] += err
    return out


def format_ansi_rows(rows_cells) -> str:
    out_lines = []
    for row in rows_cells:
        parts = []
        last_fg = None
        for ch, fg in row:
            if fg is None or ch == " " or ch == "\u2800":
                parts.append(ch)
                continue
            if fg != last_fg:
                parts.append(f"\x1b[38;2;{fg[0]};{fg[1]};{fg[2]}m{ch}")
                last_fg = fg
            else:
                parts.append(ch)
        if last_fg is not None:
            parts.append("\x1b[0m")
        out_lines.append("".join(parts))
    return "\n".join(out_lines)


def render_braille(clean: Image.Image, cols: int, cell_wh: float, color: bool = True) -> str:
    w_dots = cols * 2
    rows = max(4, int(round(cols * (clean.height / clean.width) * cell_wh)))
    h_dots = rows * 4

    im_sub = clean.resize((w_dots, h_dots), Image.Resampling.LANCZOS)
    im_fine = im_sub.filter(ImageFilter.UnsharpMask(radius=1.3, percent=195, threshold=1))
    im_sharp = im_fine.filter(ImageFilter.UnsharpMask(radius=3.5, percent=78, threshold=2))

    sub = np.array(im_sharp, dtype=np.float32)
    sub_base = np.array(im_sub, dtype=np.float32)
    lum = (0.299 * sub[:, :, 0] + 0.587 * sub[:, :, 1] + 0.114 * sub[:, :, 2]) / 255.0

    if not color:
        x = np.clip((lum - 0.088) / (0.68 - 0.088), 0.0, 1.0) ** 1.12
        x_curve = np.clip(0.88 * x + 0.12 * (3 * x * x - 2 * x * x * x), 0.0, 0.94)
        dots_on = atkinson_dither(x_curve)
        lines = []
        for r in range(rows):
            chars = []
            for c in range(cols):
                b = dots_on[r * 4:(r + 1) * 4, c * 2:(c + 1) * 2]
                code = 0x2800
                for dy in range(4):
                    for dx in range(2):
                        if b[dy, dx]:
                            code |= BRAILLE_BITS[dy][dx]
                chars.append(chr(code))
            lines.append("".join(chars))
        return "\n".join(lines)


    im_cell = clean.resize((cols, rows), Image.Resampling.LANCZOS)
    im_fine = im_cell.filter(ImageFilter.UnsharpMask(radius=1.2, percent=190, threshold=1))
    im_sharp = im_fine.filter(ImageFilter.UnsharpMask(radius=3.0, percent=75, threshold=2))
    cell_s = np.array(im_sharp, dtype=np.float32)
    cell_c = np.array(im_cell, dtype=np.float32)

    cells = []
    for r in range(rows):
        rc = []
        for c in range(cols):

            sub_peak = np.percentile(np.clip(sub[r * 4:(r + 1) * 4, c * 2:(c + 1) * 2], 0, 255), 80, axis=(0, 1))
            fg = 0.40 * cell_c[r, c] + 0.35 * np.clip(cell_s[r, c], 0, 255) + 0.25 * sub_peak

            fg_l = 0.299 * fg[0] + 0.587 * fg[1] + 0.114 * fg[2]
            fg_sat = fg_l + (fg - fg_l) * 1.65
            fg_norm = np.clip((fg_sat - 7.0) / 222.0, 0.0, 1.0)
            fg_glow = (fg_norm ** 0.68) * 255.0
            if float(fg_glow.max()) < 6.0:
                rc.append(("\u2800", None))
            else:
                fg_u8 = tuple(int(v) for v in np.clip(fg_glow, 16, 255))
                rc.append(("\u28ff", fg_u8))
        cells.append(rc)
    return format_ansi_rows(cells)


def render_heart_halftone(clean: Image.Image, cols: int, cell_wh: float) -> str:
    rows = max(4, int(round(cols * (clean.height / clean.width) * cell_wh)))
    im_sub = clean.resize((cols, rows), Image.Resampling.LANCZOS)
    im_fine = im_sub.filter(ImageFilter.UnsharpMask(radius=1.2, percent=185, threshold=1))
    im_sharp = im_fine.filter(ImageFilter.UnsharpMask(radius=3.0, percent=70, threshold=2))

    sub = np.array(im_sharp, dtype=np.float32)
    sub_base = np.array(im_sub, dtype=np.float32)
    lum = (0.299 * sub[:, :, 0] + 0.587 * sub[:, :, 1] + 0.114 * sub[:, :, 2]) / 255.0
    lum_n = np.clip((lum - 0.042) / (0.68 - 0.042), 0.0, 1.0)

    cells = []
    for r in range(rows):
        rc = []
        for c in range(cols):
            v = float(lum_n[r, c])
            rgb_c = sub_base[r, c]
            rgb_s = np.clip(sub[r, c], 0, 255)
            rgb = 0.5 * rgb_c + 0.5 * rgb_s

            if v < 0.065:
                g = "·"
            elif v < 0.165:
                g = "•"
            elif v < 0.295:
                g = "▾"
            elif v < 0.855:
                g = "♥"
            else:
                g = "+"

            fg_l = 0.299 * rgb[0] + 0.587 * rgb[1] + 0.114 * rgb[2]
            fg_sat = fg_l + (rgb - fg_l) * 1.60
            fg_norm = np.clip(fg_sat / 235.0, 0.0, 1.0)
            fg_glow = (fg_norm ** 0.68) * 255.0
            fg_u8 = tuple(int(x) for x in np.clip(fg_glow, 28, 255))
            rc.append((g, fg_u8))
        cells.append(rc)
    return format_ansi_rows(cells)


def render_braille_native(clean: Image.Image, cols: int, cell_wh: float):
    rows = max(4, int(round(cols * (clean.height / clean.width) * cell_wh)))
    w_dots = cols * 2
    h_dots = rows * 4

    im_sub = clean.resize((w_dots, h_dots), Image.Resampling.LANCZOS)
    im_fine = im_sub.filter(ImageFilter.UnsharpMask(radius=1.3, percent=195, threshold=1))
    im_sharp = im_fine.filter(ImageFilter.UnsharpMask(radius=3.5, percent=78, threshold=2))

    sub_base = np.asarray(im_sub, dtype=np.float32)
    sub_sharp = np.clip(np.asarray(im_sharp, dtype=np.float32), 0.0, 255.0)
    fg = 0.45 * sub_base + 0.55 * sub_sharp

    fg_l = 0.299 * fg[:, :, 0] + 0.587 * fg[:, :, 1] + 0.114 * fg[:, :, 2]
    fg_sat = fg_l[:, :, None] + (fg - fg_l[:, :, None]) * 1.65
    fg_norm = np.clip((fg_sat - 7.0) / 222.0, 0.0, 1.0)
    fg_glow = (fg_norm ** 0.68) * 255.0
    rgb_u8 = np.rint(np.clip(fg_glow, 0.0, 255.0)).astype(np.uint8)
    return rgb_u8.tobytes(), rows


def render_heart_native(clean: Image.Image, cols: int, cell_wh: float):
    rows = max(4, int(round(cols * (clean.height / clean.width) * cell_wh)))
    sub_rows = rows * 2

    im_sub = clean.resize((cols, sub_rows), Image.Resampling.LANCZOS)
    im_fine = im_sub.filter(ImageFilter.UnsharpMask(radius=1.2, percent=185, threshold=1))
    im_sharp = im_fine.filter(ImageFilter.UnsharpMask(radius=3.0, percent=70, threshold=2))

    rgb_c = np.asarray(im_sub, dtype=np.float32)
    rgb_s = np.clip(np.asarray(im_sharp, dtype=np.float32), 0.0, 255.0)
    lum = (0.299 * rgb_s[:, :, 0] + 0.587 * rgb_s[:, :, 1] + 0.114 * rgb_s[:, :, 2]) / 255.0
    lum_n = np.clip((lum - 0.042) / (0.68 - 0.042), 0.0, 1.0)


    sym = np.full((sub_rows, cols), 5, dtype=np.uint8)
    sym[lum_n < 0.855] = 4
    sym[lum_n < 0.295] = 3
    sym[lum_n < 0.165] = 2
    sym[lum_n < 0.065] = 1

    rgb = 0.5 * rgb_c + 0.5 * rgb_s
    fg_l = 0.299 * rgb[:, :, 0] + 0.587 * rgb[:, :, 1] + 0.114 * rgb[:, :, 2]
    fg_sat = fg_l[:, :, None] + (rgb - fg_l[:, :, None]) * 1.60
    fg_norm = np.clip(fg_sat / 235.0, 0.0, 1.0)
    fg_glow = (fg_norm ** 0.68) * 255.0
    rgb_u8 = np.rint(np.clip(fg_glow, 28.0, 255.0)).astype(np.uint8)

    out = np.empty((sub_rows, cols, 4), dtype=np.uint8)
    out[:, :, 0] = sym
    out[:, :, 1:4] = rgb_u8
    return out.tobytes(), rows


def query_tty_geometry():
    stdout_is_tty = False
    try:
        stdout_is_tty = os.isatty(sys.stdout.fileno())
    except (OSError, ValueError):
        pass
    for stream in (sys.stdout, sys.stdin, sys.stderr):
        try:
            fd = stream.fileno()
            if not os.isatty(fd):
                continue
            raw = fcntl.ioctl(fd, termios.TIOCGWINSZ, b"\x00" * 8)
            ws_row, ws_col, ws_xpixel, ws_ypixel = struct.unpack("HHHH", raw)
            if ws_col > 0 and ws_row > 0:
                if stdout_is_tty and stream is sys.stdout and ws_xpixel > 0 and ws_ypixel > 0:
                    cw = ws_xpixel / ws_col
                    ch = ws_ypixel / ws_row
                    return ws_col, ws_row, float(np.clip(cw / ch, 0.25, 0.85))
                return ws_col, ws_row, DEFAULT_CELL_WH_RATIO
        except OSError:
            continue
    ts = shutil.get_terminal_size((NATIVE_LATTICE_COLS, 76))
    return ts.columns, ts.lines, DEFAULT_CELL_WH_RATIO


def aurora():
    y, x = np.mgrid[:512, :768]
    band = y - 248 - 80 * np.sin(x / 130) - 32 * np.cos(x / 55)
    glow = np.exp(-np.abs(band) / 55)
    wave = (1 + np.sin(x / 74 + y / 90)) / 2
    rgb = np.stack((22 + 205 * wave, 226 - 148 * wave, 246 + 0 * wave), axis=-1)
    return Image.fromarray((rgb * glow[..., None] + (4, 5, 9)).astype(np.uint8))


def main():
    ap = argparse.ArgumentParser(description="Render images as high-resolution dot art")
    ap.add_argument("-m", "--mode", choices=("braille", "heart", "mono"), default="braille")
    ap.add_argument("--mono", action="store_true", help="Pure Unicode monochrome braille (alias for -m mono)")
    ap.add_argument("-w", "--cols", "--width", dest="cols", type=int, default=None, help="Output width in terminal columns")
    ap.add_argument("-n", "--native", action="store_true", help="Use a fixed width (171 cols)")
    ap.add_argument("-a", "--cell-aspect", type=float, default=None, help="Override cell width/height ratio")
    ap.add_argument("-i", "--image", default=DEFAULT_IMG if os.path.isfile(DEFAULT_IMG) else None, help="Source image path")
    proto = ap.add_mutually_exclusive_group()
    proto.add_argument("--ansi", action="store_true", help="Force legacy 24-bit ANSI output (skip APC probe)")
    proto.add_argument("--force-native", action="store_true", help="Force Luma native RGB APC stream output")
    args = ap.parse_args()

    if args.cols is not None and args.cols < 1:
        ap.error("Output width must be >= 1 column")

    mode = "mono" if args.mono else args.mode
    if mode == "mono" and args.force_native:
        ap.error("--mono / -m mono cannot be combined with --force-native")

    clean = Image.open(args.image).convert("RGB") if args.image else aurora()
    tty_cols, _, tty_cell_wh = query_tty_geometry()
    if args.native:
        cols = NATIVE_LATTICE_COLS
    elif args.cols is not None:
        cols = args.cols
    else:
        cols = max(28, tty_cols - 1)
    cell_wh = args.cell_aspect if (args.cell_aspect and args.cell_aspect > 0) else tty_cell_wh

    if mode == "mono":
        sys.stdout.write(render_braille(clean, cols, cell_wh, color=False) + "\n")
        return

    layout = "2x4" if mode == "braille" else "1x2"
    rows = max(4, int(round(cols * (clean.height / clean.width) * cell_wh)))
    bytes_per_cell = 24 if layout == "2x4" else 8
    fits_native = (
        1 <= cols <= LUMA_MAX_DIM
        and 1 <= rows <= LUMA_MAX_DIM
        and bytes_per_cell * cols * rows <= LUMA_MAX_BYTES
    )

    use_native = False
    if not args.ansi:
        if args.force_native:
            if not fits_native:
                ap.error(f"Grid {cols}x{rows} ({layout}) exceeds Luma native APC protocol limits")
            use_native = True
        elif fits_native and layout in probe_luma_capabilities():
            use_native = True

    if use_native:
        if layout == "2x4":
            payload, rows = render_braille_native(clean, cols, cell_wh)
        else:
            payload, rows = render_heart_native(clean, cols, cell_wh)
        stream = encode_luma_apc(payload, cols, rows, layout=layout, block_id=1)
        sys.stdout.flush()
        sys.stdout.buffer.write(stream)
        sys.stdout.buffer.flush()
        return

    if mode == "braille":
        out = render_braille(clean, cols, cell_wh, color=True)
    else:
        out = render_heart_halftone(clean, cols, cell_wh)
    sys.stdout.write(out + "\n")


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, BrokenPipeError):
        pass
