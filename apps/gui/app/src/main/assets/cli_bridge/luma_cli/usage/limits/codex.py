from __future__ import annotations

import datetime as dt
import json
import os
import select
import subprocess
import time
from pathlib import Path
from typing import Any

from ..common import (
    MAX_PROBE_RPC_BUFFER_BYTES,
    _kill_probe_proc,
    _register_probe_proc,
    _resolve_cli_binary,
    _safe_float,
    _safe_int,
    _tr,
    _unregister_probe_proc,
)
from .store import _iso_from_epoch_sec, _limit_result, _make_window

def _has_codex_oauth(home: Path) -> bool:
    codex_home = Path(os.environ.get("CODEX_HOME") or (home / ".codex"))
    auth_file = codex_home / "auth.json"
    if not auth_file.is_file():
        return False
    try:
        raw = json.loads(auth_file.read_text("utf-8"))
    except Exception:
        return False
    if not isinstance(raw, dict):
        return False
    mode = str(raw.get("auth_mode") or "").strip().lower()
    if mode in ("apikey", "api_key"):
        return False
    tokens = raw.get("tokens")
    if isinstance(tokens, dict):
        for key in ("access_token", "refresh_token", "accessToken", "refreshToken"):
            val = tokens.get(key)
            if isinstance(val, str) and val.strip():
                return True
    for key in ("access_token", "refresh_token", "accessToken", "refreshToken"):
        val = raw.get(key)
        if isinstance(val, str) and val.strip():
            return True
    return mode in ("chatgpt", "oauth")


def _recent_codex_session_files(sessions_dir: Path, limit: int = 8) -> list[Path]:
    if not sessions_dir.is_dir():
        return []
    found: list[Path] = []
    dirs_visited = 0

    def walk_desc(directory: Path) -> None:
        nonlocal dirs_visited
        if len(found) >= limit or dirs_visited >= 64:
            return
        dirs_visited += 1
        try:
            entries = list(os.scandir(directory))
        except OSError:
            return
        subdirs = sorted((e for e in entries if e.is_dir(follow_symlinks=False)), key=lambda e: e.name, reverse=True)
        jsonl_files = [Path(e.path) for e in entries if e.is_file(follow_symlinks=False) and e.name.endswith(".jsonl")]
        if jsonl_files:
            jsonl_files.sort(
                key=lambda p: (p.stat().st_mtime_ns if p.exists() else 0, p.name),
                reverse=True,
            )
            for p in jsonl_files:
                found.append(p)
                if len(found) >= limit:
                    return
        for sd in subdirs:
            walk_desc(Path(sd.path))
            if len(found) >= limit:
                return

    walk_desc(sessions_dir)
    return found[:limit]


def _resolve_codex_binary(home: Path) -> str | None:
    return _resolve_cli_binary(
        "codex",
        home,
        search_paths=(
            home / ".local" / "share" / "pnpm" / "bin" / "codex",
            home / ".npm-global" / "bin" / "codex",
            home / ".local" / "bin" / "codex",
            Path("/usr/local/bin/codex"),
            Path("/usr/bin/codex"),
        ),
    )


def _extract_codex_windows(rl: dict[str, Any], camel: bool = False) -> list[dict[str, Any]]:
    windows: list[dict[str, Any]] = []
    lbl_5h = _tr("短期", "Session")
    lbl_7d = _tr("每周", "Weekly")
    for key, default_label, default_mins in (("primary", lbl_5h, 300), ("secondary", lbl_7d, 10080)):
        slot = rl.get(key)
        if not isinstance(slot, dict):
            continue
        raw_used = (slot.get("usedPercent") if "usedPercent" in slot else slot.get("used_percent")) if camel else slot.get("used_percent")
        used_p = _safe_float(raw_used)
        if used_p is None:
            continue
        raw_mins = (slot.get("windowDurationMins") or slot.get("window_minutes")) if camel else slot.get("window_minutes")
        mins = _safe_int(raw_mins) or default_mins
        lbl = lbl_5h if mins == 300 else (lbl_7d if mins == 10080 else default_label)
        resets = (slot.get("resetsAt") or slot.get("resets_at")) if camel else slot.get("resets_at")
        resets_iso = resets if (camel and isinstance(resets, str)) else _iso_from_epoch_sec(resets)
        windows.append(_make_window(key, lbl, used_p, resets_iso, mins * 60_000))
    return windows


