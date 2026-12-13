from __future__ import annotations

import datetime as dt
import hashlib
import json
from typing import Any

from . import common, pricing
from .common import _atomic_write_text, _safe_float, _safe_int
from .scanners.antigravity import AGY_CANONICAL_MODELS

ARCHIVE_VERSION = 2


def _load_daily_archive() -> dict[str, Any]:
    p = common._cache_dir() / "usage-daily-archive-v1.json"
    if not p.is_file():
        return {"version": ARCHIVE_VERSION, "seededTimezones": [], "byTz": {}}
    try:
        data = json.loads(p.read_text("utf-8"))
        if isinstance(data, dict) and data.get("version") == ARCHIVE_VERSION and isinstance(data.get("byTz"), dict):
            if not isinstance(data.get("seededTimezones"), list):
                data["seededTimezones"] = []
            return data
    except Exception:
        pass
    return {"version": ARCHIVE_VERSION, "seededTimezones": [], "byTz": {}}


def _save_daily_archive(archive: dict[str, Any]) -> None:
    p = common._cache_dir() / "usage-daily-archive-v1.json"
    try:
        _atomic_write_text(p, json.dumps(archive, ensure_ascii=False))
    except Exception:
        pass


def _compute_activity_summary(tz_archive: dict[str, dict[str, Any]], today_start: dt.datetime) -> dict[str, Any]:
    today_key = today_start.strftime("%Y-%m-%d")
    yesterday_key = (today_start - dt.timedelta(days=1)).strftime("%Y-%m-%d")

    day_totals: dict[str, tuple[int, float]] = {}
    for dk, m_map in tz_archive.items():
        if dk > today_key or not isinstance(m_map, dict):
            continue
        tok = 0
        cost = 0.0
        for entry in m_map.values():
            if isinstance(entry, dict):
                tok += _safe_int(entry.get("totalTokens"))
                cost += float(_safe_float(entry.get("costUsd")) or 0.0)
        if tok > 0:
            day_totals[dk] = (tok, cost)

    active_dates = sorted(day_totals.keys())
    active_days = len(active_dates)

    longest_streak = 0
    cur_run = 0
    prev_date: dt.date | None = None
    for dk in active_dates:
        try:
            d_obj = dt.date.fromisoformat(dk)
        except ValueError:
            continue
        if prev_date is not None and (d_obj - prev_date).days == 1:
            cur_run += 1
        else:
            cur_run = 1
        if cur_run > longest_streak:
            longest_streak = cur_run
        prev_date = d_obj

    current_streak = 0
    anchor_key = today_key if today_key in day_totals else (yesterday_key if yesterday_key in day_totals else None)
    if anchor_key is not None:
        cursor = dt.date.fromisoformat(anchor_key)
        while cursor.isoformat() in day_totals:
            current_streak += 1
            cursor -= dt.timedelta(days=1)

    peak_day_date: str | None = None
    peak_day_tokens = 0
    for dk, (tok, _) in day_totals.items():
        if tok > peak_day_tokens or (tok == peak_day_tokens and peak_day_date is not None and dk > peak_day_date):
            peak_day_tokens = tok
            peak_day_date = dk

    cur_week_mon = today_start - dt.timedelta(days=today_start.weekday())
    heat_start = cur_week_mon - dt.timedelta(weeks=25)
    total_heat_days = (today_start - heat_start).days + 1
    heat_days: list[dict[str, Any]] = []
    for i in range(total_heat_days):
        d_dt = heat_start + dt.timedelta(days=i)
        dk = d_dt.strftime("%Y-%m-%d")
        tok, cost = day_totals.get(dk, (0, 0.0))
        heat_days.append({
            "date": dk,
            "totalTokens": tok,
            "costUsd": round(cost, 6),
        })

    return {
        "days": heat_days,
        "activeDays": active_days,
        "activeMonths": len({day[:7] for day in active_dates}),
        "currentStreak": current_streak,
        "longestStreak": longest_streak,
        "peakDayDate": peak_day_date,
        "peakDayTokens": peak_day_tokens,
    }


