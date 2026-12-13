# Adapted from usage formats documented by junhoyeo/tokscale (MIT, see TOKSCALE-LICENSE.txt) and MoonshotAI/kimi-cli (Apache-2.0).
from __future__ import annotations

import datetime as dt
import gzip
import io
import json
import re
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

from . import common
from .common import (
    _atomic_write_text,
    _file_lock,
    _fnv1a64,
    _normalize_model_id,
    _read_response_bytes,
    _run_daemon_tasks,
    _safe_float,
    _safe_int,
    _validate_http_url,
)

PRICING_CACHE_VERSION = 2


CACHE_WRITE_1H_INPUT_MULTIPLIER = 2.0


PRICING_CACHE_TTL_SECONDS = 86400


PRICING_OFFLINE_BACKOFF_SECONDS = 300


MAX_PRICING_RESPONSE_BYTES = 33_554_432


RateTuple = tuple[float, float, float, float, tuple[int, float, float, float, float] | None]


MODELS_DEV_API_URL = "https://models.dev/api.json"


LITELLM_PRICES_URLS = (
    "https://cdn.jsdelivr.net/gh/BerriAI/litellm@main/model_prices_and_context_window.json",
    "https://raw.githubusercontent.com/BerriAI/litellm/main/model_prices_and_context_window.json",
)


TRUSTED_MODELS_DEV_PROVIDERS = (
    "anthropic",
    "openai",
    "google",
    "deepseek",
    "moonshotai",
    "zhipuai",
    "xai",
    "minimax",
    "mistral",
    "cohere",
    "alibaba",
    "moonshotai-cn",
    "minimax-cn",
    "alibaba-cn",
    "google-vertex",
)


TRUSTED_MODELS_DEV_PROVIDER_PREFIXES: dict[str, tuple[str, ...]] = {
    "anthropic": ("claude-",),
    "openai": ("gpt-", "o1", "o3", "o4", "codex", "chatgpt"),
    "google": ("gemini-", "gemma-"),
    "google-vertex": ("gemini-", "gemma-"),
    "deepseek": ("deepseek-",),
    "moonshotai": ("kimi-", "moonshot-"),
    "moonshotai-cn": ("kimi-", "moonshot-"),
    "zhipuai": ("glm-",),
    "xai": ("grok-",),
    "minimax": ("minimax-",),
    "minimax-cn": ("minimax-",),
    "alibaba": ("qwen", "qwq"),
    "alibaba-cn": ("qwen", "qwq"),
    "mistral": ("mistral", "ministral", "codestral", "devstral", "pixtral", "magistral"),
    "cohere": ("command",),
}


PREFERRED_MODELS_DEV_SECONDARY = (
    "openrouter",
    "vercel",
    "azure",
    "amazon-bedrock",
    "helicone",
    "github-models",
    "github-copilot",
)


PRICING_SOURCE_CATALOG = (
    {
        "id": "models.dev",
        "name": "models.dev",
        "repo": "anomalyco/models.dev",
        "url": "https://github.com/anomalyco/models.dev",
        "siteUrl": "https://models.dev",
    },
    {
        "id": "litellm",
        "name": "LiteLLM",
        "repo": "BerriAI/litellm",
        "url": "https://github.com/BerriAI/litellm",
        "siteUrl": "https://models.litellm.ai",
    },
)


BUILTIN_PRICING_FILENAME = "model_pricing.json"


_PRICING_LOCK = threading.Lock()


_PRICING_RUNTIME_STATE: dict[str, Any] = {
    "cache_path": "",
    "mtime_ns": -2,
    "checked_mono": 0.0,
    "catalog": None,
}


def _pricing_cache_path() -> Path:
    return common._cache_dir() / f"pricing-catalog-v{PRICING_CACHE_VERSION}.json"


def _coerce_rate_tuple(val: Any) -> RateTuple | None:
    if not isinstance(val, (list, tuple)) or len(val) < 4:
        return None
    in_m = _safe_float(val[0])
    out_m = _safe_float(val[1])
    read_m = _safe_float(val[2])
    write_m = _safe_float(val[3])
    if in_m is None or out_m is None or read_m is None or write_m is None:
        return None
    tiered: tuple[int, float, float, float, float] | None = None
    raw_tier = val[4] if len(val) >= 5 else None
    if isinstance(raw_tier, (list, tuple)) and len(raw_tier) >= 5:
        thresh = _safe_int(raw_tier[0])
        t_in = _safe_float(raw_tier[1])
        t_out = _safe_float(raw_tier[2])
        t_read = _safe_float(raw_tier[3])
        t_write = _safe_float(raw_tier[4])
        if thresh > 0 and t_in is not None and t_out is not None and t_read is not None and t_write is not None:
            tiered = (thresh, t_in, t_out, t_read, t_write)
    return (in_m, out_m, read_m, write_m, tiered)


