# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import json
import os
from pathlib import Path
from typing import Any

from ..cache import _build_cache_entry, _cache_entry_covers
from ..common import _normalize_model_id, _parse_ts_ms, _safe_int, _total_tokens

def _read_kimi_cli_default_model(kimi_root: Path) -> str:
    toml_path = kimi_root / "config.toml"
    if toml_path.is_file():
        try:
            import tomllib
            cfg = tomllib.loads(toml_path.read_text("utf-8"))
            if isinstance(cfg, dict):
                def_key = str(cfg.get("default_model") or "").strip()
                models_map = cfg.get("models") if isinstance(cfg.get("models"), dict) else {}
                if def_key and isinstance(models_map.get(def_key), dict):
                    m_name = str(models_map[def_key].get("model") or "").strip()
                    if m_name:
                        return _normalize_model_id(m_name)
                if def_key:
                    return _normalize_model_id(def_key)
        except Exception:
            pass
    json_path = kimi_root / "config.json"
    if json_path.is_file():
        try:
            cfg = json.loads(json_path.read_text("utf-8"))
            if isinstance(cfg, dict):
                m_name = str(cfg.get("model") or cfg.get("default_model") or "").strip()
                if m_name:
                    return _normalize_model_id(m_name)
        except Exception:
            pass
    return "kimi-for-coding"


def _concrete_kimi_code_model(raw: Any) -> str | None:
    if not isinstance(raw, str):
        return None
    s = raw.strip()
    if s.lower().startswith("kimi-code/"):
        s = s[len("kimi-code/"):].strip()
    if len(s) >= 4 and s.startswith("__") and s.endswith("__"):
        return None
    if not s or s.lower() in ("default", "auto", "config", "unknown"):
        return None
    return _normalize_model_id(s)


