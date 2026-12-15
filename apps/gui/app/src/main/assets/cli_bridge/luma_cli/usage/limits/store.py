from __future__ import annotations

import datetime as dt
import email.utils
import hashlib
import json
import math
import threading
import time
from pathlib import Path
from typing import Any

from .. import common
from ..common import _atomic_write_text, _parse_ts_ms, _safe_float, _tr

LIMITS_CACHE_TTL_SECONDS = 60


def _iso_from_epoch_sec(sec: Any) -> str | None:
    f = _safe_float(sec)
    if f is None or f <= 0:
        return None
    if f > 10_000_000_000:
        f = f / 1000.0
    try:
        return dt.datetime.fromtimestamp(f, tz=dt.timezone.utc).isoformat()
    except Exception:
        return None


def _make_window(
    wid: str,
    label: str,
    used_pct: float,
    resets_at: str | None = None,
    duration_ms: int | None = None,
    group_label: str | None = None,
) -> dict[str, Any]:
    clamped_used = max(0.0, min(100.0, float(used_pct)))
    return {
        "id": wid,
        "label": label,
        "usedPercent": round(clamped_used, 1),
        "remainingPercent": round(max(0.0, 100.0 - clamped_used), 1),
        "resetsAt": resets_at,
        "windowDurationMs": duration_ms,
        "groupLabel": group_label,
    }


def _limit_result(
    cli: str,
    updated_at: str,
    *,
    plan_type: str | None = None,
    source: str = "unavailable",
    status: str = "error",
    message: str | None = None,
    windows: list[dict[str, Any]] | None = None,
    credits: dict[str, Any] | None = None,
) -> dict[str, Any]:
    return {
        "cli": cli,
        "planType": plan_type,
        "updatedAt": updated_at,
        "source": source,
        "status": status,
        "message": message,
        "windows": list(windows) if windows else [],
        "credits": credits,
    }


QUOTA_COOLDOWN_DEFAULT_SECONDS = 300


QUOTA_COOLDOWN_MIN_SECONDS = 30


QUOTA_COOLDOWN_MAX_SECONDS = 3600


_QUOTA_COOLDOWN_LOCK = threading.Lock()


def _quota_cooldown_path() -> Path:
    return common._cache_dir() / "quota-cooldowns-v1.json"


def _quota_account_hash(provider: str, secret: str) -> str:
    digest = hashlib.sha256(secret.encode("utf-8")).hexdigest()[:16]
    return f"{provider}:{digest}"


def _parse_retry_after_seconds(headers: Any, now_sec: float | None = None) -> int:
    now = time.time() if now_sec is None else now_sec
    raw_val: str | None = None
    if headers is not None:
        if hasattr(headers, "items"):
            for k, v in headers.items():
                if str(k).lower() == "retry-after" and v is not None:
                    raw_val = str(v).strip()
                    break
        elif hasattr(headers, "get"):
            cand = headers.get("Retry-After") or headers.get("retry-after")
            if cand is not None:
                raw_val = str(cand).strip()
    if raw_val:
        try:
            secs = float(raw_val)
            if math.isfinite(secs):
                return max(QUOTA_COOLDOWN_MIN_SECONDS, min(QUOTA_COOLDOWN_MAX_SECONDS, int(math.ceil(secs))))
        except ValueError:
            pass
        try:
            parsed = email.utils.parsedate_to_datetime(raw_val)
            if parsed is not None:
                if parsed.tzinfo is None:
                    parsed = parsed.replace(tzinfo=dt.timezone.utc)
                delta = parsed.timestamp() - now
                if math.isfinite(delta):
                    return max(QUOTA_COOLDOWN_MIN_SECONDS, min(QUOTA_COOLDOWN_MAX_SECONDS, int(math.ceil(delta))))
        except Exception:
            pass
    return QUOTA_COOLDOWN_DEFAULT_SECONDS


def _load_quota_cooldowns_locked(now_sec: float) -> dict[str, float]:
    path = _quota_cooldown_path()
    if not path.is_file():
        return {}
    try:
        raw = json.loads(path.read_text("utf-8"))
    except Exception:
        return {}
    if not isinstance(raw, dict):
        return {}
    active: dict[str, float] = {}
    for k, v in raw.items():
        if isinstance(k, str) and isinstance(v, (int, float)) and not isinstance(v, bool) and math.isfinite(v) and v > now_sec:
            active[k] = float(v)
    return active


def _quota_cooldown_remaining(provider: str, secret: str, now_sec: float | None = None) -> int:
    if not secret:
        return 0
    now = time.time() if now_sec is None else now_sec
    key = _quota_account_hash(provider, secret)
    with _QUOTA_COOLDOWN_LOCK:
        active = _load_quota_cooldowns_locked(now)
    until = active.get(key)
    if until is None or until <= now:
        return 0
    return max(1, int(math.ceil(until - now)))


def _quota_cooldown_record(
    provider: str,
    secret: str,
    headers: Any = None,
    now_sec: float | None = None,
) -> int:
    now = time.time() if now_sec is None else now_sec
    wait_sec = _parse_retry_after_seconds(headers, now)
    if not secret:
        return wait_sec
    key = _quota_account_hash(provider, secret)
    with _QUOTA_COOLDOWN_LOCK:
        active = _load_quota_cooldowns_locked(now)
        active[key] = now + wait_sec
        try:
            _atomic_write_text(_quota_cooldown_path(), json.dumps(active, separators=(",", ":")), mode=0o600)
        except Exception:
            pass
    return wait_sec


