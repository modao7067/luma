# Luma

Use Codex, Claude Code, OpenCode and other coding agents on an Android phone — powered by a custom native terminal, GPU display engine, persistent VT daemon, and native Compose Markdown & typesetting engine.

[![License: GPL-3.0-only](https://img.shields.io/badge/license-GPL--3.0--only-blue.svg)](LICENSE)
![Android 12+](https://img.shields.io/badge/Android-12%2B%20(API%2031)-3ddc84)
![ABI](https://img.shields.io/badge/ABI-arm64--v8a-lightgrey)

Luma runs unmodified coding-agent CLIs in an on-device Debian environment and turns their streams into native mobile conversations, approval sheets, sub-agent timelines and notifications. It does not bundle agents or accounts: install each CLI and sign in with your own account; each CLI keeps its own configuration.

## Features

### Multi-CLI Agent Workspace & Bridge Engine

- **10 CLIs in one session UI**: Codex, OpenCode, Claude Code, pi, DeepSeek Harness, Kimi Code, Antigravity (native adapter), Qoder CLI, Grok Build and CodeBuddy Code.
- **Incremental sync & sub-agents**: Delta line sync, on-demand sub-agent histories/previews (name, task, model, live state), background task tracking, plan review and an inline workspace picker for new sessions.
- **Reliable delivery & diagnostics**: Uncertain submissions stay visibly pending instead of silently resending; built-in local diagnostics (`LumaDiag`) export redacted, R8-mapped logs and bridge snapshots from Settings.
- **Tools & analytics**: Built-in browser controllable by agents, cross-session inspection, unified file browser/previewer with content sniffing, and modular multi-CLI usage & cost analytics.

### Custom Native Markdown, Typesetting, Media & Prism Glass UI

- **Self-developed native Markdown & typesetting engine**: Built directly on Compose without WebView or third-party Markdown/math renderers (`MarkdownDocument`, `NativeMarkdown`, `TypesetEngine`, `MarkdownTableLayout`, `MarkdownInlineMath`). Supports streaming incremental rendering, custom CJK/Latin line-breaking and justification, GFM tables with column sizing, inline & block LaTeX math, non-wrapping syntax-highlighted code blocks, intraline diffs, footnotes, images, PDFs, SVGs and video — with dynamic per-device GPU texture caps (`GL_MAX_TEXTURE_SIZE`).
- **Custom AGSL Prism Glass chrome**: API 33+ hardware-accelerated refraction and morphing glass shaders (`PrismGlass`, `LiquidChrome`, `MorphMenu`) engineered for cross-GPU safety (Adreno, Mali, Xclipse, PowerVR) with automatic API 31–32 and software-Canvas fallbacks.

### Custom Terminal, Persistent VT Daemon & GPU Dot-Matrix Engine

- **Ghostty VT core & bundled typography**: `libghostty-vt` v1.1.0 via JNI on a unified 1:2 cell grid, paired with 14 bundled fonts (Maple Mono, JetBrains Mono, CJK box-drawing, Nerd Font icons, math/music symbols and emoji, with zero system font fallback), full Kitty graphics, iTerm2 inline images, an animated cursor trail and unified Root/NoRoot extra-keys and window-grid chrome.
- **Persistent Root VT daemon (`luma_vtd`)**: Static-PIE `aarch64-linux-musl` headless `libghostty-vt` daemon over a binary v4 protocol with streaming `GHOSTSNP` snapshots, idle scrollback compression under a bounded memory budget, OSC 133/7501 semantic command/status tracking and cross-ABI compatibility fallback. Sessions survive app process death with full scrollback, images and media state without Shizuku or a foreground service.
- **Native RGB Dot-Matrix & Interactive Media Engine (`ESC _ L` v1 / V13)**:
  - **Single-pass FP16 AGSL GPU dot shader (`LumaDotShader`)** with zero-copy native NEON upload (`luma_dots_jni`), linear-light cross-seam box integration (eliminating non-integer grid moiré), seamless solid-pixel mode (`d=50`), flat-block dot merging, halftone sizing, sub-dot ambient glow and API 34+ Window HDR headroom arbitration (`LumaHdrWindow`) across sRGB, Display P3 and Extended sRGB — plus CPU software fallback (`LumaRgbDotsRenderer`).
  - **2×4 per-dot RGB & 1×2 geometric vector symbols** with in-place video frame updates (`a=f`), bounded Wuffs zlib decompression, 8 isolated client slots and GPU-batched per-dot 8-color Braille (`a=p`, `BrailleDotLayer`).
  - **Full interactive terminal I/O**: Raw pixel-grid multi-touch (`a=m`/`a=u`, `T=1`), foreground tactile haptics (`a=v`, `H=1`), low-latency native PCM `AudioTrack` streaming (`a=a`, `A=1`, 8–48 kHz s16le), phone-only immersive landscape (`a=o`), end-to-end render fences (`a=k`) and per-session temporary font/column scaling with optional integer dot-pitch lock (`a=s`, `S=1`, auto-restored on exit/reset).

### Try the terminal playground

Build the nine [Playground](tools/playground) programs inside Luma's ARM64 Linux environment. From the repository root, with the [build dependencies](tools/playground#build) installed:

```sh
make -C tools/playground -j2
git log --oneline -20 | tools/playground/build/dots-pet-next
```

Drag the slime or type to feed it. Press **Esc** to exit. See [what changed in 1.3.0](CHANGELOG.md).

### Dual On-Device Linux Runtimes

- **PRoot Debian (default, no Root)**: ARM64 Debian with Python, Git, Node.js and pnpm.
- **Root Chroot (optional)**: Switch in Environment settings on rooted devices for native chroot performance and `luma_vtd` persistence. Returning to PRoot requires clearing app data.

## Install

Download the APK from [Releases](../../releases/latest). Luma requires an ARM64 device running Android 12 (API 31) or later. GPU dot/glass shaders require Android 13+ (API 33+); window HDR requires Android 14+ (API 34+); all features degrade cleanly on Android 12 and software canvases.

## Build and test

Prerequisites: JDK 21, Android SDK platform 37.2, build-tools 37.0.0 and Python 3.11+. Rebuilding native libraries also requires NDK r27c and Zig 0.17.0.

A fresh clone can compile and run JVM tests. APK builds additionally need large inputs that are not stored in Git. `tools/bootstrap.py` restores fonts, pnpm and native sources, and rebuilds native binaries including the Root service launcher (`libluma_service_launch.so`, using `aarch64-linux-musl-gcc` / ARM64 `musl-gcc` or Zig 0.17.0) and the Ghostty JNI/VTD libraries (`libluma_vt_jni.so`, `libluma_vtd.so`). Download `debian-arm64.zip.xz` and `rootfs-manifest.json` from the [`rootfs-v1`](../../releases/tag/rootfs-v1) release and place them under `runtime/noroot/src/main/assets/` before bootstrapping and building the APK.

```sh
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
export JAVA_HOME=/path/to/jdk-21

./tools/luma verify --static
./gradlew :apps:gui:compileDebugKotlin :apps:gui:testDebugUnitTest
./tools/luma lint gui

python3 tools/bootstrap.py
LUMA_ONLINE=1 ./luma build gui
```

To rebuild only the PRoot executables with NDK r27c, run `python3 tools/build-native-proot.py`; `--ndk`, `--out-dir` and `--build-dir` override its defaults. Use `--package-sources-only` to regenerate the corresponding source archive without compiling.

The static gate checks tracked and untracked, non-ignored sources without requiring the Android SDK or downloaded artifacts. For UI interaction changes, also run `./tools/luma test-ui 'TEST_PATTERN'` and compare the relevant screens.

Before a release, run the full verification and delivery checks:

```sh
./tools/luma verify
./tools/luma build gui
python3 tools/delivery.py --target gui
```

Release APKs are signed only when the ignored `apps/gui/signing/luma-release.properties` file exists; otherwise the release build is unsigned. Do not commit signing material, credentials, APKs, build outputs or large binaries. External inputs belong in `artifacts/` and must be pinned in `tools/artifacts.lock.json`.

## Project map

```text
Compose UI + NativeMarkdown / TypesetEngine + PrismGlass
   └──► SessionController ──┬─► Codex / OpenCode clients ─────► CLI server
                            └─► NativeCliSession ─► cli_bridge ─► other CLIs
TerminalView + LumaDotShader / BrailleDotLayer / LumaHdrWindow / LumaAudioEngine
   └──► libghostty-vt + luma_dots_jni (JNI) ◄── PTY / luma_vtd ──► Debian (PRoot or Root Chroot)
```

| Path | Responsibility |
| --- | --- |
| `apps/gui` | Android app, Compose UI, custom native Markdown/typesetting/Prism Glass engines, sessions, CLI bridge, diagnostics, browser and JVM tests |
| `runtime/noroot` | Debian/PRoot installer and runtime, managed services and Shizuku integration |
| `runtime/root` | Root Chroot terminal runtime, `VtdBackend` v4 client and static-PIE service launcher |
| `backend/root` | Static-PIE headless `libghostty-vt` daemon (`luma_vtd`) and v3 compatibility keeper |
| `shared` | Terminal emulator, `TerminalView`, AGSL dot/braille shaders, HDR/audio/haptics engines, Ghostty JNI and shared UI |
| `gradle` | Version catalog and shared build conventions |
| `tools` | Bootstrap, native builds, static/runtime/GPU verification, tests and release validation |

The main session entry point is `apps/gui/app/src/main/java/io/github/modao7067/luma/gui/session/SessionController.kt`. CLI adapters live under `apps/gui/app/src/main/assets/cli_bridge/luma_cli/`; their focused tests are in `tools/tests/cli/`. Compose interaction tests are in `tools/tests/ui/compose/`, and Android GPU/VTD/terminal checks are in `tools/tests/ghostty/`.

## Contribute

Issues and focused pull requests are welcome in English or Chinese. Discuss large changes in an issue first, avoid unrelated reformatting and use [Conventional Commits](https://www.conventionalcommits.org/). Run the checks above before submitting.

New third-party code, fonts and icons must have a GPL-3.0-compatible license and be recorded in [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md). Preserve upstream copyright and license notices. Contributions are licensed under GPL-3.0-only; no CLA or sign-off is required.

## Security

Do not open a public issue for a vulnerability. Email **modao7067@gmail.com** with the affected component and version, device and Android version, Root-mode status, reproduction steps and expected impact. Security reports should receive an acknowledgement within seven days; allow reasonable time for a fix before public disclosure.

Only the latest release and the latest `main` commit receive security fixes. Vulnerabilities in third-party CLIs, Debian packages, Android or the Root solution should be reported to their respective maintainers.

## License

GNU GPL v3.0 only — see [`LICENSE`](LICENSE), [`NOTICE`](NOTICE) and [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md). Luma is independent and is not affiliated with or endorsed by any CLI vendor; product names and icons belong to their respective owners.

## Thanks

Built on [Termux](https://github.com/termux/termux-app) (via [Termix](https://github.com/jeffusion/Termix)), [Ghostty](https://github.com/ghostty-org/ghostty), [PRoot](https://proot-me.github.io/), [Debian](https://www.debian.org/), [Maple Mono](https://github.com/subframe7536/maple-font) and [compose-miuix-ui](https://github.com/compose-miuix-ui/miuix), along with the Android and Kotlin communities. See [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md) for component versions, provenance and maintenance notes.
