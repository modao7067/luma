from __future__ import annotations

import os
from pathlib import Path
from typing import Any

from ..cache import _read_jsonl_incremental
from ..common import _fnv1a64, _normalize_model_id, _parse_ts_ms, _safe_float, _safe_int

def _extract_qoder_usage_buckets(usage: dict[str, Any]) -> tuple[int, int, int, int, int] | None:
    if "promptTokenCount" in usage or "candidatesTokenCount" in usage:
        prompt_tok = _safe_int(usage.get("promptTokenCount"))
        c_read = _safe_int(usage.get("cachedContentTokenCount"))
        c_write = 0
        uncached = max(0, prompt_tok - c_read)
        cand_tok = _safe_int(usage.get("candidatesTokenCount"))
        reason = _safe_int(usage.get("thoughtsTokenCount"))
        tot = _safe_int(usage.get("totalTokenCount"))
        out_tok = max(0, cand_tok - reason) if (tot > 0 and tot == prompt_tok + cand_tok) else cand_tok
    else:
        inp_raw = _safe_int(
            usage.get("input_tokens")
            or usage.get("inputTokens")
            or usage.get("prompt_tokens")
            or usage.get("promptTokens")
        )
        c_read = _safe_int(
            usage.get("cache_read_input_tokens")
            or usage.get("cacheReadInputTokens")
            or usage.get("cache_read_tokens")
            or usage.get("cacheReadTokens")
        )
        c_write_base = _safe_int(
            usage.get("cache_creation_input_tokens")
            or usage.get("cacheCreationInputTokens")
            or usage.get("cache_write_tokens")
            or usage.get("cacheWriteTokens")
        )
        cc_sub = usage.get("cache_creation") if isinstance(usage.get("cache_creation"), dict) else {}
        c_write_1h = _safe_int(cc_sub.get("ephemeral_1h_input_tokens") or usage.get("ephemeral_1h_input_tokens"))
        c_write = max(c_write_base, c_write_1h)
        has_split = any(
            k in usage
            for k in (
                "cache_read_input_tokens",
                "cacheReadInputTokens",
                "cache_creation_input_tokens",
                "cacheCreationInputTokens",
            )
        )
        uncached = inp_raw if has_split else max(0, inp_raw - c_read - c_write)
        out_raw = _safe_int(
            usage.get("output_tokens")
            or usage.get("outputTokens")
            or usage.get("completion_tokens")
            or usage.get("completionTokens")
        )
        reason = _safe_int(
            usage.get("thinking_tokens")
            or usage.get("thinkingTokens")
            or usage.get("reasoning_tokens")
            or usage.get("reasoningTokens")
        )
        out_tok = max(0, out_raw - reason)
    if uncached + c_read + c_write + out_tok + reason <= 0:
        return None
    return uncached, c_read, c_write, out_tok, reason