def _serialize_rate_tuple(rate: RateTuple) -> list[Any]:
    in_m, out_m, read_m, write_m, tiered = rate
    return [
        round(in_m, 6),
        round(out_m, 6),
        round(read_m, 6),
        round(write_m, 6),
        [tiered[0], round(tiered[1], 6), round(tiered[2], 6), round(tiered[3], 6), round(tiered[4], 6)]
        if tiered is not None
        else None,
    ]


def _load_builtin_pricing_table() -> tuple[dict[str, str], dict[str, RateTuple]]:
    raw_file = Path(__file__).absolute()
    candidates = [
        raw_file.with_name(BUILTIN_PRICING_FILENAME),
        raw_file.parent.with_name(BUILTIN_PRICING_FILENAME),
    ]
    try:
        resolved_file = Path(__file__).resolve()
        for resolved_path in (
            resolved_file.with_name(BUILTIN_PRICING_FILENAME),
            resolved_file.parent.with_name(BUILTIN_PRICING_FILENAME),
        ):
            if resolved_path not in candidates:
                candidates.append(resolved_path)
    except OSError:
        pass
    obj = None
    for path in candidates:
        try:
            obj = json.loads(path.read_text("utf-8"))
            break
        except Exception:
            continue
    if not isinstance(obj, dict):
        return {}, {}
    aliases: dict[str, str] = {}
    raw_aliases = obj.get("aliases")
    if isinstance(raw_aliases, dict):
        for k, v in raw_aliases.items():
            if isinstance(k, str) and isinstance(v, str):
                lk = k.strip().lower()
                lv = v.strip().lower()
                if lk and lv:
                    aliases[lk] = lv
    rates: dict[str, RateTuple] = {}
    raw_rates = obj.get("rates")
    if isinstance(raw_rates, dict):
        for k, v in raw_rates.items():
            if isinstance(k, str):
                lk = k.strip().lower()
                rt = _coerce_rate_tuple(v)
                if lk and rt is not None:
                    rates[lk] = rt
    return aliases, rates


MODEL_PRICING_ALIASES, MODEL_RATES_PER_M = _load_builtin_pricing_table()


def _pricing_backoff_path() -> Path:
    return common._cache_dir() / "pricing-catalog-backoff-v1.json"


def _fetch_remote_json(url: str, timeout: float = 6.5) -> Any | None:
    safe_url = _validate_http_url(url)
    if safe_url is None:
        return None
    try:
        req = urllib.request.Request(
            safe_url,
            headers={
                "User-Agent": "Luma/1.0",
                "Accept": "application/json",
                "Accept-Encoding": "gzip",
            },
        )
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = _read_response_bytes(resp, MAX_PRICING_RESPONSE_BYTES)
            enc = (resp.headers.get("Content-Encoding") or "").lower()
        if "gzip" in enc or raw[:2] == b"\x1f\x8b":
            with gzip.GzipFile(fileobj=io.BytesIO(raw)) as gz:
                raw = gz.read(MAX_PRICING_RESPONSE_BYTES + 1)
            if len(raw) > MAX_PRICING_RESPONSE_BYTES:
                return None
        return json.loads(raw.decode("utf-8"))
    except Exception:
        return None


def _extract_models_dev_rate(cost: Any) -> RateTuple | None:
    if not isinstance(cost, dict):
        return None
    in_m = _safe_float(cost.get("input"))
    out_m = _safe_float(cost.get("output"))
    if in_m is None or out_m is None or (in_m <= 0.0 and out_m <= 0.0):
        return None
    if in_m > 1000.0 or out_m > 2000.0:
        return None
    cr_raw = _safe_float(cost.get("cache_read"))
    read_m = cr_raw if cr_raw is not None else in_m
    cw_raw = _safe_float(cost.get("cache_write"))
    write_m = cw_raw if (cw_raw is not None and cw_raw > 0.0) else in_m

    tiered: tuple[int, float, float, float, float] | None = None
    tiers_raw = cost.get("tiers")
    best_thresh = 0
    best_tier_obj: dict[str, Any] | None = None
    if isinstance(tiers_raw, list):
        for item in tiers_raw:
            if not isinstance(item, dict):
                continue
            tier_meta = item.get("tier")
            if isinstance(tier_meta, dict) and tier_meta.get("type") == "context":
                sz = _safe_int(tier_meta.get("size"))
                if sz > 0 and (best_thresh == 0 or sz < best_thresh):
                    best_thresh = sz
                    best_tier_obj = item
    if best_tier_obj is None and isinstance(cost.get("context_over_200k"), dict):
        best_thresh = 200_000
        best_tier_obj = cost["context_over_200k"]
    if best_tier_obj is not None and best_thresh > 0:
        t_in = _safe_float(best_tier_obj.get("input"))
        t_out = _safe_float(best_tier_obj.get("output"))
        if t_in is not None and t_out is not None and (t_in > 0.0 or t_out > 0.0):
            t_cr = _safe_float(best_tier_obj.get("cache_read"))
            t_read = t_cr if t_cr is not None else t_in
            t_cw = _safe_float(best_tier_obj.get("cache_write"))
            t_write = t_cw if (t_cw is not None and t_cw > 0.0) else t_in
            tiered = (best_thresh, t_in, t_out, t_read, t_write)
    return (in_m, out_m, read_m, write_m, tiered)