def _reprice_archived_entry(entry: dict[str, Any], catalog: dict[str, Any]) -> None:
    reprice_buckets = entry.get("repriceBuckets")
    fixed_rep = entry.get("fixedReported")
    if isinstance(reprice_buckets, dict) or isinstance(fixed_rep, dict):
        fr = fixed_rep if isinstance(fixed_rep, dict) else {}
        rep_cost = float(_safe_float(fr.get("costUsd")) or 0.0)
        tot_cost = rep_cost
        mod_cost = 0.0
        unp_ev = 0
        unp_tok = 0
        cache_sav = float(_safe_float(fr.get("cacheSavingsUsd")) or 0.0)
        fixed_cats = fr.get("categoryCostUsd") if isinstance(fr.get("categoryCostUsd"), dict) else {}
        cat_cost = {
            ck: float(_safe_float(fixed_cats.get(ck)) or 0.0)
            for ck in ("input", "cacheRead", "cacheWrite", "output")
        }
        if isinstance(reprice_buckets, dict):
            for rb in reprice_buckets.values():
                if not isinstance(rb, dict):
                    continue
                b_events = max(1, _safe_int(rb.get("events")))
                b_unc = _safe_int(rb.get("uncachedInputTokens"))
                b_cr = _safe_int(rb.get("cachedInputTokens"))
                b_cw = _safe_int(rb.get("cacheCreationTokens"))
                b_cw1h = _safe_int(rb.get("cacheWrite1hTokens"))
                b_out = _safe_int(rb.get("outputTokens"))
                b_rea = _safe_int(rb.get("reasoningTokens"))
                if b_unc + b_cr + b_cw + b_out + b_rea <= 0:
                    continue
                priced = pricing._price_record(
                    {
                        "model": entry.get("model"),
                        "speed": rb.get("speed"),
                        "uncachedInputTokens": b_unc,
                        "cachedInputTokens": b_cr,
                        "cacheCreationTokens": b_cw,
                        "cacheWrite1hTokens": b_cw1h,
                        "outputTokens": b_out,
                        "reasoningTokens": b_rea,
                    },
                    catalog=catalog,
                    event_count=b_events,
                )
                tot_cost += priced["costUsd"]
                cache_sav += priced["cacheSavingsUsd"]
                for ck in ("input", "cacheRead", "cacheWrite", "output"):
                    cat_cost[ck] += priced["categoryCostUsd"][ck]
                cost_src = priced["costSource"]
                if cost_src == "providerReported":
                    rep_cost += priced["costUsd"]
                elif cost_src == "modelPriced":
                    mod_cost += priced["costUsd"]
                else:
                    unp_ev += _safe_int(rb.get("events"))
                    unp_tok += priced["totalTokens"]
        entry["costUsd"] = tot_cost
        entry["providerReportedCostUsd"] = rep_cost
        entry["modelPricedCostUsd"] = mod_cost
        entry["unpricedEvents"] = unp_ev
        entry["unpricedTokens"] = unp_tok
        entry["cacheSavingsUsd"] = cache_sav
        entry["categoryCostUsd"] = cat_cost
        return

    rep_cost = float(_safe_float(entry.get("providerReportedCostUsd")) or 0.0)
    if rep_cost > 0.0:
        return
    events = max(1, _safe_int(entry.get("events")))
    uncached = _safe_int(entry.get("uncachedInputTokens"))
    cached = _safe_int(entry.get("cachedInputTokens"))
    cache_write = _safe_int(entry.get("cacheCreationTokens"))
    out_tok = _safe_int(entry.get("outputTokens"))
    reason_tok = _safe_int(entry.get("reasoningTokens"))
    tot_tok = uncached + cached + cache_write + out_tok + reason_tok
    if tot_tok <= 0:
        return
    priced = pricing._price_record(
        {
            "model": entry.get("model"),
            "uncachedInputTokens": uncached,
            "cachedInputTokens": cached,
            "cacheCreationTokens": cache_write,
            "cacheWrite1hTokens": _safe_int(entry.get("cacheWrite1hTokens")),
            "outputTokens": out_tok,
            "reasoningTokens": reason_tok,
        },
        catalog=catalog,
        event_count=events,
    )
    cost_usd = priced["costUsd"]
    cost_src = priced["costSource"]
    entry["totalTokens"] = tot_tok
    entry["costUsd"] = cost_usd
    entry["cacheSavingsUsd"] = priced["cacheSavingsUsd"]
    entry["categoryCostUsd"] = dict(priced["categoryCostUsd"])
    if cost_src == "providerReported":
        entry["providerReportedCostUsd"] = cost_usd
        entry["modelPricedCostUsd"] = 0.0
        entry["unpricedEvents"] = 0
        entry["unpricedTokens"] = 0
    elif cost_src == "modelPriced":
        entry["providerReportedCostUsd"] = 0.0
        entry["modelPricedCostUsd"] = cost_usd
        entry["unpricedEvents"] = 0
        entry["unpricedTokens"] = 0
    else:
        entry["providerReportedCostUsd"] = 0.0
        entry["modelPricedCostUsd"] = 0.0
        entry["unpricedEvents"] = events
        entry["unpricedTokens"] = tot_tok


