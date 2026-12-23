import fcntl
import gzip
import http.client
import json
import os
import re
import signal
import shutil
import socket
import struct
import subprocess
import threading
import time
from pathlib import Path
from .i18n import lang_code, tr
from .native_owner import process_start
from .transport import Rejected, spawn_process

AGY_NATIVE_PROTOCOL = "antigravity-native"
MIN_AGY_NATIVE_VERSION = (1, 6, 0)
MAX_RESPONSE = 64 * 1024 * 1024
LS_SERVICE = "exa.language_server_pb.LanguageServerService"
CONV_SERVICE = "product.v1.ConversationService"
_GATEWAYS = {}
_GATEWAYS_LOCK = threading.Lock()
_VERSION_CACHE = {}
_VERSION_CACHE_LOCK = threading.Lock()
_VERSION_RE = re.compile(r"(\d+)\.(\d+)\.(\d+)")
_ORIG_SUBPROCESS_RUN = subprocess.run
_ORIG_SHUTIL_WHICH = shutil.which


class AgyNativeIncompatible(Rejected):
    pass


class AgyNativeError(RuntimeError):
    def __init__(self, code, message, status=None):
        self.code = code
        self.status = status
        super().__init__(message)


def _agy_home_dir():
    return Path(os.environ.get("HOME") or str(Path.home()))


def _agy_app_data_dir():
    gemini = os.environ.get("GEMINI_HOME")
    if isinstance(gemini, str) and gemini.strip():
        home = Path(gemini.strip())
        return home if home.name == "antigravity-cli" else home / "antigravity-cli"
    raw = os.environ.get("ANTIGRAVITY_APP_DATA_DIR")
    if isinstance(raw, str) and raw.strip():
        return Path(raw.strip())
    return _agy_home_dir() / ".gemini" / "antigravity-cli"


def cli_server_json_path():
    return _agy_app_data_dir() / "daemon" / "cli-server.json"


def _agy_default_gogc():
    return os.environ.get("GOGC") or os.environ.get("LUMA_AGY_GOGC", "40")


def agy_native_gateway_ttl_sec():
    for env_name in ("LUMA_AGY_NATIVE_TTL_SEC", "LUMA_AGY_STANDBY_TTL_SEC"):
        raw = os.environ.get(env_name)
        if raw is not None:
            try:
                return max(0, int(raw))
            except ValueError:
                pass
    bridge_raw = os.environ.get("LUMA_BRIDGE_IDLE_EXIT_SEC")
    if bridge_raw is not None:
        try:
            bridge_val = int(bridge_raw)
            if bridge_val < 300:
                return max(0, bridge_val)
        except ValueError:
            pass
    return 1800


def _current_bridge_owner():
    pid = os.getpid()
    return {"ownerPid": pid, "ownerStart": process_start(pid)}


def _owned_by_other_live_bridge(handle):
    if not isinstance(handle, dict):
        return False
    owner_pid = handle.get("ownerPid")
    if not isinstance(owner_pid, int) or owner_pid <= 0 or owner_pid == os.getpid():
        return False
    return _pid_alive(owner_pid, handle.get("ownerStart"))


def _has_active_agy_native_observer_lock(state_dir):
    root = Path(state_dir)
    for path in root.glob("*.json"):
        key = path.stem
        lock_path = root / f".{key}.observer"
        if not lock_path.exists():
            continue
        try:
            cfg = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if not isinstance(cfg, dict) or cfg.get("cli") != "Antigravity":
            continue
        proto = cfg.get("nativeProtocol")
        if proto is not None and proto != AGY_NATIVE_PROTOCOL:
            continue
        try:
            handle = open(lock_path, "rb")
        except OSError:
            continue
        try:
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return True
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
        finally:
            try:
                handle.close()
            except OSError:
                pass
    return False


def _pid_alive(pid, expected_start=None):
    if not isinstance(pid, int) or pid <= 0:
        return False
    try:
        os.kill(pid, 0)
    except OSError:
        return False
    if expected_start is not None:
        actual = process_start(pid)
        if actual is None or actual != expected_start:
            return False
    return True


def _pid_in_pgroup(pid, pgrp):
    if not isinstance(pid, int) or pid <= 0 or not isinstance(pgrp, int) or pgrp <= 0:
        return False
    if pid == pgrp:
        return True
    try:
        return os.getpgid(pid) == pgrp
    except OSError:
        return False


