# Luma 1.3.0 — An interactive terminal playground

Feed your Git history to a translucent slime, stretch a playing video with two fingers, or turn a directory into a handheld game. The new [Playground](https://github.com/modao7067/luma/tree/main/tools/playground) includes nine programs you can build inside Luma, with C and Python libraries for making your own.

## Terminal and media

- Draw eight independently colored dots per terminal cell, switch to geometric symbols, or render selectable Braille text. Improved sampling reduces dark seams at fractional dot spacing.
- Play video with audio, switch to immersive landscape on phones, and try halftone dots or seamless pixels. HDR highlights are available on supported displays.
- Terminal programs can now track multiple fingers, request haptic feedback, and adjust the column count temporarily. Root sessions preserve more display state when you reconnect.

## Conversations and coding agents

- Markdown tables adapt to narrow screens. Inline math stays intact as replies stream in, and Chinese and Latin text wrap more naturally.
- Codex can show staged, unstaged, and untracked changes together. Outside Git repositories, it falls back to changes from the current turn when available.
- Improved background task tracking, subagent updates, and queued message delivery. Manually stopping Claude Code no longer leaves unfinished tools looking active.

## Diagnostics and reliability

- Export a redacted diagnostic report from Settings, or clear local logs there.
- Large image previews now respect the GPU's texture limit. Improved rendering fallbacks reduce black patches in images and glass effects on some devices.
