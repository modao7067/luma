from __future__ import annotations

import contextlib
import datetime as dt
import math
import os
import re
import shutil
import signal
import sqlite3
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any

try:
    import fcntl
except ImportError:
    fcntl = None


def _is_zh() -> bool:
    return os.environ.get("LUMA_LANG", "zh").strip().lower().startswith("zh")


def _lang_code() -> str:
    return "zh" if _is_zh() else "en"


def _tr(zh: str, en: str) -> str:
    return zh if _is_zh() else en


HEAD_FINGERPRINT_BYTES = 4096


TAIL_FINGERPRINT_BYTES = 256


MAX_HTTP_RESPONSE_BYTES = 1_048_576


MAX_SQLITE_SNAPSHOT_BYTES = 67_108_864


MAX_PROBE_RPC_BUFFER_BYTES = 2_097_152


LOOPBACK_HOSTS = frozenset({"127.0.0.1", "localhost", "::1"})


def _cache_dir() -> Path:
    base = Path(os.environ.get("XDG_CACHE_HOME") or (Path.home() / ".cache")) / "luma-gui"
    try:
        base.mkdir(parents=True, exist_ok=True)
    except Exception:
        pass
    return base


def _fnv1a64(data: bytes) -> str:
    h = 0xCBF29CE484222325
    for b in data:
        h ^= b
        h = (h * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return f"{h:016x}"


def _safe_int(val: Any) -> int:
    if isinstance(val, bool):
        return 0
    if isinstance(val, (int, float)) and math.isfinite(val):
        return max(0, int(val))
    if isinstance(val, str):
        try:
            f = float(val)
            if math.isfinite(f):
                return max(0, int(f))
        except Exception:
            pass
    return 0


def _safe_float(val: Any) -> float | None:
    if isinstance(val, bool):
        return None
    if isinstance(val, (int, float)) and math.isfinite(val) and val >= 0:
        return float(val)
    if isinstance(val, str):
        try:
            f = float(val)
            if math.isfinite(f) and f >= 0:
                return f
        except Exception:
            pass
    return None


def _total_tokens(rec: dict[str, Any]) -> int:
    return (
        _safe_int(rec.get("uncachedInputTokens"))
        + _safe_int(rec.get("cachedInputTokens"))
        + _safe_int(rec.get("cacheCreationTokens"))
        + _safe_int(rec.get("outputTokens"))
        + _safe_int(rec.get("reasoningTokens"))
    )


def _parse_ts_ms(val: Any) -> int | None:
    if isinstance(val, (int, float)) and not isinstance(val, bool) and math.isfinite(val):
        if val <= 0:
            return None
        if val < 10_000_000_000:
            return int(val * 1000)
        n = int(val)
        if n > 10_000_000_000_000:
            return n // 1000
        return n
    if isinstance(val, str):
        s = val.strip()
        if not s:
            return None
        if s.isdigit():
            return _parse_ts_ms(int(s))
        if re.fullmatch(r"\d+\.\d+", s):
            try:
                return _parse_ts_ms(float(s))
            except Exception:
                return None
        try:
            if s.endswith("Z"):
                s = s[:-1] + "+00:00"
            s = re.sub(r"\.(\d{6})\d+", r".\1", s)
            parsed = dt.datetime.fromisoformat(s)
            if parsed.tzinfo is None:
                parsed = parsed.replace(tzinfo=dt.timezone.utc)
            return int(parsed.timestamp() * 1000)
        except Exception:
            return None
    return None


def _normalize_model_id(raw: Any) -> str:
    if not isinstance(raw, str):
        return "unknown"
    m = raw.strip()
    if not m:
        return "unknown"
    if "/" in m:
        m = m.split("/")[-1].strip()
    if ":" in m and not m.lower().endswith((":fast", ":free")):
        m = m.split(":")[-1].strip()
    m = m.strip()
    if not m:
        return "unknown"
    low = m.lower()
    if low.startswith("claude-"):
        low = re.sub(r"^claude-([4-9](?:\.\d+)?)-(sonnet|opus|haiku)(.*)$", r"claude-\2-\1\3", low)
        low = re.sub(r"^(claude-(?:sonnet|opus|haiku)-\d+)\.(\d+)(.*)$", r"\1-\2\3", low)
        return low
    return low


def _is_variant_endpoint(model_id: str) -> bool:
    m = model_id.lower().strip()
    if not m or m in ("unknown", "antigravity-unknown", "gemini-default"):
        return False
    if any(tag in m for tag in ("-trial", "-exp", "-canary", "-nightly", "-alpha", "-beta", "-internal")):
        return True
    if re.search(r"-(?:[a-z]|[0-9][a-z])$", m) and not m.endswith(("-v1", "-v2", "-v3", "-v4")):
        return True
    return False


def _validate_http_url(url: Any) -> str | None:
    if not isinstance(url, str):
        return None
    cleaned = url.strip()
    if not cleaned or any(ord(ch) < 32 or ord(ch) == 127 or ch.isspace() for ch in cleaned):
        return None
    try:
        parsed = urllib.parse.urlparse(cleaned)
    except Exception:
        return None
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https") or not parsed.netloc:
        return None
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        return None
    if parsed.params or parsed.query or parsed.fragment:
        return None
    origin = _url_origin(cleaned)
    if origin is None:
        return None
    if scheme == "http" and origin[1] not in LOOPBACK_HOSTS:
        return None
    return cleaned


def _is_trusted_deepseek_origin(url: Any) -> bool:
    if not isinstance(url, str):
        return False
    cleaned = url.strip()
    if not cleaned or any(ord(ch) < 32 or ord(ch) == 127 or ch.isspace() for ch in cleaned):
        return False
    try:
        parsed = urllib.parse.urlparse(cleaned)
    except Exception:
        return False
    if parsed.scheme.lower() != "https" or not parsed.netloc:
        return False
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        return False
    if parsed.path not in ("", "/") or parsed.params or parsed.query or parsed.fragment:
        return False
    try:
        port = parsed.port
    except ValueError:
        return False
    if port not in (None, 443):
        return False
    host = (parsed.hostname or "").lower()
    if host == "platform.deepseek.com":
        return True
    return host.endswith(".deepseek.com") and len(host) > len(".deepseek.com") and not host.startswith(".") and ".." not in host


def _url_origin(url: str) -> tuple[str, str, int] | None:
    try:
        parsed = urllib.parse.urlparse(url)
    except Exception:
        return None
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https"):
        return None
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        return None
    host = (parsed.hostname or "").lower()
    if not host:
        return None
    try:
        port = parsed.port
    except ValueError:
        return None
    if port is None:
        port = 443 if scheme == "https" else 80
    return (scheme, host, port)


class _SameOriginRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        src_origin = _url_origin(req.full_url)
        dst_origin = _url_origin(newurl)
        if src_origin is None or dst_origin is None or src_origin != dst_origin:
            raise urllib.error.HTTPError(
                req.full_url,
                code,
                f"Blocked cross-origin redirect ({code})",
                headers,
                fp,
            )
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def _urlopen_auth(req: urllib.request.Request, timeout: float):
    opener = urllib.request.build_opener(_SameOriginRedirectHandler())
    return opener.open(req, timeout=timeout)


@contextlib.contextmanager
def _file_lock(lock_path: Path):
    if fcntl is None:
        yield
        return
    fh = None
    try:
        lock_path.parent.mkdir(parents=True, exist_ok=True)
        fh = open(lock_path, "a+")
        fcntl.flock(fh.fileno(), fcntl.LOCK_EX)
    except OSError:
        if fh is not None:
            try:
                fh.close()
            except Exception:
                pass
            fh = None
    try:
        yield
    finally:
        if fh is not None:
            try:
                fcntl.flock(fh.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
            try:
                fh.close()
            except Exception:
                pass


_PROBE_PGIDS_LOCK = threading.Lock()


_ACTIVE_PROBE_PROCS: dict[int, subprocess.Popen[Any]] = {}


_PROBE_RUN_PROCS = threading.local()


def _kill_probe_proc(
    pid: int,
    proc: subprocess.Popen[Any],
    graceful_timeout: float = 0.0,
    wait_timeout: float = 0.5,
) -> None:
    if graceful_timeout > 0.0:
        try:
            os.killpg(pid, signal.SIGTERM)
        except Exception:
            try:
                proc.terminate()
            except Exception:
                pass
        try:
            proc.wait(timeout=graceful_timeout)
            return
        except Exception:
            pass
    try:
        os.killpg(pid, signal.SIGKILL)
    except Exception:
        try:
            proc.kill()
        except Exception:
            pass
    try:
        proc.wait(timeout=wait_timeout)
    except Exception:
        pass


def _resolve_cli_binary(
    name: str,
    home: Path,
    env_keys: tuple[str, ...] = (),
    search_paths: tuple[Path, ...] = (),
) -> str | None:
    for env_key in env_keys:
        override = (os.environ.get(env_key) or "").strip()
        if override:
            cand = Path(override).expanduser()
            if cand.is_file() and os.access(cand, os.X_OK):
                return str(cand)
            return None
    found = shutil.which(name)
    if found:
        return found
    for candidate in search_paths:
        if candidate.is_file() and os.access(candidate, os.X_OK):
            return str(candidate)
    return None


def _collect_recent_files(roots: list[Path] | tuple[Path, ...], pattern: str, cutoff_ms: int) -> set[str]:
    files: set[str] = set()
    min_ms = cutoff_ms - 86_400_000
    for root in roots:
        if root.is_dir():
            for path in root.rglob(pattern):
                try:
                    if path.stat().st_mtime_ns // 1_000_000 >= min_ms:
                        files.add(str(path))
                except OSError:
                    pass
    return files


def _stringify_record_id(raw: Any, fallback: str) -> str:
    if isinstance(raw, str) and raw.strip():
        return raw.strip()
    if isinstance(raw, (int, float)) and not isinstance(raw, bool):
        return str(raw)
    return fallback


def _register_probe_proc(proc: subprocess.Popen[Any]) -> None:
    pid = getattr(proc, "pid", None)
    if not isinstance(pid, int) or pid <= 0:
        return
    state = getattr(_PROBE_RUN_PROCS, "state", None)
    should_kill = False
    with _PROBE_PGIDS_LOCK:
        if isinstance(state, dict) and state.get("cancelled"):
            should_kill = True
        else:
            _ACTIVE_PROBE_PROCS[pid] = proc
            if isinstance(state, dict):
                state["procs"][pid] = proc
    if should_kill:
        _kill_probe_proc(pid, proc)


def _unregister_probe_proc(proc: subprocess.Popen[Any]) -> None:
    pid = getattr(proc, "pid", None)
    if not isinstance(pid, int) or pid <= 0:
        return
    state = getattr(_PROBE_RUN_PROCS, "state", None)
    with _PROBE_PGIDS_LOCK:
        if _ACTIVE_PROBE_PROCS.get(pid) is proc:
            _ACTIVE_PROBE_PROCS.pop(pid, None)
        if isinstance(state, dict) and state["procs"].get(pid) is proc:
            state["procs"].pop(pid, None)


def _read_response_bytes(resp: Any, max_bytes: int = MAX_HTTP_RESPONSE_BYTES) -> bytes:
    try:
        raw = resp.read(max_bytes + 1)
    except TypeError:
        raw = resp.read()
    if not isinstance(raw, (bytes, bytearray)):
        raise ValueError("invalid response body")
    data = bytes(raw)
    if len(data) > max_bytes:
        raise ValueError("response too large")
    return data


def _atomic_write_text(path: Path, text: str, mode: int | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path: Path | None = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="w",
            encoding="utf-8",
            dir=str(path.parent),
            prefix=f".{path.name}.",
            suffix=".tmp",
            delete=False,
        ) as fh:
            tmp_path = Path(fh.name)
            if mode is not None and hasattr(os, "fchmod"):
                os.fchmod(fh.fileno(), mode)
            fh.write(text)
            fh.flush()
            try:
                os.fsync(fh.fileno())
            except OSError:
                pass
        if mode is not None:
            try:
                os.chmod(tmp_path, mode)
            except Exception:
                pass
        os.replace(tmp_path, path)
        tmp_path = None
    finally:
        if tmp_path is not None:
            try:
                tmp_path.unlink(missing_ok=True)
            except Exception:
                pass


def _run_daemon_tasks(tasks: dict[str, Any], timeout: float) -> dict[str, tuple[bool, Any]]:
    results: dict[str, tuple[bool, Any]] = {}
    lock = threading.Lock()
    done_events: list[threading.Event] = []

    def _runner(key: str, fn: Any, ev: threading.Event) -> None:
        try:
            val = fn()
            with lock:
                results[key] = (True, val)
        except Exception as exc:
            with lock:
                results[key] = (False, type(exc).__name__)
        finally:
            ev.set()

    for key, fn in tasks.items():
        ev = threading.Event()
        done_events.append(ev)
        t = threading.Thread(
            target=_runner,
            args=(key, fn, ev),
            daemon=True,
        )
        t.start()

    deadline = time.monotonic() + max(0.0, timeout)
    for ev in done_events:
        rem = deadline - time.monotonic()
        if rem <= 0.0:
            break
        ev.wait(timeout=rem)

    with lock:
        return dict(results)


def _safe_stat_sig(path: Path) -> tuple[int, int] | None:
    try:
        st = os.stat(path)
        return (st.st_size, st.st_mtime_ns)
    except OSError:
        return None


def _db_fingerprint_sig(
    db_path: Path,
    extra_paths: tuple[Path, ...] = (),
) -> str | None:
    db_sig = _safe_stat_sig(db_path)
    if db_sig is None:
        return None
    parts = [f"{db_sig[0]}:{db_sig[1]}"]
    for p in (Path(str(db_path) + "-wal"), Path(str(db_path) + "-journal"), *extra_paths):
        s = _safe_stat_sig(p)
        parts.append(f"{s[0]}:{s[1]}" if s is not None else "0:0")
    return "|".join(parts)


@contextlib.contextmanager
def _open_readonly_sqlite(db_path: Path, timeout: float = 2.0):
    abs_path = Path(os.path.abspath(db_path))
    if not abs_path.is_file():
        raise FileNotFoundError(str(abs_path))
    wal_path = Path(str(abs_path) + "-wal")
    wal_sig = _safe_stat_sig(wal_path)
    is_wal_hdr = False
    try:
        with open(abs_path, "rb") as fh:
            hdr = fh.read(20)
            is_wal_hdr = len(hdr) >= 20 and hdr[18:20] == b"\x02\x02"
    except OSError:
        pass
    if wal_sig is not None and wal_sig[0] > 0:
        db_sig = _safe_stat_sig(abs_path)
        db_bytes = db_sig[0] if db_sig is not None else 0
        if db_bytes + wal_sig[0] <= MAX_SQLITE_SNAPSHOT_BYTES:
            with tempfile.TemporaryDirectory(prefix="luma-sqlite-") as tmpdir:
                t_db = Path(tmpdir) / "db.sqlite"
                t_wal = Path(str(t_db) + "-wal")
                shutil.copy2(abs_path, t_db)
                try:
                    os.chmod(t_db, 0o600)
                except OSError:
                    pass
                try:
                    shutil.copy2(wal_path, t_wal)
                    try:
                        os.chmod(t_wal, 0o600)
                    except OSError:
                        pass
                except FileNotFoundError:
                    shutil.copy2(abs_path, t_db)
                    try:
                        os.chmod(t_db, 0o600)
                    except OSError:
                        pass
                con = sqlite3.connect(str(t_db), timeout=timeout)
                try:
                    con.execute("PRAGMA query_only = ON")
                    yield con
                finally:
                    con.close()
            return
        uri = f"{abs_path.as_uri()}?mode=ro"
    elif is_wal_hdr or wal_sig is not None:
        uri = f"{abs_path.as_uri()}?mode=ro&immutable=1"
    else:
        uri = f"{abs_path.as_uri()}?mode=ro"
    con = sqlite3.connect(uri, uri=True, timeout=timeout)
    if "immutable=1" not in uri and (is_wal_hdr or wal_sig is not None):
        try:
            con.execute("PRAGMA schema_version")
        except sqlite3.OperationalError:
            con.close()
            con = sqlite3.connect(f"{abs_path.as_uri()}?mode=ro&immutable=1", uri=True, timeout=timeout)
    try:
        yield con
    finally:
        con.close()
