from __future__ import annotations

import json
import os
import select
import subprocess
import time
from pathlib import Path
from typing import Any

from ..cache import _build_cache_entry, _cache_entry_covers
from ..common import _normalize_model_id, _parse_ts_ms, _safe_int

MAX_DSH_DECOMPRESSED_BYTES = 134_217_728


MAX_DSH_LINE_BYTES = 16_777_216


MAX_PRE_HEADER_EVENTS = 64


MAX_V3_BUFFERED_EVENTS = 4096


def _iter_dsh_json_objects(path: Path, on_obj: Any) -> bool:
    try:
        with path.open("rb") as fh:
            magic = fh.read(4)
    except OSError:
        return False

    def _consume_line_text(raw_line: str, idx: int) -> None:
        if idx == 0 and raw_line.startswith("\ufeff"):
            raw_line = raw_line[1:]
        line = raw_line.strip()
        if not line:
            return
        try:
            obj = json.loads(line)
        except Exception:
            return
        if isinstance(obj, dict) and isinstance(obj.get("type"), str):
            on_obj(obj)

    def _consume_raw_line(raw_bytes: bytes, idx: int) -> None:
        _consume_line_text(raw_bytes.decode("utf-8", errors="replace"), idx)

    def _consume_lines(line_iter: Any) -> None:
        for idx, raw_line in enumerate(line_iter):
            _consume_line_text(raw_line, idx)

    if magic == b"\x28\xb5\x2f\xfd":
        try:
            from compression import zstd
            deadline = time.monotonic() + 15.0
            total_bytes = 0
            with zstd.ZstdFile(path, "rb") as zf:
                for idx, raw_bytes in enumerate(zf):
                    if time.monotonic() > deadline:
                        return False
                    total_bytes += len(raw_bytes)
                    if total_bytes > MAX_DSH_DECOMPRESSED_BYTES:
                        return False
                    _consume_raw_line(raw_bytes, idx)
            return True
        except ImportError:
            proc: subprocess.Popen[bytes] | None = None
            try:
                proc = subprocess.Popen(
                    ["zstd", "-dc", "--", str(path)],
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.DEVNULL,
                    cwd="/",
                )
                if proc.stdout is None:
                    return False
                fd = proc.stdout.fileno()
                deadline = time.monotonic() + 15.0
                buf = bytearray()
                total_bytes = 0
                line_idx = 0
                while True:
                    rem = deadline - time.monotonic()
                    if rem <= 0:
                        return False
                    ready, _, _ = select.select([fd], [], [], min(0.25, rem))
                    if not ready:
                        if proc.poll() is not None:
                            break
                        continue
                    chunk = os.read(fd, 65536)
                    if not chunk:
                        break
                    total_bytes += len(chunk)
                    if total_bytes > MAX_DSH_DECOMPRESSED_BYTES:
                        return False
                    buf.extend(chunk)
                    while True:
                        nl = buf.find(b"\n")
                        if nl < 0:
                            break
                        raw_line = bytes(buf[:nl])
                        del buf[: nl + 1]
                        _consume_raw_line(raw_line, line_idx)
                        line_idx += 1
                    if len(buf) > MAX_DSH_LINE_BYTES:
                        return False
                if buf:
                    _consume_raw_line(bytes(buf), line_idx)
                rem = max(0.1, deadline - time.monotonic())
                rc = proc.wait(timeout=rem)
                return rc == 0
            except Exception:
                return False
            finally:
                if proc is not None:
                    if proc.stdout is not None:
                        try:
                            proc.stdout.close()
                        except Exception:
                            pass
                    if proc.poll() is None:
                        try:
                            proc.kill()
                        except Exception:
                            pass
                    try:
                        proc.wait(timeout=1.0)
                    except Exception:
                        pass
        except Exception:
            return False
    try:
        with path.open("r", encoding="utf-8", errors="replace") as fh:
            _consume_lines(fh)
        return True
    except OSError:
        return False


def _extract_dsh_event_usage(data: dict[str, Any], event_type: str) -> dict[str, Any] | None:
    if event_type in ("assistant/message", "compaction/summary") and isinstance(data.get("usage"), dict):
        return data["usage"]
    if event_type not in ("assistant/message", "assistant/attempt"):
        return None
    stream = data.get("stream")
    if not isinstance(stream, list):
        return None
    for item in reversed(stream):
        if not isinstance(item, dict):
            continue
        chunk = item.get("chunk") if isinstance(item.get("chunk"), dict) else item
        if chunk.get("type") == "usage" and isinstance(chunk.get("usage"), dict):
            return chunk["usage"]
    return None


