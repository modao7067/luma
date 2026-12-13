# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import importlib
import json
import sys
from pathlib import Path

if __package__ in (None, ""):
    _candidates = [Path(__file__).absolute().parents[1]]
    try:
        _resolved_root = Path(__file__).resolve().parents[1]
        if _resolved_root not in _candidates:
            _candidates.append(_resolved_root)
    except OSError:
        pass
    for _root in _candidates:
        _root_str = str(_root)
        if (_root / "luma_cli").is_dir() and _root_str not in sys.path:
            sys.path.insert(0, _root_str)
            break

_LAZY_EXPORTS: dict[str, tuple[str, str]] = {
    "dt": ("datetime", ""),
    "sqlite3": ("sqlite3", ""),
    "subprocess": ("subprocess", ""),
    "urllib": ("urllib.request", "__urllib__"),
    "ARCHIVE_VERSION": ("luma_cli.usage.archive", "ARCHIVE_VERSION"),
    "_compute_activity_summary": ("luma_cli.usage.archive", "_compute_activity_summary"),
    "_load_daily_archive": ("luma_cli.usage.archive", "_load_daily_archive"),
    "_merge_archived_daily_entry": ("luma_cli.usage.archive", "_merge_archived_daily_entry"),
    "_migrate_archived_agy_aliases": ("luma_cli.usage.archive", "_migrate_archived_agy_aliases"),
    "_reprice_archived_entry": ("luma_cli.usage.archive", "_reprice_archived_entry"),
    "_save_daily_archive": ("luma_cli.usage.archive", "_save_daily_archive"),
    "_source_digest": ("luma_cli.usage.archive", "_source_digest"),
    "CACHE_VERSION": ("luma_cli.usage.cache", "CACHE_VERSION"),
    "MAX_RECORDS_PER_SOURCE": ("luma_cli.usage.cache", "MAX_RECORDS_PER_SOURCE"),
    "_USAGE_TOKEN_FIELDS": ("luma_cli.usage.cache", "_USAGE_TOKEN_FIELDS"),
    "_build_cache_entry": ("luma_cli.usage.cache", "_build_cache_entry"),
    "_cache_entry_covers": ("luma_cli.usage.cache", "_cache_entry_covers"),
    "_cache_key_path": ("luma_cli.usage.cache", "_cache_key_path"),
    "_head_digest": ("luma_cli.usage.cache", "_head_digest"),
    "_load_scan_cache": ("luma_cli.usage.cache", "_load_scan_cache"),
    "_read_jsonl_incremental": ("luma_cli.usage.cache", "_read_jsonl_incremental"),
    "_save_scan_cache": ("luma_cli.usage.cache", "_save_scan_cache"),
    "_trim_cache_records": ("luma_cli.usage.cache", "_trim_cache_records"),
    "_valid_codex_state": ("luma_cli.usage.cache", "_valid_codex_state"),
    "_valid_scan_entry": ("luma_cli.usage.cache", "_valid_scan_entry"),
    "HEAD_FINGERPRINT_BYTES": ("luma_cli.usage.common", "HEAD_FINGERPRINT_BYTES"),
    "LOOPBACK_HOSTS": ("luma_cli.usage.common", "LOOPBACK_HOSTS"),
    "MAX_HTTP_RESPONSE_BYTES": ("luma_cli.usage.common", "MAX_HTTP_RESPONSE_BYTES"),
    "MAX_PROBE_RPC_BUFFER_BYTES": ("luma_cli.usage.common", "MAX_PROBE_RPC_BUFFER_BYTES"),
    "MAX_SQLITE_SNAPSHOT_BYTES": ("luma_cli.usage.common", "MAX_SQLITE_SNAPSHOT_BYTES"),
    "TAIL_FINGERPRINT_BYTES": ("luma_cli.usage.common", "TAIL_FINGERPRINT_BYTES"),
    "_SameOriginRedirectHandler": ("luma_cli.usage.common", "_SameOriginRedirectHandler"),
    "_atomic_write_text": ("luma_cli.usage.common", "_atomic_write_text"),
    "_cache_dir": ("luma_cli.usage.common", "_cache_dir"),
    "_db_fingerprint_sig": ("luma_cli.usage.common", "_db_fingerprint_sig"),
    "_file_lock": ("luma_cli.usage.common", "_file_lock"),
    "_fnv1a64": ("luma_cli.usage.common", "_fnv1a64"),
    "_is_trusted_deepseek_origin": ("luma_cli.usage.common", "_is_trusted_deepseek_origin"),
    "_is_variant_endpoint": ("luma_cli.usage.common", "_is_variant_endpoint"),
    "_is_zh": ("luma_cli.usage.common", "_is_zh"),
    "_lang_code": ("luma_cli.usage.common", "_lang_code"),
    "_normalize_model_id": ("luma_cli.usage.common", "_normalize_model_id"),
    "_open_readonly_sqlite": ("luma_cli.usage.common", "_open_readonly_sqlite"),
    "_parse_ts_ms": ("luma_cli.usage.common", "_parse_ts_ms"),
    "_read_response_bytes": ("luma_cli.usage.common", "_read_response_bytes"),
    "_run_daemon_tasks": ("luma_cli.usage.common", "_run_daemon_tasks"),
    "_safe_float": ("luma_cli.usage.common", "_safe_float"),
    "_safe_int": ("luma_cli.usage.common", "_safe_int"),
    "_safe_stat_sig": ("luma_cli.usage.common", "_safe_stat_sig"),
    "_total_tokens": ("luma_cli.usage.common", "_total_tokens"),
    "_tr": ("luma_cli.usage.common", "_tr"),
    "_url_origin": ("luma_cli.usage.common", "_url_origin"),
    "_urlopen_auth": ("luma_cli.usage.common", "_urlopen_auth"),
    "_validate_http_url": ("luma_cli.usage.common", "_validate_http_url"),
    "_has_antigravity_cli_dir": ("luma_cli.usage.limits.antigravity", "_has_antigravity_cli_dir"),
    "_has_antigravity_oauth": ("luma_cli.usage.limits.antigravity", "_has_antigravity_oauth"),
    "_parse_agy_cli_usage": ("luma_cli.usage.limits.antigravity", "_parse_agy_cli_usage"),
    "_probe_antigravity_limits": ("luma_cli.usage.limits.antigravity", "_probe_antigravity_limits"),
    "_resolve_agy_binary": ("luma_cli.usage.limits.antigravity", "_resolve_agy_binary"),
    "_extract_claude_oauth": ("luma_cli.usage.limits.claude", "_extract_claude_oauth"),
    "_has_claude_oauth": ("luma_cli.usage.limits.claude", "_has_claude_oauth"),
    "_probe_claude_limits": ("luma_cli.usage.limits.claude", "_probe_claude_limits"),
    "_has_codex_oauth": ("luma_cli.usage.limits.codex", "_has_codex_oauth"),
    "_probe_codex_limits": ("luma_cli.usage.limits.codex", "_probe_codex_limits"),
    "_recent_codex_session_files": ("luma_cli.usage.limits.codex", "_recent_codex_session_files"),
    "_resolve_codex_binary": ("luma_cli.usage.limits.codex", "_resolve_codex_binary"),
    "collect_limits": ("luma_cli.usage.limits.collector", "collect_limits"),
    "_extract_deepseek_auth": ("luma_cli.usage.limits.deepseek", "_extract_deepseek_auth"),
    "_has_deepseek_auth": ("luma_cli.usage.limits.deepseek", "_has_deepseek_auth"),
    "_probe_deepseek_limits": ("luma_cli.usage.limits.deepseek", "_probe_deepseek_limits"),
    "_grok_login_hint": ("luma_cli.usage.limits.grok", "_grok_login_hint"),
    "_has_grok_oauth": ("luma_cli.usage.limits.grok", "_has_grok_oauth"),
    "_parse_grok_rpc_billing": ("luma_cli.usage.limits.grok", "_parse_grok_rpc_billing"),
    "_probe_grok_limits": ("luma_cli.usage.limits.grok", "_probe_grok_limits"),
    "_resolve_grok_binary": ("luma_cli.usage.limits.grok", "_resolve_grok_binary"),
    "_extract_kimi_oauth": ("luma_cli.usage.limits.kimi", "_extract_kimi_oauth"),
    "_has_kimi_oauth": ("luma_cli.usage.limits.kimi", "_has_kimi_oauth"),
    "_probe_kimi_limits": ("luma_cli.usage.limits.kimi", "_probe_kimi_limits"),
    "OPENCODE_GO_USAGE_URL": ("luma_cli.usage.limits.opencode", "OPENCODE_GO_USAGE_URL"),
    "_has_opencode_go_auth": ("luma_cli.usage.limits.opencode", "_has_opencode_go_auth"),
    "_probe_opencode_limits": ("luma_cli.usage.limits.opencode", "_probe_opencode_limits"),
    "_read_opencode_go_tokens": ("luma_cli.usage.limits.opencode", "_read_opencode_go_tokens"),
    "LIMITS_CACHE_TTL_SECONDS": ("luma_cli.usage.limits.store", "LIMITS_CACHE_TTL_SECONDS"),
    "QUOTA_COOLDOWN_DEFAULT_SECONDS": ("luma_cli.usage.limits.store", "QUOTA_COOLDOWN_DEFAULT_SECONDS"),
    "QUOTA_COOLDOWN_MAX_SECONDS": ("luma_cli.usage.limits.store", "QUOTA_COOLDOWN_MAX_SECONDS"),
    "QUOTA_COOLDOWN_MIN_SECONDS": ("luma_cli.usage.limits.store", "QUOTA_COOLDOWN_MIN_SECONDS"),
    "_build_historical_limit_result": ("luma_cli.usage.limits.store", "_build_historical_limit_result"),
    "_format_cooldown_wait": ("luma_cli.usage.limits.store", "_format_cooldown_wait"),
    "_has_limit_snapshot_data": ("luma_cli.usage.limits.store", "_has_limit_snapshot_data"),
    "_iso_from_epoch_sec": ("luma_cli.usage.limits.store", "_iso_from_epoch_sec"),
    "_load_limit_snapshots_archive": ("luma_cli.usage.limits.store", "_load_limit_snapshots_archive"),
    "_lookup_limit_snapshot": ("luma_cli.usage.limits.store", "_lookup_limit_snapshot"),
    "_make_window": ("luma_cli.usage.limits.store", "_make_window"),
    "_normalize_limit_snapshot_entry": ("luma_cli.usage.limits.store", "_normalize_limit_snapshot_entry"),
    "_parse_retry_after_seconds": ("luma_cli.usage.limits.store", "_parse_retry_after_seconds"),
    "BUILTIN_PRICING_FILENAME": ("luma_cli.usage.pricing", "BUILTIN_PRICING_FILENAME"),
    "CACHE_WRITE_1H_INPUT_MULTIPLIER": ("luma_cli.usage.pricing", "CACHE_WRITE_1H_INPUT_MULTIPLIER"),
    "LITELLM_PRICES_URLS": ("luma_cli.usage.pricing", "LITELLM_PRICES_URLS"),
    "MAX_PRICING_RESPONSE_BYTES": ("luma_cli.usage.pricing", "MAX_PRICING_RESPONSE_BYTES"),
    "MODEL_PRICING_ALIASES": ("luma_cli.usage.pricing", "MODEL_PRICING_ALIASES"),
    "MODEL_RATES_PER_M": ("luma_cli.usage.pricing", "MODEL_RATES_PER_M"),
    "MODELS_DEV_API_URL": ("luma_cli.usage.pricing", "MODELS_DEV_API_URL"),
    "PRICING_CACHE_TTL_SECONDS": ("luma_cli.usage.pricing", "PRICING_CACHE_TTL_SECONDS"),
    "PRICING_CACHE_VERSION": ("luma_cli.usage.pricing", "PRICING_CACHE_VERSION"),
    "PRICING_OFFLINE_BACKOFF_SECONDS": ("luma_cli.usage.pricing", "PRICING_OFFLINE_BACKOFF_SECONDS"),
    "PRICING_SOURCE_CATALOG": ("luma_cli.usage.pricing", "PRICING_SOURCE_CATALOG"),
    "TRUSTED_MODELS_DEV_PROVIDERS": ("luma_cli.usage.pricing", "TRUSTED_MODELS_DEV_PROVIDERS"),
    "RateTuple": ("luma_cli.usage.pricing", "RateTuple"),
    "_PRICING_LOCK": ("luma_cli.usage.pricing", "_PRICING_LOCK"),
    "_PRICING_RUNTIME_STATE": ("luma_cli.usage.pricing", "_PRICING_RUNTIME_STATE"),
    "_build_runtime_catalog": ("luma_cli.usage.pricing", "_build_runtime_catalog"),
    "_coerce_rate_tuple": ("luma_cli.usage.pricing", "_coerce_rate_tuple"),
    "_fetch_litellm_json": ("luma_cli.usage.pricing", "_fetch_litellm_json"),
    "_fetch_remote_json": ("luma_cli.usage.pricing", "_fetch_remote_json"),
    "_get_pricing_catalog": ("luma_cli.usage.pricing", "_get_pricing_catalog"),
    "_load_builtin_pricing_table": ("luma_cli.usage.pricing", "_load_builtin_pricing_table"),
    "_load_cached_pricing_payload": ("luma_cli.usage.pricing", "_load_cached_pricing_payload"),
    "_lookup_model_rate": ("luma_cli.usage.pricing", "_lookup_model_rate"),
    "_lookup_model_rate_in_catalog": ("luma_cli.usage.pricing", "_lookup_model_rate_in_catalog"),
    "_merge_rate_maps": ("luma_cli.usage.pricing", "_merge_rate_maps"),
    "_parse_litellm_rates": ("luma_cli.usage.pricing", "_parse_litellm_rates"),
    "_parse_models_dev_rates": ("luma_cli.usage.pricing", "_parse_models_dev_rates"),
    "_price_record": ("luma_cli.usage.pricing", "_price_record"),
    "_pricing_backoff_path": ("luma_cli.usage.pricing", "_pricing_backoff_path"),
    "_pricing_cache_path": ("luma_cli.usage.pricing", "_pricing_cache_path"),
    "_pricing_source_metadata": ("luma_cli.usage.pricing", "_pricing_source_metadata"),
    "_serialize_pricing_catalog": ("luma_cli.usage.pricing", "_serialize_pricing_catalog"),
    "_serialize_rate_tuple": ("luma_cli.usage.pricing", "_serialize_rate_tuple"),
    "_sync_pricing_catalog": ("luma_cli.usage.pricing", "_sync_pricing_catalog"),
    "SCANNER_REV": ("luma_cli.usage.scanners", "SCANNER_REV"),
    "AGY_CANONICAL_MODELS": ("luma_cli.usage.scanners.antigravity", "AGY_CANONICAL_MODELS"),
    "AGY_MODEL_ENUM": ("luma_cli.usage.scanners.antigravity", "AGY_MODEL_ENUM"),
    "_extract_agy_db_session": ("luma_cli.usage.scanners.antigravity", "_extract_agy_db_session"),
    "_extract_agy_db_session_checked": ("luma_cli.usage.scanners.antigravity", "_extract_agy_db_session_checked"),
    "_scan_antigravity": ("luma_cli.usage.scanners.antigravity", "_scan_antigravity"),
    "_scan_claude": ("luma_cli.usage.scanners.claude", "_scan_claude"),
    "_scan_codebuddy": ("luma_cli.usage.scanners.codebuddy", "_scan_codebuddy"),
    "_codex_rollout_init_state": ("luma_cli.usage.scanners.codex", "_codex_rollout_init_state"),
    "_codex_rollout_parse_line": ("luma_cli.usage.scanners.codex", "_codex_rollout_parse_line"),
    "_scan_codex": ("luma_cli.usage.scanners.codex", "_scan_codex"),
    "collect_codex_session_pricing": ("luma_cli.usage.scanners.codex", "collect_codex_session_pricing"),
    "summarize_codex_rollout": ("luma_cli.usage.scanners.codex", "summarize_codex_rollout"),
    "_scan_deepseek": ("luma_cli.usage.scanners.deepseek", "_scan_deepseek"),
    "_scan_grok": ("luma_cli.usage.scanners.grok", "_scan_grok"),
    "_concrete_kimi_code_model": ("luma_cli.usage.scanners.kimi", "_concrete_kimi_code_model"),
    "_scan_kimi": ("luma_cli.usage.scanners.kimi", "_scan_kimi"),
    "_scan_opencode": ("luma_cli.usage.scanners.opencode", "_scan_opencode"),
    "_scan_pi": ("luma_cli.usage.scanners.pi", "_scan_pi"),
    "_scan_qoder": ("luma_cli.usage.scanners.qoder", "_scan_qoder"),
    "ALL_TIME_BAR_LIMIT": ("luma_cli.usage.summary", "ALL_TIME_BAR_LIMIT"),
    "_all_time_buckets": ("luma_cli.usage.summary", "_all_time_buckets"),
    "collect_summary": ("luma_cli.usage.summary", "collect_summary"),
}


