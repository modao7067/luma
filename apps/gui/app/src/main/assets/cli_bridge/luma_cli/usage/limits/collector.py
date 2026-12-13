from __future__ import annotations

import datetime as dt
import json
import time
from pathlib import Path
from typing import Any

from .. import common
from ..common import (
    _atomic_write_text,
    _kill_probe_proc,
    _lang_code,
    _parse_ts_ms,
    _run_daemon_tasks,
    _tr,
)
from . import (
    antigravity as antigravity_limits,
    claude as claude_limits,
    codex as codex_limits,
    deepseek as deepseek_limits,
    grok as grok_limits,
    kimi as kimi_limits,
    opencode as opencode_limits,
)
from .store import (
    LIMITS_CACHE_TTL_SECONDS,
    _build_historical_limit_result,
    _has_limit_snapshot_data,
    _load_limit_snapshots_archive,
    _lookup_limit_snapshot,
    _normalize_limit_snapshot_entry,
)

_DEFAULT_HAS_OPENCODE_GO_AUTH = opencode_limits._has_opencode_go_auth


_DEFAULT_PROBE_OPENCODE_LIMITS = opencode_limits._probe_opencode_limits


def collect_limits(fresh: bool = False, probe_timeout: float = 20.0) -> dict[str, Any]:
    cache_dir = common._cache_dir()
    cache_path = cache_dir / "usage-limits-cache-v5.json"
    now_sec = time.time()
    lang = _lang_code()
    if not fresh and cache_path.is_file():
        try:
            cached = json.loads(cache_path.read_text("utf-8"))
            if (
                isinstance(cached, dict)
                and cached.get("lang", "zh") == lang
                and now_sec - float(cached.get("cachedAtEpoch", 0)) < LIMITS_CACHE_TTL_SECONDS
            ):
                providers = cached.get("providers")
                if isinstance(providers, list):
                    cached["providers"] = [
                        p for p in providers if isinstance(p, dict) and p.get("status") != "unconfigured"
                    ]
                return cached
        except Exception:
            pass

    home = Path.home()
    candidate_probes = [
        ("Codex", codex_limits._has_codex_oauth, codex_limits._probe_codex_limits),
        ("Claude Code", claude_limits._has_claude_oauth, claude_limits._probe_claude_limits),
        ("Antigravity", antigravity_limits._has_antigravity_oauth, antigravity_limits._probe_antigravity_limits),
        ("OpenCode", opencode_limits._has_opencode_go_auth, opencode_limits._probe_opencode_limits),
        ("Grok Build", grok_limits._has_grok_oauth, grok_limits._probe_grok_limits),
        ("DeepSeek Harness", deepseek_limits._has_deepseek_auth, deepseek_limits._probe_deepseek_limits),
        ("Kimi Code", kimi_limits._has_kimi_oauth, kimi_limits._probe_kimi_limits),
    ]
    active_probes: list[tuple[str, Any]] = []
    for name, has_oauth, fn in candidate_probes:
        if (
            name == "OpenCode"
            and has_oauth is _DEFAULT_HAS_OPENCODE_GO_AUTH
            and fn is _DEFAULT_PROBE_OPENCODE_LIMITS
        ):
            try:
                pre_tokens = opencode_limits._read_opencode_go_tokens(home)
            except Exception:
                pre_tokens = []
            if pre_tokens:
                active_probes.append((name, lambda h, t=pre_tokens: opencode_limits._probe_opencode_limits(h, tokens=t)))
            continue
        try:
            configured = bool(has_oauth(home))
        except Exception:
            configured = False
        if configured:
            active_probes.append((name, fn))

    results_map: dict[str, dict[str, Any]] = {}
    timed_out = False
    if active_probes:
        run_state: dict[str, Any] = {"cancelled": False, "procs": {}}

        def _run_scoped_probe(fn: Any) -> Any:
            common._PROBE_RUN_PROCS.state = run_state
            try:
                return fn(home)
            finally:
                common._PROBE_RUN_PROCS.state = None

        task_res = _run_daemon_tasks(
            {name: (lambda p=p: _run_scoped_probe(p)) for name, p in active_probes},
            timeout=probe_timeout,
        )
        for name, _ in active_probes:
            if name not in task_res:
                timed_out = True
                results_map[name] = {
                    "cli": name,
                    "planType": None,
                    "updatedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
                    "source": "unavailable",
                    "status": "error",
                    "message": _tr("实时限额探测超时，请检查网络后刷新重试", "Live limit probe timed out; check network and refresh"),
                    "windows": [],
                    "credits": None,
                }
            else:
                ok, val = task_res[name]
                if ok:
                    results_map[name] = val
                else:
                    exc_name = str(val or "Exception")
                    results_map[name] = {
                        "cli": name,
                        "planType": None,
                        "updatedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
                        "source": "unavailable",
                        "status": "error",
                        "message": _tr(f"探测异常：{exc_name}", f"Probe error: {exc_name}"),
                        "windows": [],
                        "credits": None,
                    }
        if timed_out:
            with common._PROBE_PGIDS_LOCK:
                run_state["cancelled"] = True
                dangling = list(run_state["procs"].items())
                run_state["procs"].clear()
                for pid, proc in dangling:
                    if common._ACTIVE_PROBE_PROCS.get(pid) is proc:
                        common._ACTIVE_PROBE_PROCS.pop(pid, None)
            for pid, proc in dangling:
                _kill_probe_proc(pid, proc)

    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    snapshots, snapshots_dirty = _load_limit_snapshots_archive(cache_dir)
    for name, _ in active_probes:
        cur = results_map.get(name)
        if not isinstance(cur, dict) or cur.get("status") == "unconfigured":
            continue
        hist = _lookup_limit_snapshot(snapshots, name, lang)
        if _has_limit_snapshot_data(cur):
            cur_ts = _parse_ts_ms(cur.get("updatedAt")) or 0
            hist_ts = (_parse_ts_ms(hist.get("updatedAt")) or 0) if hist else 0
            if cur.get("source") == "session_fallback" and hist is not None and hist_ts > cur_ts:
                results_map[name] = _build_historical_limit_result(name, hist, now_iso)
            else:
                slot_key = f"{name}::{lang}"
                prev = snapshots.get(slot_key)
                prev_ts = (_parse_ts_ms(prev.get("updatedAt")) or 0) if isinstance(prev, dict) else -1
                if cur.get("source") == "live" or prev is None or cur_ts > prev_ts:
                    norm = _normalize_limit_snapshot_entry(cur, lang, now_iso)
                    if prev != norm:
                        snapshots[slot_key] = norm
                        snapshots_dirty = True
        elif hist is not None:
            results_map[name] = _build_historical_limit_result(name, hist, now_iso)

    if snapshots_dirty:
        try:
            _atomic_write_text(
                cache_dir / "usage-limits-snapshots-v1.json",
                json.dumps({"version": 1, "entries": snapshots}, ensure_ascii=False),
                mode=0o600,
            )
        except Exception:
            pass

    def _provider_sort_rank(item: dict[str, Any]) -> int:
        has_data = bool(item.get("windows")) or item.get("credits") is not None
        if has_data:
            return 0
        if item.get("status") == "error":
            return 1
        return 2

    ordered = [
        results_map[name]
        for name, _ in active_probes
        if name in results_map and results_map[name].get("status") != "unconfigured"
    ]
    ordered.sort(key=_provider_sort_rank)

    payload = {
        "generatedAt": dt.datetime.now(dt.timezone.utc).isoformat(),
        "cachedAtEpoch": now_sec,
        "lang": lang,
        "providers": ordered,
    }
    if not timed_out:
        try:
            _atomic_write_text(cache_path, json.dumps(payload, ensure_ascii=False))
        except Exception:
            pass
    return payload