def _parse_models_dev_rates(payload: Any) -> tuple[dict[str, RateTuple], dict[str, RateTuple]]:
    primary: dict[str, RateTuple] = {}
    secondary: dict[str, RateTuple] = {}
    if not isinstance(payload, dict):
        return primary, secondary

    def _collect_provider(
        models_obj: Any,
        dest: dict[str, RateTuple],
        check_modality: bool,
        allowed_prefixes: tuple[str, ...] | None = None,
    ) -> None:
        if not isinstance(models_obj, dict):
            return
        local_map: dict[str, RateTuple] = {}
        for raw_mid, m_info in models_obj.items():
            if not isinstance(raw_mid, str) or not isinstance(m_info, dict):
                continue
            if check_modality:
                mods = m_info.get("modalities")
                if isinstance(mods, dict):
                    out_mods = mods.get("output")
                    if isinstance(out_mods, list) and out_mods and "text" not in out_mods:
                        continue
            rate = _extract_models_dev_rate(m_info.get("cost"))
            if rate is None:
                continue
            norm = _normalize_model_id(raw_mid)
            if not norm or norm == "unknown":
                continue
            if allowed_prefixes is not None and not norm.startswith(allowed_prefixes):
                continue
            if norm not in local_map or raw_mid.strip().lower() == norm:
                local_map[norm] = rate
        for norm, rate in local_map.items():
            prev = dest.get(norm)
            if prev is None:
                dest[norm] = rate
            elif abs(rate[0] - prev[0]) < 1e-6 and abs(rate[1] - prev[1]) < 1e-6:
                read_m = rate[2] if (abs(prev[2] - prev[0]) < 1e-6 and rate[2] < rate[0] - 1e-6) else prev[2]
                tiered = rate[4] if (prev[4] is None and rate[4] is not None) else prev[4]
                dest[norm] = (prev[0], prev[1], read_m, prev[3], tiered)

    trusted_set = set(TRUSTED_MODELS_DEV_PROVIDERS)
    for prov in TRUSTED_MODELS_DEV_PROVIDERS:
        p_info = payload.get(prov)
        if isinstance(p_info, dict):
            _collect_provider(
                p_info.get("models"),
                primary,
                check_modality=False,
                allowed_prefixes=TRUSTED_MODELS_DEV_PROVIDER_PREFIXES.get(prov),
            )

    seen_sec: set[str] = set()
    for prov in PREFERRED_MODELS_DEV_SECONDARY:
        p_info = payload.get(prov)
        if isinstance(p_info, dict):
            seen_sec.add(prov)
            _collect_provider(p_info.get("models"), secondary, check_modality=True)

    for prov in TRUSTED_MODELS_DEV_PROVIDERS:
        p_info = payload.get(prov)
        if isinstance(p_info, dict):
            _collect_provider(p_info.get("models"), secondary, check_modality=True)

    for prov, p_info in payload.items():
        if not isinstance(prov, str) or prov in trusted_set or prov in seen_sec or not isinstance(p_info, dict):
            continue
        low_prov = prov.lower()
        if "plan" in low_prov or "free" in low_prov:
            continue
        _collect_provider(p_info.get("models"), secondary, check_modality=True)

    return primary, secondary


_LITELLM_REGIONAL_PREFIX_RE = re.compile(
    r"^(?:(?:us|eu|ap|au|ca|jp|us-gov)\.|azure/(?:us|eu|ap|au|ca|jp)/|bedrock_mantle/)",
    re.IGNORECASE,
)


_LITELLM_BEDROCK_PREFIX_RE = re.compile(
    r"^(?:global\.)?(?:anthropic|amazon|meta|mistral|cohere|deepseek|xai)\.",
    re.IGNORECASE,
)


