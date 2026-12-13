# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from .. import pricing
from ..cache import _read_jsonl_incremental, _valid_codex_state
from ..common import _normalize_model_id, _parse_ts_ms, _safe_float, _safe_int

def _codex_rollout_init_state() -> dict[str, Any]:
    return {
        "model": "gpt-5-codex",
        "fast": False,
        "prev_totals": None,
        "fork_child_id": None,
        "fork_replay": False,
        "fork_user": False,
    }


def _uuid7_ms(value: Any) -> int | None:
    if not isinstance(value, str):
        return None
    hexed = value.replace("-", "")
    if len(hexed) != 32 or hexed[12] != "7":
        return None
    try:
        return int(hexed[:12], 16)
    except ValueError:
        return None


def _codex_fork_parent(payload: dict[str, Any]) -> str:
    parent = payload.get("forked_from_id")
    if isinstance(parent, str) and parent:
        return parent
    source = payload.get("source")
    spawn = source.get("subagent") if isinstance(source, dict) else None
    spawn = spawn.get("thread_spawn") if isinstance(spawn, dict) else None
    parent = spawn.get("parent_thread_id") if isinstance(spawn, dict) else None
    return parent if isinstance(parent, str) else ""


def _codex_turn_is_child_own(state: dict[str, Any], turn_id: Any, task_started: bool) -> bool:
    child_ms = _uuid7_ms(state.get("fork_child_id"))
    turn_ms = _uuid7_ms(turn_id)
    if child_ms is not None and turn_ms is not None:
        return turn_ms >= child_ms
    return task_started or bool(state.get("fork_user"))


def _codex_totals(usage: Any) -> dict[str, int] | None:
    if not isinstance(usage, dict):
        return None
    return {
        "in": _safe_int(usage.get("input_tokens")),
        "cached": _safe_int(usage.get("cached_input_tokens")),
        "write": _safe_int(usage.get("cache_write_input_tokens")),
        "out": _safe_int(usage.get("output_tokens")),
        "reason": _safe_int(usage.get("reasoning_output_tokens")),
    }