def _scan_kimi(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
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
        if p not in roots and (p / "sessions").is_dir():
            roots.append(p)
    if not roots:
        return []

    deduped: dict[str, dict[str, Any]] = {}
    default_models: dict[Path, str] = {}

    for root in roots:
        sessions_dir = root / "sessions"
        for wire_path in sorted(sessions_dir.rglob("wire.jsonl")):
            try:
                st = wire_path.stat()
            except OSError:
                continue
            fallback_ts = st.st_mtime_ns // 1_000_000
            if fallback_ts < cutoff_ms - 86_400_000:
                continue
            is_kimi_code = wire_path.parent.parent.name == "agents"
            if not is_kimi_code:
                root_default_model = default_models.get(root)
                if root_default_model is None:
                    root_default_model = _read_kimi_cli_default_model(root)
                    default_models[root] = root_default_model
                fp_sig = f"{st.st_mtime_ns}:{st.st_size}:{root_default_model}"
            else:
                root_default_model = "kimi-for-coding"
                fp_sig = f"{st.st_mtime_ns}:{st.st_size}"

            cache_key = f"kimi::{wire_path}"
            cached = cache_files.get(cache_key)
            if isinstance(cached, dict) and cached.get("fp_sig") == fp_sig and _cache_entry_covers(cached, cutoff_ms):
                file_records = cached["records"]
            else:
                file_records = []
                try:
                    with wire_path.open("r", encoding="utf-8", errors="replace") as fh:
                        if is_kimi_code:
                            session_id = wire_path.parent.parent.parent.name or "unknown"
                            agent_id = wire_path.parent.name or "main"
                            latest_req_model: str | None = None
                            pending_req_ms: int | None = None
                            for idx, raw_ln in enumerate(fh):
                                if idx == 0 and raw_ln.startswith("\ufeff"):
                                    raw_ln = raw_ln[1:]
                                ln = raw_ln.strip()
                                if not ln:
                                    continue
                                try:
                                    obj = json.loads(ln)
                                except Exception:
                                    continue
                                if not isinstance(obj, dict):
                                    continue
                                ltype = obj.get("type")
                                if ltype == "llm.request":
                                    cm = _concrete_kimi_code_model(obj.get("model"))
                                    if cm:
                                        latest_req_model = cm
                                    pending_req_ms = _parse_ts_ms(obj.get("time"))
                                    continue
                                if ltype != "usage.record" or obj.get("usageScope") != "turn":
                                    continue
                                req_ms = pending_req_ms
                                pending_req_ms = None
                                u = obj.get("usage")
                                if not isinstance(u, dict):
                                    continue
                                inp = _safe_int(u.get("inputOther") if "inputOther" in u else u.get("input_other"))
                                out_tok = _safe_int(u.get("output"))
                                c_read = _safe_int(u.get("inputCacheRead") if "inputCacheRead" in u else u.get("input_cache_read"))
                                c_write = _safe_int(u.get("inputCacheCreation") if "inputCacheCreation" in u else u.get("input_cache_creation"))
                                if inp + out_tok + c_read + c_write <= 0:
                                    continue
                                model = _concrete_kimi_code_model(obj.get("model")) or latest_req_model or "kimi-for-coding"
                                wire_ms = _parse_ts_ms(obj.get("time"))
                                ts = req_ms if (req_ms is not None and wire_ms is not None and wire_ms > req_ms) else (wire_ms or fallback_ts)
                                file_records.append({
                                    "cli": "Kimi Code",
                                    "model": model,
                                    "timestampMs": ts,
                                    "uncachedInputTokens": inp,
                                    "cachedInputTokens": c_read,
                                    "cacheCreationTokens": c_write,
                                    "outputTokens": out_tok,
                                    "reasoningTokens": 0,
                                    "reportedCostUsd": None,
                                    "dedupKey": f"kimi-code:{session_id}:{agent_id}:{idx}:{ts}",
                                })
                        else:
                            session_id = wire_path.parent.name or "unknown"
                            by_msg_id: dict[str, tuple[int, bool]] = {}
                            for idx, raw_ln in enumerate(fh):
                                if idx == 0 and raw_ln.startswith("\ufeff"):
                                    raw_ln = raw_ln[1:]
                                ln = raw_ln.strip()
                                if not ln:
                                    continue
                                try:
                                    obj = json.loads(ln)
                                except Exception:
                                    continue
                                if not isinstance(obj, dict) or obj.get("type") == "metadata":
                                    continue
                                msg = obj.get("message")
                                if not isinstance(msg, dict) or msg.get("type") != "StatusUpdate":
                                    continue
                                payload = msg.get("payload")
                                if not isinstance(payload, dict):
                                    continue
                                tu = payload.get("token_usage")
                                if not isinstance(tu, dict):
                                    continue
                                inp = _safe_int(tu.get("input_other") if "input_other" in tu else tu.get("inputOther"))
                                out_tok = _safe_int(tu.get("output"))
                                c_read = _safe_int(tu.get("input_cache_read") if "input_cache_read" in tu else tu.get("inputCacheRead"))
                                c_write = _safe_int(tu.get("input_cache_creation") if "input_cache_creation" in tu else tu.get("inputCacheCreation"))
                                tot_cand = inp + out_tok + c_read + c_write
                                if tot_cand <= 0:
                                    continue
                                ts_parsed = _parse_ts_ms(obj.get("timestamp"))
                                has_wire_ts = ts_parsed is not None
                                ts = ts_parsed if ts_parsed is not None else fallback_ts
                                raw_mid = str(payload.get("message_id") or "").strip()
                                dedup_key = f"kimi:{session_id}:{raw_mid or f'line-{idx}'}"
                                rec = {
                                    "cli": "Kimi Code",
                                    "model": root_default_model,
                                    "timestampMs": ts,
                                    "uncachedInputTokens": inp,
                                    "cachedInputTokens": c_read,
                                    "cacheCreationTokens": c_write,
                                    "outputTokens": out_tok,
                                    "reasoningTokens": 0,
                                    "reportedCostUsd": None,
                                    "dedupKey": dedup_key,
                                }
                                if raw_mid and raw_mid in by_msg_id:
                                    prev_idx, prev_wire = by_msg_id[raw_mid]
                                    prev_rec = file_records[prev_idx]
                                    prev_tot = _total_tokens(prev_rec)
                                    replace = (
                                        tot_cand > prev_tot
                                        or (
                                            tot_cand == prev_tot
                                            and (
                                                (has_wire_ts and not prev_wire)
                                                or (has_wire_ts == prev_wire and ts >= int(prev_rec["timestampMs"]))
                                            )
                                        )
                                    )
                                    if replace:
                                        file_records[prev_idx] = rec
                                        by_msg_id[raw_mid] = (prev_idx, has_wire_ts)
                                else:
                                    if raw_mid:
                                        by_msg_id[raw_mid] = (len(file_records), has_wire_ts)
                                    file_records.append(rec)
                except OSError:
                    continue

                cache_files[cache_key] = _build_cache_entry(file_records, fp_sig=fp_sig)

            for rec in file_records:
                if rec["timestampMs"] >= cutoff_ms:
                    deduped[rec["dedupKey"]] = rec

    return list(deduped.values())
