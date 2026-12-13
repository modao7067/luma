from __future__ import annotations

import datetime as dt
import json
import os
import select
import shutil
import signal
import subprocess
import time
from pathlib import Path
from typing import Any

from ..common import (
    MAX_PROBE_RPC_BUFFER_BYTES,
    _parse_ts_ms,
    _register_probe_proc,
    _safe_float,
    _tr,
    _unregister_probe_proc,
)
from .store import _make_window

def _resolve_grok_binary(home: Path) -> str | None:
    for env_key in ("LUMA_GROK_BIN", "GROK_CLI_PATH"):
        override = (os.environ.get(env_key) or "").strip()
        if override:
            cand = Path(override).expanduser()
            if cand.is_file() and os.access(cand, os.X_OK):
                return str(cand)
            return None
    found = shutil.which("grok")
    if found:
        return found
    for candidate in (
        home / ".grok" / "bin" / "grok",
        home / ".local" / "bin" / "grok",
        home / ".npm-global" / "bin" / "grok",
        Path("/usr/local/bin/grok"),
        Path("/usr/bin/grok"),
    ):
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return None


def _grok_login_hint(home: Path) -> tuple[bool, str | None]:
    grok_home = Path(os.environ.get("GROK_HOME") or str(home / ".grok")).expanduser()
    auth_file = grok_home / "auth.json"
    if not auth_file.is_file():
        return (False, None)
    try:
        raw = json.loads(auth_file.read_text("utf-8"))
    except Exception:
        return (False, None)
    if not isinstance(raw, dict):
        return (False, None)

    cred: dict[str, Any] | None = None
    for k, v in raw.items():
        if isinstance(k, str) and k.startswith("https://auth.x.ai::") and isinstance(v, dict):
            cred = v
            break
    if cred is None and isinstance(raw.get("https://accounts.x.ai/sign-in"), dict):
        cred = raw["https://accounts.x.ai/sign-in"]
    if cred is None:
        for v in raw.values():
            if isinstance(v, dict) and (v.get("key") or v.get("access_token") or v.get("refresh_token")):
                cred = v
                break
    if cred is None:
        return (False, None)

    auth_mode = str(cred.get("auth_mode") or "").strip().lower()
    if auth_mode in ("api_key", "apikey"):
        return (False, None)
    token = str(cred.get("key") or cred.get("access_token") or "").strip()
    has_refresh = bool(str(cred.get("refresh_token") or "").strip())
    is_oauth_mode = auth_mode in ("oidc", "oauth")
    if not token:
        if not has_refresh and not is_oauth_mode:
            return (False, None)
    elif token.startswith("xai-") and not has_refresh and not is_oauth_mode:
        return (False, None)

    email = str(cred.get("email") or "").strip() or None
    return (True, email)


