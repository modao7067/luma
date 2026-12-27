---
name: luma-dots
description: Build, preview offscreen, and run interactive dot-matrix terminal programs (*.dots.py) on Luma's native GPU RGB Dots engine.
---

# Luma Dots

Build interactive dot-matrix toys, animations, visualizers, and mini-games for Luma Terminal (`2x4` dots per cell, true-color GPU shader, multi-touch, haptics, audio, HDR, temporary font scaling).

## CLI

- `luma-dots capabilities --json`: check Python, `numpy`/`pillow`/`ffmpeg`, SDK path, and terminal state (`unprobed` when non-TTY, never opens `/dev/tty`).
- `luma-dots preview <file.dots.py> --out <shot.png> [--preset phone|landscape] [--grid CxR] [--frames 30] [--gesture none|tap|drag|pinch] [--events events.json] [--scale 1..4] [--json]`: run the exact `draw(s, t)` loop offscreen with virtual screen/clock/touch and write a dot-buffer PNG so you can visually inspect before handing off.
- `luma-dots run <file.dots.py> [-- ARG...]`: run in an interactive TTY (`PYTHONPATH` auto-wired to `/opt/luma/agent/dots/sdk`).
- `luma-dots examples [--json]` / `luma-dots run --example <id>`: inspect or run bundled static native demos (`dots-knead`, `dots-pet-next`, `dots-ripple`, `dots-life`, `dots-sand`, `luma-dotplay`).

## Minimal Program (`*.dots.py`)

Name deliverable single-file programs `*.dots.py` so Luma GUI `FilePreviewScreen` shows a one-tap `▶ Run` button in a dedicated terminal window.

```python
import math
import lumadots

def draw(s, t):
    s.clear((6, 8, 16))
    cx, cy = s.width * 0.5, s.height * 0.5
    s.circle(cx + math.cos(t * 2) * 24, cy + math.sin(t * 2) * 24, 14, (0, 220, 255))
    for f in s.fingers:
        s.light(f.x, f.y, 26, (255, 160, 40))
        if f.down:
            s.haptic(12, 160, lumadots.HAPTIC_CLICK)

if __name__ == "__main__":
    lumadots.run(draw, fps=30)
```

## Screen API (`s`) & `lumadots.run(...)`

- Geometry & frame: `s.width`, `s.height` (`2x4` dots per terminal cell), `s.frame`, `s.dt`, `s.resized`, `s.quit()`.
- Drawing (works offline with **pure stdlib Python** even without NumPy; uses fast float32 NumPy `s.px` `(H, W, 3)` when `numpy` is installed):
  - `s.clear((r, g, b))`, `s.fade(keep)`, `s.dot(x, y, rgb)`, `s.circle(x, y, radius, rgb)`, `s.line(x0, y0, x1, y1, rgb, width=1.0)`, `s.light(x, y, radius, rgb)`.
- Input & feedback:
  - `s.fingers` (`f.id`, `f.x`, `f.y`, `f.dx`, `f.dy`, `f.down`, `f.up`, `f.age`, `f.cancelled`), `s.taps`, `s.releases`, `s.keys` (`"up"`, `"down"`, `"left"`, `"right"`, `"enter"`, `"esc"`, `" "`, chars), `s.scroll`.
  - `s.haptic(duration_ms, strength=128, preset=0)` (`HAPTIC_CUSTOM/CLICK/HEAVY/DOUBLE/PURR`).
  - `s.glow`, `s.dot_radius` (`0.50` = seamless pixels), `s.hdr` (`None` or peak multiplier).
- `lumadots.run(draw, fps=30.0, *, landscape=False, scale=None, align_pitch=False, glow=0.10, dot_radius=0.46, gamma=1.0, hdr=None, round_dots=True, halftone=False, no_fade=False, quit_keys=("q", "esc"))`
  - `scale="max"` or `scale=<cols>` temporarily scales terminal font density (V13 `a=s`) and auto-restores on exit.

## Workflow & Environment Notes

1. Prefer pure `s.clear/dot/circle/line/light/fade` for zero-dependency portability on stock Debian 13; check `luma-dots capabilities --json` before using `s.px` (`python3-numpy`) or `Movie` (`ffmpeg`).
2. Default preview is phone portrait (`64x48` cells = `128x192` dots); scripts with `landscape=True` auto-preview in `96x32`. Always verify with `luma-dots preview` + inspect the PNG before replying.
3. Optional `--events` JSON array items: `{"frame": 10, "type": "touch_down|touch_move|touch_up|touch_cancel", "id": 1, "x": 0.5, "y": 0.5}`, `{"frame": 10, "type": "key", "key": "space"}`, `{"frame": 10, "type": "resize", "cols": 80, "rows": 40}`.