_LITELLM_CANONICAL_PREFIXES = (
    "anthropic/",
    "openai/",
    "gemini/",
    "deepseek/",
    "moonshot/",
    "xai/",
    "zai/",
    "dashscope/",
    "qwen/",
    "minimax/",
    "mistral/",
    "cohere/",
)


_LITELLM_PREFERRED_SECONDARY_PREFIXES = (
    "openrouter/",
    "vercel_ai_gateway/",
    "azure/",
    "azure_ai/",
    "vertex_ai/",
)


_LITELLM_SKIP_MODES = {
    "embedding",
    "image_generation",
    "audio_transcription",
    "audio_speech",
    "moderation",
    "rerank",
    "video_generation",
}


def _parse_litellm_rates(payload: Any) -> tuple[dict[str, RateTuple], dict[str, RateTuple]]:
    pri_ranked: dict[str, tuple[tuple[int, int, int], RateTuple]] = {}
    sec_ranked: dict[str, tuple[tuple[int, int, int], RateTuple]] = {}
    if not isinstance(payload, dict):
        return {}, {}
    for raw_key, info in payload.items():
        if not isinstance(raw_key, str) or raw_key == "sample_spec" or not isinstance(info, dict):
            continue
        mode = str(info.get("mode") or "").strip().lower()
        if mode in _LITELLM_SKIP_MODES:
            continue
        in_tok = _safe_float(info.get("input_cost_per_token"))
        out_tok = _safe_float(info.get("output_cost_per_token"))
        if in_tok is None or out_tok is None:
            continue
        in_m = round(in_tok * 1_000_000.0, 6)
        out_m = round(out_tok * 1_000_000.0, 6)
        if (in_m <= 0.0 and out_m <= 0.0) or in_m > 1000.0 or out_m > 2000.0:
            continue
        cr_tok = _safe_float(info.get("cache_read_input_token_cost"))
        read_m = round(cr_tok * 1_000_000.0, 6) if cr_tok is not None else in_m
        cw_tok = _safe_float(info.get("cache_creation_input_token_cost"))
        write_m = round(cw_tok * 1_000_000.0, 6) if (cw_tok is not None and cw_tok > 0.0) else in_m

        tiered: tuple[int, float, float, float, float] | None = None
        t_in_tok = _safe_float(info.get("input_cost_per_token_above_200k_tokens"))
        t_out_tok = _safe_float(info.get("output_cost_per_token_above_200k_tokens"))
        if t_in_tok is not None and t_out_tok is not None and (t_in_tok > 0.0 or t_out_tok > 0.0):
            t_in = round(t_in_tok * 1_000_000.0, 6)
            t_out = round(t_out_tok * 1_000_000.0, 6)
            t_cr_tok = _safe_float(info.get("cache_read_input_token_cost_above_200k_tokens"))
            t_read = round(t_cr_tok * 1_000_000.0, 6) if t_cr_tok is not None else t_in
            t_cw_tok = _safe_float(info.get("cache_creation_input_token_cost_above_200k_tokens"))
            t_write = round(t_cw_tok * 1_000_000.0, 6) if (t_cw_tok is not None and t_cw_tok > 0.0) else t_in
            tiered = (200_000, t_in, t_out, t_read, t_write)

        low_raw = raw_key.strip().lower()
        if _LITELLM_REGIONAL_PREFIX_RE.match(low_raw):
            continue
        stripped_key = _LITELLM_BEDROCK_PREFIX_RE.sub("", raw_key.strip())
        norm = _normalize_model_id(stripped_key)
        if not norm or norm == "unknown":
            continue
        rate: RateTuple = (in_m, out_m, read_m, write_m, tiered)
        has_cr = 0 if (cr_tok is not None and read_m < in_m) else 1
        has_tier = 0 if tiered is not None else 1
        if low_raw == norm:
            rank = (0, has_cr, has_tier)
            dest = pri_ranked
        elif low_raw.startswith(_LITELLM_CANONICAL_PREFIXES):
            rank = (1, has_cr, has_tier)
            dest = pri_ranked
        elif "/" not in low_raw and stripped_key.lower() == norm:
            rank = (2, has_cr, has_tier)
            dest = pri_ranked
        elif low_raw.startswith("vertex_ai/") and norm.startswith(("gemini-", "gemma-")):
            rank = (2, has_cr, has_tier)
            dest = pri_ranked
        else:
            sec_idx = len(_LITELLM_PREFERRED_SECONDARY_PREFIXES)
            for idx, pref in enumerate(_LITELLM_PREFERRED_SECONDARY_PREFIXES):
                if low_raw.startswith(pref):
                    sec_idx = idx
                    break
            rank = (sec_idx, has_cr, has_tier)
            dest = sec_ranked
        prev = dest.get(norm)
        if prev is None or rank < prev[0]:
            dest[norm] = (rank, rate)
    return {k: v[1] for k, v in pri_ranked.items()}, {k: v[1] for k, v in sec_ranked.items()}


