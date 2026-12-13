# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

from pathlib import Path
from typing import Any

from ..cache import _read_jsonl_incremental
from ..common import _normalize_model_id, _parse_ts_ms, _safe_float, _safe_int

def _scan_pi(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    cli_name, dot_dir = "pi", ".pi"
    sessions_dir = home / dot_dir / "agent" / "sessions"
    if not sessions_dir.is_dir():
        return []
    files: set[str] = set()
    for path in sessions_dir.rglob("*.jsonl"):
        try:
            if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                files.add(str(path))
        except OSError:
            pass

    def parse_line(obj: dict[str, Any], _state: dict[str, Any]) -> dict[str, Any] | None:
        if obj.get("type") != "message":
            return None
        msg = obj.get("message")
        if not isinstance(msg, dict) or msg.get("role") != "assistant":
            return None
        usage = msg.get("usage")
        if not isinstance(usage, dict):
            return None
        inp = _safe_int(usage.get("input"))
        out = _safe_int(usage.get("output"))
        c_read = _safe_int(usage.get("cacheRead"))
        c_write = _safe_int(usage.get("cacheWrite"))
        reason = _safe_int(usage.get("reasoning"))
        if inp + out + c_read + c_write + reason <= 0:
            return None
        ts = _parse_ts_ms(msg.get("timestamp") or obj.get("timestamp"))
        if ts is None:
            return None
        model = _normalize_model_id(msg.get("model") or obj.get("model"))
        cost_obj = usage.get("cost") if isinstance(usage.get("cost"), dict) else {}
        raw_cost = _safe_float(cost_obj.get("total") if cost_obj else usage.get("cost"))
        cost_val = raw_cost if raw_cost is not None and raw_cost > 0 else None
        entry_id = str(obj.get("id") or msg.get("id") or "")
        return {
            "cli": cli_name,
            "model": model,
            "timestampMs": ts,
            "uncachedInputTokens": inp,
            "cachedInputTokens": c_read,
            "cacheCreationTokens": c_write,
            "outputTokens": max(0, out - reason),
            "reasoningTokens": reason,
            "reportedCostUsd": cost_val,
            "dedupKey": f"{cli_name}:{entry_id}:{ts}:{model}",
        }

    deduped: dict[str, dict[str, Any]] = {}
    for fp in sorted(files):
        for rec in _read_jsonl_incremental(fp, cache_files, parse_line, cutoff_ms=cutoff_ms):
            if rec["timestampMs"] >= cutoff_ms:
                deduped[rec["dedupKey"]] = rec
    return list(deduped.values())
