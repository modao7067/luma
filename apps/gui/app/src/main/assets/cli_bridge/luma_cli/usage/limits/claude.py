from __future__ import annotations

import datetime as dt
import json
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from .. import common
from ..common import _parse_ts_ms, _read_response_bytes, _safe_float, _tr
from .store import (
    _format_cooldown_wait,
    _make_window,
    _quota_cooldown_record,
    _quota_cooldown_remaining,
)

def _extract_claude_oauth(home: Path) -> dict[str, Any] | None:
    cred_paths = [
        home / ".claude" / ".credentials.json",
        home / ".config" / "claude" / ".credentials.json",
    ]
    for cp in cred_paths:
        if cp.is_file():
            try:
                d = json.loads(cp.read_text("utf-8"))
                if not isinstance(d, dict):
                    continue
                has_oauth_container = isinstance(d.get("claudeAiOauth"), dict)
                oauth = d["claudeAiOauth"] if has_oauth_container else d
                t = oauth.get("accessToken") or oauth.get("access_token")
                rt = oauth.get("refreshToken") or oauth.get("refresh_token")
                sub_type = oauth.get("subscriptionType") or oauth.get("plan")
                exp_ms = _parse_ts_ms(oauth.get("expiresAt") if "expiresAt" in oauth else oauth.get("expires_at"))
                exp_sec = (exp_ms / 1000.0) if exp_ms is not None else None
                if isinstance(t, str) and t.strip():
                    tok = t.strip()
                    if not has_oauth_container and tok.startswith("sk-ant-api"):
                        continue
                    return {
                        "token": tok,
                        "subscriptionType": str(sub_type) if sub_type else None,
                        "expiresAt": exp_sec,
                    }
                if has_oauth_container and isinstance(rt, str) and rt.strip():
                    return {
                        "token": "",
                        "subscriptionType": str(sub_type) if sub_type else None,
                        "expiresAt": exp_sec,
                    }
            except Exception:
                pass
    return None