def _merge_rate_maps(
    base_map: dict[str, RateTuple],
    override_map: dict[str, RateTuple],
    inherit_tiered: bool = True,
    inherit_cache_read: bool = True,
) -> dict[str, RateTuple]:
    merged = dict(base_map)
    for key, rate in override_map.items():
        prev = merged.get(key)
        if prev is not None and abs(rate[0] - prev[0]) < 1e-6 and abs(rate[1] - prev[1]) < 1e-6:
            read_m = (
                prev[2]
                if (inherit_cache_read and abs(rate[2] - rate[0]) < 1e-6 and prev[2] < prev[0] - 1e-6)
                else rate[2]
            )
            tiered = prev[4] if (inherit_tiered and rate[4] is None and prev[4] is not None) else rate[4]
            merged[key] = (rate[0], rate[1], read_m, rate[3], tiered)
        else:
            merged[key] = rate
    return merged


def _build_runtime_catalog(
    online_rates: dict[str, RateTuple],
    mode: str,
    updated_at: str,
    active_sources: list[str],
) -> dict[str, Any]:
    merged = _merge_rate_maps(MODEL_RATES_PER_M, online_rates)
    sorted_keys = sorted(merged.keys(), key=len, reverse=True)
    sorted_aliases = sorted(MODEL_PRICING_ALIASES.keys(), key=len, reverse=True)
    digest_payload = json.dumps(
        [[k, _serialize_rate_tuple(merged[k])] for k in sorted(merged.keys())],
        separators=(",", ":"),
    ).encode("utf-8")
    return {
        "mode": mode,
        "updatedAt": updated_at,
        "activeSources": list(active_sources),
        "modelCount": len(merged),
        "rates": merged,
        "sortedKeys": sorted_keys,
        "sortedAliases": sorted_aliases,
        "digest": _fnv1a64(digest_payload),
        "memo": {},
    }


def _load_cached_pricing_payload(path: Path) -> dict[str, Any] | None:
    try:
        if not path.is_file():
            return None
        obj = json.loads(path.read_text("utf-8"))
        if not isinstance(obj, dict) or obj.get("version") != PRICING_CACHE_VERSION:
            return None
        raw_rates = obj.get("rates")
        if not isinstance(raw_rates, dict) or not raw_rates:
            return None
        parsed_rates: dict[str, RateTuple] = {}
        for k, v in raw_rates.items():
            if isinstance(k, str) and k:
                rt = _coerce_rate_tuple(v)
                if rt is not None:
                    parsed_rates[k] = rt
        if not parsed_rates:
            return None
        return {
            "fetchedAtEpoch": _safe_int(obj.get("fetchedAtEpoch")),
            "updatedAt": str(obj.get("updatedAt") or ""),
            "activeSources": [str(s) for s in (obj.get("activeSources") or []) if isinstance(s, str)],
            "rates": parsed_rates,
        }
    except Exception:
        return None


def _get_pricing_catalog(force_reload_disk: bool = False) -> dict[str, Any]:
    path = _pricing_cache_path()
    path_str = str(path)
    now_mono = time.monotonic()
    with _PRICING_LOCK:
        cached_cat = _PRICING_RUNTIME_STATE.get("catalog")
        if (
            not force_reload_disk
            and cached_cat is not None
            and _PRICING_RUNTIME_STATE.get("cache_path") == path_str
            and (now_mono - float(_PRICING_RUNTIME_STATE.get("checked_mono") or 0.0)) < 2.0
        ):
            return cached_cat
        try:
            st_mtime = path.stat().st_mtime_ns
        except Exception:
            st_mtime = -1
        if (
            not force_reload_disk
            and cached_cat is not None
            and _PRICING_RUNTIME_STATE.get("cache_path") == path_str
            and _PRICING_RUNTIME_STATE.get("mtime_ns") == st_mtime
        ):
            _PRICING_RUNTIME_STATE["checked_mono"] = now_mono
            return cached_cat

    disk = _load_cached_pricing_payload(path) if st_mtime >= 0 else None
    if disk is not None:
        cat = _build_runtime_catalog(
            online_rates=disk["rates"],
            mode="cached",
            updated_at=disk["updatedAt"],
            active_sources=disk["activeSources"],
        )
    else:
        cat = _build_runtime_catalog(
            online_rates={},
            mode="builtin",
            updated_at="",
            active_sources=[],
        )
    with _PRICING_LOCK:
        _PRICING_RUNTIME_STATE["cache_path"] = path_str
        _PRICING_RUNTIME_STATE["mtime_ns"] = st_mtime
        _PRICING_RUNTIME_STATE["checked_mono"] = now_mono
        _PRICING_RUNTIME_STATE["catalog"] = cat
    return cat


