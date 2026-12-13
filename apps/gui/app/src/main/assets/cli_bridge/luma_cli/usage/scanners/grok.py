from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from ..cache import _build_cache_entry, _cache_entry_covers, _read_jsonl_incremental
from ..common import _normalize_model_id, _parse_ts_ms, _safe_float, _safe_int, _total_tokens

def _grok_has_incomplete_usage(u: dict[str, Any]) -> bool:
    return any(
        u.get(k) is True
        for k in ("usageIsIncomplete", "usage_is_incomplete")
    )


def _grok_has_untrustworthy_cost(u: dict[str, Any]) -> bool:
    return _grok_has_incomplete_usage(u) or any(
        u.get(k) is True
        for k in ("costIsPartial", "cost_is_partial")
    )


def _grok_extract_ticks(u: dict[str, Any]) -> float | None:
    if _grok_has_untrustworthy_cost(u):
        return None
    for k in ("costUsdTicks", "cost_usd_ticks", "costInUsdTicks", "cost_in_usd_ticks"):
        v = _safe_float(u.get(k))
        if v is not None and v > 0:
            return v
    return None


def _grok_usage_record(
    u: dict[str, Any],
    raw_model: Any,
    ts: int,
    dedup_key: str,
    parent_upd: dict[str, Any] | None = None,
) -> dict[str, Any] | None:
    total_in = _safe_int(u.get("inputTokens") or u.get("input_tokens") or u.get("promptTokens"))
    out_tok = _safe_int(u.get("outputTokens") or u.get("output_tokens") or u.get("completionTokens"))
    c_read = _safe_int(u.get("cachedReadTokens") or u.get("cacheReadTokens") or u.get("cache_read_input_tokens"))
    c_write = _safe_int(
        u.get("cacheCreationTokens")
        or u.get("cachedWriteTokens")
        or u.get("cacheWriteTokens")
        or u.get("cache_creation_input_tokens")
    )
    reason = _safe_int(u.get("reasoningTokens") or u.get("thoughtTokens") or u.get("thinkingTokens"))
    if total_in + out_tok + c_read + c_write + reason <= 0:
        return None
    rep_tot_raw = u.get("totalTokens") if "totalTokens" in u else u.get("total_tokens")
    rep_tot = _safe_int(rep_tot_raw) if rep_tot_raw is not None else None
    is_inclusive = rep_tot is None or rep_tot == (total_in + out_tok)
    uncached = max(0, total_in - c_read - c_write) if is_inclusive else total_in
    out_excl = max(0, out_tok - reason) if is_inclusive else out_tok
    if uncached + c_read + c_write + out_excl + reason <= 0:
        return None
    m = _normalize_model_id(raw_model or "grok-4")
    if parent_upd is not None and _grok_has_untrustworthy_cost(parent_upd):
        ticks = None
    else:
        ticks = _grok_extract_ticks(u)
        if ticks is None and parent_upd is not None:
            ticks = _grok_extract_ticks(parent_upd)
    cost_usd = (ticks / 10_000_000_000.0) if (ticks is not None and ticks > 0) else None
    return {
        "cli": "Grok Build",
        "model": m,
        "timestampMs": ts,
        "uncachedInputTokens": uncached,
        "cachedInputTokens": c_read,
        "cacheCreationTokens": c_write,
        "outputTokens": out_excl,
        "reasoningTokens": reason,
        "reportedCostUsd": cost_usd,
        "dedupKey": dedup_key,
    }


def _grok_session_model_from_dir(session_dir: Path) -> str:
    sig_path = session_dir / "signals.json"
    if sig_path.is_file():
        try:
            sig = json.loads(sig_path.read_text("utf-8"))
            if isinstance(sig, dict):
                m = str(sig.get("modelId") or sig.get("model") or sig.get("primaryModelId") or "").strip()
                if m:
                    return _normalize_model_id(m)
        except Exception:
            pass
    sum_path = session_dir / "summary.json"
    if sum_path.is_file():
        try:
            sm = json.loads(sum_path.read_text("utf-8"))
            if isinstance(sm, dict):
                m = str(sm.get("modelId") or sm.get("model") or sm.get("primaryModelId") or "").strip()
                if m:
                    return _normalize_model_id(m)
        except Exception:
            pass
    return "grok-4.7-build"


