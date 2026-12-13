from __future__ import annotations

import datetime as dt
import json
import os
import re
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from .. import common
from ..common import _parse_ts_ms, _read_response_bytes, _safe_float, _safe_int, _tr, _validate_http_url
from .store import (
    _format_cooldown_wait,
    _iso_from_epoch_sec,
    _make_window,
    _quota_cooldown_record,
    _quota_cooldown_remaining,
)

def _extract_kimi_oauth(home: Path) -> dict[str, Any] | None:
    default_base = (os.environ.get("KIMI_CODE_BASE_URL") or "https://api.kimi.com/coding/v1").strip().rstrip("/")

    roots: list[Path] = []
    for raw_root in (
        os.environ.get("KIMI_SHARE_DIR"),
        str(home / ".kimi"),
        os.environ.get("KIMI_CODE_HOME"),
        str(home / ".kimi-code"),
    ):
        if not raw_root:
            continue
        p = Path(raw_root).expanduser()
        if p not in roots and p.is_dir():
            roots.append(p)

    for root in roots:
        base_url = default_base
        cfg_api_key = ""
        toml_path = root / "config.toml"
        if toml_path.is_file():
            try:
                import tomllib
                cfg = tomllib.loads(toml_path.read_text("utf-8"))
                providers = cfg.get("providers") if isinstance(cfg, dict) and isinstance(cfg.get("providers"), dict) else {}
                for pk, pv in providers.items():
                    if not isinstance(pv, dict):
                        continue
                    b_url = str(pv.get("base_url") or "").strip().rstrip("/")
                    if "kimi-code" in str(pk).lower() or "/coding" in b_url:
                        if b_url:
                            base_url = b_url
                        ak = str(pv.get("api_key") or "").strip()
                        if ak:
                            cfg_api_key = ak
                        break
            except Exception:
                pass

        cred_file = root / "credentials" / "kimi-code.json"
        if cred_file.is_file():
            try:
                raw_cred = json.loads(cred_file.read_text("utf-8"))
            except Exception:
                raw_cred = None
            if isinstance(raw_cred, dict):
                acc = str(raw_cred.get("access_token") or "").strip()
                has_ref = bool(str(raw_cred.get("refresh_token") or "").strip())
                exp_ms = _parse_ts_ms(raw_cred.get("expires_at"))
                exp = (exp_ms / 1000.0) if exp_ms is not None else _safe_float(raw_cred.get("expires_at"))
                if acc or has_ref:
                    return {
                        "accessToken": acc,
                        "expiresAt": exp,
                        "baseUrl": base_url,
                    }

        if cfg_api_key:
            return {
                "accessToken": cfg_api_key,
                "expiresAt": None,
                "baseUrl": base_url,
            }
    env_key = (os.environ.get("KIMI_CODE_API_KEY") or "").strip()
    if env_key:
        return {
            "accessToken": env_key,
            "expiresAt": None,
            "baseUrl": default_base,
        }
    return None


def _kimi_reset_iso(data: dict[str, Any], now_sec: float) -> str | None:
    for key in ("reset_at", "resetAt", "reset_time", "resetTime"):
        val = data.get(key)
        if isinstance(val, str) and val.strip():
            ts_ms = _parse_ts_ms(val)
            if ts_ms is not None:
                return _iso_from_epoch_sec(ts_ms / 1000.0)
    for key in ("reset_in", "resetIn", "ttl"):
        sec = _safe_float(data.get(key))
        if sec is not None and sec > 0:
            return _iso_from_epoch_sec(now_sec + sec)
    return None