def _compact_dsh_event(obj: dict[str, Any]) -> dict[str, Any] | None:
    ev_type = obj.get("type")
    data = obj.get("data") if isinstance(obj.get("data"), dict) else {}
    if ev_type == "session":
        return {"type": "session", "id": obj.get("id")}
    if ev_type == "request/header":
        hdr = data.get("header") if isinstance(data.get("header"), dict) else {}
        cfg = hdr.get("config") if isinstance(hdr.get("config"), dict) else {}
        compact_ctx: dict[str, str] = {}
        if isinstance(cfg.get("provider"), str) and cfg["provider"].strip():
            compact_ctx["provider"] = cfg["provider"].strip()
        if isinstance(cfg.get("model"), str) and cfg["model"].strip():
            compact_ctx["model"] = cfg["model"].strip()
        return {"type": "request/context", "data": compact_ctx} if compact_ctx else None
    if ev_type == "request/context":
        compact_ctx = {}
        if isinstance(data.get("provider"), str) and data["provider"].strip():
            compact_ctx["provider"] = data["provider"].strip()
        if isinstance(data.get("model"), str) and data["model"].strip():
            compact_ctx["model"] = data["model"].strip()
        return {"type": "request/context", "data": compact_ctx} if compact_ctx else None
    if ev_type in ("step/start", "llm/retry-started"):
        turn_v = data.get("turn")
        step_v = data.get("step")
        if isinstance(turn_v, int) and isinstance(step_v, int):
            return {"type": ev_type, "time": obj.get("time"), "data": {"turn": turn_v, "step": step_v}}
        return None
    if ev_type in ("assistant/message", "assistant/attempt", "compaction/summary"):
        usage = _extract_dsh_event_usage(data, ev_type)
        if not isinstance(usage, dict):
            return None
        uncached = _safe_int(usage.get("inputTokens"))
        c_read = _safe_int(usage.get("cacheReadTokens"))
        c_write = _safe_int(usage.get("cacheWriteTokens"))
        out_raw = _safe_int(usage.get("outputTokens"))
        reason = _safe_int(usage.get("reasoningTokens"))
        out_tok = max(0, out_raw - reason)
        if uncached + c_read + c_write + out_tok + reason <= 0:
            return None
        if _parse_ts_ms(obj.get("time")) is None:
            return None
        compact_usage = {
            "inputTokens": uncached,
            "cacheReadTokens": c_read,
            "cacheWriteTokens": c_write,
            "outputTokens": out_raw,
            "reasoningTokens": reason,
        }
        msg_obj = data.get("message") if isinstance(data.get("message"), dict) else {}
        source = msg_obj.get("source") if isinstance(msg_obj.get("source"), dict) else {}
        replay = source.get("replayState") if isinstance(source.get("replayState"), dict) else {}
        resp_meta = replay.get("response") if isinstance(replay.get("response"), dict) else {}
        compact_source: dict[str, Any] = {}
        if source.get("provider") is not None:
            compact_source["provider"] = source.get("provider")
        if isinstance(source.get("model"), str) and source["model"].strip():
            compact_source["model"] = source["model"]
        if resp_meta.get("responseModel") is not None:
            compact_source["replayState"] = {"response": {"responseModel": resp_meta.get("responseModel")}}
        compact_data: dict[str, Any] = {
            "turn": data.get("turn"),
            "step": data.get("step"),
            "message": {"id": msg_obj.get("id"), "source": compact_source},
        }
        if ev_type == "assistant/attempt":
            compact_data["stream"] = [{"type": "usage", "usage": compact_usage}]
            if data.get("attemptId") is not None:
                compact_data["attemptId"] = data.get("attemptId")
            if data.get("retryId") is not None:
                compact_data["retryId"] = data.get("retryId")
        else:
            compact_data["usage"] = compact_usage
            if ev_type == "compaction/summary" and data.get("compactionId") is not None:
                compact_data["compactionId"] = data.get("compactionId")
        return {
            "type": ev_type,
            "seq": obj.get("seq"),
            "time": obj.get("time"),
            "data": compact_data,
        }
    return None


