# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import os
from pathlib import Path
from typing import Any

from ..cache import _read_jsonl_incremental
from ..common import _normalize_model_id, _parse_ts_ms, _safe_float, _safe_int

def _scan_claude(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    roots = [home / ".claude" / "projects", home / ".config" / "claude" / "projects"]
    env_dir = os.environ.get("CLAUDE_CONFIG_DIR")
    if env_dir:
        for p in env_dir.split(","):
            if p.strip():
                roots.append(Path(p.strip()) / "projects")

    files: set[str] = set()
    for r in roots:
        if r.is_dir():
            for path in r.rglob("*.jsonl"):
                try:
                    if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                        files.add(str(path))
                except OSError:
                    pass

    def parse_line(obj: dict[str, Any], _state: dict[str, Any]) -> dict[str, Any] | None:
        if obj.get("type") != "assistant":
            return None
        msg = obj.get("message")
        if not isinstance(msg, dict):
            return None
        usage = msg.get("usage")
        if not isinstance(usage, dict):
            return None
        model = _normalize_model_id(msg.get("model"))
        if model in ("unknown", "<synthetic>", "synthetic"):
            return None
        ts = _parse_ts_ms(obj.get("timestamp"))
        if ts is None:
            return None
        uncached = _safe_int(usage.get("input_tokens"))
        cache_read = _safe_int(usage.get("cache_read_input_tokens"))
        split = usage.get("cache_creation")
        raw_1h = _safe_int(split.get("ephemeral_1h_input_tokens")) if isinstance(split, dict) else 0
        raw_5m = _safe_int(split.get("ephemeral_5m_input_tokens")) if isinstance(split, dict) else 0
        cache_write = max(_safe_int(usage.get("cache_creation_input_tokens")), raw_1h + raw_5m)
        write_1h = min(cache_write, raw_1h)
        output = _safe_int(usage.get("output_tokens"))
        if uncached + cache_read + cache_write + output <= 0:
            return None
        msg_id = str(msg.get("id") or "").strip()
        req_id = str(obj.get("requestId") or "").strip()
        dedup_key = f"claude:{msg_id}:{req_id}" if (msg_id or req_id) else None
        return {
            "cli": "Claude Code",
            "model": model,
            "timestampMs": ts,
            "uncachedInputTokens": uncached,
            "cachedInputTokens": cache_read,
            "cacheCreationTokens": cache_write,
            "cacheWrite1hTokens": write_1h,
            "outputTokens": output,
            "reasoningTokens": 0,
            "reportedCostUsd": _safe_float(obj.get("costUSD") or obj.get("total_cost_usd")),
            "dedupKey": dedup_key,
        }

    deduped: dict[str, dict[str, Any]] = {}
    anonymous: list[dict[str, Any]] = []
    for fp in sorted(files):
        for rec in _read_jsonl_incremental(fp, cache_files, parse_line, cutoff_ms=cutoff_ms):
            if rec["timestampMs"] < cutoff_ms:
                continue
            dk = rec.get("dedupKey")
            if dk:
                deduped[dk] = rec
            else:
                anonymous.append(rec)
    return list(deduped.values()) + anonymous
