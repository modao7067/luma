from __future__ import annotations

import bisect
import calendar
import datetime as dt
import math
import os
from pathlib import Path
from typing import Any

from . import archive as archive_store
from . import cache, common, pricing
from .cache import CACHE_VERSION
from .common import _file_lock, _is_variant_endpoint, _safe_float, _safe_int
from .scanners import (
    SCANNER_REV,
    antigravity as antigravity_scanner,
    claude as claude_scanner,
    codebuddy as codebuddy_scanner,
    codex as codex_scanner,
    deepseek as deepseek_scanner,
    grok as grok_scanner,
    kimi as kimi_scanner,
    opencode as opencode_scanner,
    pi as pi_scanner,
    qoder as qoder_scanner,
)

ALL_TIME_BAR_LIMIT = 60


def _all_time_buckets(first: dt.date, today: dt.date) -> tuple[str, int, list[dict[str, Any]]]:
    span = (today - first).days + 1
    start = min(first, today - dt.timedelta(days=13))
    unit = "day"
    for step in (1, 2, 3, 4, 5, 7, 10, 14, 21):
        if span <= ALL_TIME_BAR_LIMIT * step:
            starts = [start + dt.timedelta(days=i) for i in range(0, max(14, span), step)]
            break
    else:
        unit = "month"
        lo = first.year * 12 + first.month - 1
        hi = today.year * 12 + today.month - 1
        years = today.year - first.year + 1
        for step in (1, 2, 3, 6, 12, 12 * math.ceil(years / (ALL_TIME_BAR_LIMIT - 1))):
            if hi // step - lo // step < ALL_TIME_BAR_LIMIT:
                break
        starts = [first] + [
            dt.date(m // 12, m % 12 + 1, 1)
            for m in range((lo // step + 1) * step, hi + 1, step)
        ]

    buckets = []
    for i, date in enumerate(starts):
        end = starts[i + 1] - dt.timedelta(days=1) if i + 1 < len(starts) else today
        anchor = end if i == len(starts) - 1 else date
        if unit == "month":
            label = anchor.strftime("%Y" if step >= 12 else "%Y-%m")
        else:
            label = anchor.strftime("%m-%d" if start.year == today.year else "%y-%m-%d")
        buckets.append({
            "date": date.isoformat(),
            "endDate": end.isoformat(),
            "label": label,
            "totalTokens": 0,
            "costUsd": 0.0,
            "byCli": {},
        })
    return unit, step, buckets


def collect_summary(
    days: int = 30,
    tz_name: str = "UTC",
    refresh: bool = False,
    period: str | None = None,
    sync_pricing: bool = True,
    *,
    rebuild: bool = False,
) -> dict[str, Any]:
    refresh = refresh or rebuild
    now_dt = dt.datetime.now(dt.timezone.utc)
    now_ms = int(now_dt.timestamp() * 1000)

    clean_tz_name = tz_name.strip() if isinstance(tz_name, str) and tz_name.strip() else ""
    resolved_tz_key = clean_tz_name or "LOCAL"
    try:
        from zoneinfo import ZoneInfo
        tz = ZoneInfo(clean_tz_name) if clean_tz_name else (dt.datetime.now().astimezone().tzinfo or dt.timezone.utc)
    except Exception:
        resolved_tz_key = "LOCAL"
        tz = dt.datetime.now().astimezone().tzinfo or dt.timezone.utc

    local_now = now_dt.astimezone(tz)
    today_start = dt.datetime.combine(local_now.date(), dt.time.min, tzinfo=tz)
    today_key = today_start.strftime("%Y-%m-%d")
    month_start = dt.datetime.combine(local_now.date().replace(day=1), dt.time.min, tzinfo=tz)

    norm_period = period.strip().lower() if isinstance(period, str) and period.strip() else None
    if norm_period not in ("today", "week", "month", "all"):
        norm_period = None

    hourly_start_utc: dt.datetime | None = None
    hourly_count = 0
    if norm_period == "today":
        effective_period = "today"
        effective_days = 1
        hourly = True
        start_dt = today_start
        next_day_start = dt.datetime.combine(today_start.date() + dt.timedelta(days=1), dt.time.min, tzinfo=tz)
        hourly_start_utc = start_dt.astimezone(dt.timezone.utc)
        next_day_utc = next_day_start.astimezone(dt.timezone.utc)
        hourly_count = max(1, int(round((next_day_utc - hourly_start_utc).total_seconds() / 3600.0)))
        period_cutoff_ms = int(hourly_start_utc.timestamp() * 1000)
    elif norm_period == "week":
        effective_period = "week"
        effective_days = 7
        hourly = False
        start_dt = dt.datetime.combine(today_start.date() - dt.timedelta(days=today_start.weekday()), dt.time.min, tzinfo=tz)
        period_cutoff_ms = int(start_dt.timestamp() * 1000)
    elif norm_period == "month":
        effective_period = "month"
        _, days_in_month = calendar.monthrange(today_start.year, today_start.month)
        effective_days = days_in_month
        hourly = False
        start_dt = month_start
        period_cutoff_ms = int(start_dt.timestamp() * 1000)
    elif norm_period == "all":
        effective_period = "all"
        effective_days = 365
        hourly = False
        start_dt = today_start
        period_cutoff_ms = 0
    else:
        effective_period = "custom"
        effective_days = max(1, min(365, int(days)))
        hourly = effective_days == 1
        if hourly:
            cur_hour = local_now.replace(minute=0, second=0, microsecond=0)
            cur_hour_utc = cur_hour.astimezone(dt.timezone.utc)
            hourly_start_utc = cur_hour_utc - dt.timedelta(hours=23)
            hourly_count = 24
            start_dt = hourly_start_utc.astimezone(tz)
            period_cutoff_ms = int(hourly_start_utc.timestamp() * 1000)
        else:
            start_dt = dt.datetime.combine(today_start.date() - dt.timedelta(days=effective_days - 1), dt.time.min, tzinfo=tz)
            period_cutoff_ms = int(start_dt.timestamp() * 1000)

    pricing_catalog = pricing._sync_pricing_catalog(force=refresh) if sync_pricing else pricing._get_pricing_catalog()
    pricing_digest = str(pricing_catalog.get("digest") or "")

    with _file_lock(common._cache_dir() / ".usage-summary.lock"):
        archive = archive_store._load_daily_archive()
        seeded_tzs: list[str] = archive.setdefault("seededTimezones", [])
        by_tz_all: dict[str, Any] = archive.setdefault("byTz", {})
        tz_archive: dict[str, dict[str, Any]] = by_tz_all.setdefault(resolved_tz_key, {})
        pricing_changed = bool(pricing_digest) and archive.get("pricingDigest") != pricing_digest
        archive_rev_changed = archive.get("scannerRev") != SCANNER_REV
        raw_tz_revs = archive.get("scannerRevByTz")
        if archive_rev_changed or not isinstance(raw_tz_revs, dict):
            scanner_revs: dict[str, int] = {}
            if archive_rev_changed:
                archive["scannerRevByTz"] = scanner_revs
        else:
            scanner_revs = raw_tz_revs
        scanner_changed = archive_rev_changed or (
            isinstance(raw_tz_revs, dict) and scanner_revs.get(resolved_tz_key) != SCANNER_REV
        )

        if archive_rev_changed:
            archive_store._migrate_archived_agy_aliases(by_tz_all)

        if pricing_changed or archive_rev_changed:
            for tz_days in by_tz_all.values():
                if not isinstance(tz_days, dict):
                    continue
                for day_models in tz_days.values():
                    if not isinstance(day_models, dict):
                        continue
                    for arch_entry in day_models.values():
                        if isinstance(arch_entry, dict):
                            archive_store._reprice_archived_entry(arch_entry, pricing_catalog)

        rolling_30d_start = today_start - dt.timedelta(days=29)
        rolling_30d_start_key = rolling_30d_start.strftime("%Y-%m-%d")
        rolling_30d_cutoff_ms = int(rolling_30d_start.timestamp() * 1000)
        if resolved_tz_key not in seeded_tzs or norm_period == "all" or refresh or pricing_changed or scanner_changed:
            scan_cutoff_ms = 0
        else:
            scan_cutoff_ms = min(period_cutoff_ms, rolling_30d_cutoff_ms)

        prev_cache_files: dict[str, Any] = {}
        if scanner_changed or rebuild:
            prev_cache = cache._load_scan_cache()
            if isinstance(prev_cache.get("files"), dict):
                prev_cache_files = prev_cache["files"]
        scan_cache = {"version": CACHE_VERSION, "files": {}} if (rebuild or scanner_changed) else cache._load_scan_cache()
        cache_files = scan_cache.setdefault("files", {})
        home = Path.home()

        records: list[dict[str, Any]] = []
        for scanner in (
            codex_scanner._scan_codex,
            claude_scanner._scan_claude,
            antigravity_scanner._scan_antigravity,
            opencode_scanner._scan_opencode,
            pi_scanner._scan_pi,
            deepseek_scanner._scan_deepseek,
            kimi_scanner._scan_kimi,
            grok_scanner._scan_grok,
            qoder_scanner._scan_qoder,
            codebuddy_scanner._scan_codebuddy,
        ):
            try:
                records.extend(scanner(home, cache_files, scan_cutoff_ms))
            except Exception:
                continue

        for dead_key in [
            k for k in list(cache_files.keys())
            if not isinstance(k, str) or not os.path.exists(cache._cache_key_path(k))
        ]:
            cache_files.pop(dead_key, None)

        cache._save_scan_cache(scan_cache)

        scan_start_day_key = (
            ""
            if scan_cutoff_ms <= 0
            else dt.datetime.fromtimestamp(scan_cutoff_ms / 1000.0, tz=dt.timezone.utc).astimezone(tz).strftime("%Y-%m-%d")
        )

        live_daily: dict[str, dict[str, dict[str, Any]]] = {}
        priced_records: list[tuple[dict[str, Any], dt.datetime, dict[str, Any]]] = []

        for rec in records:
            ts_ms = rec["timestampMs"]
            if ts_ms < scan_cutoff_ms or ts_ms > now_ms + 3_600_000:
                continue
            priced = pricing._price_record(rec, catalog=pricing_catalog)
            tot_tok = priced["totalTokens"]
            if tot_tok <= 0:
                continue
            rec_dt = dt.datetime.fromtimestamp(ts_ms / 1000.0, tz=dt.timezone.utc).astimezone(tz)
            if hourly and ts_ms >= period_cutoff_ms:
                priced_records.append((rec, rec_dt, priced))

            day_key = rec_dt.strftime("%Y-%m-%d")
            if scan_start_day_key and day_key < scan_start_day_key:
                continue
            cli = rec["cli"]
            model = rec["model"]
            m_key = f"{cli}::{model}"
            day_slot = live_daily.setdefault(day_key, {})
            d_entry = day_slot.setdefault(
                m_key,
                {
                    "cli": cli,
                    "model": model,
                    "events": 0,
                    "uncachedInputTokens": 0,
                    "cachedInputTokens": 0,
                    "cacheCreationTokens": 0,
                    "cacheWrite1hTokens": 0,
                    "outputTokens": 0,
                    "reasoningTokens": 0,
                    "totalTokens": 0,
                    "costUsd": 0.0,
                    "providerReportedCostUsd": 0.0,
                    "modelPricedCostUsd": 0.0,
                    "unpricedEvents": 0,
                    "unpricedTokens": 0,
                    "cacheSavingsUsd": 0.0,
                    "categoryCostUsd": {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0},
                    "uiLabels": [],
                    "fixedReported": {
                        "events": 0,
                        "tokens": 0,
                        "costUsd": 0.0,
                        "cacheSavingsUsd": 0.0,
                        "categoryCostUsd": {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0},
                    },
                    "repriceBuckets": {},
                },
            )
            cost_usd = priced["costUsd"]
            cost_src = priced["costSource"]
            d_entry["events"] += 1
            d_entry["uncachedInputTokens"] += rec["uncachedInputTokens"]
            d_entry["cachedInputTokens"] += rec["cachedInputTokens"]
            d_entry["cacheCreationTokens"] += rec["cacheCreationTokens"]
            d_entry["cacheWrite1hTokens"] = _safe_int(d_entry.get("cacheWrite1hTokens")) + _safe_int(rec.get("cacheWrite1hTokens"))
            d_entry["outputTokens"] += rec["outputTokens"]
            d_entry["reasoningTokens"] += rec["reasoningTokens"]
            d_entry["totalTokens"] += tot_tok
            d_entry["costUsd"] += cost_usd
            d_entry["cacheSavingsUsd"] += priced["cacheSavingsUsd"]
            for ck in ("input", "cacheRead", "cacheWrite", "output"):
                d_entry["categoryCostUsd"][ck] += priced["categoryCostUsd"][ck]
            if cost_src == "providerReported":
                d_entry["providerReportedCostUsd"] += cost_usd
                fr = d_entry["fixedReported"]
                fr["events"] += 1
                fr["tokens"] += tot_tok
                fr["costUsd"] += cost_usd
                fr["cacheSavingsUsd"] += priced["cacheSavingsUsd"]
                for ck in ("input", "cacheRead", "cacheWrite", "output"):
                    fr["categoryCostUsd"][ck] += priced["categoryCostUsd"][ck]
            else:
                if cost_src == "modelPriced":
                    d_entry["modelPricedCostUsd"] += cost_usd
                else:
                    d_entry["unpricedEvents"] += 1
                    d_entry["unpricedTokens"] += tot_tok
                prompt_tok = (
                    rec["uncachedInputTokens"]
                    + rec["cachedInputTokens"]
                    + rec["cacheCreationTokens"]
                )
                tier_band = (
                    0 if prompt_tok <= 128_000 else (1 if prompt_tok <= 200_000 else (2 if prompt_tok <= 272_000 else 3))
                )
                rate_obj = pricing._lookup_model_rate_in_catalog(model, pricing_catalog)
                cat_above = 1 if (rate_obj is not None and rate_obj[4] is not None and prompt_tok > rate_obj[4][0]) else 0
                speed_str = str(rec.get("speed") or "")
                rb_key = f"{speed_str}|{tier_band}|{cat_above}"
                rb = d_entry["repriceBuckets"].setdefault(
                    rb_key,
                    {
                        "speed": speed_str or None,
                        "events": 0,
                        "uncachedInputTokens": 0,
                        "cachedInputTokens": 0,
                        "cacheCreationTokens": 0,
                        "cacheWrite1hTokens": 0,
                        "outputTokens": 0,
                        "reasoningTokens": 0,
                    },
                )
                rb["events"] += 1
                rb["uncachedInputTokens"] += rec["uncachedInputTokens"]
                rb["cachedInputTokens"] += rec["cachedInputTokens"]
                rb["cacheCreationTokens"] += rec["cacheCreationTokens"]
                rb["cacheWrite1hTokens"] = _safe_int(rb.get("cacheWrite1hTokens")) + _safe_int(rec.get("cacheWrite1hTokens"))
                rb["outputTokens"] += rec["outputTokens"]
                rb["reasoningTokens"] += rec["reasoningTokens"]
            ui_lbl = rec.get("uiLabel")
            if isinstance(ui_lbl, str) and ui_lbl and ui_lbl not in d_entry["uiLabels"] and len(d_entry["uiLabels"]) < 4:
                d_entry["uiLabels"].append(ui_lbl)

        live_sources_by_day_model: dict[tuple[str, str], set[str]] = {}
        for src_key, c_entry in cache_files.items():
            if not isinstance(src_key, str) or not isinstance(c_entry, dict):
                continue
            c_recs = c_entry.get("records")
            if not isinstance(c_recs, list) or not c_recs:
                continue
            src_dig = archive_store._source_digest(src_key)
            for rec in c_recs:
                if not isinstance(rec, dict):
                    continue
                ts_ms = rec.get("timestampMs")
                if not isinstance(ts_ms, (int, float)) or ts_ms < scan_cutoff_ms or ts_ms > now_ms + 3_600_000:
                    continue
                cli = rec.get("cli")
                model = rec.get("model")
                if not cli or not model:
                    continue
                day_k = dt.datetime.fromtimestamp(ts_ms / 1000.0, tz=dt.timezone.utc).astimezone(tz).strftime("%Y-%m-%d")
                if scan_start_day_key and day_k < scan_start_day_key:
                    continue
                live_sources_by_day_model.setdefault((day_k, f"{cli}::{model}"), set()).add(src_dig)

        missing_prev_day_models: set[tuple[str, str]] = set()
        if (scanner_changed or rebuild) and prev_cache_files:
            for src_key, c_entry in prev_cache_files.items():
                if not isinstance(src_key, str) or os.path.exists(cache._cache_key_path(src_key)):
                    continue
                if not isinstance(c_entry, dict):
                    continue
                c_recs = c_entry.get("records")
                if not isinstance(c_recs, list):
                    continue
                for rec in c_recs:
                    if not isinstance(rec, dict):
                        continue
                    ts_ms = rec.get("timestampMs")
                    cli = rec.get("cli")
                    model = rec.get("model")
                    if not isinstance(ts_ms, (int, float)) or not cli or not model:
                        continue
                    day_k = dt.datetime.fromtimestamp(ts_ms / 1000.0, tz=dt.timezone.utc).astimezone(tz).strftime("%Y-%m-%d")
                    missing_prev_day_models.add((day_k, f"{cli}::{model}"))

        for day_key, live_models in live_daily.items():
            arch_day = tz_archive.setdefault(day_key, {})
            for m_key, live_entry in live_models.items():
                live_srcs = sorted(live_sources_by_day_model.get((day_key, m_key), ()))
                if live_srcs:
                    live_entry["sourceDigests"] = live_srcs
                existing = arch_day.get(m_key)
                if not isinstance(existing, dict):
                    arch_day[m_key] = live_entry
                    continue
                live_tok = _safe_int(live_entry.get("totalTokens"))
                existing_tok = _safe_int(existing.get("totalTokens"))
                if live_tok >= existing_tok:
                    if live_tok == existing_tok:
                        prev_srcs = existing.get("sourceDigests")
                        if isinstance(prev_srcs, list) and prev_srcs:
                            merged_srcs = sorted({s for s in prev_srcs if isinstance(s, str)} | set(live_srcs))
                            if merged_srcs:
                                live_entry["sourceDigests"] = merged_srcs
                    arch_day[m_key] = live_entry
                elif scanner_changed or rebuild:
                    existing_srcs = existing.get("sourceDigests")
                    if isinstance(existing_srcs, list) and existing_srcs:
                        existing_set = {s for s in existing_srcs if isinstance(s, str)}
                        can_replace = bool(existing_set) and existing_set.issubset(set(live_srcs))
                    else:
                        can_replace = day_key >= today_key and (day_key, m_key) not in missing_prev_day_models
                    if can_replace:
                        arch_day[m_key] = live_entry

        prune_before_key = (today_start - dt.timedelta(days=400)).strftime("%Y-%m-%d")
        by_tz_all[resolved_tz_key] = {k: v for k, v in tz_archive.items() if k >= prune_before_key}
        if effective_period != "all":
            tz_archive = by_tz_all[resolved_tz_key]
        if resolved_tz_key not in seeded_tzs:
            seeded_tzs.append(resolved_tz_key)
        if pricing_digest:
            archive["pricingDigest"] = pricing_digest
        scanner_revs[resolved_tz_key] = SCANNER_REV
        archive["scannerRevByTz"] = scanner_revs
        archive["scannerRev"] = SCANNER_REV
        archive_store._save_daily_archive(archive)

    rolling_30d_cost_by_cli: dict[str, float] = {}
    for dk, m_map in tz_archive.items():
        if dk < rolling_30d_start_key or dk > today_key or not isinstance(m_map, dict):
            continue
        for entry in m_map.values():
            if isinstance(entry, dict):
                c_name = str(entry.get("cli") or "")
                c_cost = float(_safe_float(entry.get("costUsd")) or 0.0)
                if c_name and c_cost > 0:
                    rolling_30d_cost_by_cli[c_name] = round(rolling_30d_cost_by_cli.get(c_name, 0.0) + c_cost, 6)

    activity = archive_store._compute_activity_summary(tz_archive, today_start)

    buckets: list[dict[str, Any]] = []
    bucket_index: dict[str, dict[str, Any]] = {}
    bucket_granularity = "hour" if hourly else "day"
    bucket_size = 1

    hourly_start_epoch_sec = int(hourly_start_utc.timestamp()) if hourly_start_utc is not None else 0
    if hourly and hourly_start_utc is not None:
        for i in range(hourly_count):
            b_dt = (hourly_start_utc + dt.timedelta(hours=i)).astimezone(tz)
            key = b_dt.strftime("%Y-%m-%dT%H:00")
            entry = {
                "date": key,
                "label": b_dt.strftime("%H:00"),
                "totalTokens": 0,
                "costUsd": 0.0,
                "byCli": {},
            }
            buckets.append(entry)
    elif effective_period == "all":
        active_arch_keys = sorted(k for k, v in tz_archive.items() if k <= today_key and v)
        earliest_key = active_arch_keys[0] if active_arch_keys else today_key
        try:
            earliest_date = dt.date.fromisoformat(earliest_key)
        except ValueError:
            earliest_date = today_start.date()
        effective_days = (today_start.date() - earliest_date).days + 1
        bucket_granularity, bucket_size, buckets = _all_time_buckets(earliest_date, today_start.date())
        starts = [b["date"] for b in buckets]
        for key in active_arch_keys:
            bucket_index[key] = buckets[bisect.bisect_right(starts, key) - 1]
    else:
        for i in range(effective_days):
            b_dt = start_dt + dt.timedelta(days=i)
            key = b_dt.strftime("%Y-%m-%d")
            label = b_dt.strftime("%d") if effective_period == "month" else b_dt.strftime("%m-%d")
            entry = {
                "date": key,
                "label": label,
                "totalTokens": 0,
                "costUsd": 0.0,
                "byCli": {},
            }
            buckets.append(entry)
            bucket_index[key] = entry

    totals = {
        "events": 0,
        "uncachedInputTokens": 0,
        "cachedInputTokens": 0,
        "cacheCreationTokens": 0,
        "outputTokens": 0,
        "reasoningTokens": 0,
        "totalTokens": 0,
        "costUsd": 0.0,
        "providerReportedCostUsd": 0.0,
        "modelPricedCostUsd": 0.0,
        "unpricedEvents": 0,
        "unpricedTokens": 0,
        "cacheSavingsUsd": 0.0,
        "categoryCostUsd": {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0},
    }

    by_cli: dict[str, dict[str, Any]] = {}
    by_model: dict[str, dict[str, Any]] = {}

    def _accumulate_chunk(
        bucket: dict[str, Any] | None,
        cli: str,
        model: str,
        events: int,
        uncached: int,
        cached: int,
        cache_write: int,
        out_tok: int,
        reason_tok: int,
        tot_tok: int,
        cost_usd: float,
        rep_cost: float,
        mod_cost: float,
        unpriced_ev: int,
        unpriced_tok: int,
        cache_sav: float,
        cat_cost: dict[str, Any],
        ui_labels: list[str],
    ) -> None:
        if tot_tok <= 0:
            return
        totals["events"] += events
        totals["uncachedInputTokens"] += uncached
        totals["cachedInputTokens"] += cached
        totals["cacheCreationTokens"] += cache_write
        totals["outputTokens"] += out_tok
        totals["reasoningTokens"] += reason_tok
        totals["totalTokens"] += tot_tok
        totals["costUsd"] += cost_usd
        totals["providerReportedCostUsd"] += rep_cost
        totals["modelPricedCostUsd"] += mod_cost
        totals["unpricedEvents"] += unpriced_ev
        totals["unpricedTokens"] += unpriced_tok
        totals["cacheSavingsUsd"] += cache_sav
        for ck in ("input", "cacheRead", "cacheWrite", "output"):
            totals["categoryCostUsd"][ck] += float(_safe_float(cat_cost.get(ck)) or 0.0)

        if bucket is not None:
            bucket["totalTokens"] += tot_tok
            bucket["costUsd"] += cost_usd
            c_slot = bucket["byCli"].setdefault(cli, {"totalTokens": 0, "costUsd": 0.0})
            c_slot["totalTokens"] += tot_tok
            c_slot["costUsd"] += cost_usd

        p_entry = by_cli.setdefault(
            cli,
            {
                "cli": cli,
                "events": 0,
                "totalTokens": 0,
                "uncachedInputTokens": 0,
                "cachedInputTokens": 0,
                "cacheCreationTokens": 0,
                "outputTokens": 0,
                "reasoningTokens": 0,
                "costUsd": 0.0,
                "providerReportedCostUsd": 0.0,
                "modelPricedCostUsd": 0.0,
                "unpricedTokens": 0,
                "cacheSavingsUsd": 0.0,
            },
        )
        p_entry["events"] += events
        p_entry["totalTokens"] += tot_tok
        p_entry["uncachedInputTokens"] += uncached
        p_entry["cachedInputTokens"] += cached
        p_entry["cacheCreationTokens"] += cache_write
        p_entry["outputTokens"] += out_tok
        p_entry["reasoningTokens"] += reason_tok
        p_entry["costUsd"] += cost_usd
        p_entry["providerReportedCostUsd"] += rep_cost
        p_entry["modelPricedCostUsd"] += mod_cost
        p_entry["unpricedTokens"] += unpriced_tok
        p_entry["cacheSavingsUsd"] += cache_sav

        m_key = f"{cli}::{model}"
        m_entry = by_model.setdefault(
            m_key,
            {
                "cli": cli,
                "model": model,
                "events": 0,
                "totalTokens": 0,
                "inputTokens": 0,
                "outputTokens": 0,
                "costUsd": 0.0,
                "costSource": "unpriced",
                "isVariantEndpoint": _is_variant_endpoint(model),
                "uiLabels": [],
                "_repCost": 0.0,
                "_modCost": 0.0,
                "_unpricedEvents": 0,
            },
        )
        m_entry["events"] += events
        m_entry["totalTokens"] += tot_tok
        m_entry["inputTokens"] += uncached + cached + cache_write
        m_entry["outputTokens"] += out_tok + reason_tok
        m_entry["costUsd"] += cost_usd
        m_entry["_repCost"] += rep_cost
        m_entry["_modCost"] += mod_cost
        m_entry["_unpricedEvents"] += unpriced_ev
        for lbl in ui_labels:
            if isinstance(lbl, str) and lbl and lbl not in m_entry["uiLabels"] and len(m_entry["uiLabels"]) < 4:
                m_entry["uiLabels"].append(lbl)

    if hourly and effective_period == "today":
        for rec, rec_dt, priced in priced_records:
            ts_ms = rec["timestampMs"]
            if ts_ms < period_cutoff_ms or ts_ms > now_ms + 3_600_000:
                continue
            slot = (ts_ms // 1000 - hourly_start_epoch_sec) // 3600
            bucket = buckets[slot] if 0 <= slot < len(buckets) else None
            if bucket is None:
                continue
            tot_tok = priced["totalTokens"]
            if tot_tok <= 0:
                continue
            cost_usd = priced["costUsd"]
            cli = rec["cli"]
            bucket["totalTokens"] += tot_tok
            bucket["costUsd"] += cost_usd
            c_slot = bucket["byCli"].setdefault(cli, {"totalTokens": 0, "costUsd": 0.0})
            c_slot["totalTokens"] += tot_tok
            c_slot["costUsd"] += cost_usd
        today_map = tz_archive.get(today_key)
        if isinstance(today_map, dict):
            for entry in today_map.values():
                if not isinstance(entry, dict):
                    continue
                _accumulate_chunk(
                    bucket=None,
                    cli=str(entry.get("cli") or "Unknown"),
                    model=str(entry.get("model") or "unknown"),
                    events=_safe_int(entry.get("events")),
                    uncached=_safe_int(entry.get("uncachedInputTokens")),
                    cached=_safe_int(entry.get("cachedInputTokens")),
                    cache_write=_safe_int(entry.get("cacheCreationTokens")),
                    out_tok=_safe_int(entry.get("outputTokens")),
                    reason_tok=_safe_int(entry.get("reasoningTokens")),
                    tot_tok=_safe_int(entry.get("totalTokens")),
                    cost_usd=float(_safe_float(entry.get("costUsd")) or 0.0),
                    rep_cost=float(_safe_float(entry.get("providerReportedCostUsd")) or 0.0),
                    mod_cost=float(_safe_float(entry.get("modelPricedCostUsd")) or 0.0),
                    unpriced_ev=_safe_int(entry.get("unpricedEvents")),
                    unpriced_tok=_safe_int(entry.get("unpricedTokens")),
                    cache_sav=float(_safe_float(entry.get("cacheSavingsUsd")) or 0.0),
                    cat_cost=entry.get("categoryCostUsd") if isinstance(entry.get("categoryCostUsd"), dict) else {},
                    ui_labels=entry.get("uiLabels") if isinstance(entry.get("uiLabels"), list) else [],
                )
    elif hourly:
        for rec, rec_dt, priced in priced_records:
            ts_ms = rec["timestampMs"]
            if ts_ms < period_cutoff_ms or ts_ms > now_ms + 3_600_000:
                continue
            slot = (ts_ms // 1000 - hourly_start_epoch_sec) // 3600
            bucket = buckets[slot] if 0 <= slot < len(buckets) else None
            if bucket is None:
                continue
            cost_usd = priced["costUsd"]
            cost_src = priced["costSource"]
            tot_tok = priced["totalTokens"]
            ui_lbl = rec.get("uiLabel")
            _accumulate_chunk(
                bucket=bucket,
                cli=rec["cli"],
                model=rec["model"],
                events=1,
                uncached=rec["uncachedInputTokens"],
                cached=rec["cachedInputTokens"],
                cache_write=rec["cacheCreationTokens"],
                out_tok=rec["outputTokens"],
                reason_tok=rec["reasoningTokens"],
                tot_tok=tot_tok,
                cost_usd=cost_usd,
                rep_cost=cost_usd if cost_src == "providerReported" else 0.0,
                mod_cost=cost_usd if cost_src == "modelPriced" else 0.0,
                unpriced_ev=1 if cost_src == "unpriced" else 0,
                unpriced_tok=tot_tok if cost_src == "unpriced" else 0,
                cache_sav=priced["cacheSavingsUsd"],
                cat_cost=priced["categoryCostUsd"],
                ui_labels=[ui_lbl] if isinstance(ui_lbl, str) and ui_lbl else [],
            )
    else:
        min_day_key = "" if effective_period == "all" else start_dt.strftime("%Y-%m-%d")
        max_day_key = (start_dt + dt.timedelta(days=effective_days - 1)).strftime("%Y-%m-%d") if effective_period != "all" else today_key
        for dk, m_map in sorted(tz_archive.items()):
            if (min_day_key and dk < min_day_key) or dk > max_day_key or not isinstance(m_map, dict):
                continue
            bucket = bucket_index.get(dk)
            for entry in m_map.values():
                if not isinstance(entry, dict):
                    continue
                _accumulate_chunk(
                    bucket=bucket,
                    cli=str(entry.get("cli") or "Unknown"),
                    model=str(entry.get("model") or "unknown"),
                    events=_safe_int(entry.get("events")),
                    uncached=_safe_int(entry.get("uncachedInputTokens")),
                    cached=_safe_int(entry.get("cachedInputTokens")),
                    cache_write=_safe_int(entry.get("cacheCreationTokens")),
                    out_tok=_safe_int(entry.get("outputTokens")),
                    reason_tok=_safe_int(entry.get("reasoningTokens")),
                    tot_tok=_safe_int(entry.get("totalTokens")),
                    cost_usd=float(_safe_float(entry.get("costUsd")) or 0.0),
                    rep_cost=float(_safe_float(entry.get("providerReportedCostUsd")) or 0.0),
                    mod_cost=float(_safe_float(entry.get("modelPricedCostUsd")) or 0.0),
                    unpriced_ev=_safe_int(entry.get("unpricedEvents")),
                    unpriced_tok=_safe_int(entry.get("unpricedTokens")),
                    cache_sav=float(_safe_float(entry.get("cacheSavingsUsd")) or 0.0),
                    cat_cost=entry.get("categoryCostUsd") if isinstance(entry.get("categoryCostUsd"), dict) else {},
                    ui_labels=entry.get("uiLabels") if isinstance(entry.get("uiLabels"), list) else [],
                )

    for m_entry in by_model.values():
        rep_c = m_entry.pop("_repCost", 0.0)
        mod_c = m_entry.pop("_modCost", 0.0)
        unp_e = m_entry.pop("_unpricedEvents", 0)
        if rep_c > 0 and mod_c > 0:
            m_entry["costSource"] = "mixed"
        elif rep_c > 0:
            m_entry["costSource"] = "providerReported"
        elif mod_c > 0:
            m_entry["costSource"] = "modelPriced"
        elif unp_e == 0 and m_entry["events"] > 0:
            m_entry["costSource"] = "providerReported"
        else:
            m_entry["costSource"] = "unpriced"

    sorted_providers = sorted(
        by_cli.values(), key=lambda x: (x["totalTokens"], x["costUsd"]), reverse=True
    )
    sorted_models = sorted(
        by_model.values(), key=lambda x: (x["costUsd"], x["totalTokens"]), reverse=True
    )[:80]

    return {
        "generatedAt": now_dt.isoformat(),
        "period": effective_period,
        "days": effective_days,
        "granularity": bucket_granularity,
        "bucketSize": bucket_size,
        "totals": totals,
        "buckets": buckets,
        "byProvider": sorted_providers,
        "byModel": sorted_models,
        "rolling30dCostByCli": rolling_30d_cost_by_cli,
        "activity": activity,
        "pricingSource": pricing._pricing_source_metadata(pricing_catalog),
    }