def _codex_rollout_parse_line(
    obj: dict[str, Any],
    state: dict[str, Any],
    require_ts: bool = True,
) -> dict[str, Any] | None:
    t = obj.get("type")
    ts = _parse_ts_ms(obj.get("timestamp"))
    payload = obj.get("payload")
    if not isinstance(payload, dict):
        payload = {}

    if t == "session_meta":
        if not state.get("fork_child_id") and _codex_fork_parent(payload):
            raw_id = payload.get("id")
            state["fork_child_id"] = raw_id if isinstance(raw_id, str) and raw_id else "fork"
            state["fork_replay"] = True
            state["fork_user"] = payload.get("thread_source") == "user"
        m_info = payload.get("model_info") if isinstance(payload.get("model_info"), dict) else {}
        m = payload.get("model") or payload.get("model_id") or m_info.get("slug") or m_info.get("model")
        if isinstance(m, str) and m.strip():
            state["model"] = _normalize_model_id(m)
        if "service_tier" in payload:
            tier = str(payload.get("service_tier") or "").lower()
            state["fast"] = tier in ("fast", "priority")
        return None

    if t in ("turn_context", "event_msg") and state.get("fork_replay"):
        started = t == "event_msg" and payload.get("type") == "task_started"
        if (t == "turn_context" or started) and _codex_turn_is_child_own(state, payload.get("turn_id"), started):
            state["fork_replay"] = False

    if t == "turn_context":
        m_info = payload.get("model_info") if isinstance(payload.get("model_info"), dict) else {}
        m = payload.get("model") or payload.get("model_name") or m_info.get("slug") or m_info.get("model")
        if isinstance(m, str) and m.strip():
            state["model"] = _normalize_model_id(m)
        if "service_tier" in payload:
            tier = str(payload.get("service_tier") or "").lower()
            state["fast"] = tier in ("fast", "priority")
        return None

    if t == "response_item":
        m = payload.get("model") or payload.get("model_name")
        if isinstance(m, str) and m.strip():
            state["model"] = _normalize_model_id(m)
        return None

    if t == "thread_settings_applied" or (t == "event_msg" and payload.get("type") == "thread_settings_applied"):
        settings = payload.get("thread_settings")
        if not isinstance(settings, dict):
            settings = payload.get("settings")
        if isinstance(settings, dict):
            tier = str(settings.get("service_tier") or "").lower()
            state["fast"] = tier in ("fast", "priority")
            m = settings.get("model")
            if isinstance(m, str) and m.strip():
                state["model"] = _normalize_model_id(m)
        return None

    if t == "event_msg" and payload.get("type") in ("model_rerouted", "rerouted"):
        r_info = payload.get("info") if isinstance(payload.get("info"), dict) else {}
        rerouted = (
            payload.get("to_model")
            or payload.get("destination_model")
            or payload.get("target_model")
            or payload.get("model")
            or r_info.get("to_model")
            or r_info.get("destination_model")
            or r_info.get("model")
        )
        if isinstance(rerouted, str) and rerouted.strip():
            state["model"] = _normalize_model_id(rerouted)
        return None

    if t != "event_msg" or payload.get("type") != "token_count":
        return None

    if require_ts and ts is None:
        return None
    info = payload.get("info")
    if not isinstance(info, dict):
        return None

    last = info.get("last_token_usage")
    raw_prev = state.get("prev_totals")
    prev = raw_prev if isinstance(raw_prev, dict) else None
    cur_tot = _codex_totals(info.get("total_token_usage"))

    if state.get("fork_replay"):
        if cur_tot is not None:
            state["prev_totals"] = cur_tot
        return None

    if cur_tot is not None:
        if prev is not None and (
            cur_tot["in"] == prev.get("in")
            and cur_tot["cached"] == prev.get("cached")
            and cur_tot["write"] == prev.get("write")
            and cur_tot["out"] == prev.get("out")
            and cur_tot["reason"] == prev.get("reason")
        ):
            return None

    if isinstance(last, dict):
        d_in = _safe_int(last.get("input_tokens"))
        d_cached = _safe_int(last.get("cached_input_tokens"))
        d_write = _safe_int(last.get("cache_write_input_tokens"))
        d_out = _safe_int(last.get("output_tokens"))
        d_reason = _safe_int(last.get("reasoning_output_tokens"))
        if cur_tot is not None and prev is not None:
            p_in = _safe_int(prev.get("in"))
            p_out = _safe_int(prev.get("out"))
            if cur_tot["in"] >= p_in and cur_tot["out"] >= p_out:
                diff_in = cur_tot["in"] - p_in
                diff_out = cur_tot["out"] - p_out
                if d_in > diff_in or d_out > diff_out:
                    d_in = diff_in
                    d_cached = max(0, cur_tot["cached"] - _safe_int(prev.get("cached")))
                    d_write = max(0, cur_tot["write"] - _safe_int(prev.get("write")))
                    d_out = diff_out
                    d_reason = max(0, cur_tot["reason"] - _safe_int(prev.get("reason")))
    elif cur_tot is not None:
        if prev is not None and cur_tot["in"] >= _safe_int(prev.get("in")) and cur_tot["out"] >= _safe_int(prev.get("out")):
            d_in = cur_tot["in"] - _safe_int(prev.get("in"))
            d_cached = max(0, cur_tot["cached"] - _safe_int(prev.get("cached")))
            d_write = max(0, cur_tot["write"] - _safe_int(prev.get("write")))
            d_out = cur_tot["out"] - _safe_int(prev.get("out"))
            d_reason = max(0, cur_tot["reason"] - _safe_int(prev.get("reason")))
        else:
            d_in = cur_tot["in"]
            d_cached = cur_tot["cached"]
            d_write = cur_tot["write"]
            d_out = cur_tot["out"]
            d_reason = cur_tot["reason"]
    else:
        return None

    if cur_tot is not None:
        state["prev_totals"] = cur_tot

    uncached = max(0, d_in - d_cached - d_write)
    if uncached + d_cached + d_write + d_out <= 0:
        return None

    reason_tok = min(d_out, max(0, d_reason))
    text_out = max(0, d_out - reason_tok)
    model = _normalize_model_id(
        info.get("model") or info.get("model_name") or payload.get("model") or state.get("model") or "gpt-5-codex"
    )
    return {
        "cli": "Codex",
        "model": model,
        "speed": "codex:fast" if state.get("fast") else None,
        "timestampMs": ts or 0,
        "uncachedInputTokens": uncached,
        "cachedInputTokens": d_cached,
        "cacheCreationTokens": d_write,
        "outputTokens": text_out,
        "reasoningTokens": reason_tok,
        "reportedCostUsd": None,
        "_lineOffset": _safe_int(state.get("_line_offset")),
    }