def _probe_claude_limits(home: Path) -> dict[str, Any]:
    now_sec = time.time()
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    extracted = _extract_claude_oauth(home)
    if extracted is None:
        return {
            "cli": "Claude Code",
            "planType": None,
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "unconfigured",
            "message": _tr("未配置 Claude.ai OAuth 凭证（API Key 模式无订阅窗口限额）", "Claude.ai OAuth credentials not configured (API key mode has no subscription window limits)"),
            "windows": [],
            "credits": None,
        }
    token = str(extracted.get("token") or "").strip()
    sub_type = extracted.get("subscriptionType")
    exp_at = _safe_float(extracted.get("expiresAt"))
    if not token or (exp_at is not None and exp_at > 0 and exp_at <= now_sec):
        return {
            "cli": "Claude Code",
            "planType": sub_type or "Claude OAuth",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr("Claude OAuth 令牌已过期，请在 Claude Code 中重新登录", "Claude OAuth token expired; sign in again in Claude Code"),
            "windows": [],
            "credits": None,
        }

    cooldown_wait = _quota_cooldown_remaining("claude", token, now_sec)
    if cooldown_wait > 0:
        return {
            "cli": "Claude Code",
            "planType": str(sub_type) if sub_type else "Claude OAuth",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _format_cooldown_wait(cooldown_wait),
            "windows": [],
            "credits": None,
        }

    try:
        req = urllib.request.Request(
            "https://api.anthropic.com/api/oauth/usage",
            headers={
                "Authorization": f"Bearer {token}",
                "anthropic-beta": "oauth-2025-04-20",
                "Accept": "application/json",
                "User-Agent": "luma-usage/1",
            },
        )
        with common._urlopen_auth(req, timeout=3.5) as resp:
            body = json.loads(_read_response_bytes(resp).decode("utf-8"))
        if not isinstance(body, dict):
            raise ValueError("Invalid Claude usage payload")
        windows: list[dict[str, Any]] = []
        seen_ids: set[str] = set()
        mapping = [
            ("five_hour", _tr("短期", "Session"), 5 * 3_600_000),
            ("seven_day", _tr("每周", "Weekly"), 7 * 86_400_000),
            ("seven_day_sonnet", _tr("每周 · Sonnet", "Weekly · Sonnet"), 7 * 86_400_000),
            ("seven_day_opus", _tr("每周 · Opus", "Weekly · Opus"), 7 * 86_400_000),
            ("seven_day_oauth_apps", _tr("每周 · OAuth 应用", "Weekly · OAuth Apps"), 7 * 86_400_000),
        ]
        for key, label, dur_ms in mapping:
            slot = body.get(key)
            if isinstance(slot, dict) and _safe_float(slot.get("utilization")) is not None:
                seen_ids.add(key)
                windows.append(
                    _make_window(
                        key,
                        label,
                        float(slot["utilization"]),
                        slot.get("resets_at"),
                        dur_ms,
                    )
                )
        raw_limits = body.get("limits")
        if isinstance(raw_limits, list):
            for idx, item in enumerate(raw_limits):
                if not isinstance(item, dict):
                    continue
                util = _safe_float(item.get("utilization"))
                if util is None:
                    continue
                lim_type = str(item.get("type") or "").strip().lower()
                family = str(item.get("model_family") or item.get("scope") or "").strip()
                if lim_type == "five_hour":
                    wid, label, dur_ms = "five_hour", _tr("短期", "Session"), 5 * 3_600_000
                elif lim_type == "seven_day":
                    wid, label, dur_ms = "seven_day", _tr("每周", "Weekly"), 7 * 86_400_000
                elif lim_type == "weekly_scoped" and family:
                    wid = f"seven_day_{family.lower()}"
                    label = f"{_tr('每周', 'Weekly')} · {family.title()}"
                    dur_ms = 7 * 86_400_000
                else:
                    wid = f"limit_{idx}"
                    label = family.title() if family else _tr("限额", "Limit")
                    dur_ms = None
                if wid in seen_ids:
                    continue
                seen_ids.add(wid)
                windows.append(_make_window(wid, label, util, item.get("resets_at"), dur_ms))
        credits = None
        extra = body.get("extra_usage")
        if isinstance(extra, dict) and extra.get("is_enabled"):
            used_c = _safe_float(extra.get("used_credits"))
            limit_c = _safe_float(extra.get("monthly_limit"))
            if used_c is not None:
                credits = {
                    "label": _tr("额外用量额度", "Extra usage credits"),
                    "used": round(used_c / 100.0, 2),
                    "limit": round(limit_c / 100.0, 2) if limit_c else None,
                    "remaining": round(max(0.0, (limit_c - used_c) / 100.0), 2) if limit_c else None,
                    "unit": "USD",
                }
        return {
            "cli": "Claude Code",
            "planType": str(sub_type) if sub_type else "Claude OAuth",
            "updatedAt": now_iso,
            "source": "live",
            "status": "ok",
            "message": None,
            "windows": windows,
            "credits": credits,
        }
    except urllib.error.HTTPError as he:
        code = he.code
        hdrs = he.headers
        try:
            he.close()
        except Exception:
            pass
        if code == 429:
            wait_sec = _quota_cooldown_record("claude", token, hdrs, now_sec)
            msg = _format_cooldown_wait(wait_sec)
        elif code in (401, 403):
            msg = _tr("Claude OAuth 令牌已失效或无权限，请在 Claude Code 中重新登录", "Claude OAuth token expired or unauthorized; sign in again in Claude Code")
        else:
            msg = _tr(f"读取限额失败：HTTP {code}", f"Failed to read limits: HTTP {code}")
        return {
            "cli": "Claude Code",
            "planType": str(sub_type) if sub_type else "Claude OAuth",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": msg,
            "windows": [],
            "credits": None,
        }
    except Exception as exc:
        return {
            "cli": "Claude Code",
            "planType": str(sub_type) if sub_type else None,
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr(f"读取限额失败：{type(exc).__name__}", f"Failed to read limits: {type(exc).__name__}"),
            "windows": [],
            "credits": None,
        }


def _has_claude_oauth(home: Path) -> bool:
    return _extract_claude_oauth(home) is not None
