from __future__ import annotations

import hashlib
import json
import os
from typing import Any

from . import common
from .common import (
    HEAD_FINGERPRINT_BYTES,
    TAIL_FINGERPRINT_BYTES,
    _atomic_write_text,
    _safe_int,
)

CACHE_VERSION = 8


MAX_RECORDS_PER_SOURCE = 25000


_USAGE_TOKEN_FIELDS = ("uncachedInputTokens", "cachedInputTokens", "cacheCreationTokens", "outputTokens", "reasoningTokens")
_CODEX_TOTAL_FIELDS = ("in", "cached", "write", "out", "reason")


def _valid_codex_state(state: Any) -> bool:
    if not isinstance(state, dict):
        return False
    if not isinstance(state.get("model"), str) or not state["model"].strip():
        return False
    for flag in ("fast", "fork_replay", "fork_user"):
        if type(state.get(flag)) is not bool:
            return False
    fork_child = state.get("fork_child_id")
    if fork_child is not None and (not isinstance(fork_child, str) or not fork_child):
        return False
    if "prev_totals" not in state:
        return False
    prev_totals = state["prev_totals"]
    if prev_totals is not None:
        if not isinstance(prev_totals, dict):
            return False
        for field in _CODEX_TOTAL_FIELDS:
            val = prev_totals.get(field)
            if type(val) is not int or val < 0:
                return False
    return True


def _valid_scan_entry(key: str, entry: Any) -> bool:
    if not key or not isinstance(entry, dict) or not isinstance(entry.get("records"), list):
        return False
    if "fp_sig" in entry:
        if not isinstance(entry["fp_sig"], str) or not entry["fp_sig"]:
            return False
    else:
        if type(entry.get("size")) is not int or type(entry.get("mtime_ns")) is not int:
            return False
        if "state" in entry and not isinstance(entry["state"], dict):
            return False
        if "offset" in entry and (type(entry["offset"]) is not int or not 0 <= entry["offset"] <= entry["size"]):
            return False
    unified = key.startswith("grok_unified::")
    has_codex = False
    for rec in entry["records"]:
        if not isinstance(rec, dict) or type(rec.get("timestampMs")) is not int or rec["timestampMs"] < 0:
            return False
        for field in _USAGE_TOKEN_FIELDS:
            if type(rec.get(field)) is not int or rec[field] < 0:
                return False
        cli = rec.get("cli")
        if unified:
            if not isinstance(rec.get("sid"), str) or not rec["sid"]:
                return False
        else:
            if not isinstance(cli, str) or not cli:
                return False
            if not isinstance(rec.get("model"), str) or not rec["model"]:
                return False
            if cli == "Codex":
                has_codex = True
                if type(rec.get("_lineOffset")) is not int or rec["_lineOffset"] < 0:
                    return False
        dedup = rec.get("dedupKey")
        if unified or dedup is not None or cli not in ("Claude Code", "Codex", "Antigravity"):
            if not isinstance(dedup, str) or not dedup:
                return False
    if "fp_sig" not in entry:
        state = entry.get("state")
        if has_codex:
            if not _valid_codex_state(state):
                return False
        elif isinstance(state, dict) and state:
            if not _valid_codex_state(state):
                return False
    return True


def _load_scan_cache() -> dict[str, Any]:
    path = common._cache_dir() / "usage-scan-cache-v1.json"
    if not path.is_file():
        return {"version": CACHE_VERSION, "files": {}}
    try:
        data = json.loads(path.read_text("utf-8"))
        if isinstance(data, dict) and data.get("version") == CACHE_VERSION and isinstance(data.get("files"), dict):
            data["files"] = {key: entry for key, entry in data["files"].items() if _valid_scan_entry(key, entry)}
            return data
    except Exception:
        pass
    return {"version": CACHE_VERSION, "files": {}}


def _save_scan_cache(cache: dict[str, Any]) -> None:
    path = common._cache_dir() / "usage-scan-cache-v1.json"
    try:
        _atomic_write_text(path, json.dumps(cache, ensure_ascii=False, separators=(",", ":")))
    except Exception:
        pass


def _cache_key_path(key: str) -> str:
    if "::" in key:
        prefix, rest = key.split("::", 1)
        if prefix in ("grok_usage", "grok_unified", "dsh", "kimi"):
            return rest
    return key


def _cache_entry_covers(entry: Any, cutoff_ms: int) -> bool:
    if not isinstance(entry, dict) or not isinstance(entry.get("records"), list):
        return False
    if not entry.get("truncated"):
        return True
    min_ts = entry.get("min_ts_ms")
    return isinstance(min_ts, (int, float)) and cutoff_ms > 0 and cutoff_ms > min_ts


def _trim_cache_records(records: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], bool, int | None]:
    if len(records) <= MAX_RECORDS_PER_SOURCE:
        return records, False, None
    sorted_recs = sorted(records, key=lambda r: _safe_int(r.get("timestampMs")))
    kept = sorted_recs[-MAX_RECORDS_PER_SOURCE:]
    min_ts = _safe_int(kept[0].get("timestampMs")) if kept else None
    return kept, True, min_ts


