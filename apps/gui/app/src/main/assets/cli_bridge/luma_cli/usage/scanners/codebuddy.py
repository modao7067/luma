from __future__ import annotations

from pathlib import Path
from typing import Any

from ..cache import _read_jsonl_incremental
from ..common import _fnv1a64, _normalize_model_id, _parse_ts_ms, _safe_int

def _scan_codebuddy(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    projects_dir = home / ".codebuddy" / "projects"
    if not projects_dir.is_dir():
        return []
    files: set[str] = set()
    for path in projects_dir.rglob("*.jsonl"):
        try:
            if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                files.add(str(path))
        except OSError:
            pass

    cur_fp_id = ""

    def parse_line(obj: dict[str, Any], _state: dict[str, Any]) -> dict[str, Any] | None:
        if obj.get("type") != "message" or obj.get("role") != "assistant":
            return None
        pd = obj.get("providerData")
        if not isinstance(pd, dict):
            return None
        raw_u = pd.get("rawUsage") if isinstance(pd.get("rawUsage"), dict) else {}
        u = pd.get("usage") if isinstance(pd.get("usage"), dict) else {}
        if not raw_u and not u:
            return None
        ts = _parse_ts_ms(obj.get("timestamp"))
        if ts is None:
            return None
        c_read = _safe_int(
            raw_u.get("cache_read_input_tokens")
            or raw_u.get("cacheReadInputTokens")
            or raw_u.get("cacheTokens")
            or raw_u.get("prompt_cache_hit_tokens")
            or raw_u.get("cached_tokens")
            or u.get("cacheReadInputTokens")
            or u.get("cacheTokens")
        )
        c_write = _safe_int(
            raw_u.get("cache_creation_input_tokens")
            or raw_u.get("cacheCreationInputTokens")
            or raw_u.get("cachedWriteTokens")
            or raw_u.get("prompt_cache_write_tokens")
            or u.get("cacheCreationInputTokens")
            or u.get("cachedWriteTokens")
        )
        out_raw = _safe_int(
            raw_u.get("output_tokens")
            or raw_u.get("outputTokens")
            or raw_u.get("completion_tokens")
            or u.get("outputTokens")
            or u.get("output_tokens")
        )
        reason = _safe_int(
            raw_u.get("completion_thinking_tokens")
            or raw_u.get("completionThinkingTokens")
            or raw_u.get("reasoningTokens")
            or u.get("reasoningTokens")
        )
        miss_val = (
            raw_u.get("cachedMissTokens")
            if "cachedMissTokens" in raw_u
            else (
                raw_u.get("cache_miss_tokens")
                if "cache_miss_tokens" in raw_u
                else (u.get("cachedMissTokens") if "cachedMissTokens" in u else u.get("cache_miss_tokens"))
            )
        )
        if miss_val is not None:
            uncached = _safe_int(miss_val)
        elif ("input_tokens" in raw_u or "inputTokens" in raw_u or "inputTokens" in u or "input_tokens" in u):
            inp_raw = _safe_int(
                raw_u.get("input_tokens")
                or raw_u.get("inputTokens")
                or u.get("inputTokens")
                or u.get("input_tokens")
            )
            tot_raw = (
                raw_u.get("total_tokens")
                if "total_tokens" in raw_u
                else (raw_u.get("totalTokens") if "totalTokens" in raw_u else (u.get("totalTokens") if "totalTokens" in u else u.get("total_tokens")))
            )
            if tot_raw is not None:
                tot = _safe_int(tot_raw)
                incl_tot = inp_raw + out_raw
                excl_tot = incl_tot + c_read + c_write + max(0, reason)
                uncached = max(0, inp_raw - c_read) if (c_read > 0 and tot == incl_tot and incl_tot != excl_tot) else inp_raw
            else:
                uncached = inp_raw
        else:
            prompt_in = _safe_int(raw_u.get("prompt_tokens") or u.get("prompt_tokens"))
            uncached = max(0, prompt_in - c_read - c_write)
        out_tok = max(0, out_raw - reason) if ("completion_tokens" in raw_u and "output_tokens" not in raw_u and "outputTokens" not in raw_u) else out_raw
        if uncached + c_read + c_write + out_tok + reason <= 0:
            return None
        model = _normalize_model_id(pd.get("model") or pd.get("requestModelId") or "unknown")
        raw_mid = pd.get("messageId") or pd.get("conversationRequestId") or obj.get("id")
        if isinstance(raw_mid, str) and raw_mid.strip():
            msg_id = raw_mid.strip()
        elif isinstance(raw_mid, (int, float)) and not isinstance(raw_mid, bool):
            msg_id = str(raw_mid)
        else:
            msg_id = f"{cur_fp_id}:{_safe_int(_state.get('_line_offset'))}"
        return {
            "cli": "CodeBuddy Code",
            "model": model,
            "timestampMs": ts,
            "uncachedInputTokens": uncached,
            "cachedInputTokens": c_read,
            "cacheCreationTokens": c_write,
            "outputTokens": out_tok,
            "reasoningTokens": reason,
            "reportedCostUsd": None,
            "dedupKey": f"codebuddy:{msg_id}",
        }

    deduped: dict[str, dict[str, Any]] = {}
    for fp in sorted(files):
        cur_fp_id = _fnv1a64(fp.encode("utf-8"))[:12]
        for rec in _read_jsonl_incremental(fp, cache_files, parse_line, cutoff_ms=cutoff_ms):
            if rec["timestampMs"] >= cutoff_ms:
                deduped[rec["dedupKey"]] = rec
    return list(deduped.values())
