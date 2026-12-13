from __future__ import annotations

import datetime as dt
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

from .. import common
from ..common import _read_response_bytes, _safe_float, _tr
from .store import (
    QUOTA_COOLDOWN_DEFAULT_SECONDS,
    _format_cooldown_wait,
    _make_window,
    _quota_cooldown_record,
    _quota_cooldown_remaining,
)

OPENCODE_GO_USAGE_URL = "https://opencode.ai/zen/go/v1/usage"


def _opencode_data_dir(home: Path) -> Path:
    return Path(os.environ.get("XDG_DATA_HOME") or (home / ".local" / "share")) / "opencode"


def _is_default_opencode_console(raw_server: Any) -> bool:
    if raw_server is None:
        return True
    if not isinstance(raw_server, str):
        return False
    parsed = urllib.parse.urlparse(raw_server.strip())
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        return False
    return f"{parsed.scheme}://{parsed.netloc}{parsed.path.rstrip('/')}" == "https://opencode.ai/console"


def _read_opencode_go_tokens(home: Path) -> list[str]:
    base_dir = _opencode_data_dir(home)
    inline_auth = os.environ.get("OPENCODE_AUTH_CONTENT")
    raw_auth = inline_auth or ""
    if not raw_auth:
        auth_file = base_dir / "auth.json"
        if auth_file.is_file():
            try:
                raw_auth = auth_file.read_text("utf-8")
            except (OSError, UnicodeError):
                raw_auth = ""

    file_token: str | None = None
    if raw_auth:
        try:
            auth_doc = json.loads(raw_auth)
            entry = auth_doc.get("opencode-go") if isinstance(auth_doc, dict) else None
            if isinstance(entry, dict) and entry.get("type") == "api":
                cand = entry.get("key")
                if isinstance(cand, str) and cand.strip():
                    file_token = cand.strip()
        except Exception:
            pass
    if not file_token:
        env_tok = (os.environ.get("OPENCODE_API_KEY") or "").strip()
        if env_tok:
            file_token = env_tok

    db_tokens: dict[str, str | None] = {}
    db_name = os.environ.get("OPENCODE_DB") or "opencode.db"
    if not inline_auth and db_name != ":memory:":
        db_path = (base_dir / db_name).resolve()
        if db_path.is_file():
            try:
                with common._open_readonly_sqlite(db_path, timeout=1.5) as con:
                    exists = con.execute(
                        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='credential'"
                    ).fetchone()
                    if exists:
                        rows = con.execute(
                            "SELECT integration_id, value FROM credential "
                            "WHERE integration_id IN ('opencode', 'opencode-go') AND active IS NOT 0 "
                            "ORDER BY active DESC, time_created DESC, id DESC"
                        ).fetchall()
                        for integ_id, raw_val in rows:
                            if integ_id in db_tokens:
                                continue
                            parsed_tok: str | None = None
                            if isinstance(raw_val, str):
                                try:
                                    rec = json.loads(raw_val)
                                except Exception:
                                    rec = None
                                if isinstance(rec, dict) and rec.get("type") == "key":
                                    meta = rec.get("metadata")
                                    server_ok = True if meta is None else (
                                        isinstance(meta, dict) and _is_default_opencode_console(meta.get("server"))
                                    )
                                    if server_ok and isinstance(rec.get("key"), str) and rec["key"].strip():
                                        parsed_tok = rec["key"].strip()
                            db_tokens[integ_id] = parsed_tok
            except Exception:
                db_tokens = {}

    result: list[str] = []
    seen: set[str] = set()
    for tok in (db_tokens.get("opencode"), db_tokens.get("opencode-go"), file_token):
        if isinstance(tok, str) and tok and tok not in seen:
            seen.add(tok)
            result.append(tok)
    return result


