from __future__ import annotations

import datetime as dt
import json
import os
import re
import shutil
import subprocess
from pathlib import Path
from typing import Any

from ..common import (
    _kill_probe_proc,
    _parse_ts_ms,
    _register_probe_proc,
    _safe_float,
    _tr,
    _unregister_probe_proc,
)
from .store import _make_window

def _resolve_agy_binary(home: Path) -> str | None:
    override = (os.environ.get("LUMA_AGY_BIN") or "").strip()
    if override:
        cand = Path(override).expanduser()
        if cand.is_file() and os.access(cand, os.X_OK):
            return str(cand)
        return None
    found = shutil.which("agy")
    if found:
        return found
    for candidate in (
        home / ".local" / "bin" / "agy",
        home / ".npm-global" / "bin" / "agy",
        home / ".local" / "share" / "pnpm" / "bin" / "agy",
        Path("/usr/local/bin/agy"),
        Path("/usr/bin/agy"),
    ):
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return None


def _has_antigravity_cli_dir(home: Path) -> bool:
    return (home / ".gemini" / "antigravity-cli").is_dir() or (home / ".gemini" / "antigravity").is_dir()


def _parse_agy_cli_usage(payload: Any) -> list[dict[str, Any]]:
    if not isinstance(payload, dict):
        return []
    cmd = payload.get("command")
    data = cmd.get("data") if isinstance(cmd, dict) and isinstance(cmd.get("data"), dict) else payload
    if not isinstance(data, dict):
        return []
    groups = data.get("groups")
    if not isinstance(groups, list):
        return []

    by_id: dict[str, dict[str, Any]] = {}
    for g in groups:
        if not isinstance(g, dict):
            continue
        g_name = str(g.get("name") or g.get("displayName") or "").strip()
        for b in g.get("buckets") or []:
            if not isinstance(b, dict) or b.get("disabled") is True:
                continue
            rem_frac = _safe_float(
                b.get("remaining_fraction") if "remaining_fraction" in b else b.get("remainingFraction")
            )
            if rem_frac is None:
                continue
            bid = str(b.get("id") or b.get("bucketId") or "").strip()
            if not bid:
                continue
            if bid.startswith("gemini-argon-"):
                family = g_name or "Gemini Argon"
            elif bid.startswith("gemini-"):
                family = "Gemini"
            elif bid.startswith("3p-"):
                family = "Claude & GPT"
            else:
                family = g_name or bid
            win_type = str(b.get("window") or "").strip().lower()
            if win_type == "weekly":
                dur_ms: int | None = 7 * 86_400_000
                win_lbl = _tr("每周", "Weekly")
            elif win_type == "5h":
                dur_ms = 5 * 3_600_000
                win_lbl = _tr("短期", "Session")
            else:
                dur_ms = None
                raw_name = re.sub(
                    r"(?i)\b(?:limits?|quotas?|windows?|remaining)\b|限额|配额|窗口|剩余",
                    "",
                    str(b.get("name") or b.get("displayName") or ""),
                ).strip()
                win_lbl = raw_name or _tr("短期", "Session")
            used_pct = max(0.0, min(100.0, (1.0 - rem_frac) * 100.0))
            raw_reset = b.get("reset_time") if "reset_time" in b else b.get("resetTime")
            reset_ms = _parse_ts_ms(raw_reset)
            reset_iso = (
                raw_reset.strip()
                if isinstance(raw_reset, str) and reset_ms is not None and reset_ms > 0
                else None
            )
            by_id[bid] = _make_window(
                bid,
                f"{family} · {win_lbl}",
                used_pct,
                reset_iso,
                dur_ms,
                group_label=family,
            )

    def _sort_key(w: dict[str, Any]) -> tuple[int, int, str]:
        wid = str(w.get("id") or "")
        if wid.startswith("gemini-") and not wid.startswith("gemini-argon-"):
            fam_rank = 0
        elif wid.startswith("gemini-argon-"):
            fam_rank = 1
        elif wid.startswith("3p-"):
            fam_rank = 2
        else:
            fam_rank = 3
        win_rank = 0 if wid.endswith("-5h") else (1 if wid.endswith("-weekly") else 2)
        return (fam_rank, win_rank, wid)

    return sorted(by_id.values(), key=_sort_key)


