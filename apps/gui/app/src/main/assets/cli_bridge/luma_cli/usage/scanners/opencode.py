# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from .. import common
from ..cache import _build_cache_entry, _cache_entry_covers
from ..common import _db_fingerprint_sig, _normalize_model_id, _parse_ts_ms, _safe_float, _safe_int

def _scan_opencode(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    data_dir = Path(os.environ.get("XDG_DATA_HOME") or (home / ".local" / "share")) / "opencode"
    if not data_dir.is_dir():
        return []

    deduped: dict[str, dict[str, Any]] = {}

    def parse_msg_data(msg_id: str, time_created: Any, data: dict[str, Any]) -> dict[str, Any] | None:
        role = data.get("role") or data.get("type")
        if role and role != "assistant":
            return None
        tokens = data.get("tokens")
        if not isinstance(tokens, dict):
            return None
        inp = _safe_int(tokens.get("input"))
        out = _safe_int(tokens.get("output"))
        reason = _safe_int(tokens.get("reasoning"))
        cache = tokens.get("cache") if isinstance(tokens.get("cache"), dict) else {}
        c_read = _safe_int(cache.get("read"))
        c_write = _safe_int(cache.get("write"))
        if inp + c_read + c_write + out + reason <= 0:
            return None

        t_obj = data.get("time") if isinstance(data.get("time"), dict) else {}
        ts = _parse_ts_ms(t_obj.get("completed") or t_obj.get("created") or time_created)
        if ts is None:
            return None

        model_raw = data.get("modelID")
        if not model_raw and isinstance(data.get("model"), dict):
            model_raw = data["model"].get("id") or data["model"].get("modelID")
        elif not model_raw and isinstance(data.get("model"), str):
            model_raw = data.get("model")
        model = _normalize_model_id(model_raw)

        cost_val = _safe_float(data.get("cost"))
        return {
            "cli": "OpenCode",
            "model": model,
            "timestampMs": ts,
            "uncachedInputTokens": inp,
            "cachedInputTokens": c_read,
            "cacheCreationTokens": c_write,
            "outputTokens": out,
            "reasoningTokens": reason,
            "reportedCostUsd": cost_val,
            "dedupKey": f"opencode:{msg_id}",
        }

    for db_path in sorted(data_dir.glob("opencode*.db")):
        db_str = str(db_path)
        fp_sig = _db_fingerprint_sig(db_path)
        if fp_sig is None:
            continue

        cached_entry = cache_files.get(db_str)
        if isinstance(cached_entry, dict) and cached_entry.get("fp_sig") == fp_sig and _cache_entry_covers(cached_entry, cutoff_ms):
            db_records = cached_entry["records"]
        else:
            db_records = []
            scan_ok = False
            try:
                with common._open_readonly_sqlite(db_path, timeout=2.0) as con:
                    tables = {r[0] for r in con.execute("SELECT name FROM sqlite_master WHERE type='table'")}
                    if "session_message" in tables:
                        cur = con.execute(
                            "SELECT id, time_created, data FROM session_message WHERE type = 'assistant'"
                        )
                        for m_id, t_created, raw_data in cur:
                            if not raw_data:
                                continue
                            try:
                                d = json.loads(raw_data)
                            except Exception:
                                continue
                            if isinstance(d, dict):
                                rec = parse_msg_data(str(m_id), t_created, d)
                                if rec:
                                    db_records.append(rec)
                    if "message" in tables:
                        cur = con.execute("SELECT id, time_created, data FROM message")
                        for m_id, t_created, raw_data in cur:
                            if not raw_data:
                                continue
                            try:
                                d = json.loads(raw_data)
                            except Exception:
                                continue
                            if isinstance(d, dict):
                                rec = parse_msg_data(str(m_id), t_created, d)
                                if rec:
                                    db_records.append(rec)
                scan_ok = True
            except Exception:
                db_records = []
                scan_ok = False
            if scan_ok:
                cache_files[db_str] = _build_cache_entry(db_records, fp_sig=fp_sig)

        for rec in db_records:
            if rec["timestampMs"] >= cutoff_ms:
                deduped[rec["dedupKey"]] = rec

    return list(deduped.values())