def _scan_codex(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    codex_home = Path(os.environ.get("CODEX_HOME") or (home / ".codex"))
    roots = [codex_home / "sessions", codex_home / "archived_sessions"]
    files: set[str] = set()
    for r in roots:
        if r.is_dir():
            for path in r.rglob("*.jsonl"):
                try:
                    if path.stat().st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
                        files.add(str(path))
                except OSError:
                    pass

    deduped: dict[str, dict[str, Any]] = {}
    for fp in sorted(files):
        fname = Path(fp).name
        for rec in _read_jsonl_incremental(
            fp,
            cache_files,
            _codex_rollout_parse_line,
            _codex_rollout_init_state,
            cutoff_ms=cutoff_ms,
            state_validator=_valid_codex_state,
        ):
            if rec["timestampMs"] >= cutoff_ms:
                dkey = f"codex:{fname}:{_safe_int(rec.get('_lineOffset'))}"
                clean_rec = dict(rec)
                clean_rec.pop("_lineOffset", None)
                deduped[dkey] = clean_rec
    return list(deduped.values())


def _normalize_codex_plan_status(raw: Any) -> str:
    if not isinstance(raw, str):
        return "unknown"
    key = raw.strip().lower().replace("-", "_")
    if key in ("pending", "todo", "not_started"):
        return "pending"
    if key in ("in_progress", "inprogress", "running", "active"):
        return "in_progress"
    if key in ("completed", "done", "finished", "succeeded"):
        return "completed"
    if key == "skipped":
        return "skipped"
    if key in ("failed", "error"):
        return "failed"
    if key in ("cancelled", "canceled", "aborted"):
        return "cancelled"
    return "unknown"


def _parse_codex_rollout_plan(raw: Any, turn_ordinal: int) -> tuple[bool, dict[str, Any] | None]:
    if isinstance(raw, str):
        s = raw.strip()
        if not s.startswith("{"):
            return False, None
        try:
            raw = json.loads(s)
        except ValueError:
            return False, None
    if not isinstance(raw, dict):
        return False, None
    raw_plan = raw.get("plan")
    if not isinstance(raw_plan, list):
        return False, None
    entries: list[dict[str, Any]] = []
    for item in raw_plan:
        if not isinstance(item, dict):
            return False, None
        step = item.get("step") or item.get("content") or item.get("title")
        if not isinstance(step, str) or not step.strip():
            return False, None
        entries.append({
            "text": step.strip(),
            "status": _normalize_codex_plan_status(item.get("status")),
        })
    if not entries:
        return True, None
    explanation = raw.get("explanation")
    plan_obj: dict[str, Any] = {
        "source": "codexPlan",
        "entries": entries,
        "turnOrdinal": turn_ordinal if turn_ordinal > 0 else 0,
        "knownStatus": True,
    }
    if isinstance(explanation, str) and explanation.strip():
        plan_obj["explanation"] = explanation.strip()
    return True, plan_obj


def summarize_codex_rollout(
    rollout_path: str | Path,
    catalog: dict[str, Any] | None = None,
) -> dict[str, Any]:
    active_cat = catalog if catalog is not None else pricing._get_pricing_catalog()
    state = _codex_rollout_init_state()
    cost_usd = 0.0
    priced = False
    event_count = 0
    uncached_sum = 0
    cached_sum = 0
    write_sum = 0
    output_sum = 0
    reasoning_sum = 0
    last_usage: dict[str, Any] | None = None
    total_usage: dict[str, Any] | None = None
    context_window: int | None = None
    last_model: str | None = None
    last_speed: str | None = None
    user_event_ordinal = 0
    user_response_ordinal = 0
    latest_task_plan: dict[str, Any] | None = None
    path = Path(rollout_path)
    if path.is_file():
        try:
            with path.open("r", encoding="utf-8", errors="ignore") as f:
                for line_idx, line in enumerate(f, start=1):
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        obj = json.loads(line)
                    except Exception:
                        continue
                    if not isinstance(obj, dict):
                        continue
                    state["_line_offset"] = line_idx
                    t = obj.get("type")
                    payload = obj.get("payload")
                    if t == "event_msg" and isinstance(payload, dict):
                        ptype = payload.get("type")
                        if ptype == "user_message":
                            user_event_ordinal += 1
                        elif ptype == "plan_update":
                            ok_p, parsed_p = _parse_codex_rollout_plan(
                                payload,
                                user_event_ordinal or user_response_ordinal,
                            )
                            if ok_p:
                                latest_task_plan = parsed_p
                        elif ptype == "token_count":
                            info = payload.get("info")
                            if isinstance(info, dict):
                                if isinstance(info.get("last_token_usage"), dict):
                                    last_usage = info["last_token_usage"]
                                if isinstance(info.get("total_token_usage"), dict):
                                    total_usage = info["total_token_usage"]
                                cw = _safe_int(info.get("model_context_window"))
                                if cw > 0:
                                    context_window = cw
                    elif t == "response_item" and isinstance(payload, dict):
                        ptype = payload.get("type")
                        if ptype == "message" and payload.get("role") == "user":
                            user_response_ordinal += 1
                        elif ptype == "function_call" and payload.get("name") == "update_plan":
                            ok_p, parsed_p = _parse_codex_rollout_plan(
                                payload.get("arguments"),
                                user_event_ordinal or user_response_ordinal,
                            )
                            if ok_p:
                                latest_task_plan = parsed_p
                    rec = _codex_rollout_parse_line(obj, state, require_ts=False)
                    if rec is not None:
                        priced_rec = pricing._price_record(rec, catalog=active_cat, event_count=1)
                        event_count += 1
                        cost_usd += _safe_float(priced_rec.get("costUsd")) or 0.0
                        if priced_rec.get("costSource") != "unpriced":
                            priced = True
                        uncached_sum += _safe_int(rec.get("uncachedInputTokens"))
                        cached_sum += _safe_int(rec.get("cachedInputTokens"))
                        write_sum += _safe_int(rec.get("cacheCreationTokens"))
                        output_sum += _safe_int(rec.get("outputTokens"))
                        reasoning_sum += _safe_int(rec.get("reasoningTokens"))
                        last_model = rec.get("model")
                        last_speed = "fast" if rec.get("speed") == "codex:fast" else None
        except OSError:
            pass
    prev = state.get("prev_totals")
    if isinstance(prev, dict):
        baseline_totals = {
            "inputTokens": _safe_int(prev.get("in")),
            "cachedInputTokens": _safe_int(prev.get("cached")),
            "cacheWriteInputTokens": _safe_int(prev.get("write")),
            "outputTokens": _safe_int(prev.get("out")),
            "reasoningOutputTokens": _safe_int(prev.get("reason")),
        }
    elif isinstance(total_usage, dict):
        baseline_totals = {
            "inputTokens": _safe_int(total_usage.get("input_tokens")),
            "cachedInputTokens": _safe_int(total_usage.get("cached_input_tokens")),
            "cacheWriteInputTokens": _safe_int(total_usage.get("cache_write_input_tokens")),
            "outputTokens": _safe_int(total_usage.get("output_tokens")),
            "reasoningOutputTokens": _safe_int(total_usage.get("reasoning_output_tokens")),
        }
    else:
        baseline_totals = {
            "inputTokens": uncached_sum + cached_sum + write_sum,
            "cachedInputTokens": cached_sum,
            "cacheWriteInputTokens": write_sum,
            "outputTokens": output_sum + reasoning_sum,
            "reasoningOutputTokens": reasoning_sum,
        }
    return {
        "costUsd": cost_usd,
        "priced": priced,
        "eventCount": event_count,
        "hasUsage": event_count > 0 or isinstance(total_usage, dict) or isinstance(last_usage, dict),
        "totals": baseline_totals,
        "last": last_usage,
        "modelContextWindow": context_window,
        "model": last_model or state.get("model"),
        "speed": last_speed if last_speed is not None else ("fast" if state.get("fast") else None),
        "taskPlan": latest_task_plan,
        "userTurnCount": user_event_ordinal or user_response_ordinal,
    }


def collect_codex_session_pricing(rollout_path: str | None = None) -> dict[str, Any]:
    cat = pricing._get_pricing_catalog()
    res: dict[str, Any] = {
        "catalog": pricing._serialize_pricing_catalog(cat),
    }
    if isinstance(rollout_path, str) and rollout_path.strip():
        res["rollout"] = summarize_codex_rollout(rollout_path.strip(), catalog=cat)
    else:
        res["rollout"] = None
    return res