def _parse_grok_rpc_billing(body: Any) -> tuple[list[dict[str, Any]], dict[str, Any] | None, str]:
    if not isinstance(body, dict):
        return ([], None, "")
    windows: list[dict[str, Any]] = []
    credits: dict[str, Any] | None = None
    cfg = body.get("config") if isinstance(body.get("config"), dict) else {}
    period = cfg.get("currentPeriod") if isinstance(cfg.get("currentPeriod"), dict) else {}
    raw_type = str(period.get("type") or "").upper()
    if raw_type.endswith("WEEKLY"):
        period_kind = "weekly"
    elif raw_type.endswith("MONTHLY"):
        period_kind = "monthly"
    else:
        period_kind = "other"

    start_iso = period.get("start") if isinstance(period.get("start"), str) else cfg.get("billingPeriodStart")
    end_iso = period.get("end") if isinstance(period.get("end"), str) else cfg.get("billingPeriodEnd")
    if not isinstance(end_iso, str) or not end_iso.strip():
        end_iso = None
    else:
        end_iso = end_iso.strip()

    used_pct = _safe_float(cfg.get("creditUsagePercent"))
    if used_pct is None and period_kind in ("weekly", "monthly") and start_iso and end_iso:
        used_pct = 0.0
    if used_pct is not None:
        if period_kind == "weekly":
            dur_ms: int | None = 7 * 86_400_000
            lbl = _tr("每周", "Weekly")
        elif period_kind == "monthly":
            dur_ms = 30 * 86_400_000
            lbl = _tr("每月", "Monthly")
        else:
            s_ms = _parse_ts_ms(start_iso)
            e_ms = _parse_ts_ms(end_iso)
            dur_ms = (e_ms - s_ms) if (s_ms is not None and e_ms is not None and e_ms > s_ms) else None
            lbl = _tr("当前", "Current")
        windows.append(_make_window("subscription", lbl, used_pct, end_iso, dur_ms))

    raw_rem = body.get("effectiveRemaining")
    if raw_rem is None:
        raw_rem = body.get("remainingCredits")
    raw_tot = body.get("totalCredits")
    if raw_tot is None:
        raw_tot = body.get("monthlyCredits")
    rem_cents = _safe_float(raw_rem)
    tot_cents = _safe_float(raw_tot)
    if rem_cents is not None:
        rem_usd = rem_cents / 100.0
        tot_usd = (tot_cents / 100.0) if (tot_cents and tot_cents > 0) else None
        used_usd = max(0.0, tot_usd - rem_usd) if tot_usd is not None else 0.0
        credits = {
            "label": _tr("可用额度", "Available credits"),
            "used": round(used_usd, 2),
            "limit": round(tot_usd, 2) if tot_usd else None,
            "remaining": round(rem_usd, 2),
            "unit": "USD",
        }
        if not windows and tot_usd and tot_usd > 0:
            windows.append(_make_window("credits", _tr("每月", "Monthly"), (used_usd / tot_usd) * 100.0, end_iso, 30 * 86_400_000))
    else:
        prepaid = cfg.get("prepaidBalance")
        prepaid_cents = _safe_float(prepaid.get("val")) if isinstance(prepaid, dict) else None
        if prepaid_cents is not None and (prepaid_cents > 0 or not windows):
            credits = {
                "label": _tr("可用额度", "Available credits"),
                "used": 0.0,
                "limit": None,
                "remaining": round(prepaid_cents / 100.0, 2),
                "unit": "USD",
            }

    raw_tier = body.get("subscription_tier") or body.get("subscriptionTier") or body.get("plan")
    tier = str(raw_tier).strip() if isinstance(raw_tier, str) and raw_tier.strip() else ""
    return (windows, credits, tier)