def _fetch_litellm_json() -> Any | None:
    for url in LITELLM_PRICES_URLS:
        data = _fetch_remote_json(url)
        if isinstance(data, dict) and data:
            return data
    return None


def _sync_pricing_catalog(force: bool = False) -> dict[str, Any]:
    with _file_lock(common._cache_dir() / ".pricing-sync.lock"):
        return _sync_pricing_catalog_locked(force=force)


def _sync_pricing_catalog_locked(force: bool = False) -> dict[str, Any]:
    path = _pricing_cache_path()
    backoff_path = _pricing_backoff_path()
    now_sec = int(time.time())
    disk = _load_cached_pricing_payload(path)
    if (
        not force
        and disk is not None
        and disk["fetchedAtEpoch"] > 0
        and (now_sec - disk["fetchedAtEpoch"]) < PRICING_CACHE_TTL_SECONDS
    ):
        return _get_pricing_catalog()
    if not force and backoff_path.is_file():
        try:
            backoff_raw = json.loads(backoff_path.read_text("utf-8"))
            failed_at = _safe_int(backoff_raw.get("failedAtEpoch")) if isinstance(backoff_raw, dict) else 0
            if failed_at > 0 and 0 <= (now_sec - failed_at) < PRICING_OFFLINE_BACKOFF_SECONDS:
                return _get_pricing_catalog()
        except Exception:
            pass

    task_res = _run_daemon_tasks(
        {
            "md": lambda: _fetch_remote_json(MODELS_DEV_API_URL),
            "ll": _fetch_litellm_json,
        },
        timeout=8.0,
    )
    md_raw = task_res["md"][1] if "md" in task_res and task_res["md"][0] else None
    ll_raw = task_res["ll"][1] if "ll" in task_res and task_res["ll"][0] else None

    md_primary, md_secondary = _parse_models_dev_rates(md_raw) if md_raw is not None else ({}, {})
    ll_primary, ll_secondary = _parse_litellm_rates(ll_raw) if ll_raw is not None else ({}, {})

    active_sources: list[str] = []
    if md_primary or md_secondary:
        active_sources.append("models.dev")
    if ll_primary or ll_secondary:
        active_sources.append("litellm")

    merged_online = _merge_rate_maps(ll_secondary, md_secondary)
    merged_online = _merge_rate_maps(merged_online, ll_primary)
    merged_online = _merge_rate_maps(merged_online, md_primary, inherit_tiered=False)

    official_primary = _merge_rate_maps(ll_primary, md_primary, inherit_tiered=False)
    for key, rate in official_primary.items():
        if key.endswith("-preview"):
            base_key = key[:-8]
            if base_key and base_key not in official_primary:
                existing = merged_online.get(base_key)
                if existing is not None:
                    merged_online[base_key] = _merge_rate_maps(
                        {base_key: existing},
                        {base_key: rate},
                        inherit_tiered=False,
                    )[base_key]
                else:
                    merged_online[base_key] = rate

    if merged_online:
        updated_iso = dt.datetime.now(dt.timezone.utc).isoformat()
        payload = {
            "version": PRICING_CACHE_VERSION,
            "fetchedAtEpoch": now_sec,
            "updatedAt": updated_iso,
            "activeSources": active_sources,
            "rates": {k: _serialize_rate_tuple(v) for k, v in sorted(merged_online.items())},
        }
        try:
            _atomic_write_text(path, json.dumps(payload, separators=(",", ":")))
        except Exception:
            pass
        try:
            backoff_path.unlink(missing_ok=True)
        except Exception:
            pass
        cat = _build_runtime_catalog(
            online_rates=merged_online,
            mode="online",
            updated_at=updated_iso,
            active_sources=active_sources,
        )
        try:
            st_mtime = path.stat().st_mtime_ns
        except Exception:
            st_mtime = -1
        with _PRICING_LOCK:
            _PRICING_RUNTIME_STATE["cache_path"] = str(path)
            _PRICING_RUNTIME_STATE["mtime_ns"] = st_mtime
            _PRICING_RUNTIME_STATE["checked_mono"] = time.monotonic()
            _PRICING_RUNTIME_STATE["catalog"] = cat
        return cat

    try:
        _atomic_write_text(backoff_path, json.dumps({"failedAtEpoch": now_sec}, separators=(",", ":")))
    except Exception:
        pass
    return _get_pricing_catalog(force_reload_disk=True)