def __getattr__(name: str):
    spec = _LAZY_EXPORTS.get(name)
    if spec is None:
        raise AttributeError(f"module {__name__!r} has no attribute {name!r}")
    mod_name, attr_name = spec
    if attr_name == "__urllib__":
        importlib.import_module("urllib.error")
        importlib.import_module("urllib.parse")
        importlib.import_module("urllib.request")
        val = importlib.import_module("urllib")
    else:
        mod = importlib.import_module(mod_name)
        val = mod if not attr_name else getattr(mod, attr_name)
    globals()[name] = val
    return val


def _resolve_export(name: str):
    if name in globals():
        return globals()[name]
    return __getattr__(name)


def _parse_days_or_period_arg(raw_arg: str | None) -> tuple[int, str | None]:
    if not raw_arg:
        return 30, None
    norm = raw_arg.strip().lower()
    if norm in ("today", "week", "month", "all"):
        return 30, norm
    try:
        return int(norm), None
    except ValueError:
        return 30, None


def main(argv: list[str]) -> int:
    cmd = argv[1] if len(argv) > 1 else "summary"
    if cmd in ("summary", "all"):
        args = [arg for arg in argv[2:] if arg not in ("--refresh", "--rebuild")]
        days, period = _parse_days_or_period_arg(args[0] if args else None)
        tz_name = args[1] if len(args) > 1 else "UTC"
        refresh = "--refresh" in argv
        rebuild = "--rebuild" in argv
        res = _resolve_export("collect_summary")(days=days, tz_name=tz_name, refresh=refresh, period=period, rebuild=rebuild)
        if cmd == "all":
            res = {"summary": res, "limits": _resolve_export("collect_limits")(fresh=refresh or rebuild)}
        sys.stdout.write(json.dumps(res, ensure_ascii=False))
        return 0
    if cmd == "limits":
        fresh = "--fresh" in argv
        res = _resolve_export("collect_limits")(fresh=fresh)
        sys.stdout.write(json.dumps(res, ensure_ascii=False))
        return 0
    if cmd == "codex-session":
        rollout_path = argv[2] if len(argv) > 2 else None
        sys.stdout.write(json.dumps(_resolve_export("collect_codex_session_pricing")(rollout_path), ensure_ascii=False))
        return 0
    sys.stderr.write(f"Unknown command: {cmd}\n")
    return 1


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
