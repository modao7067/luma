# Luma Playground

Feed a slime from a Unix pipe, turn a video into jelly, or play through a directory. These are Linux terminal programs. Build them in Luma's ARM64 Debian or Ubuntu shell; no Android SDK or APK rebuild is needed.

## Build

Install the build and media dependencies from your distribution. On Debian or Ubuntu, run as the package administrator:

```sh
apt install build-essential clang llvm pkg-config libpng-dev zlib1g-dev libdeflate0 ffmpeg
```

From the repository root:

```sh
cd tools/playground
make -j2
git log --oneline -20 | ./build/dots-pet-next
```

Type a few more letters, drag the slime around, then pull it apart with two fingers. **Esc** or **Ctrl+C** exits; the slime eats `q`. The examples below also run from this directory. Replace the sample filenames with your own files.

## Try all nine

| Command | Try this |
| --- | --- |
| `./build/dots-pet-next` | Feed the slime letters and numbers to change its tint. |
| `./build/dots-pet` | Pet Lumi, throw a ball with **b**, or offer a treat with **f**. |
| `./build/dots-sand -m star` | Tap to scatter the picture; tap again to reassemble it. |
| `./build/dots-knead clip.mp4` | Stretch the video. **Space** toggles between clay and elastic motion. |
| `./build/dots-ripple photo.jpg` | Tap to send ripples across the image. |
| `./build/dots-life` | Seed new cells by touch. **Space** starts a fresh population. |
| `./build/luma-pocket native` | Play a handheld shooter. File names and sizes define the level; the files are never modified. |
| `./build/neon-dotart -i photo.jpg -m heart` | Print a still image in the scrollback. Omit `-i photo.jpg` for a sample. |
| `./build/luma-dotplay -L clip.mp4` | Watch in landscape with sound. Try `--halftone`, `--dot-radius 0.50`, or `-m braille`. |

Sand, knead, ripples, and life also work without media. Run each program with `--help` for controls. Use a direct Luma terminal for per-dot color, raw multi-touch, sound, and haptics. The player and image viewer support `--ansi` for terminals without native dot rendering.

## Make a toy

Install `python3 python3-numpy python3-pil` for the Python clients and tests. Save this as a Python file next to `lumadots.py` and run it interactively with `python3`. Drag a finger to paint a fading trail:

```python
from lumadots import run

def draw(screen, t):
    screen.fade(0.9)
    for finger in screen.fingers:
        screen.circle(finger.x, finger.y, 6, (255, 90, 60))

run(draw)
```

For C, see [lumadots.h](native/lumadots.h) and [dots_life.c](native/dots_life.c). The default build targets generic ARM64 with NEON. Use `make -B -j2 CPU=native` for a build tuned to the current device.

## Test

Run `make test` to check the Python and native implementations, including synthetic media, pseudo-terminal interaction, and frame parity. Tests that reconnect to a real terminal daemon run when the repository's ARM64 Root VTD binary is built. For the additional playback and audio checks with that daemon, run `python3 -B test_dotplay_vtd.py`.