def _kill_process_group(pid, sig):
    if not isinstance(pid, int) or pid <= 0:
        return
    try:
        os.killpg(pid, sig)
    except (ProcessLookupError, PermissionError, OSError):
        try:
            os.kill(pid, sig)
        except OSError:
            pass


def _agy_version_tuple(binary):
    if not binary:
        return None
    use_cache = subprocess.run is _ORIG_SUBPROCESS_RUN and shutil.which is _ORIG_SHUTIL_WHICH
    key = None
    if use_cache:
        try:
            st = os.stat(binary)
            key = (os.path.realpath(binary), st.st_mtime_ns, st.st_size)
        except OSError:
            key = None
        if key is not None:
            with _VERSION_CACHE_LOCK:
                if key in _VERSION_CACHE:
                    return _VERSION_CACHE[key]
    try:
        res = subprocess.run(
            [binary, "--version"],
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            timeout=5,
            check=False,
        )
        m = _VERSION_RE.search(res.stdout or "")
        ver = (int(m.group(1)), int(m.group(2)), int(m.group(3))) if (res.returncode == 0 and m) else None
    except Exception:
        ver = None
    if use_cache and key is not None:
        with _VERSION_CACHE_LOCK:
            _VERSION_CACHE[key] = ver
    return ver


def probe_agy_native():
    existing = _read_cli_server_info()
    if existing is not None:
        try:
            ConnectRpcClient(existing["port"], existing["csrfToken"]).unary("Heartbeat", {}, timeout=2.0)
            return True
        except Exception:
            pass
    binary = shutil.which("agy")
    ver = _agy_version_tuple(binary)
    return ver is not None and ver >= MIN_AGY_NATIVE_VERSION


def _read_cli_server_info(path=None):
    target = path or cli_server_json_path()
    try:
        data = json.loads(target.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if not isinstance(data, dict):
        return None
    port = data.get("port") or data.get("httpPort")
    csrf = data.get("csrfToken")
    pid = data.get("pid")
    if not isinstance(port, int) or port <= 0 or not isinstance(csrf, str) or not csrf:
        return None
    if not _pid_alive(pid):
        return None
    return {
        "pid": pid,
        "port": port,
        "csrfToken": csrf,
        "version": str(data.get("version") or data.get("lsVersion") or ""),
        "mode": str(data.get("mode") or ""),
    }


class ConnectRpcClient:
    def __init__(self, port, csrf_token):
        self.port = int(port)
        self.csrf_token = str(csrf_token)

    def unary(self, method, body=None, service=LS_SERVICE, timeout=30):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=timeout)
        try:
            payload = json.dumps({} if body is None else body, ensure_ascii=False).encode("utf-8")
            headers = {
                "Content-Type": "application/json",
                "Connect-Protocol-Version": "1",
                "x-codeium-csrf-token": self.csrf_token,
            }
            connection.request("POST", f"/{service}/{method}", payload, headers)
            response = connection.getresponse()
            raw = response.read(MAX_RESPONSE + 1)
            if len(raw) > MAX_RESPONSE:
                raise ValueError(tr("Antigravity 原生响应过大", "Antigravity native response too large"))
            text_body = raw.decode("utf-8", "replace")
            parsed = None
            if text_body.strip():
                try:
                    parsed = json.loads(text_body)
                except ValueError:
                    parsed = None
            if 200 <= response.status < 300:
                return parsed if isinstance(parsed, dict) else {}
            code = parsed.get("code") if isinstance(parsed, dict) else str(response.status)
            msg = parsed.get("message") if isinstance(parsed, dict) else (text_body.strip() or f"HTTP {response.status}")
            raise AgyNativeError(str(code or response.status), str(msg), status=response.status)
        finally:
            connection.close()

    def open_stream(self, method, body, service=LS_SERVICE, timeout=15):
        return ConnectStream(self.port, self.csrf_token, service, method, body, timeout=timeout)