def _merge_archived_daily_entry(target: dict[str, Any], source: dict[str, Any]) -> None:
    t_fixed = target.get("fixedReported")
    s_fixed = source.get("fixedReported")
    if isinstance(t_fixed, dict) or isinstance(s_fixed, dict):
        tf = t_fixed if isinstance(t_fixed, dict) else {
            "events": 0,
            "tokens": 0,
            "costUsd": 0.0,
            "cacheSavingsUsd": 0.0,
            "categoryCostUsd": {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0},
        }
        sf = s_fixed if isinstance(s_fixed, dict) else {}
        tf["events"] = _safe_int(tf.get("events")) + _safe_int(sf.get("events"))
        tf["tokens"] = _safe_int(tf.get("tokens")) + _safe_int(sf.get("tokens"))
        tf["costUsd"] = float(_safe_float(tf.get("costUsd")) or 0.0) + float(_safe_float(sf.get("costUsd")) or 0.0)
        tf["cacheSavingsUsd"] = float(_safe_float(tf.get("cacheSavingsUsd")) or 0.0) + float(_safe_float(sf.get("cacheSavingsUsd")) or 0.0)
        tf_cat = tf.get("categoryCostUsd")
        if not isinstance(tf_cat, dict):
            tf_cat = {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0}
            tf["categoryCostUsd"] = tf_cat
        sf_cat = sf.get("categoryCostUsd") if isinstance(sf.get("categoryCostUsd"), dict) else {}
        for ck in ("input", "cacheRead", "cacheWrite", "output"):
            tf_cat[ck] = float(_safe_float(tf_cat.get(ck)) or 0.0) + float(_safe_float(sf_cat.get(ck)) or 0.0)
        target["fixedReported"] = tf

    t_rb = target.get("repriceBuckets")
    s_rb = source.get("repriceBuckets")
    if isinstance(t_rb, dict) or isinstance(s_rb, dict):
        out_rb: dict[str, dict[str, Any]] = {}
        for src_entry, src_map in ((target, t_rb), (source, s_rb)):
            if isinstance(src_map, dict):
                bucket_items = src_map.items()
            elif float(_safe_float(src_entry.get("providerReportedCostUsd")) or 0.0) <= 0.0:
                bucket_items = [(
                    "|0|0",
                    {
                        "speed": None,
                        "events": _safe_int(src_entry.get("events")),
                        "uncachedInputTokens": _safe_int(src_entry.get("uncachedInputTokens")),
                        "cachedInputTokens": _safe_int(src_entry.get("cachedInputTokens")),
                        "cacheCreationTokens": _safe_int(src_entry.get("cacheCreationTokens")),
                        "cacheWrite1hTokens": _safe_int(src_entry.get("cacheWrite1hTokens")),
                        "outputTokens": _safe_int(src_entry.get("outputTokens")),
                        "reasoningTokens": _safe_int(src_entry.get("reasoningTokens")),
                    },
                )]
            else:
                bucket_items = ()
            for rb_key, rb_val in bucket_items:
                if not isinstance(rb_val, dict):
                    continue
                dst = out_rb.setdefault(
                    rb_key,
                    {
                        "speed": rb_val.get("speed"),
                        "events": 0,
                        "uncachedInputTokens": 0,
                        "cachedInputTokens": 0,
                        "cacheCreationTokens": 0,
                        "cacheWrite1hTokens": 0,
                        "outputTokens": 0,
                        "reasoningTokens": 0,
                    },
                )
                for bk in ("events", "uncachedInputTokens", "cachedInputTokens", "cacheCreationTokens", "cacheWrite1hTokens", "outputTokens", "reasoningTokens"):
                    dst[bk] = _safe_int(dst.get(bk)) + _safe_int(rb_val.get(bk))
        target["repriceBuckets"] = out_rb

    for int_k in (
        "events",
        "uncachedInputTokens",
        "cachedInputTokens",
        "cacheCreationTokens",
        "cacheWrite1hTokens",
        "outputTokens",
        "reasoningTokens",
        "totalTokens",
        "unpricedEvents",
        "unpricedTokens",
    ):
        target[int_k] = _safe_int(target.get(int_k)) + _safe_int(source.get(int_k))
    for float_k in ("costUsd", "providerReportedCostUsd", "modelPricedCostUsd", "cacheSavingsUsd"):
        target[float_k] = float(_safe_float(target.get(float_k)) or 0.0) + float(_safe_float(source.get(float_k)) or 0.0)
    t_cat = target.get("categoryCostUsd")
    if not isinstance(t_cat, dict):
        t_cat = {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0}
        target["categoryCostUsd"] = t_cat
    s_cat = source.get("categoryCostUsd") if isinstance(source.get("categoryCostUsd"), dict) else {}
    for ck in ("input", "cacheRead", "cacheWrite", "output"):
        t_cat[ck] = float(_safe_float(t_cat.get(ck)) or 0.0) + float(_safe_float(s_cat.get(ck)) or 0.0)

    t_labels = target.get("uiLabels")
    if not isinstance(t_labels, list):
        t_labels = []
        target["uiLabels"] = t_labels
    s_labels = source.get("uiLabels") if isinstance(source.get("uiLabels"), list) else []
    for lbl in s_labels:
        if isinstance(lbl, str) and lbl and lbl not in t_labels and len(t_labels) < 4:
            t_labels.append(lbl)
    t_srcs = [s for s in target.get("sourceDigests", []) if isinstance(s, str)] if isinstance(target.get("sourceDigests"), list) else []
    s_srcs = [s for s in source.get("sourceDigests", []) if isinstance(s, str)] if isinstance(source.get("sourceDigests"), list) else []
    if t_srcs or s_srcs:
        target["sourceDigests"] = sorted(set(t_srcs) | set(s_srcs))