def _pricing_source_metadata(catalog: dict[str, Any]) -> dict[str, Any]:
    active_set = set(catalog.get("activeSources") or [])
    sources_out = []
    for item in PRICING_SOURCE_CATALOG:
        sources_out.append({
            "id": item["id"],
            "name": item["name"],
            "repo": item["repo"],
            "url": item["url"],
            "siteUrl": item["siteUrl"],
            "active": item["id"] in active_set,
        })
    return {
        "mode": str(catalog.get("mode") or "builtin"),
        "updatedAt": str(catalog.get("updatedAt") or ""),
        "modelCount": _safe_int(catalog.get("modelCount")),
        "sources": sources_out,
    }


def _scale_rate_tuple(rate: RateTuple, factor: float) -> RateTuple:
    in_m, out_m, read_m, write_m, tiered = rate
    scaled_tier = (
        (
            tiered[0],
            round(tiered[1] * factor, 6),
            round(tiered[2] * factor, 6),
            round(tiered[3] * factor, 6),
            round(tiered[4] * factor, 6),
        )
        if tiered is not None
        else None
    )
    return (
        round(in_m * factor, 6),
        round(out_m * factor, 6),
        round(read_m * factor, 6),
        round(write_m * factor, 6),
        scaled_tier,
    )


def _resolve_alias_rate(alias_key: str, rates: dict[str, RateTuple]) -> RateTuple | None:
    target = MODEL_PRICING_ALIASES.get(alias_key)
    if not target:
        return None
    if target.endswith(":fast"):
        base = rates.get(target[:-5])
        return _scale_rate_tuple(base, 2.0) if base is not None else None
    return rates.get(target)


def _lookup_model_rate_in_catalog(model_id: str, catalog: dict[str, Any]) -> RateTuple | None:
    m = _normalize_model_id(model_id)
    if m.endswith(":fast"):
        m = m[:-5]
    if not m or m in ("unknown", "<synthetic>", "synthetic", "gemini-default", "antigravity-unknown"):
        return None
    memo: dict[str, RateTuple | None] = catalog["memo"]
    if m in memo:
        return memo[m]
    rates: dict[str, RateTuple] = catalog["rates"]

    def _resolve() -> RateTuple | None:
        alias_rate = _resolve_alias_rate(m, rates)
        if alias_rate is not None:
            return alias_rate
        if m in rates:
            return rates[m]
        cleaned = m
        for suffix in (
            "-thinking",
            "-extra-low",
            "-xhigh",
            "-medium",
            "-high",
            "-low",
            "-max",
            "-preview",
            "-latest",
            "-trial",
            "-exp",
            "-canary",
            "-tiered",
        ):
            if cleaned.endswith(suffix):
                cleaned = cleaned[: -len(suffix)]
                alias_rate = _resolve_alias_rate(cleaned, rates)
                if alias_rate is not None:
                    return alias_rate
                if cleaned in rates:
                    return rates[cleaned]
                if f"{cleaned}-preview" in rates:
                    return rates[f"{cleaned}-preview"]
        alias_rate = _resolve_alias_rate(cleaned, rates)
        if alias_rate is not None:
            return alias_rate
        if cleaned in rates:
            return rates[cleaned]
        if f"{cleaned}-preview" in rates:
            return rates[f"{cleaned}-preview"]
        alt_hyphen = cleaned.replace(".", "-")
        if alt_hyphen in rates:
            return rates[alt_hyphen]
        if f"{alt_hyphen}-preview" in rates:
            return rates[f"{alt_hyphen}-preview"]
        for key in catalog["sortedKeys"]:
            if cleaned == key or cleaned.startswith(key + "-") or cleaned.startswith(key + "."):
                return rates[key]
            if alt_hyphen == key or alt_hyphen.startswith(key + "-"):
                return rates[key]
        sorted_aliases = catalog.get("sortedAliases")
        if sorted_aliases is None:
            sorted_aliases = sorted(MODEL_PRICING_ALIASES.keys(), key=len, reverse=True)
        for alias in sorted_aliases:
            if (
                cleaned == alias
                or cleaned.startswith(alias + "-")
                or cleaned.startswith(alias + ".")
                or alt_hyphen == alias
                or alt_hyphen.startswith(alias + "-")
            ):
                alias_rate = _resolve_alias_rate(alias, rates)
                if alias_rate is not None:
                    return alias_rate
        return None

    ans = _resolve()
    if len(memo) < 4096:
        memo[m] = ans
    return ans