def _probe_opencode_limits(home: Path, tokens: list[str] | None = None) -> dict[str, Any]:
    now_sec = time.time()
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    resolved = tokens if tokens is not None else _read_opencode_go_tokens(home)
    if not resolved:
        return {
            "cli": "OpenCode",
            "planType": None,
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "unconfigured",
            "message": None,
            "windows": [],
            "credits": None,
        }

    try:
        body: Any = None
        min_cooldown: int | None = None
        candidates: list[str] = []
        for tok in resolved:
            wait_sec = _quota_cooldown_remaining("opencode", tok, now_sec)
            if wait_sec > 0:
                min_cooldown = wait_sec if min_cooldown is None else min(min_cooldown, wait_sec)
            else:
                candidates.append(tok)
        if not candidates:
            return {
                "cli": "OpenCode",
                "planType": "Go",
                "updatedAt": now_iso,
                "source": "unavailable",
                "status": "error",
                "message": _format_cooldown_wait(min_cooldown or QUOTA_COOLDOWN_DEFAULT_SECONDS),
                "windows": [],
                "credits": None,
            }

        for idx, tok in enumerate(candidates):
            req = urllib.request.Request(
                OPENCODE_GO_USAGE_URL,
                headers={
                    "Authorization": f"Bearer {tok}",
                    "Accept": "application/json",
                    "User-Agent": "luma-usage/1",
                },
            )
            try:
                with common._urlopen_auth(req, timeout=4.0) as resp:
                    body = json.loads(_read_response_bytes(resp).decode("utf-8"))
                break
            except urllib.error.HTTPError as exc:
                status_code = exc.code
                hdrs = exc.headers
                try:
                    exc.close()
                except Exception:
                    pass
                if status_code == 429:
                    wait_sec = _quota_cooldown_record("opencode", tok, hdrs, now_sec)
                    return {
                        "cli": "OpenCode",
                        "planType": "Go",
                        "updatedAt": now_iso,
                        "source": "unavailable",
                        "status": "error",
                        "message": _format_cooldown_wait(wait_sec),
                        "windows": [],
                        "credits": None,
                    }
                if status_code in (401, 403) and idx + 1 < len(candidates):
                    continue
                if status_code == 403:
                    return {
                        "cli": "OpenCode",
                        "planType": None,
                        "updatedAt": now_iso,
                        "source": "unavailable",
                        "status": "unconfigured",
                        "message": None,
                        "windows": [],
                        "credits": None,
                    }
                return {
                    "cli": "OpenCode",
                    "planType": "Go",
                    "updatedAt": now_iso,
                    "source": "unavailable",
                    "status": "error",
                    "message": _tr(
                        f"读取 OpenCode Go 限额失败：HTTP {status_code}",
                        f"Failed to read OpenCode Go limits: HTTP {status_code}",
                    ),
                    "windows": [],
                    "credits": None,
                }

        usage = body.get("usage") if isinstance(body, dict) else None
        if not isinstance(usage, dict):
            raise ValueError("Invalid OpenCode Go usage payload")

        windows: list[dict[str, Any]] = []
        for field_name, wid, label, dur_ms in (
            ("rolling", "go_rolling", _tr("短期", "Session"), 5 * 3_600_000),
            ("weekly", "go_weekly", _tr("每周", "Weekly"), 7 * 86_400_000),
            ("monthly", "go_monthly", _tr("每月", "Monthly"), None),
        ):
            slot = usage.get(field_name)
            if not isinstance(slot, dict):
                continue
            pct = _safe_float(slot.get("percent"))
            if pct is None:
                continue
            raw_reset = slot.get("resetsAt")
            resets_at = raw_reset.strip() if isinstance(raw_reset, str) and raw_reset.strip() else None
            windows.append(_make_window(wid, label, pct, resets_at, dur_ms))

        if not windows:
            raise ValueError("No OpenCode Go usage windows")

        return {
            "cli": "OpenCode",
            "planType": "Go",
            "updatedAt": now_iso,
            "source": "live",
            "status": "ok",
            "message": None,
            "windows": windows,
            "credits": None,
        }
    except Exception as exc:
        return {
            "cli": "OpenCode",
            "planType": "Go",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr(
                f"读取 OpenCode Go 限额失败：{type(exc).__name__}",
                f"Failed to read OpenCode Go limits: {type(exc).__name__}",
            ),
            "windows": [],
            "credits": None,
        }


def _has_opencode_go_auth(home: Path) -> bool:
    return bool(_read_opencode_go_tokens(home))