def _source_digest(source_key: str) -> str:
    return hashlib.sha256(source_key.encode("utf-8", errors="replace")).hexdigest()[:12]


def _migrate_archived_agy_aliases(by_tz_all: dict[str, Any]) -> None:
    for tz_days in by_tz_all.values():
        if not isinstance(tz_days, dict):
            continue
        for day_models in tz_days.values():
            if not isinstance(day_models, dict):
                continue
            for m_key in list(day_models.keys()):
                if not m_key.startswith("Antigravity::"):
                    continue
                old_model = m_key[len("Antigravity::"):]
                new_model = AGY_CANONICAL_MODELS.get(old_model)
                if not new_model:
                    continue
                old_entry = day_models.pop(m_key)
                if not isinstance(old_entry, dict):
                    continue
                if old_model == "gemini-flash-worker-agy" and isinstance(old_entry.get("uiLabels"), list):
                    clean_labels: list[str] = []
                    for lbl in old_entry["uiLabels"]:
                        if not isinstance(lbl, str) or not lbl:
                            continue
                        norm_lbl = "Gemini 4 Hydrogen (Orchestrator)" if lbl.strip().lower() == "gemini flash" else lbl
                        if norm_lbl not in clean_labels and len(clean_labels) < 4:
                            clean_labels.append(norm_lbl)
                    old_entry["uiLabels"] = clean_labels
                old_entry["model"] = new_model
                new_key = f"Antigravity::{new_model}"
                target = day_models.get(new_key)
                if isinstance(target, dict):
                    _merge_archived_daily_entry(target, old_entry)
                else:
                    day_models[new_key] = old_entry