def _scan_deepseek(home: Path, cache_files: dict[str, Any], cutoff_ms: int) -> list[dict[str, Any]]:
    dsh_home = Path(os.environ.get("DSH_HOME") or (home / ".dsh"))
    sessions_dir = dsh_home / "sessions"
    if not sessions_dir.is_dir():
        return []
    deduped: dict[str, dict[str, Any]] = {}
    candidates: list[Path] = []
    for path in sessions_dir.rglob("session*.jsonl*"):
        name = path.name
        if name.endswith((".lock", ".tmp")) or not name.endswith((".jsonl", ".jsonl.zst", ".jsonl.zstd")):
            continue
        try:
            st = path.stat()
        except OSError:
            continue
        if st.st_mtime_ns // 1_000_000 >= cutoff_ms - 86_400_000:
            candidates.append(path)

    for path in sorted(candidates):
        try:
            st = path.stat()
        except OSError:
            continue
        cache_key = f"dsh::{path}"
        fp_sig = f"{st.st_mtime_ns}:{st.st_size}"
        cached = cache_files.get(cache_key)
        if isinstance(cached, dict) and cached.get("fp_sig") == fp_sig and _cache_entry_covers(cached, cutoff_ms):
            file_records = cached["records"]
        else:
            pass_state: dict[str, Any] = {
                "header_seen": False,
                "pre_header_raw": 0,
                "pre_header_flushed": False,
                "seeded_v3": False,
                "v3_overflow": False,
                "rescan_needed": False,
                "seed_cut": 0,
                "last_tagged_cut": None,
            }
            pre_header: list[dict[str, Any]] = []
            v3_buffer: list[dict[str, Any]] = []

            dsh_state: dict[str, Any] = {
                "session_id": path.parent.name or "unknown",
                "session_header_seen": False,
                "fallback_provider": "",
                "fallback_model": "",
                "last_settlement": None,
            }
            step_started: dict[tuple[int, int], int] = {}
            seen_local: set[str] = set()
            file_records = []

            def _reset_dsh_output() -> None:
                dsh_state["session_id"] = path.parent.name or "unknown"
                dsh_state["session_header_seen"] = False
                dsh_state["fallback_provider"] = ""
                dsh_state["fallback_model"] = ""
                dsh_state["last_settlement"] = None
                step_started.clear()
                seen_local.clear()
                file_records.clear()

            def _on_dsh_obj(obj: dict[str, Any]) -> None:
                ev_type = obj["type"]
                data = obj.get("data") if isinstance(obj.get("data"), dict) else {}

                if ev_type == "session":
                    dsh_state["session_header_seen"] = True
                    sid = str(obj.get("id") or "").strip()
                    if sid:
                        dsh_state["session_id"] = sid
                elif ev_type == "request/header":
                    hdr = data.get("header") if isinstance(data.get("header"), dict) else {}
                    cfg = hdr.get("config") if isinstance(hdr.get("config"), dict) else {}
                    if isinstance(cfg.get("provider"), str) and cfg["provider"].strip():
                        dsh_state["fallback_provider"] = cfg["provider"].strip()
                    if isinstance(cfg.get("model"), str) and cfg["model"].strip():
                        dsh_state["fallback_model"] = cfg["model"].strip()
                elif ev_type == "request/context":
                    if isinstance(data.get("provider"), str) and data["provider"].strip():
                        dsh_state["fallback_provider"] = data["provider"].strip()
                    if isinstance(data.get("model"), str) and data["model"].strip():
                        dsh_state["fallback_model"] = data["model"].strip()
                elif ev_type == "step/start":
                    turn_v = data.get("turn")
                    step_v = data.get("step")
                    if isinstance(turn_v, int) and isinstance(step_v, int):
                        ts_start = _parse_ts_ms(obj.get("time"))
                        if ts_start is not None:
                            step_started[(turn_v, step_v)] = ts_start
                        else:
                            step_started.pop((turn_v, step_v), None)
                elif ev_type == "llm/retry-started":
                    turn_v = data.get("turn")
                    step_v = data.get("step")
                    if isinstance(turn_v, int) and isinstance(step_v, int):
                        ts_retry = _parse_ts_ms(obj.get("time"))
                        if ts_retry is not None:
                            step_started[(turn_v, step_v)] = ts_retry
                        else:
                            step_started.pop((turn_v, step_v), None)
                        ls = dsh_state["last_settlement"]
                        if ls is not None and ls[0] == turn_v and ls[1] == step_v:
                            dsh_state["last_settlement"] = None
                elif ev_type in ("assistant/message", "assistant/attempt", "compaction/summary"):
                    seq_val = obj.get("seq")
                    seed_cut = pass_state["seed_cut"]
                    if dsh_state["session_header_seen"] and seed_cut > 0 and isinstance(seq_val, int) and seq_val < seed_cut:
                        return
                    usage = _extract_dsh_event_usage(data, ev_type)
                    if not isinstance(usage, dict):
                        return
                    uncached = _safe_int(usage.get("inputTokens"))
                    c_read = _safe_int(usage.get("cacheReadTokens"))
                    c_write = _safe_int(usage.get("cacheWriteTokens"))
                    out_raw = _safe_int(usage.get("outputTokens"))
                    reason = _safe_int(usage.get("reasoningTokens"))
                    out_tok = max(0, out_raw - reason)
                    if uncached + c_read + c_write + out_tok + reason <= 0:
                        return
                    raw_ts = _parse_ts_ms(obj.get("time"))
                    if raw_ts is None:
                        return

                    is_summary = ev_type == "compaction/summary"
                    is_attempt = ev_type == "assistant/attempt"
                    msg_obj = data.get("message") if isinstance(data.get("message"), dict) else {}
                    source = msg_obj.get("source") if isinstance(msg_obj.get("source"), dict) else {}
                    prov_id = str(source.get("provider") or dsh_state["fallback_provider"] or "deepseek").strip()
                    if prov_id.lower().startswith("migrated:"):
                        return

                    replay = source.get("replayState") if isinstance(source.get("replayState"), dict) else {}
                    resp_meta = replay.get("response") if isinstance(replay.get("response"), dict) else {}
                    resp_model_raw = str(resp_meta.get("responseModel") or "").strip()
                    if resp_model_raw.lower() == "keepalive":
                        resp_model_raw = ""
                    raw_model = (
                        resp_model_raw
                        or (source.get("model") if isinstance(source.get("model"), str) and source["model"].strip() else None)
                        or dsh_state["fallback_model"]
                        or "deepseek-chat"
                    )
                    model = _normalize_model_id(raw_model)

                    turn_v = data.get("turn")
                    step_v = data.get("step")
                    slot = (turn_v, step_v) if isinstance(turn_v, int) and isinstance(step_v, int) else None
                    anchor_ts = step_started.get(slot) if (not is_summary and slot is not None) else None
                    rec_ts = anchor_ts if (anchor_ts is not None and 0 < anchor_ts <= raw_ts) else raw_ts

                    cur_sid = dsh_state["session_id"]
                    if is_attempt:
                        att_id = str(data.get("attemptId") or data.get("retryId") or "").strip()
                        if att_id:
                            ident = f"attempt-id:{att_id}"
                        elif isinstance(seq_val, int):
                            ident = f"attempt-session:{cur_sid}:seq:{seq_val}"
                        elif slot is not None:
                            ident = f"attempt-session:{cur_sid}:turn:{slot[0]}:step:{slot[1]}:{raw_ts}"
                        else:
                            ident = f"attempt-session:{cur_sid}:{raw_ts}"
                    else:
                        msg_id = str(msg_obj.get("id") or "").strip()
                        cmp_id = str(data.get("compactionId") or "").strip() if is_summary else ""
                        if msg_id:
                            ident = f"msg:{msg_id}"
                        elif cmp_id:
                            ident = f"cmp:{cmp_id}"
                        elif isinstance(seq_val, int):
                            ident = f"seq:{seq_val}"
                        else:
                            ident = f"sid:{cur_sid}"

                    kind = "summary:" if is_summary else ("attempt:" if is_attempt else "")
                    dedup_key = f"dsh:{kind}{ident}:{raw_ts}:{prov_id}:{model}:{uncached}:{out_tok}:{c_read}:{c_write}:{reason}"
                    if dedup_key in seen_local:
                        return
                    seen_local.add(dedup_key)

                    rec = {
                        "cli": "DeepSeek Harness",
                        "model": model,
                        "timestampMs": rec_ts,
                        "uncachedInputTokens": uncached,
                        "cachedInputTokens": c_read,
                        "cacheCreationTokens": c_write,
                        "outputTokens": out_tok,
                        "reasoningTokens": reason,
                        "reportedCostUsd": None,
                        "dedupKey": dedup_key,
                    }
                    if is_summary:
                        file_records.append(rec)
                        return
                    if slot is not None:
                        ls = dsh_state["last_settlement"]
                        if ls is not None and ls[0] == slot[0] and ls[1] == slot[1]:
                            file_records[ls[2]] = rec
                            return
                        idx = len(file_records)
                        file_records.append(rec)
                        dsh_state["last_settlement"] = (slot[0], slot[1], idx)
                    else:
                        file_records.append(rec)
                        dsh_state["last_settlement"] = None

            def _append_v3_compact(obj: dict[str, Any]) -> None:
                if pass_state["v3_overflow"]:
                    return
                compact = _compact_dsh_event(obj)
                if compact is None:
                    return
                if len(v3_buffer) >= MAX_V3_BUFFERED_EVENTS:
                    v3_buffer.clear()
                    pass_state["v3_overflow"] = True
                    return
                v3_buffer.append(compact)

            def _on_single_pass_obj(obj: dict[str, Any]) -> None:
                ev_type = obj.get("type")
                if ev_type == "session/end-seed":
                    d = obj.get("data")
                    if isinstance(d, dict) and d.get("inherited") is True and isinstance(obj.get("seq"), int):
                        pass_state["last_tagged_cut"] = obj["seq"]
                if not pass_state["header_seen"]:
                    if ev_type == "session":
                        pass_state["header_seen"] = True
                        if "seedLength" in obj and obj.get("seedLength") is not None:
                            pass_state["seed_cut"] = max(0, _safe_int(obj.get("seedLength")))
                            if pass_state["pre_header_flushed"]:
                                if pass_state["seed_cut"] > 0:
                                    pass_state["rescan_needed"] = True
                                else:
                                    _on_dsh_obj(obj)
                                return
                        elif obj.get("isSeeded") is True:
                            pass_state["seeded_v3"] = True
                            if pass_state["pre_header_flushed"]:
                                pass_state["v3_overflow"] = True
                                return
                            if len(pre_header) >= MAX_V3_BUFFERED_EVENTS:
                                pre_header.clear()
                                pass_state["v3_overflow"] = True
                                return
                            v3_buffer.extend(pre_header)
                            pre_header.clear()
                            _append_v3_compact(obj)
                            return
                        for pending_obj in pre_header:
                            _on_dsh_obj(pending_obj)
                        pre_header.clear()
                        _on_dsh_obj(obj)
                        return
                    if pass_state["pre_header_flushed"]:
                        _on_dsh_obj(obj)
                        return
                    pass_state["pre_header_raw"] += 1
                    compact = _compact_dsh_event(obj)
                    if compact is not None:
                        pre_header.append(compact)
                    if pass_state["pre_header_raw"] >= MAX_PRE_HEADER_EVENTS:
                        pass_state["pre_header_flushed"] = True
                        for pending_obj in pre_header:
                            _on_dsh_obj(pending_obj)
                        pre_header.clear()
                    return
                if pass_state["rescan_needed"]:
                    return
                if pass_state["seeded_v3"]:
                    _append_v3_compact(obj)
                    return
                _on_dsh_obj(obj)

            if not _iter_dsh_json_objects(path, _on_single_pass_obj):
                continue
            if pass_state["seeded_v3"]:
                if pass_state["last_tagged_cut"] is None:
                    continue
                pass_state["seed_cut"] = max(0, pass_state["last_tagged_cut"])
                if pass_state["v3_overflow"]:
                    _reset_dsh_output()
                    if not _iter_dsh_json_objects(path, _on_dsh_obj):
                        continue
                else:
                    for buffered_obj in v3_buffer:
                        _on_dsh_obj(buffered_obj)
            elif pass_state["rescan_needed"]:
                _reset_dsh_output()
                if not _iter_dsh_json_objects(path, _on_dsh_obj):
                    continue
            elif not pass_state["header_seen"] and pre_header:
                for pending_obj in pre_header:
                    _on_dsh_obj(pending_obj)

            cache_files[cache_key] = _build_cache_entry(file_records, fp_sig=fp_sig)

        for rec in file_records:
            if rec["timestampMs"] >= cutoff_ms:
                deduped[rec["dedupKey"]] = rec

    return list(deduped.values())