def _scan_qoder(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    base_roots: list[Path] = []
    for raw_root in (
        os.environ.get("QODER_CONFIG_DIR"),
        os.environ.get("QODER_HOME"),
        str(home / ".qoder"),
        os.environ.get("QODERCN_CONFIG_DIR"),
        str(home / ".qoder-cn"),
    ):
        if not raw_root:
            continue
        base_p = Path(raw_root).expanduser()
        if base_p not in base_roots and base_p.is_dir():
            base_roots.append(base_p)
    if not base_roots:
        return []

    project_sids: set[str] = set()
    files: list[str] = []
    for base_p in base_roots:
        projects_dir = base_p / "projects"
        if projects_dir.is_dir():
            for path in projects_dir.rglob("*.jsonl"):
                name = path.name
                if name.endswith(".checkpoints.jsonl"):
                    continue
                if name == "journal.jsonl" and any(p.name == "subagents" for p in path.parents):
                    continue
                project_sids.add(path.stem)
                try:
                    if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                        files.append(str(path))
                except OSError:
                    pass
        logs_sess_dir = base_p / "logs" / "sessions"
        if logs_sess_dir.is_dir():
            try:
                sid_dirs = list(logs_sess_dir.iterdir())
            except OSError:
                sid_dirs = []
            for sid_dir in sid_dirs:
                if not sid_dir.is_dir() or sid_dir.name in project_sids:
                    continue
                seg_dir = sid_dir / "segments"
                target_dir = seg_dir if seg_dir.is_dir() else sid_dir
                for path in target_dir.rglob("*.jsonl"):
                    try:
                        if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                            files.append(str(path))
                    except OSError:
                        pass

    cur_fp_id = ""

    def parse_line(obj: dict[str, Any], state: dict[str, Any]) -> dict[str, Any] | None:
        etype = str(obj.get("type") or obj.get("role") or "")
        if etype == "runtime-config":
            rm = str(obj.get("model") or "").strip()
            if rm and rm.lower() not in ("<synthetic>", "auto"):
                state["active_model"] = rm
            return None
        if etype == "user":
            msg_u = obj.get("message") if isinstance(obj.get("message"), dict) else {}
            bmk = str(obj.get("businessModelKey") or msg_u.get("businessModelKey") or "").strip()
            if bmk and bmk.lower() not in ("<synthetic>", "auto"):
                state["active_model"] = bmk
            return None
        if etype == "model.response.completed":
            data = obj.get("data") if isinstance(obj.get("data"), dict) else {}
            u_src = data.get("usage") if isinstance(data.get("usage"), dict) else (data or (obj.get("usage") if isinstance(obj.get("usage"), dict) else obj))
            if not isinstance(u_src, dict):
                return None
            buckets = _extract_qoder_usage_buckets(u_src)
            if buckets is None:
                return None
            cand_m = str(data.get("model") or obj.get("model") or "").strip()
            raw_model = cand_m if (cand_m and cand_m.lower() != "auto") else str(state.get("active_model") or cand_m or "auto")
            if not raw_model or raw_model.lower() == "<synthetic>":
                return None
            ts = _parse_ts_ms(obj.get("ts") or obj.get("timestamp") or data.get("timestamp"))
            if ts is None:
                return None
            uncached, c_read, c_write, out_tok, reason = buckets
            model = _normalize_model_id(raw_model)
            raw_rid = obj.get("request_id") or data.get("request_id")
            if isinstance(raw_rid, str) and raw_rid.strip():
                req_id = raw_rid.strip()
            elif isinstance(raw_rid, (int, float)) and not isinstance(raw_rid, bool):
                req_id = str(raw_rid)
            else:
                req_id = f"{cur_fp_id}:{_safe_int(state.get('_line_offset'))}:{ts}:{model}"
            return {
                "cli": "Qoder CLI",
                "model": model,
                "timestampMs": ts,
                "uncachedInputTokens": uncached,
                "cachedInputTokens": c_read,
                "cacheCreationTokens": c_write,
                "outputTokens": out_tok,
                "reasoningTokens": reason,
                "reportedCostUsd": None,
                "dedupKey": f"qoder:{req_id}",
            }
        if etype != "assistant":
            return None
        msg = obj.get("message") if isinstance(obj.get("message"), dict) else {}
        cand_m = str(msg.get("model") or obj.get("model") or "").strip()
        raw_model = cand_m if (cand_m and cand_m.lower() != "auto") else str(state.get("active_model") or cand_m or "")
        if not raw_model or raw_model.lower() == "<synthetic>":
            return None
        usage = msg.get("usage") if isinstance(msg.get("usage"), dict) else (obj.get("usage") if isinstance(obj.get("usage"), dict) else None)
        if not isinstance(usage, dict):
            return None
        ts = _parse_ts_ms(obj.get("timestamp") or msg.get("timestamp"))
        if ts is None:
            return None
        buckets = _extract_qoder_usage_buckets(usage)
        if buckets is None:
            return None
        uncached, c_read, c_write, out_tok, reason = buckets
        model = _normalize_model_id(raw_model)
        raw_mid = msg.get("id") or obj.get("requestId") or obj.get("uuid")
        if isinstance(raw_mid, str) and raw_mid.strip():
            msg_id = raw_mid.strip()
        elif isinstance(raw_mid, (int, float)) and not isinstance(raw_mid, bool):
            msg_id = str(raw_mid)
        else:
            msg_id = f"{cur_fp_id}:{_safe_int(state.get('_line_offset'))}:{ts}:{model}"
        return {
            "cli": "Qoder CLI",
            "model": model,
            "timestampMs": ts,
            "uncachedInputTokens": uncached,
            "cachedInputTokens": c_read,
            "cacheCreationTokens": c_write,
            "outputTokens": out_tok,
            "reasoningTokens": reason,
            "reportedCostUsd": _safe_float(obj.get("costUSD")),
            "dedupKey": f"qoder:{msg_id}",
        }

    deduped: dict[str, dict[str, Any]] = {}
    for fp in sorted(files):
        cur_fp_id = _fnv1a64(fp.encode("utf-8"))[:12]
        for rec in _read_jsonl_incremental(fp, cache_files, parse_line, cutoff_ms=cutoff_ms):
            if rec["timestampMs"] >= cutoff_ms:
                deduped[rec["dedupKey"]] = rec
    return list(deduped.values())