def _probe_kimi_limits(home: Path) -> dict[str, Any]:
    now_sec = time.time()
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    auth = _extract_kimi_oauth(home)
    if auth is None:
        return {
            "cli": "Kimi Code",
            "planType": None,
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "unconfigured",
            "message": _tr("未检测到 Kimi Code 登录凭证", "Kimi Code credentials not detected"),
            "windows": [],
            "credits": None,
        }
    token = str(auth.get("accessToken") or "").strip()
    exp_at = _safe_float(auth.get("expiresAt"))
    if not token or (exp_at is not None and exp_at > 0 and exp_at <= now_sec):
        return {
            "cli": "Kimi Code",
            "planType": "Kimi Code",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr("Kimi Code OAuth 令牌已过期，请在 Kimi Code 中重新登录", "Kimi Code OAuth token expired; sign in again in Kimi Code"),
            "windows": [],
            "credits": None,
        }

    cooldown_wait = _quota_cooldown_remaining("kimi", token, now_sec)
    if cooldown_wait > 0:
        return {
            "cli": "Kimi Code",
            "planType": "Kimi Code",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _format_cooldown_wait(cooldown_wait),
            "windows": [],
            "credits": None,
        }

    safe_base = _validate_http_url(auth.get("baseUrl") or "https://api.kimi.com/coding/v1")
    if safe_base is None:
        return {
            "cli": "Kimi Code",
            "planType": "Kimi Code",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr("Kimi Code 接口地址无效", "Invalid Kimi Code base URL"),
            "windows": [],
            "credits": None,
        }
    base_url = safe_base.rstrip("/")
    try:
        req = urllib.request.Request(
            f"{base_url}/usages",
            headers={
                "Authorization": f"Bearer {token}",
                "Accept": "application/json",
                "User-Agent": "luma-usage/1",
            },
        )
        with common._urlopen_auth(req, timeout=4.0) as resp:
            body = json.loads(_read_response_bytes(resp).decode("utf-8"))

        if isinstance(body, dict) and isinstance(body.get("data"), dict):
            body = body["data"]
        if not isinstance(body, dict):
            raise ValueError("Invalid Kimi usage payload")

        user_obj = body.get("user") if isinstance(body.get("user"), dict) else {}
        mem_obj = user_obj.get("membership") if isinstance(user_obj.get("membership"), dict) else {}
        raw_level = str(mem_obj.get("level") or "").strip()
        plan_label = raw_level.removeprefix("LEVEL_").replace("_", " ").title() if raw_level else "Kimi Code"

        windows: list[dict[str, Any]] = []
        usage_map = body.get("usage")
        if isinstance(usage_map, dict):
            lim_v = _safe_float(usage_map.get("limit"))
            used_v = _safe_float(usage_map.get("used"))
            if used_v is None and lim_v is not None:
                rem_v = _safe_float(usage_map.get("remaining"))
                if rem_v is not None:
                    used_v = max(0.0, lim_v - rem_v)
            if lim_v is not None and lim_v > 0 and used_v is not None:
                windows.append(
                    _make_window(
                        "weekly",
                        _tr("每周", "Weekly"),
                        (used_v / lim_v) * 100.0,
                        _kimi_reset_iso(usage_map, now_sec),
                        7 * 86_400_000,
                    )
                )

        raw_limits = body.get("limits")
        if isinstance(raw_limits, list):
            for idx, item in enumerate(raw_limits):
                if not isinstance(item, dict):
                    continue
                detail = item.get("detail") if isinstance(item.get("detail"), dict) else item
                win_meta = item.get("window") if isinstance(item.get("window"), dict) else {}
                lim_v = _safe_float(detail.get("limit"))
                used_v = _safe_float(detail.get("used"))
                if used_v is None and lim_v is not None:
                    rem_v = _safe_float(detail.get("remaining"))
                    if rem_v is not None:
                        used_v = max(0.0, lim_v - rem_v)
                if lim_v is None or lim_v <= 0 or used_v is None:
                    continue
                dur = _safe_int(win_meta.get("duration") or item.get("duration") or detail.get("duration"))
                t_unit = str(win_meta.get("timeUnit") or item.get("timeUnit") or detail.get("timeUnit") or "").upper()
                dur_ms: int | None = None
                auto_lbl: str | None = None
                if dur > 0:
                    if "MIN" in t_unit:
                        dur_ms = dur * 60_000
                        if dur == 300:
                            auto_lbl = _tr("短期", "Session")
                        else:
                            auto_lbl = f"{dur // 60}h" if (dur >= 60 and dur % 60 == 0) else f"{dur}m"
                    elif "HOUR" in t_unit:
                        dur_ms = dur * 3_600_000
                        auto_lbl = _tr("短期", "Session") if dur == 5 else f"{dur}h"
                    elif "DAY" in t_unit:
                        dur_ms = dur * 86_400_000
                        auto_lbl = _tr("每周", "Weekly") if dur == 7 else (_tr("每月", "Monthly") if dur == 30 else f"{dur}d")
                    elif "WEEK" in t_unit:
                        dur_ms = dur * 7 * 86_400_000
                        auto_lbl = _tr("每周", "Weekly") if dur == 1 else f"{dur}w"
                    elif "MONTH" in t_unit:
                        dur_ms = dur * 30 * 86_400_000
                        auto_lbl = _tr("每月", "Monthly") if dur == 1 else f"{dur}mo"
                    else:
                        dur_ms = dur * 1000
                raw_name = str(item.get("name") or item.get("title") or detail.get("name") or detail.get("title") or "").strip()
                clean_name = re.sub(
                    r"(?i)\b(?:subscription|limits?|quotas?|windows?)\b|订阅额度|订阅限额|限额|配额|窗口",
                    "",
                    raw_name,
                )
                clean_name = re.sub(r"\s+", " ", clean_name).strip(" -_·:/()[]")
                period_probe = re.sub(r"[_-]+", " ", clean_name).strip()
                is_period_only = bool(
                    period_probe
                    and re.fullmatch(
                        r"(?i)(?:(?:limit|quota|window)\s+)?(?:\d+\s*(?:s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hrs|hours?|d|days?|w|wk|wks|weeks?|mo|mon|mons|months?|秒|分钟|小时|天|周|月)|short(?:\s*term)?|session|rolling|hourly|daily|weekly|monthly|短期|每小时|每日|每天|每周|每月)",
                        period_probe,
                    )
                )
                if auto_lbl:
                    if clean_name and not is_period_only:
                        lbl = clean_name if auto_lbl.lower() in clean_name.lower() else f"{auto_lbl} · {clean_name}"
                    else:
                        lbl = auto_lbl
                else:
                    lbl = clean_name or f"#{idx + 1}"
                windows.append(
                    _make_window(
                        f"limit_{idx}",
                        lbl,
                        (used_v / lim_v) * 100.0,
                        _kimi_reset_iso(detail, now_sec) or _kimi_reset_iso(item, now_sec),
                        dur_ms,
                    )
                )

        usages_map = body.get("usages")
        if isinstance(usages_map, dict):
            has_short = any((w.get("windowDurationMs") or 0) in range(1, 6 * 3_600_000 + 1) for w in windows)
            pool_5h = usages_map.get("limit_5h")
            if not has_short and isinstance(pool_5h, dict):
                ratio_5h = _safe_float(pool_5h.get("used_ratio") if "used_ratio" in pool_5h else pool_5h.get("usedRatio"))
                if ratio_5h is not None:
                    windows.append(
                        _make_window(
                            "limit_5h",
                            _tr("短期", "Session"),
                            max(0.0, min(100.0, ratio_5h * 100.0)),
                            _kimi_reset_iso(pool_5h, now_sec),
                            5 * 3_600_000,
                        )
                    )
            has_long = any((w.get("windowDurationMs") or 0) >= 7 * 86_400_000 for w in windows)
            pool_mo = usages_map.get("limit_month_total") or usages_map.get("limit_month_code")
            if not has_long and isinstance(pool_mo, dict):
                ratio_mo = _safe_float(pool_mo.get("used_ratio") if "used_ratio" in pool_mo else pool_mo.get("usedRatio"))
                if ratio_mo is not None:
                    windows.append(
                        _make_window(
                            "monthly",
                            _tr("每月", "Monthly"),
                            max(0.0, min(100.0, ratio_mo * 100.0)),
                            _kimi_reset_iso(pool_mo, now_sec),
                            30 * 86_400_000,
                        )
                    )

        return {
            "cli": "Kimi Code",
            "planType": plan_label,
            "updatedAt": now_iso,
            "source": "live",
            "status": "ok",
            "message": None,
            "windows": windows,
            "credits": None,
        }
    except urllib.error.HTTPError as he:
        code = he.code
        hdrs = he.headers
        try:
            he.close()
        except Exception:
            pass
        if code == 429:
            wait_sec = _quota_cooldown_record("kimi", token, hdrs, now_sec)
            msg = _format_cooldown_wait(wait_sec)
        elif code in (401, 403):
            msg = _tr("Kimi Code OAuth 令牌已失效，请在 Kimi Code 中重新登录", "Kimi Code OAuth token expired; sign in again in Kimi Code")
        else:
            msg = _tr(f"读取 Kimi Code 限额失败：HTTP {code}", f"Failed to read Kimi Code limits: HTTP {code}")
        return {
            "cli": "Kimi Code",
            "planType": "Kimi Code",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": msg,
            "windows": [],
            "credits": None,
        }
    except Exception as exc:
        return {
            "cli": "Kimi Code",
            "planType": "Kimi Code",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr(f"读取 Kimi Code 限额失败：{type(exc).__name__}", f"Failed to read Kimi Code limits: {type(exc).__name__}"),
            "windows": [],
            "credits": None,
        }


def _has_kimi_oauth(home: Path) -> bool:
    return _extract_kimi_oauth(home) is not None