def _scan_grok(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    grok_home = Path(os.environ.get("GROK_HOME") or (home / ".grok"))
    sessions_dir = grok_home / "sessions"
    unified_log = grok_home / "logs" / "unified.jsonl"
    if not sessions_dir.is_dir() and not unified_log.is_file():
        return []
    deduped: dict[str, dict[str, Any]] = {}
    usage_json_dirs: set[Path] = set()
    covered_sids: set[str] = set()
    session_dirs_by_sid: dict[str, Path] = {}

    if sessions_dir.is_dir():
        try:
            ws_dirs = sorted(sessions_dir.iterdir())
        except OSError:
            ws_dirs = []
        for ws_dir in ws_dirs:
            if not ws_dir.is_dir():
                continue
            try:
                s_dirs = sorted(ws_dir.iterdir())
            except OSError:
                continue
            for s_dir in s_dirs:
                if s_dir.is_dir():
                    session_dirs_by_sid[s_dir.name] = s_dir

        for uj_path in sorted(sessions_dir.rglob("usage.json")):
            try:
                st = uj_path.stat()
            except OSError:
                continue
            usage_json_dirs.add(uj_path.parent)
            covered_sids.add(uj_path.parent.name)
            if st.st_mtime_ns // 1_000_000 < cutoff_ms - 86_400_000:
                continue
            cache_key = f"grok_usage::{uj_path}"
            fp_sig = f"{st.st_mtime_ns}:{st.st_size}"
            cached = cache_files.get(cache_key)
            if isinstance(cached, dict) and cached.get("fp_sig") == fp_sig and _cache_entry_covers(cached, cutoff_ms):
                file_records = cached["records"]
            else:
                file_records = []
                try:
                    data = json.loads(uj_path.read_text("utf-8"))
                except Exception:
                    data = None
                if isinstance(data, dict):
                    session_id = str(data.get("sessionId") or uj_path.parent.name)
                    covered_sids.add(session_id)
                    sess_obj = data.get("session") if isinstance(data.get("session"), dict) else {}
                    default_model = sess_obj.get("primaryModelId") or "grok-4"
                    turns = data.get("turns")
                    if isinstance(turns, list) and turns:
                        for idx, turn in enumerate(turns):
                            if not isinstance(turn, dict):
                                continue
                            ts = _parse_ts_ms(turn.get("endedAt") or data.get("updatedAt"))
                            if ts is None:
                                continue
                            turn_id = str(turn.get("turnNumber") if turn.get("turnNumber") is not None else idx)
                            model_usage = turn.get("modelUsage")
                            if isinstance(model_usage, dict) and model_usage:
                                for raw_m, mu in model_usage.items():
                                    if isinstance(mu, dict):
                                        rec = _grok_usage_record(
                                            mu,
                                            raw_m,
                                            ts,
                                            f"grok:{session_id}:turn:{turn_id}:{_normalize_model_id(raw_m)}",
                                            turn,
                                        )
                                        if rec:
                                            file_records.append(rec)
                            else:
                                raw_m = turn.get("primaryModelId") or default_model
                                rec = _grok_usage_record(
                                    turn,
                                    raw_m,
                                    ts,
                                    f"grok:{session_id}:turn:{turn_id}:{_normalize_model_id(raw_m)}",
                                )
                                if rec:
                                    file_records.append(rec)
                    elif sess_obj:
                        ts = _parse_ts_ms(data.get("updatedAt"))
                        if ts is not None:
                            model_usage = sess_obj.get("modelUsage")
                            if isinstance(model_usage, dict) and model_usage:
                                for raw_m, mu in model_usage.items():
                                    if isinstance(mu, dict):
                                        rec = _grok_usage_record(
                                            mu,
                                            raw_m,
                                            ts,
                                            f"grok:{session_id}:session:{_normalize_model_id(raw_m)}",
                                            sess_obj,
                                        )
                                        if rec:
                                            file_records.append(rec)
                            else:
                                rec = _grok_usage_record(
                                    sess_obj,
                                    default_model,
                                    ts,
                                    f"grok:{session_id}:session:{_normalize_model_id(default_model)}",
                                )
                                if rec:
                                    file_records.append(rec)
                    cache_files[cache_key] = _build_cache_entry(file_records, fp_sig=fp_sig)

            for rec in file_records:
                sid_part = rec["dedupKey"].split(":", 2)[1] if ":" in rec["dedupKey"] else ""
                if sid_part:
                    covered_sids.add(sid_part)
                if rec["timestampMs"] >= cutoff_ms:
                    deduped[rec["dedupKey"]] = rec

        update_files: list[str] = []
        for path in sessions_dir.rglob("updates.jsonl"):
            if path.parent in usage_json_dirs:
                continue
            try:
                if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                    update_files.append(str(path))
            except OSError:
                pass

        def parse_line(obj: dict[str, Any], state: dict[str, Any]) -> list[dict[str, Any]] | None:
            params = obj.get("params") if isinstance(obj.get("params"), dict) else obj
            upd = params.get("update")
            if not isinstance(upd, dict) or upd.get("sessionUpdate") != "turn_completed":
                return None
            params_meta = params.get("_meta") if isinstance(params.get("_meta"), dict) else {}
            ts = _parse_ts_ms(params_meta.get("agentTimestampMs") or obj.get("timestamp"))
            if ts is None:
                return None
            session_id = str(params.get("sessionId") or obj.get("sessionId") or "")
            prompt_id = str(upd.get("prompt_id") or upd.get("promptId") or "").strip()
            seq_idx = int(state.get("u_idx") or 0)
            state["u_idx"] = seq_idx + 1
            turn_ident = f"prompt:{prompt_id}" if prompt_id else f"idx:{seq_idx}:{params_meta.get('eventId') or ts}"

            usage_obj = upd.get("usage")
            if isinstance(usage_obj, dict):
                model_usage = usage_obj.get("modelUsage")
                out_recs: list[dict[str, Any]] = []
                if isinstance(model_usage, dict) and model_usage:
                    for raw_m, mu in model_usage.items():
                        if isinstance(mu, dict):
                            rec = _grok_usage_record(
                                mu,
                                raw_m,
                                ts,
                                f"grok:{session_id}:{turn_ident}:{_normalize_model_id(raw_m)}",
                                upd,
                            )
                            if rec:
                                out_recs.append(rec)
                    return out_recs or None
                raw_m = usage_obj.get("primaryModelId") or usage_obj.get("model") or "grok-4"
                rec = _grok_usage_record(
                    usage_obj,
                    raw_m,
                    ts,
                    f"grok:{session_id}:{turn_ident}:{_normalize_model_id(raw_m)}",
                    upd,
                )
                return [rec] if rec else None

            meta = upd.get("_meta")
            if not isinstance(meta, dict) or _grok_has_incomplete_usage(meta):
                return None
            by_model = meta.get("byModel")
            if isinstance(by_model, list) and by_model:
                out_recs = []
                for item in by_model:
                    if not isinstance(item, dict):
                        continue
                    u = item.get("usage") if isinstance(item.get("usage"), dict) else item
                    raw_m = item.get("model")
                    rec = _grok_usage_record(
                        u,
                        raw_m,
                        ts,
                        f"grok:{session_id}:{turn_ident}:{_normalize_model_id(raw_m)}",
                        meta,
                    )
                    if rec:
                        out_recs.append(rec)
                return out_recs or None
            raw_m = meta.get("model") or "grok-4"
            rec = _grok_usage_record(
                meta,
                raw_m,
                ts,
                f"grok:{session_id}:{turn_ident}:{_normalize_model_id(raw_m)}",
                meta,
            )
            return [rec] if rec else None

        for fp in sorted(update_files):
            fp_sid = Path(fp).parent.name
            recs = _read_jsonl_incremental(fp, cache_files, parse_line, cutoff_ms=cutoff_ms)
            if recs:
                covered_sids.add(fp_sid)
            for rec in recs:
                sid_part = rec["dedupKey"].split(":", 2)[1] if ":" in rec["dedupKey"] else ""
                if sid_part:
                    covered_sids.add(sid_part)
                if rec["timestampMs"] >= cutoff_ms:
                    prev_rec = deduped.get(rec["dedupKey"])
                    if prev_rec is None or _total_tokens(rec) >= _total_tokens(prev_rec):
                        deduped[rec["dedupKey"]] = rec

    if unified_log.is_file():
        try:
            u_st = unified_log.stat()
        except OSError:
            u_st = None
        if u_st is not None and u_st.st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
            u_cache_key = f"grok_unified::{unified_log}"
            u_fp_sig = f"{u_st.st_mtime_ns}:{u_st.st_size}"
            u_cached = cache_files.get(u_cache_key)
            if isinstance(u_cached, dict) and u_cached.get("fp_sig") == u_fp_sig and _cache_entry_covers(u_cached, cutoff_ms):
                uni_records = u_cached["records"]
            else:
                uni_records = []
                pid_models: dict[int, str] = {}
                sid_models: dict[str, str] = {}
                try:
                    with unified_log.open("r", encoding="utf-8", errors="replace") as uf:
                        for idx, raw_ln in enumerate(uf):
                            if "inference_done" not in raw_ln and "model" not in raw_ln and "subagent" not in raw_ln:
                                continue
                            try:
                                obj = json.loads(raw_ln)
                            except Exception:
                                continue
                            if not isinstance(obj, dict):
                                continue
                            msg = obj.get("msg")
                            pid = obj.get("pid") if isinstance(obj.get("pid"), int) else None
                            ctx = obj.get("ctx") if isinstance(obj.get("ctx"), dict) else {}
                            if msg in ("subagent spawn credentials", "subagent completed"):
                                sub_id = str(ctx.get("subagent_id") or "").strip()
                                eff_m = str(ctx.get("effective_model") or ctx.get("effective_model_raw") or "").strip()
                                if sub_id and eff_m:
                                    sid_models[sub_id] = _normalize_model_id(eff_m)
                                continue
                            if msg == "subagent read parent config (live)":
                                pm = str(ctx.get("session_model_id") or ctx.get("parent_model") or ctx.get("global_model_id") or "").strip()
                                if pid is not None and pm:
                                    pid_models[pid] = _normalize_model_id(pm)
                                continue
                            if msg != "shell.turn.inference_done":
                                continue
                            sid = str(obj.get("sid") or "").strip()
                            if not sid:
                                continue
                            ts = _parse_ts_ms(obj.get("ts"))
                            if ts is None:
                                continue
                            p_tok = _safe_int(ctx.get("prompt_tokens"))
                            c_read = _safe_int(ctx.get("cached_prompt_tokens"))
                            c_tok = _safe_int(ctx.get("completion_tokens"))
                            r_tok = _safe_int(ctx.get("reasoning_tokens"))
                            if p_tok + c_tok <= 0:
                                continue
                            m_str = (
                                str(ctx.get("model") or "").strip()
                                or sid_models.get(sid)
                                or (pid_models.get(pid) if pid is not None else None)
                                or ""
                            )
                            uni_records.append({
                                "sid": sid,
                                "model": _normalize_model_id(m_str) if m_str else "",
                                "timestampMs": ts,
                                "uncachedInputTokens": max(0, p_tok - c_read),
                                "cachedInputTokens": c_read,
                                "cacheCreationTokens": 0,
                                "outputTokens": max(0, c_tok - r_tok),
                                "reasoningTokens": r_tok,
                                "dedupKey": f"grok-unified:{sid}:{idx}:{ts}",
                            })
                    cache_files[u_cache_key] = _build_cache_entry(uni_records, fp_sig=u_fp_sig)
                except OSError:
                    uni_records = []

            uni_covered: set[str] = set()
            for item in uni_records:
                sid = str(item.get("sid") or "")
                if not sid or sid in covered_sids:
                    continue
                uni_covered.add(sid)
                if int(item["timestampMs"]) < cutoff_ms:
                    continue
                m_resolved = str(item.get("model") or "")
                if not m_resolved or m_resolved == "unknown":
                    s_dir = session_dirs_by_sid.get(sid)
                    m_resolved = _grok_session_model_from_dir(s_dir) if s_dir is not None else "grok-4.7-build"
                deduped[item["dedupKey"]] = {
                    "cli": "Grok Build",
                    "model": m_resolved,
                    "timestampMs": int(item["timestampMs"]),
                    "uncachedInputTokens": int(item["uncachedInputTokens"]),
                    "cachedInputTokens": int(item["cachedInputTokens"]),
                    "cacheCreationTokens": 0,
                    "outputTokens": int(item["outputTokens"]),
                    "reasoningTokens": int(item["reasoningTokens"]),
                    "reportedCostUsd": None,
                    "dedupKey": item["dedupKey"],
                }
            covered_sids.update(uni_covered)

    for sid, s_dir in session_dirs_by_sid.items():
        if sid in covered_sids:
            continue
        sig_path = s_dir / "signals.json"
        if not sig_path.is_file():
            continue
        try:
            sig_st = sig_path.stat()
            if sig_st.st_mtime_ns // 1_000_000 < cutoff_ms:
                continue
            sig_obj = json.loads(sig_path.read_text("utf-8"))
        except Exception:
            continue
        if not isinstance(sig_obj, dict):
            continue
        eff_total = _safe_int(sig_obj.get("totalTokensBeforeCompaction")) + _safe_int(sig_obj.get("contextTokensUsed"))
        if eff_total <= 0:
            continue
        ts = sig_st.st_mtime_ns // 1_000_000
        m_resolved = _grok_session_model_from_dir(s_dir)
        d_key = f"grok:{sid}:signals"
        deduped[d_key] = {
            "cli": "Grok Build",
            "model": m_resolved,
            "timestampMs": ts,
            "uncachedInputTokens": eff_total,
            "cachedInputTokens": 0,
            "cacheCreationTokens": 0,
            "outputTokens": 0,
            "reasoningTokens": 0,
            "reportedCostUsd": None,
            "dedupKey": d_key,
        }

    return list(deduped.values())