def _lookup_model_rate(model_id: str) -> RateTuple | None:
    if not isinstance(model_id, str):
        return None
    return _lookup_model_rate_in_catalog(model_id, _get_pricing_catalog())


def _price_record(
    rec: dict[str, Any],
    catalog: dict[str, Any] | None = None,
    event_count: int | None = 1,
) -> dict[str, Any]:
    uncached = _safe_int(rec.get("uncachedInputTokens"))
    cached = _safe_int(rec.get("cachedInputTokens"))
    cache_write = _safe_int(rec.get("cacheCreationTokens"))
    write_1h = min(cache_write, _safe_int(rec.get("cacheWrite1hTokens")))
    output = _safe_int(rec.get("outputTokens"))
    reasoning = _safe_int(rec.get("reasoningTokens"))
    total = uncached + cached + cache_write + output + reasoning

    model = str(rec.get("model") or "unknown")
    is_fast = str(rec.get("speed") or "") == "codex:fast" or model.lower().endswith(":fast")
    multiplier = 2.0 if is_fast else 1.0

    reported = _safe_float(rec.get("reportedCostUsd"))
    active_cat = catalog if catalog is not None else _get_pricing_catalog()
    rate = _lookup_model_rate_in_catalog(model, active_cat)
    is_explicit_free = model.lower().endswith("-free") or model.lower().endswith(":free")

    cat_in = 0.0
    cat_read = 0.0
    cat_write = 0.0
    cat_out = 0.0
    cache_savings = 0.0

    if rate is not None:
        in_m, out_m, read_m, write_m, tiered = rate
        prompt_tokens = uncached + cached + cache_write
        if tiered is not None and event_count is not None and (prompt_tokens / max(1, event_count)) > tiered[0]:
            _, in_m, out_m, read_m, write_m = tiered

        cat_in = (uncached * in_m / 1_000_000.0) * multiplier
        cat_read = (cached * read_m / 1_000_000.0) * multiplier
        write_1h_m = in_m * CACHE_WRITE_1H_INPUT_MULTIPLIER
        cat_write = (((cache_write - write_1h) * write_m + write_1h * write_1h_m) / 1_000_000.0) * multiplier
        cat_out = ((output + reasoning) * out_m / 1_000_000.0) * multiplier
        full_cached_as_input = (cached * in_m / 1_000_000.0) * multiplier
        cache_savings = max(0.0, full_cached_as_input - cat_read)

    rate_total = cat_in + cat_read + cat_write + cat_out

    if reported is not None and reported > 0:
        if rate_total > 0:
            scale = reported / rate_total
            cat_in *= scale
            cat_read *= scale
            cat_write *= scale
            cat_out *= scale
        else:
            cat_in = reported
        return {
            "totalTokens": total,
            "costUsd": reported,
            "costSource": "providerReported",
            "cacheSavingsUsd": cache_savings,
            "categoryCostUsd": {
                "input": cat_in,
                "cacheRead": cat_read,
                "cacheWrite": cat_write,
                "output": cat_out,
            },
        }

    if is_explicit_free and (reported is None or reported == 0.0):
        return {
            "totalTokens": total,
            "costUsd": 0.0,
            "costSource": "providerReported",
            "cacheSavingsUsd": 0.0,
            "categoryCostUsd": {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0},
        }

    if rate is not None:
        return {
            "totalTokens": total,
            "costUsd": rate_total,
            "costSource": "modelPriced",
            "cacheSavingsUsd": cache_savings,
            "categoryCostUsd": {
                "input": cat_in,
                "cacheRead": cat_read,
                "cacheWrite": cat_write,
                "output": cat_out,
            },
        }

    return {
        "totalTokens": total,
        "costUsd": 0.0,
        "costSource": "unpriced",
        "cacheSavingsUsd": 0.0,
        "categoryCostUsd": {"input": 0.0, "cacheRead": 0.0, "cacheWrite": 0.0, "output": 0.0},
    }


def _serialize_pricing_catalog(catalog: dict[str, Any]) -> dict[str, Any]:
    return {
        "mode": catalog["mode"],
        "updatedAt": catalog["updatedAt"],
        "digest": catalog["digest"],
        "aliases": dict(MODEL_PRICING_ALIASES),
        "rates": {
            key: _serialize_rate_tuple(rate)
            for key, rate in catalog["rates"].items()
        },
    }