def _format_cooldown_wait(seconds: int) -> str:
    secs = max(1, int(seconds))
    if secs >= 60:
        mins = max(1, (secs + 59) // 60)
        return _tr(f"请求过于频繁，请约 {mins} 分钟后再试", f"Rate limited; try again in about {mins}m")
    return _tr(f"请求过于频繁，请 {secs} 秒后再试", f"Rate limited; try again in {secs}s")


def _has_limit_snapshot_data(item: Any) -> bool:
    if not isinstance(item, dict) or item.get("status") != "ok":
        return False
    windows = item.get("windows")
    has_win = isinstance(windows, list) and len(windows) > 0
    return has_win or isinstance(item.get("credits"), dict)


def _normalize_limit_snapshot_entry(item: dict[str, Any], lang: str, fallback_iso: str) -> dict[str, Any]:
    raw_windows = item.get("windows")
    windows = [dict(w) for w in raw_windows if isinstance(w, dict)] if isinstance(raw_windows, list) else []
    raw_credits = item.get("credits")
    credits = dict(raw_credits) if isinstance(raw_credits, dict) else None
    updated_at = item.get("updatedAt")
    if not isinstance(updated_at, str) or not updated_at.strip():
        updated_at = fallback_iso
    return {
        "cli": str(item.get("cli") or ""),
        "planType": item.get("planType") if isinstance(item.get("planType"), str) and item.get("planType") else None,
        "updatedAt": updated_at.strip(),
        "windows": windows,
        "credits": credits,
        "lang": lang,
    }


def _load_limit_snapshots_archive(cache_dir: Path) -> tuple[dict[str, dict[str, Any]], bool]:
    archive_path = cache_dir / "usage-limits-snapshots-v1.json"
    entries: dict[str, dict[str, Any]] = {}
    dirty = False
    if archive_path.is_file():
        try:
            raw = json.loads(archive_path.read_text("utf-8"))
            raw_entries = raw.get("entries") if isinstance(raw, dict) else None
            if isinstance(raw_entries, dict):
                for key, val in raw_entries.items():
                    if isinstance(key, str) and isinstance(val, dict) and _has_limit_snapshot_data({**val, "status": "ok"}):
                        entries[key] = val
        except Exception:
            pass
    if not entries:
        for legacy_name in (
            "usage-limits-cache-v5.json",
            "usage-limits-cache-v4.json",
            "usage-limits-cache-v3.json",
            "usage-limits-cache-v2.json",
            "usage-limits-cache-v1.json",
        ):
            legacy_path = cache_dir / legacy_name
            if not legacy_path.is_file():
                continue
            try:
                legacy = json.loads(legacy_path.read_text("utf-8"))
                if not isinstance(legacy, dict):
                    continue
                legacy_lang = str(legacy.get("lang") or "zh")
                fallback_iso = str(legacy.get("generatedAt") or dt.datetime.now(dt.timezone.utc).isoformat())
                providers = legacy.get("providers")
                if not isinstance(providers, list):
                    continue
                for p in providers:
                    if not _has_limit_snapshot_data(p):
                        continue
                    cli_name = str(p.get("cli") or "").strip()
                    if not cli_name:
                        continue
                    slot_key = f"{cli_name}::{legacy_lang}"
                    norm = _normalize_limit_snapshot_entry(p, legacy_lang, fallback_iso)
                    prev = entries.get(slot_key)
                    if prev is None or (_parse_ts_ms(norm.get("updatedAt")) or 0) > (_parse_ts_ms(prev.get("updatedAt")) or 0):
                        entries[slot_key] = norm
                        dirty = True
            except Exception:
                continue
    return entries, dirty


def _lookup_limit_snapshot(entries: dict[str, dict[str, Any]], cli: str, lang: str) -> dict[str, Any] | None:
    candidates: list[tuple[int, int, dict[str, Any]]] = []
    for key, val in entries.items():
        if not isinstance(val, dict) or val.get("cli") != cli:
            continue
        ts_ms = _parse_ts_ms(val.get("updatedAt")) or 0
        same_lang = 1 if val.get("lang") == lang or key == f"{cli}::{lang}" else 0
        candidates.append((ts_ms, same_lang, val))
    if not candidates:
        return None
    candidates.sort(key=lambda t: (t[0], t[1]))
    return candidates[-1][2]


def _build_historical_limit_result(cli: str, snap: dict[str, Any], fallback_iso: str) -> dict[str, Any]:
    raw_windows = snap.get("windows")
    windows = [dict(w) for w in raw_windows if isinstance(w, dict)] if isinstance(raw_windows, list) else []
    raw_credits = snap.get("credits")
    credits = dict(raw_credits) if isinstance(raw_credits, dict) else None
    return {
        "cli": cli,
        "planType": snap.get("planType") if isinstance(snap.get("planType"), str) and snap.get("planType") else None,
        "updatedAt": str(snap.get("updatedAt") or fallback_iso),
        "source": "session_fallback",
        "status": "ok",
        "message": None,
        "windows": windows,
        "credits": credits,
    }