def _probe_grok_limits(home: Path, timeout_sec: float = 10.0) -> dict[str, Any]:
    now_iso = dt.datetime.now(dt.timezone.utc).isoformat()
    grok_bin = _resolve_grok_binary(home)
    has_login, email = _grok_login_hint(home)
    if not grok_bin or not has_login:
        return {
            "cli": "Grok Build",
            "planType": None,
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "unconfigured",
            "message": _tr("未检测到 Grok Build 登录环境", "Grok Build sign-in environment not detected"),
            "windows": [],
            "credits": None,
        }

    env = dict(os.environ)
    env["HOME"] = str(home)
    if not (env.get("GROK_HOME") or "").strip():
        env["GROK_HOME"] = str(home / ".grok")

    proc: subprocess.Popen[bytes] | None = None
    deadline = time.monotonic() + max(0.5, float(timeout_sec))
    buf = bytearray()

    def _read_rpc_response(target_id: int) -> dict[str, Any]:
        assert proc is not None and proc.stdout is not None
        fd = proc.stdout.fileno()
        while True:
            while b"\n" in buf:
                nl = buf.index(b"\n")
                raw_line = bytes(buf[:nl])
                del buf[: nl + 1]
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line:
                    continue
                try:
                    msg = json.loads(line)
                except Exception:
                    continue
                if isinstance(msg, dict) and msg.get("id") == target_id:
                    return msg
            if len(buf) > MAX_PROBE_RPC_BUFFER_BYTES:
                raise ValueError("Grok RPC response too large")
            rem = deadline - time.monotonic()
            if rem <= 0:
                raise TimeoutError("Grok RPC timed out")
            ready, _, _ = select.select([fd], [], [], min(0.25, rem))
            if not ready:
                if proc.poll() is not None:
                    raise EOFError("Grok RPC exited")
                continue
            chunk = os.read(fd, 65536)
            if not chunk:
                raise EOFError("Grok RPC closed stdout")
            buf.extend(chunk)

    try:
        proc = subprocess.Popen(
            [grok_bin, "--no-auto-update", "agent", "--no-leader", "stdio"],
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            cwd=str(home),
            env=env,
            start_new_session=True,
        )
        _register_probe_proc(proc)
        assert proc.stdin is not None
        init_req = {
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
                "protocolVersion": 1,
                "clientCapabilities": {
                    "fs": {"readTextFile": False, "writeTextFile": False},
                    "terminal": False,
                },
            },
        }
        proc.stdin.write((json.dumps(init_req) + "\n").encode("utf-8"))
        proc.stdin.flush()
        init_resp = _read_rpc_response(1)
        if isinstance(init_resp.get("error"), dict):
            raise RuntimeError(str(init_resp["error"].get("message") or "initialize failed"))

        billing_req = {
            "jsonrpc": "2.0",
            "id": 2,
            "method": "_x.ai/billing",
            "params": {},
        }
        proc.stdin.write((json.dumps(billing_req) + "\n").encode("utf-8"))
        proc.stdin.flush()
        billing_resp = _read_rpc_response(2)
        if isinstance(billing_resp.get("error"), dict):
            err_msg = str(billing_resp["error"].get("message") or "billing failed")
            low = err_msg.lower()
            if any(k in low for k in ("auth", "login", "sign in", "unauthenticated", "expired", "token")):
                return {
                    "cli": "Grok Build",
                    "planType": email or "xAI",
                    "updatedAt": now_iso,
                    "source": "unavailable",
                    "status": "error",
                    "message": _tr("Grok 登录已失效，请在 Grok Build 中重新登录", "Grok sign-in expired; sign in again in Grok Build"),
                    "windows": [],
                    "credits": None,
                }
            raise RuntimeError(err_msg)

        result = billing_resp.get("result")
        windows, credits, tier = _parse_grok_rpc_billing(result)
        if not windows and credits is None:
            return {
                "cli": "Grok Build",
                "planType": tier or email or "xAI",
                "updatedAt": now_iso,
                "source": "unavailable",
                "status": "error",
                "message": _tr("Grok 账单未返回额度信息", "Grok billing returned no quota data"),
                "windows": [],
                "credits": None,
            }
        return {
            "cli": "Grok Build",
            "planType": tier or email or "xAI",
            "updatedAt": now_iso,
            "source": "live",
            "status": "ok",
            "message": None,
            "windows": windows,
            "credits": credits,
        }
    except TimeoutError:
        return {
            "cli": "Grok Build",
            "planType": email or "xAI",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr("Grok 限额查询超时，请稍后刷新重试", "Grok usage query timed out; refresh to retry"),
            "windows": [],
            "credits": None,
        }
    except Exception as exc:
        return {
            "cli": "Grok Build",
            "planType": email or "xAI",
            "updatedAt": now_iso,
            "source": "unavailable",
            "status": "error",
            "message": _tr(f"读取 Grok 限额失败：{type(exc).__name__}", f"Failed to read Grok limits: {type(exc).__name__}"),
            "windows": [],
            "credits": None,
        }
    finally:
        if proc is not None:
            _unregister_probe_proc(proc)
            for stream in (proc.stdin, proc.stdout, proc.stderr):
                if stream is not None:
                    try:
                        stream.close()
                    except Exception:
                        pass
            try:
                os.killpg(proc.pid, signal.SIGTERM)
            except Exception:
                try:
                    proc.terminate()
                except Exception:
                    pass
            try:
                proc.wait(timeout=1.0)
            except Exception:
                try:
                    os.killpg(proc.pid, signal.SIGKILL)
                except Exception:
                    try:
                        proc.kill()
                    except Exception:
                        pass
                try:
                    proc.wait(timeout=1.0)
                except Exception:
                    pass


def _has_grok_oauth(home: Path) -> bool:
    return bool(_resolve_grok_binary(home) and _grok_login_hint(home)[0])