def _build_cache_entry(
    records: list[dict[str, Any]],
    *,
    prior_truncated: bool = False,
    prior_min_ts_ms: int | float | None = None,
    **meta: Any,
) -> dict[str, Any]:
    kept, truncated, min_ts = _trim_cache_records(records)
    if prior_truncated:
        truncated = True
        if min_ts is None:
            min_ts = _safe_int(prior_min_ts_ms) if isinstance(prior_min_ts_ms, (int, float)) else None
        elif isinstance(prior_min_ts_ms, (int, float)):
            min_ts = max(min_ts, _safe_int(prior_min_ts_ms))
    entry: dict[str, Any] = {**meta, "records": kept}
    if truncated:
        entry["truncated"] = True
        entry["min_ts_ms"] = min_ts
    return entry


def _head_digest(data: bytes) -> str:
    return hashlib.blake2b(data, digest_size=8).hexdigest()


def _read_jsonl_incremental(
    file_path: str,
    cache_files: dict[str, Any],
    line_parser,
    initial_state_fn=None,
    cutoff_ms: int = 0,
    state_validator=None,
) -> list[dict[str, Any]]:
    try:
        st = os.stat(file_path)
    except OSError:
        return []
    size = st.st_size
    mtime_ns = st.st_mtime_ns
    if size <= 0:
        return []

    prev = cache_files.get(file_path)
    prev_state = prev.get("state") if isinstance(prev, dict) else None
    state_valid = True
    if initial_state_fn is not None:
        state_valid = isinstance(prev_state, dict) and (
            state_validator(prev_state) if state_validator is not None else bool(prev_state)
        )
    if (
        isinstance(prev, dict)
        and prev.get("size") == size
        and prev.get("mtime_ns") == mtime_ns
        and state_valid
        and _cache_entry_covers(prev, cutoff_ms)
    ):
        return prev["records"]

    offset = 0
    records: list[dict[str, Any]] = []
    state = initial_state_fn() if initial_state_fn else {}
    resumed_truncated = False
    resumed_min_ts_ms: int | float | None = None

    prev_offset = prev.get("offset") if isinstance(prev, dict) else None
    if (
        isinstance(prev_offset, int)
        and 0 < prev_offset <= size
        and prev.get("dev") == st.st_dev
        and prev.get("ino") == st.st_ino
        and isinstance(prev.get("size"), int)
        and prev["size"] < size
        and isinstance(prev.get("head_len"), int)
        and 0 < prev["head_len"] <= prev_offset
        and state_valid
        and _cache_entry_covers(prev, cutoff_ms)
    ):
        try:
            with open(file_path, "rb") as f:
                head_ok = _head_digest(f.read(prev["head_len"])) == prev.get("head")
                tail_ok = True
                prev_tail_len = prev.get("tail_len")
                if isinstance(prev_tail_len, int) and 0 < prev_tail_len <= prev_offset:
                    f.seek(prev_offset - prev_tail_len)
                    tail_ok = _head_digest(f.read(prev_tail_len)) == prev.get("tail")
                f.seek(prev_offset - 1)
                if head_ok and tail_ok and f.read(1) == b"\n":
                    offset = prev_offset
                    records = list(prev["records"])
                    if prev.get("truncated"):
                        resumed_truncated = True
                        resumed_min_ts_ms = prev.get("min_ts_ms")
                    if isinstance(prev_state, dict):
                        state = dict(prev_state)
        except OSError:
            offset = 0
            records = []
            state = initial_state_fn() if initial_state_fn else {}
            resumed_truncated = False
            resumed_min_ts_ms = None

    head_len = 0
    head = ""
    tail_len = 0
    tail = ""
    try:
        with open(file_path, "rb") as f:
            f.seek(offset)
            new_resume = offset
            while True:
                line_offset = f.tell()
                raw_line_with_end = f.readline()
                if not raw_line_with_end:
                    break
                if not raw_line_with_end.endswith(b"\n"):
                    break
                new_resume = f.tell()
                raw_line = raw_line_with_end.rstrip(b"\r\n")
                if not raw_line:
                    continue
                try:
                    obj = json.loads(raw_line.decode("utf-8", errors="replace"))
                except Exception:
                    continue
                if not isinstance(obj, dict):
                    continue
                state["_line_offset"] = line_offset
                parsed = line_parser(obj, state)
                if parsed:
                    if isinstance(parsed, list):
                        records.extend(parsed)
                    else:
                        records.append(parsed)
            state.pop("_line_offset", None)
            offset = new_resume
            if offset > 0:
                head_len = min(HEAD_FINGERPRINT_BYTES, offset)
                f.seek(0)
                head = _head_digest(f.read(head_len))
                tail_len = min(TAIL_FINGERPRINT_BYTES, offset)
                f.seek(offset - tail_len)
                tail = _head_digest(f.read(tail_len))
    except Exception:
        return records

    cache_files[file_path] = _build_cache_entry(
        records,
        prior_truncated=resumed_truncated,
        prior_min_ts_ms=resumed_min_ts_ms,
        size=size,
        mtime_ns=mtime_ns,
        dev=st.st_dev,
        ino=st.st_ino,
        offset=offset,
        head_len=head_len,
        head=head,
        tail_len=tail_len,
        tail=tail,
        state=state,
    )
    return records
