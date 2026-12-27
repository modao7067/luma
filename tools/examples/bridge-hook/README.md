# CLI Bridge Hook Example: Reasoning Summary Translator

This optional example shows how to use Luma's minimal bridge startup hook (`main.py`) to translate English reasoning summaries into Chinese on the fly for all bridged CLIs (Antigravity, Claude Code, DeepSeek Harness, Kimi Code, Pi, Qoder CLI, Grok Build, CodeBuddy Code; Codex and OpenCode connect directly without the Python bridge).

When `~/.luma/bridge_hook.py` is not present, Luma performs a single startup file check and incurs zero runtime overhead.

## Quick Setup (Public Debian PRoot or Root Linux)

1. Copy the example scripts into `~/.luma/` inside Luma's Linux environment:

```bash
mkdir -p ~/.luma/bridge-hook
cp bridge_hook.py reasoning_translate.py ~/.luma/bridge-hook/
ln -sf ~/.luma/bridge-hook/bridge_hook.py ~/.luma/bridge_hook.py
chmod 600 ~/.luma/bridge-hook/bridge_hook.py ~/.luma/bridge-hook/reasoning_translate.py
```

2. Create your private config file `~/.luma/reasoning-translate.json` from `reasoning-translate.example.json`:

```bash
cp reasoning-translate.example.json ~/.luma/reasoning-translate.json
chmod 600 ~/.luma/reasoning-translate.json
```

3. Edit `~/.luma/reasoning-translate.json`, set `"enabled": true`, and fill in your own provider/model/API key (or set `"apiKeyEnv"` to read from an environment variable).

4. Restart the CLI bridge (or let it idle-exit and reconnect).

## Hook Discovery & Safety Rules

`main.py` checks these locations once at bridge startup (first match wins):

1. `LUMA_BRIDGE_HOOK` environment variable (set to `0` or `off` to disable)
2. `<session_dir>/../bridge_hook.py` (e.g. `/opt/luma/agent/bridge_hook.py` in Debian PRoot)
3. `~/.luma/bridge_hook.py` (e.g. `/root/.luma/bridge_hook.py`)

Only regular, non-world-writable files owned by root, the current user, or the session/home directory owner are loaded. Any hook error fails open without affecting bridge startup.

## Key Configuration Options

- `provider`: `"gemini"` (Google AI Studio / Gemini API), `"openai"` (any OpenAI-compatible `/chat/completions` endpoint), or `"google_cloud_tllm"` (Google Cloud Translation API v3 `general/translation-llm`).
- `holdMode`: `"strict"` hides untranslated English paragraphs briefly (up to `holdTimeoutSec`) until Chinese arrives; `"replace"` shows English immediately and swaps to Chinese in place.
- `onlyActiveViewed`: `true` by default so only the foreground session actively viewed by the GUI triggers translation; background and idle old sessions never spend API calls.
- `historyMaxAgeSec`: rows finished longer ago than this (default `120` seconds) only use the local disk cache (`~/.luma/reasoning-translate-cache.json`) and are never fetched.