def _decode_json_output(text: str) -> Any:
    stripped = text.strip()
    if not stripped:
        return None
    try:
        return json.loads(stripped)
    except Exception:
        pass
    for line in reversed(stripped.splitlines()):
        cand = line.strip()
        if cand.startswith("{") and cand.endswith("}"):
            try:
                return json.loads(cand)
            except Exception:
                continue
    start = stripped.find("{")
    end = stripped.rfind("}")
    if 0 <= start < end:
        try:
            return json.loads(stripped[start : end + 1])
        except Exception:
            return None
    return None


def _probe_antigravity_limits(home: Path, timeout_sec: float = 18.0) -> dict[str, Any]:
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    agy_bin = _resolve_agy_binary(home)
    if not agy_bin or not _has_antigravity_cli_dir(home):
        return {
            "cli": "Antigravity",
            "planType": None,
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "unconfigured",
            "message": _tr("未检测到 Antigravity CLI 登录环境", "Antigravity CLI environment not detected"),
            "windows": [],
            "credits": None,
        }

    env = dict(os.environ)
    env["HOME"] = str(home)
    proc: subprocess.Popen[bytes] | None = None
    timed_out = False
    try:
        proc = subprocess.Popen(
            [agy_bin, "-p", "/usage", "--output-format", "json"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            cwd=str(home),
            env=env,
            start_new_session=True,
        )
        _register_probe_proc(proc)
        out_bytes, err_bytes = proc.communicate(timeout=timeout_sec)
    except subprocess.TimeoutExpired:
        timed_out = True
        return {
            "cli": "Antigravity",
            "planType": "Antigravity CLI",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr("Antigravity 限额查询超时，请稍后刷新重试", "Antigravity usage query timed out; refresh to retry"),
            "windows": [],
            "credits": None,
        }
    except Exception as exc:
        return {
            "cli": "Antigravity",
            "planType": "Antigravity CLI",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr(f"调用 Antigravity CLI 失败：{type(exc).__name__}", f"Failed to run Antigravity CLI: {type(exc).__name__}"),
            "windows": [],
            "credits": None,
        }
    finally:
        if proc is not None:
            _unregister_probe_proc(proc)
            if timed_out or proc.poll() is None:
                _kill_probe_proc(proc.pid, proc)
            for stream in (proc.stdin, proc.stdout, proc.stderr):
                if stream is not None:
                    try:
                        stream.close()
                    except Exception:
                        pass

    out_text = out_bytes.decode("utf-8", errors="replace")
    err_text = err_bytes.decode("utf-8", errors="replace")
    payload = _decode_json_output(out_text)
    windows = _parse_agy_cli_usage(payload) if isinstance(payload, dict) else []
    if windows:
        return {
            "cli": "Antigravity",
            "planType": "Antigravity CLI",
            "updatedAt": now_iso,
            "source": "live",
            "status": "ok",
            "message": None,
            "windows": windows[:10],
            "credits": None,
        }

    combined = f"{out_text}\n{err_text}".lower()
    if any(k in combined for k in ("login", "sign in", "unauthenticated", "unauthorized", "not logged in")):
        msg = _tr("Antigravity 登录已失效，请在 Antigravity 会话中重新登录", "Antigravity sign-in expired; sign in again in an Antigravity session")
    else:
        msg = _tr("无法通过 agy /usage 读取限额，请检查网络或重新登录", "Unable to read limits via agy /usage; check network or sign in again")
    return {
        "cli": "Antigravity",
        "planType": "Antigravity CLI",
        "updatedAt": now_iso,
        "source": "unavailable",
        "status": "error",
        "message": msg,
        "windows": [],
        "credits": None,
    }


def _has_antigravity_oauth(home: Path) -> bool:
    return bool(_has_antigravity_cli_dir(home) and _resolve_agy_binary(home))