def _probe_codex_limits(home: Path) -> dict[str, Any]:
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    codex_home = Path(os.environ.get("CODEX_HOME") or (home / ".codex"))
    if not _has_codex_oauth(home):
        return _limit_result(
            "Codex",
            now_iso,
            status="unconfigured",
            message=_tr("未检测到 Codex OAuth 登录凭证", "Codex OAuth credentials not detected"),
        )

    def fallback_from_sessions() -> dict[str, Any] | None:
        sessions_dir = codex_home / "sessions"
        candidates = _recent_codex_session_files(sessions_dir, limit=8)
        for path in candidates:
            try:
                with open(path, "rb") as f:
                    st_size = os.fstat(f.fileno()).st_size
                    f.seek(max(0, st_size - 262144))
                    lines = f.read().splitlines()
                for raw_line in reversed(lines):
                    if b"rate_limits" not in raw_line:
                        continue
                    obj = json.loads(raw_line.decode("utf-8", errors="replace"))
                    payload = obj.get("payload") if isinstance(obj.get("payload"), dict) else {}
                    rl = payload.get("rate_limits")
                    if not isinstance(rl, dict):
                        continue
                    windows = _extract_codex_windows(rl, camel=False)
                    if windows:
                        plan = rl.get("plan_type")
                        return _limit_result(
                            "Codex",
                            obj.get("timestamp") or now_iso,
                            plan_type=str(plan) if plan else None,
                            source="session_fallback",
                            status="ok",
                            windows=windows,
                        )
            except Exception:
                continue
        return None

    codex_bin = _resolve_codex_binary(home)
    if codex_bin:
        try:
            proc = subprocess.Popen(
                [codex_bin, "app-server"],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                start_new_session=True,
            )
            _register_probe_proc(proc)
            try:
                deadline = time.monotonic() + 3.0
                pending = bytearray()

                def send(message: dict[str, Any]) -> None:
                    proc.stdin.write(json.dumps(message) + "\n")
                    proc.stdin.flush()

                def read_result(request_id: int) -> dict[str, Any]:
                    while True:
                        remaining = deadline - time.monotonic()
                        if remaining <= 0:
                            raise TimeoutError("Codex quota RPC timed out")
                        if b"\n" in pending:
                            line, _, rest = pending.partition(b"\n")
                            pending[:] = rest
                            try:
                                message = json.loads(line)
                            except (ValueError, UnicodeDecodeError):
                                continue
                            if not isinstance(message, dict) or message.get("id") != request_id:
                                continue
                            result = message.get("result")
                            if "error" in message or not isinstance(result, dict):
                                raise ValueError("Codex quota RPC failed")
                            return result
                        if len(pending) > MAX_PROBE_RPC_BUFFER_BYTES:
                            raise ValueError("Codex quota RPC response too large")
                        if not select.select([proc.stdout], [], [], remaining)[0]:
                            raise TimeoutError("Codex quota RPC timed out")
                        chunk = os.read(proc.stdout.fileno(), 65536)
                        if not chunk:
                            raise EOFError("Codex quota RPC closed before replying")
                        pending.extend(chunk)

                send({
                    "jsonrpc": "2.0",
                    "id": 1,
                    "method": "initialize",
                    "params": {"clientInfo": {"name": "luma-gui", "version": "1.0"}},
                })
                read_result(1)
                send({"jsonrpc": "2.0", "method": "initialized", "params": {}})
                send({"jsonrpc": "2.0", "id": 2, "method": "account/rateLimits/read", "params": {}})
                res = read_result(2)
                rl = res.get("rateLimits") if isinstance(res.get("rateLimits"), dict) else res
                windows = _extract_codex_windows(rl, camel=True)
                if windows:
                    plan = rl.get("planType") or rl.get("plan_type")
                    return _limit_result(
                        "Codex",
                        now_iso,
                        plan_type=str(plan) if plan else None,
                        source="live",
                        status="ok",
                        windows=windows,
                    )
            finally:
                _unregister_probe_proc(proc)
                for pipe in (proc.stdin, proc.stdout):
                    if pipe is not None:
                        try:
                            pipe.close()
                        except Exception:
                            pass
                _kill_probe_proc(proc.pid, proc, graceful_timeout=0.0, wait_timeout=0.2)
        except Exception:
            pass

    fb = fallback_from_sessions()
    if fb is not None:
        return fb

    return _limit_result(
        "Codex",
        now_iso,
        plan_type="ChatGPT OAuth",
        message=_tr("无法读取 Codex OAuth 实时限额，请检查网络或重新登录", "Unable to fetch live Codex OAuth limits; check network or sign in again"),
    )
