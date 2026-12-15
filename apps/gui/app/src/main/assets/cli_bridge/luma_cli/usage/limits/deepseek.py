from __future__ import annotations

import datetime as dt
import json
import os
import re
import urllib.request
from pathlib import Path
from typing import Any

from .. import common
from ..common import (
    _is_trusted_deepseek_origin,
    _read_response_bytes,
    _safe_float,
    _tr,
    _validate_http_url,
)
from .store import _limit_result

def _extract_deepseek_auth(home: Path) -> dict[str, str] | None:
    api_key = (os.environ.get("DEEPSEEK_API_KEY") or os.environ.get("DEEPSEEK_KEY") or "").strip()
    platform_token = ""
    platform_issuer = "https://platform.deepseek.com"
    dsh_home = Path(os.environ.get("DSH_HOME") or str(home / ".dsh")).expanduser()
    cred_path = dsh_home / ".credentials.yaml"
    if cred_path.is_file():
        try:
            text = cred_path.read_text("utf-8", errors="replace")
        except OSError:
            text = ""
        if text:
            if not api_key:
                m_key = re.search(r"(?:^|[{,\s])DEEPSEEK_API_KEY:\s*([^\s,}#]+)", text, re.M)
                if m_key:
                    api_key = m_key.group(1).strip("'\"")
            lines = text.splitlines()
            start = next(
                (
                    (idx, len(line) - len(line.lstrip()))
                    for idx, line in enumerate(lines)
                    if re.match(r"^\s*deepseek-account-platform/[^:]+:\s*$", line)
                ),
                None,
            )
            if start is not None:
                start_idx, base_indent = start
                for line in lines[start_idx + 1 :]:
                    stripped = line.strip()
                    if stripped and (len(line) - len(line.lstrip())) <= base_indent:
                        break
                    m_tok = re.match(r"^\s+token:\s*([^\s,}#]+)", line)
                    if m_tok:
                        platform_token = m_tok.group(1).strip("'\"")
                    m_iss = re.match(r"^\s+issuer:\s*([^\s,}#]+)", line)
                    if m_iss:
                        platform_issuer = m_iss.group(1).strip("'\"").rstrip("/")
    if not api_key and not platform_token:
        return None
    return {
        "apiKey": api_key,
        "platformToken": platform_token,
        "platformIssuer": platform_issuer or "https://platform.deepseek.com",
    }


def _deepseek_balance_result(
    items: list[dict[str, Any]],
    amount_key: str,
    plan_type: str,
    now_iso: str,
) -> dict[str, Any] | None:
    chosen = (
        next((x for x in items if (_safe_float(x.get(amount_key)) or 0.0) > 0), None)
        or next((x for x in items if str(x.get("currency") or "").upper() == "CNY"), None)
        or (items[0] if items else None)
    )
    if chosen is None:
        return None
    bal = _safe_float(chosen.get(amount_key)) or 0.0
    unit = str(chosen.get("currency") or "CNY").upper()
    return _limit_result(
        "DeepSeek Harness",
        now_iso,
        plan_type=plan_type,
        source="live",
        status="ok",
        credits={
            "label": _tr("账户余额", "Account balance"),
            "used": 0.0,
            "limit": None,
            "remaining": round(bal, 2),
            "unit": unit,
        },
    )


def _probe_deepseek_limits(home: Path) -> dict[str, Any]:
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    auth = _extract_deepseek_auth(home)
    if auth is None:
        return _limit_result(
            "DeepSeek Harness",
            now_iso,
            status="unconfigured",
            message=_tr("未检测到 DeepSeek 登录凭证", "DeepSeek credentials not detected"),
        )

    last_exc: Exception | None = None
    api_key = auth.get("apiKey") or ""
    if api_key:
        try:
            req = urllib.request.Request(
                "https://api.deepseek.com/user/balance",
                headers={
                    "Authorization": f"Bearer {api_key}",
                    "Accept": "application/json",
                    "User-Agent": "luma-cli/1.0",
                },
            )
            with common._urlopen_auth(req, timeout=4.0) as resp:
                payload = json.loads(_read_response_bytes(resp).decode("utf-8"))
            infos = [x for x in (payload.get("balance_infos") or []) if isinstance(x, dict)]
            res = _deepseek_balance_result(infos, "total_balance", "API Balance", now_iso)
            if res is not None:
                return res
        except Exception as exc:
            last_exc = exc

    platform_token = auth.get("platformToken") or ""
    raw_issuer = auth.get("platformIssuer") or "https://platform.deepseek.com"
    safe_issuer = _validate_http_url(raw_issuer) if _is_trusted_deepseek_origin(raw_issuer) else None
    if platform_token and safe_issuer is not None:
        platform_issuer = safe_issuer.rstrip("/")
        try:
            req = urllib.request.Request(
                f"{platform_issuer}/api/v0/users/get_user_summary",
                headers={
                    "x-dsh-auth-token": platform_token,
                    "Accept": "application/json",
                    "User-Agent": "luma-cli/1.0",
                },
            )
            with common._urlopen_auth(req, timeout=4.0) as resp:
                payload = json.loads(_read_response_bytes(resp).decode("utf-8"))
            biz = ((payload.get("data") or {}).get("biz_data")) if isinstance(payload.get("data"), dict) else None
            wallets = [w for w in ((biz or {}).get("normal_wallets") or []) if isinstance(w, dict)]
            res = _deepseek_balance_result(wallets, "balance", "DSH Account", now_iso)
            if res is not None:
                return res
        except Exception as exc:
            last_exc = exc

    err_name = type(last_exc).__name__ if last_exc is not None else "Unavailable"
    return _limit_result(
        "DeepSeek Harness",
        now_iso,
        plan_type="DeepSeek",
        message=_tr(f"读取 DeepSeek 余额失败：{err_name}", f"Failed to read DeepSeek balance: {err_name}"),
    )


def _has_deepseek_auth(home: Path) -> bool:
    return _extract_deepseek_auth(home) is not None