class ConnectStream:
    def __init__(self, port, csrf_token, service, method, body, timeout=15):
        self.closed = False
        self._lock = threading.Lock()
        self.sock = socket.create_connection(("127.0.0.1", int(port)), timeout=timeout)
        try:
            payload = json.dumps({} if body is None else body, ensure_ascii=False).encode("utf-8")
            framed = struct.pack(">BI", 0, len(payload)) + payload
            request = (
                f"POST /{service}/{method} HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{int(port)}\r\n"
                f"Content-Type: application/connect+json\r\n"
                f"Connect-Protocol-Version: 1\r\n"
                f"x-codeium-csrf-token: {csrf_token}\r\n"
                f"Content-Length: {len(framed)}\r\n"
                f"\r\n"
            ).encode("ascii") + framed
            self.sock.sendall(request)
            self.sock.settimeout(None)
        except BaseException:
            self.close()
            raise

    def close(self):
        with self._lock:
            if self.closed:
                return
            self.closed = True
            sock = self.sock
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            sock.close()
        except OSError:
            pass

    @staticmethod
    def _parse_chunked(buf):
        out = bytearray()
        while True:
            rn = buf.find(b"\r\n")
            if rn == -1:
                break
            size_token = buf[:rn].split(b";", 1)[0].strip()
            if not size_token:
                buf = buf[rn + 2:]
                continue
            chunk_size = int(size_token, 16)
            if chunk_size == 0:
                return bytes(out), b"", True
            if len(buf) < rn + 2 + chunk_size + 2:
                break
            out.extend(buf[rn + 2 : rn + 2 + chunk_size])
            buf = buf[rn + 2 + chunk_size + 2:]
        return bytes(out), buf, False

    def iter_frames(self):
        raw = b""
        hdr_done = False
        chunked = False
        proto_buf = b""
        while not self.closed:
            data = self.sock.recv(65536)
            if not data:
                break
            raw += data
            if not hdr_done:
                pos = raw.find(b"\r\n\r\n")
                if pos == -1:
                    if len(raw) > 65536:
                        raise ConnectionError(tr("原生流响应头异常", "Malformed native stream headers"))
                    continue
                head = raw[:pos].decode("iso-8859-1", "replace")
                raw = raw[pos + 4:]
                lines = head.split("\r\n")
                status_parts = lines[0].split(" ", 2)
                status_code = int(status_parts[1]) if len(status_parts) >= 2 and status_parts[1].isdigit() else 0
                if status_code != 200:
                    raise AgyNativeError(str(status_code), f"Stream HTTP {status_code}", status=status_code)
                for line in lines[1:]:
                    if ":" in line:
                        k, v = line.split(":", 1)
                        if k.strip().lower() == "transfer-encoding" and "chunked" in v.lower():
                            chunked = True
                hdr_done = True
            eof = False
            if chunked:
                decoded, raw, eof = self._parse_chunked(raw)
                proto_buf += decoded
            else:
                proto_buf += raw
                raw = b""
            while len(proto_buf) >= 5:
                flags = proto_buf[0]
                length = struct.unpack(">I", proto_buf[1:5])[0]
                if length > MAX_RESPONSE:
                    raise ValueError(tr("原生流单帧超过限制", "Native stream frame exceeds limit"))
                if len(proto_buf) < 5 + length:
                    break
                payload = proto_buf[5 : 5 + length]
                proto_buf = proto_buf[5 + length:]
                if flags & 1:
                    payload = gzip.decompress(payload)
                obj = json.loads(payload.decode("utf-8", "replace")) if payload else {}
                if flags & 2:
                    err = obj.get("error") if isinstance(obj, dict) else None
                    if isinstance(err, dict):
                        raise AgyNativeError(str(err.get("code") or "stream_error"), str(err.get("message") or "Stream error"))
                    return
                if isinstance(obj, dict):
                    yield obj
            if eof:
                return


class GatewayProcess:
    def __init__(self, gateway):
        self.gateway = gateway

    @property
    def pid(self):
        return self.gateway.handle.get("pid")

    def poll(self):
        return None if self.gateway.alive() else 0


class AgyNativeGateway:
    def __init__(self, directory):
        self.directory = Path(directory)
        self.lock = threading.RLock()
        self.observers = set()
        self.handle = {}
        self.api = None
        self.idle_timer = None
        self.owned = False
        self._summaries_lock = threading.Lock()
        self._summaries_cache = None
        self._summaries_ts = 0.0

    def get_trajectory_summaries(self, min_interval=0.35, force=False, timeout=5.0):
        now = time.monotonic()
        with self._summaries_lock:
            if not force and self._summaries_cache is not None and (now - self._summaries_ts) < min_interval:
                return dict(self._summaries_cache)
            api = self.api
            if api is None:
                return None
            try:
                resp = api.unary("GetAllCascadeTrajectories", {}, timeout=timeout)
            except Exception:
                return None
            if not isinstance(resp, dict):
                return None
            if "trajectorySummaries" not in resp:
                if resp == {}:
                    self._summaries_cache = {}
                    self._summaries_ts = time.monotonic()
                    return {}
                return None
            summaries = resp.get("trajectorySummaries")
            if not isinstance(summaries, dict):
                return None
            self._summaries_cache = dict(summaries)
            self._summaries_ts = time.monotonic()
            return dict(summaries)

    def alive(self):
        pid = self.handle.get("pid")
        port = self.handle.get("port")
        csrf = self.handle.get("csrfToken")
        if not port or not csrf:
            return False
        return _pid_alive(pid, self.handle.get("start"))

    def _probe_heartbeat(self, api, timeout=2.5):
        try:
            api.unary("Heartbeat", {}, timeout=timeout)
            return True
        except Exception:
            return False

    def _save_handle_locked(self):
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        path = self.directory / "gateway.json"
        tmp = path.with_suffix(".tmp")
        fd = os.open(str(tmp), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.fchmod(fd, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as out:
                fd = -1
                json.dump(self.handle, out, ensure_ascii=False)
                out.flush()
            os.replace(str(tmp), str(path))
        finally:
            if fd >= 0:
                try:
                    os.close(fd)
                except OSError:
                    pass

    def _load_owned_handle_locked(self):
        path = self.directory / "gateway.json"
        if not path.exists():
            return {}
        try:
            data = json.loads(path.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except (OSError, ValueError):
            return {}

    def attach(self, session=None):
        observer_id = session.config["id"] if session is not None else ""
        with self.lock:
            if self.idle_timer is not None:
                self.idle_timer.cancel()
                self.idle_timer = None
            if self.alive() and self.api is not None and self._probe_heartbeat(self.api):
                if observer_id:
                    self.observers.add(observer_id)
                if self.owned:
                    owner = _current_bridge_owner()
                    changed = (
                        "detachedAt" in self.handle
                        or self.handle.get("ownerPid") != owner["ownerPid"]
                        or self.handle.get("ownerStart") != owner["ownerStart"]
                    )
                    self.handle.pop("detachedAt", None)
                    self.handle.update(owner)
                    if changed:
                        try:
                            self._save_handle_locked()
                        except OSError:
                            pass
                return self
            self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
            with (self.directory / "gateway.lock").open("a+b") as locked:
                os.chmod(self.directory / "gateway.lock", 0o600)
                fcntl.flock(locked, fcntl.LOCK_EX)
                saved = self._load_owned_handle_locked()
                existing = _read_cli_server_info()
                if existing is not None:
                    api = ConnectRpcClient(existing["port"], existing["csrfToken"])
                    if self._probe_heartbeat(api):
                        is_owned = bool(
                            saved.get("owned")
                            and saved.get("pid") == existing["pid"]
                            and _pid_alive(existing["pid"], saved.get("start"))
                        )
                        self.owned = is_owned
                        self.handle = {
                            **existing,
                            "start": process_start(existing["pid"]),
                            "owned": is_owned,
                        }
                        self.api = api
                        if is_owned:
                            self.handle.pop("detachedAt", None)
                            self.handle.update(_current_bridge_owner())
                            self._save_handle_locked()
                        if observer_id:
                            self.observers.add(observer_id)
                        return self
                self._launch_locked()
                if observer_id:
                    self.observers.add(observer_id)
                return self

    def _launch_locked(self):
        binary = shutil.which("agy")
        if not binary:
            raise AgyNativeIncompatible(tr("未找到 agy，无法启用 Antigravity 原生协议。", "agy not found; cannot enable Antigravity native protocol."))
        ver = _agy_version_tuple(binary)
        if ver is None or ver < MIN_AGY_NATIVE_VERSION:
            raise AgyNativeIncompatible(tr("当前 agy 版本不支持原生服务协议（需要 >= 1.6.0）。", "Installed agy version does not support native server protocol (requires >= 1.6.0)."))
        env = os.environ.copy()
        env["GOGC"] = _agy_default_gogc()
        env["LUMA_LANG"] = lang_code()
        env["NO_PROXY"] = "127.0.0.1,localhost,::1"
        env["no_proxy"] = "127.0.0.1,localhost,::1"
        log_path = self.directory / "gateway.log"
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        log_fd = os.open(str(log_path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        try:
            os.fchmod(log_fd, 0o600)
            proc = spawn_process(
                [binary, "server", "run"],
                cwd="/",
                env=env,
                stdin=subprocess.DEVNULL,
                stdout=log_fd,
                stderr=log_fd,
                start_new_session=True,
            )
        except OSError as exc:
            raise AgyNativeIncompatible(tr("无法启动 agy server。", "Failed to start agy server.")) from exc
        finally:
            try:
                os.close(log_fd)
            except OSError:
                pass
        deadline = time.monotonic() + 20.0
        ready_info = None
        while time.monotonic() < deadline:
            if proc.poll() is not None:
                detail = ""
                try:
                    detail = log_path.read_bytes()[-4096:].decode("utf-8", "replace").strip()
                except OSError:
                    detail = ""
                raise AgyNativeIncompatible(detail or tr("agy server 启动失败，将回退兼容协议。", "agy server failed to start; falling back to compatibility protocol."))
            info = _read_cli_server_info()
            if info is not None and _pid_in_pgroup(info["pid"], proc.pid):
                api = ConnectRpcClient(info["port"], info["csrfToken"])
                if self._probe_heartbeat(api, timeout=2.0):
                    ready_info = info
                    self.api = api
                    break
            time.sleep(0.15)
        if ready_info is None:
            _kill_process_group(proc.pid, signal.SIGTERM)
            try:
                proc.wait(timeout=2)
            except subprocess.TimeoutExpired:
                _kill_process_group(proc.pid, signal.SIGKILL)
            raise AgyNativeIncompatible(tr("agy server 启动超时。", "Timed out waiting for agy server."))
        self.owned = True
        self.handle = {
            **ready_info,
            "start": process_start(ready_info["pid"]),
            "owned": True,
            **_current_bridge_owner(),
        }
        self._save_handle_locked()
        threading.Thread(target=proc.wait, daemon=True, name="LumaAgyNativeGateway").start()

    def detach(self, ident):
        with self.lock:
            if ident:
                self.observers.discard(ident)
            if self.observers or not self.owned:
                return
            try:
                with (self.directory / "gateway.lock").open("a+b") as locked:
                    os.chmod(self.directory / "gateway.lock", 0o600)
                    fcntl.flock(locked, fcntl.LOCK_EX)
                    if not self.handle:
                        self.handle = self._load_owned_handle_locked()
                    if self.handle and self.handle.get("owned"):
                        self.handle.update(_current_bridge_owner())
                        if "detachedAt" not in self.handle:
                            self.handle["detachedAt"] = time.time()
                        self._save_handle_locked()
            except (OSError, ValueError):
                pass
            if self.idle_timer is None:
                ttl = agy_native_gateway_ttl_sec()
                self.idle_timer = threading.Timer(ttl if ttl > 0 else 0.1, self.stop_if_idle)
                self.idle_timer.daemon = True
                self.idle_timer.start()

    def _probe_active_work_locked(self):
        if self.api is None:
            return "unknown"
        try:
            resp = self.api.unary("GetAllCascadeTrajectories", {}, timeout=3.0)
        except Exception:
            return "unknown"
        if not isinstance(resp, dict):
            return "unknown"
        if "trajectorySummaries" not in resp:
            return "idle" if resp == {} else "unknown"
        summaries = resp.get("trajectorySummaries")
        if not isinstance(summaries, dict):
            return "unknown"
        for summary in summaries.values():
            if not isinstance(summary, dict):
                return "unknown"
            status = summary.get("status", "")
            if not status or status == "CASCADE_RUN_STATUS_UNSPECIFIED":
                return "unknown"
            if status in ("CASCADE_RUN_STATUS_RUNNING", "CASCADE_RUN_STATUS_BUSY", "CASCADE_RUN_STATUS_CANCELING"):
                return "active"
            if summary.get("waitingSteps") or summary.get("notFullyIdle") or summary.get("hasRunningSubagents"):
                return "active"
            if (summary.get("backgroundTaskCount") or 0) > 0:
                return "active"
        return "idle"

    def _has_active_work_locked(self):
        return self._probe_active_work_locked() != "idle"

    def _try_shutdown_locked(self, force=False):
        if not self.handle.get("owned"):
            return False
        pid = self.handle.get("pid")
        expected_start = self.handle.get("start")
        if not _pid_alive(pid, expected_start):
            (self.directory / "gateway.json").unlink(missing_ok=True)
            self.handle = {}
            self.api = None
            self.owned = False
            return True
        if not force and self._probe_active_work_locked() != "idle":
            return False
        _kill_process_group(pid, signal.SIGTERM)
        deadline = time.monotonic() + 3.0
        while _pid_alive(pid, expected_start) and time.monotonic() < deadline:
            time.sleep(0.05)
        if _pid_alive(pid, expected_start):
            _kill_process_group(pid, signal.SIGKILL)
            deadline = time.monotonic() + 2.0
            while _pid_alive(pid, expected_start) and time.monotonic() < deadline:
                time.sleep(0.05)
        if _pid_alive(pid, expected_start):
            return False
        (self.directory / "gateway.json").unlink(missing_ok=True)
        self.handle = {}
        self.api = None
        self.owned = False
        return True

    def stop_if_idle(self):
        with self.lock:
            self.idle_timer = None
            if self.observers or not self.owned or not self.alive():
                return
            try:
                with (self.directory / "gateway.lock").open("a+b") as locked:
                    fcntl.flock(locked, fcntl.LOCK_EX)
                    saved = self._load_owned_handle_locked()
                    if _owned_by_other_live_bridge(saved) or _has_active_agy_native_observer_lock(self.directory.parent):
                        return
                    stopped = self._try_shutdown_locked(force=False)
                if not stopped:
                    self.detach("")
            except OSError:
                self.detach("")


def _gateway_instance(state_dir):
    root = str(Path(state_dir) / ".agy-native")
    with _GATEWAYS_LOCK:
        return _GATEWAYS.setdefault(root, AgyNativeGateway(root))


def gateway_for(session):
    return _gateway_instance(Path(session.config["ownerDirectory"]).parent).attach(session)


def prewarm_agy_native_gateway(state_dir):
    if not probe_agy_native():
        return False
    gw = None
    try:
        gw = _gateway_instance(state_dir).attach(None)
        ht = gw.api.unary("HasAuthToken", {}, timeout=5)
        if not ht.get("hasToken"):
            auth = gw.api.unary("GetAuthStatus", {}, timeout=5)
            if not (auth.get("authResult") or {}).get("hasValidAuth"):
                gw.detach("")
                return False
        gw.detach("")
        return True
    except Exception:
        if gw is not None:
            gw.detach("")
        return False


def reap_idle_agy_native_gateway(state_dir, max_idle_sec=None):
    root = Path(state_dir) / ".agy-native"
    file = root / "gateway.json"
    if not file.exists():
        return
    effective_ttl = agy_native_gateway_ttl_sec() if max_idle_sec is None else max_idle_sec
    gateway = _gateway_instance(state_dir)
    with gateway.lock:
        if gateway.observers:
            return
        try:
            with (root / "gateway.lock").open("a+b") as locked:
                os.chmod(root / "gateway.lock", 0o600)
                fcntl.flock(locked, fcntl.LOCK_EX)
                if not file.exists():
                    return
                saved = json.loads(file.read_text(encoding="utf-8"))
                if not isinstance(saved, dict):
                    file.unlink(missing_ok=True)
                    return
                if _owned_by_other_live_bridge(saved):
                    return
                if _has_active_agy_native_observer_lock(state_dir):
                    return
                gateway.handle = saved
                gateway.owned = bool(gateway.handle.get("owned"))
                if not gateway.owned:
                    file.unlink(missing_ok=True)
                    return
                if not gateway.alive():
                    file.unlink(missing_ok=True)
                    gateway.handle = {}
                    gateway.owned = False
                    return
                detached_at = gateway.handle.get("detachedAt")
                if not isinstance(detached_at, (int, float)):
                    if effective_ttl == 0:
                        detached_at = 0.0
                    else:
                        if gateway.handle.get("ownerPid") == os.getpid():
                            return
                        gateway.handle["detachedAt"] = time.time()
                        gateway.handle.update(_current_bridge_owner())
                        gateway._save_handle_locked()
                        return
                if effective_ttl > 0 and time.time() - detached_at < effective_ttl:
                    return
                gateway.api = ConnectRpcClient(gateway.handle["port"], gateway.handle["csrfToken"])
                if gateway._try_shutdown_locked(force=False) and gateway.idle_timer:
                    gateway.idle_timer.cancel()
                    gateway.idle_timer = None
        except (OSError, ValueError, KeyError):
            return


def has_live_agy_native_gateway(state_dir):
    root = Path(state_dir) / ".agy-native"
    file = root / "gateway.json"
    if not file.exists():
        return False
    gateway = _gateway_instance(state_dir)
    with gateway.lock:
        if gateway.observers:
            return True
        try:
            saved = json.loads(file.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return False
        if not isinstance(saved, dict):
            return False
        if _owned_by_other_live_bridge(saved):
            return False
        if not saved.get("ownerPid") and _has_active_agy_native_observer_lock(state_dir):
            return False
        gateway.handle = saved
        gateway.owned = bool(gateway.handle.get("owned"))
        return gateway.owned and gateway.alive()


def close_agy_native_gateway(state_dir):
    reap_idle_agy_native_gateway(state_dir, 0)


class AgyNativePeer:
    reconnectable = True
    pending = {}

    def __init__(self, gateway, session, on_update, on_exit):
        self.gateway = gateway
        self.session = session
        self.on_update = on_update
        self.on_exit = on_exit
        self.closed = False
        self.proc = GatewayProcess(gateway)
        self._stream = None
        self._stream_lock = threading.Lock()
        self._subscriber_id = f"luma-{session.config['id']}-{int(time.time() * 1000)}"
        self.ready = threading.Event()
        self.has_initial_state = False
        self.first_error = None
        self.thread = threading.Thread(target=self._run, daemon=True, name="LumaAgyNativeStream")

    def start_read(self):
        self.thread.start()

    def request_page_update(self, start_index, end_index_exclusive=None):
        bounds = {"startIndex": int(start_index)}
        if end_index_exclusive is not None:
            bounds["endIndexExclusive"] = int(end_index_exclusive)
        self.gateway.api.unary(
            "RequestAgentStatePageUpdate",
            {
                "conversationId": self.session.config["nativeId"],
                "subscriberId": self._subscriber_id,
                "stepPageBounds": bounds,
            },
            timeout=15,
        )

    def _run(self):
        backoff = 0.25
        while not self.closed:
            stream = None
            try:
                body = {
                    "conversationId": self.session.config["nativeId"],
                    "subscriberId": self._subscriber_id,
                    "initialStepsPageBounds": {"startIndex": -200},
                    "initialGeneratorMetadatasPageBounds": {"startIndex": -50},
                }
                stream = self.gateway.api.open_stream("StreamAgentStateUpdates", body, timeout=15)
                with self._stream_lock:
                    if self.closed:
                        stream.close()
                        return
                    self._stream = stream
                backoff = 0.25
                for frame in stream.iter_frames():
                    if self.closed:
                        return
                    upd = frame.get("update")
                    if isinstance(upd, dict):
                        try:
                            self.on_update(upd)
                        except Exception as proj_exc:
                            if not self.has_initial_state:
                                raise
                            if hasattr(self.session, "diagnostic"):
                                self.session.diagnostic("native-state-update-error", proj_exc)
                        else:
                            if not self.has_initial_state:
                                self.has_initial_state = True
                                self.ready.set()
                if self.closed:
                    return
                if not self.gateway.alive():
                    raise ConnectionError(tr("Antigravity 原生服务已退出，请重新连接", "Antigravity native server exited; reconnect"))
                time.sleep(backoff)
                backoff = min(backoff * 2.0, 4.0)
            except Exception as exc:
                if self.closed:
                    return
                if not self.has_initial_state:
                    self.first_error = exc
                    self.close()
                    self.on_exit(exc)
                    return
                if not self.gateway.alive():
                    self.close()
                    self.on_exit(exc)
                    return
                time.sleep(backoff)
                backoff = min(backoff * 2.0, 4.0)
            finally:
                if stream is not None:
                    stream.close()
                    with self._stream_lock:
                        if self._stream is stream:
                            self._stream = None

    def close(self):
        if self.closed:
            return
        self.closed = True
        self.ready.set()
        with self._stream_lock:
            stream = self._stream
            self._stream = None
        if stream is not None:
            stream.close()
        self.gateway.detach(self.session.config["id"])
