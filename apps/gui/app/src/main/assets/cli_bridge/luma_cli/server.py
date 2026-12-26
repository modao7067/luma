import contextlib
import fcntl
import hmac
import importlib
import json
import os
import re
import signal
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse, parse_qs, unquote
from .i18n import set_lang, tr
from .transport import Rejected, Conflict
from . import diagnostics

KIMI_WEB_PROTOCOL = "kimi-web-v1"
CLAUDE_PTY_PROTOCOL = "claude-tui-pty-v1"
CLAUDE_STREAM_PROTOCOL = "claude-stream-json"
AGY_NATIVE_PROTOCOL = "antigravity-native"
AGY_ACP_PROTOCOL = "antigravity-agy-acp"
AGY_PROTOCOL = "antigravity-cli-stream-json"

_ADAPTER_SPECS = {
    "pi": ("pi", "PiSession"),
    "DeepSeek Harness": ("dsh", "DshSession"),
    "Kimi Code": ("kimi", "KimiSession"),
    "Claude Code": ("claude", "ClaudeSession"),
    "Antigravity": ("antigravity", "AntigravitySession"),
    "Qoder CLI": ("qoder", "QoderSession"),
    "Grok Build": ("grok", "GrokSession"),
    "CodeBuddy Code": ("codebuddy", "CodeBuddySession"),
}

class _LazyAdapters(dict):
    def __init__(self, specs):
        super().__init__({name: None for name in specs})
        self._specs = specs

    def __getitem__(self, key):
        value = super().__getitem__(key)
        if value is None and key in self._specs:
            module_name, attr = self._specs[key]
            value = getattr(importlib.import_module("." + module_name, __package__), attr)
            super().__setitem__(key, value)
        return value

    def get(self, key, default=None):
        if key not in self:
            return default
        return self[key]

    def values(self):
        return [self[key] for key in self]

    def items(self):
        return [(key, self[key]) for key in self]

ADAPTERS = _LazyAdapters(_ADAPTER_SPECS)
NATIVE_PROTOCOLS = {
    "CodeBuddy Code": ["codebuddy-http-acp"],
    "Antigravity": [AGY_NATIVE_PROTOCOL, AGY_ACP_PROTOCOL, AGY_PROTOCOL, "antigravity-acp"],
    "Claude Code": ["claude-stream-json", "claude-tui-pty-v1"],
    "Kimi Code": ["kimi-web-v1", "kimi-acp"],
    "pi": ["pi-rpc", "pi-native-sdk-v1"],
    "Grok Build": ["grok-acp", "grok-private-leader-v1"],
}

def probe_pi_native(binary=None):
    from .pi_native import probe_pi_native as _probe
    return _probe(binary)

def foreground_terminal_protects(config):
    from .native_owner import foreground_terminal_protects as _fn
    return _fn(config)

def reap_recorded_owner(config, max_client_idle_sec, idle_tracker=None):
    from .native_owner import reap_recorded_owner as _fn
    return _fn(config, max_client_idle_sec, idle_tracker)

def recorded_owner_alive(config):
    from .native_owner import recorded_owner_alive as _fn
    return _fn(config)

def stop_recorded_owner(config):
    from .native_owner import stop_recorded_owner as _fn
    return _fn(config)

def carrier_revision():
    directory = Path(__file__).absolute().parent.parent.name
    return directory if re.fullmatch(r"cli-bridge-v[0-9]+", directory) else None

def default_new_protocol(cli):
    if cli == "Grok Build":
        return "grok-private-leader-v1", ""
    if cli == "Claude Code":
        return CLAUDE_STREAM_PROTOCOL, ""
    if cli == "pi":
        found, compatible, _, _ = probe_pi_native()
        if found and not compatible:
            return "pi-rpc", tr("当前已安装 Pi 与原生双端 SDK 契约不匹配，已自动使用原生 RPC 协议。", "Installed Pi does not match the native dual-end SDK contract; automatically using native RPC.")
        return "pi-native-sdk-v1", ""
    return None, ""

def _write_json_atomic(path, payload):
    tmp = path.parent / f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(payload, f, ensure_ascii=False)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, 0o600)
        os.replace(tmp, path)
    except BaseException:
        try:
            tmp.unlink(missing_ok=True)
        except OSError:
            pass
        raise
    directory_fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(directory_fd)
    finally:
        os.close(directory_fd)

def _dispatch_hook_post(handler, manager_ref, path, reply_fn):
    hook_key = path[len("/hooks/"):].strip("/")
    if "/" in hook_key or not hook_key:
        reply_fn(404, {"message": "Unknown hook endpoint"})
        return
    try:
        length = int(handler.headers.get("Content-Length", "0"))
        if not 0 <= length <= 4 * 1024 * 1024:
            handler.close_connection = True
            reply_fn(413, {"message": "Hook payload too large"})
            return
        raw = handler.rfile.read(length) if length > 0 else b"{}"
        payload = json.loads(raw) if raw.strip() else {}
    except (ValueError, OSError):
        reply_fn(400, {"message": "Invalid hook payload"})
        return
    status, result = manager_ref.dispatch_hook(hook_key, handler.headers.get("Authorization", ""), payload)
    reply_fn(status, result)

class Manager:
    def __init__(self, directory):
        self.directory = Path(directory)
        self.directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        if os.geteuid() == 0:
            from .base import ensure_root_media_cache_access
            ensure_root_media_cache_access(self.directory)
        self.sessions = {}
        self.save_locks = {}
        self.save_tokens = {}
        self.lock = threading.RLock()
        self.reap_lock = threading.Lock()
        self.active_connects = 0
        self.active_requests = 0
        self.last_activity = time.monotonic()
        self.adopted = set()
        self.destroying = set()
        self.retiring = set()
        self.detached_owner_idle = {}
        self.observer_locks = {}
        self.shutting_down = False
        self.hook_base_url = None
        self._hook_routes = {}
        self._fallback_hook_server = None
        self._compat_hook_servers = {}
        self._watch_cond = threading.Condition(threading.Lock())
        self._watch_seq = 0
        self._watch_session_seqs = {}
        self._session_watchers = {}
        self._agy_standby_enabled = False
        self._agy_standby_last_client_ts = 0.0
        self._agy_active_connects = 0
        self.diag = diagnostics.Diagnostics()
        self.diag_run = self.diag.run
        self._diag_stopped = False
        self.diag.record("bridge.start", site="server.bridge", phase="start", result="ok", revision=carrier_revision())

    def add_session_watcher(self, session_id):
        if not session_id:
            return
        with self.lock:
            self._session_watchers[session_id] = self._session_watchers.get(session_id, 0) + 1
            sess = self.sessions.get(session_id)
            if sess is not None:
                sess.touch()
                self.touch()

    def remove_session_watcher(self, session_id):
        if not session_id:
            return
        with self.lock:
            count = self._session_watchers.get(session_id, 0)
            if count <= 1:
                self._session_watchers.pop(session_id, None)
            else:
                self._session_watchers[session_id] = count - 1

    def has_session_watcher(self, session_id):
        if not session_id:
            return False
        with self.lock:
            return self._session_watchers.get(session_id, 0) > 0

    def touch_watched_session(self, session_id):
        if not session_id:
            return
        with self.lock:
            sess = self.sessions.get(session_id)
            if sess is not None:
                sess.touch()
                self.touch()

    def notify_watch(self, session_id=None):
        with self._watch_cond:
            self._watch_seq += 1
            if session_id:
                self._watch_session_seqs[session_id] = self._watch_seq
                if len(self._watch_session_seqs) > 512:
                    self._watch_session_seqs.pop(next(iter(self._watch_session_seqs)))
            self._watch_cond.notify_all()

    def __enter__(self):
        return self

    def __exit__(self, *args):
        self.close()

    def __del__(self):
        try:
            locks = getattr(self, "observer_locks", None)
            if not locks:
                return
            handles = list(locks.values())
            locks.clear()
        except Exception:
            return
        for handle in handles:
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
            except Exception:
                pass
            try:
                handle.close()
            except Exception:
                pass

    def close(self):
        with self.lock:
            self.shutting_down = True
            sessions = list(self.sessions.items())
            self.sessions.clear()
            lock_keys = list(self.observer_locks)
            self._hook_routes.clear()
            fallback_server = self._fallback_hook_server
            self._fallback_hook_server = None
            compat_servers = list(self._compat_hook_servers.values())
            self._compat_hook_servers.clear()
            record_stop = not self._diag_stopped
            self._diag_stopped = True
        self.notify_watch()
        for _, sess in sessions:
            try:
                sess.retire_observer()
            except Exception:
                pass
        if fallback_server is not None:
            try:
                fallback_server.shutdown()
                fallback_server.server_close()
            except Exception:
                pass
        for entry in compat_servers:
            srv = entry["server"]
            thread = entry["thread"]
            try:
                if threading.current_thread() is not thread:
                    srv.shutdown()
                srv.server_close()
            except Exception:
                pass
        with self.lock:
            for key in set(lock_keys) | set(self.observer_locks):
                self._release_observer_lock(key)
            agy_standby = self._agy_standby_enabled
        if agy_standby:
            try:
                from .antigravity_agy_acp import close_agy_standby
                close_agy_standby(self.directory)
            except Exception:
                pass
        if record_stop:
            self.diag.record("bridge.stop", site="server.bridge", phase="stop", result="ok")

    def _make_hook_handler(self):
        manager_ref = self
        class HookOnlyHandler(BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"
            def log_message(self, *args): pass
            def _reply(self, status, value):
                data = json.dumps(value, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(data)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                try: self.wfile.write(data)
                except (BrokenPipeError, ConnectionResetError): pass
            def do_POST(self):
                path = urlparse(self.path).path
                if self.headers.get("Origin") or not path.startswith("/hooks/"):
                    self.close_connection = True
                    self._reply(403, {"message": "Forbidden"})
                    return
                _dispatch_hook_post(self, manager_ref, path, self._reply)
        return HookOnlyHandler

    def _ensure_hook_base_url(self):
        with self.lock:
            if self.hook_base_url:
                return self.hook_base_url
            srv = ThreadingHTTPServer(("127.0.0.1", 0), self._make_hook_handler())
            srv.daemon_threads = True
            self._fallback_hook_server = srv
            self.hook_base_url = f"http://127.0.0.1:{srv.server_address[1]}"
            threading.Thread(target=srv.serve_forever, daemon=True, name="LumaHookFallback").start()
            return self.hook_base_url

    def ensure_compat_hook_port(self, key, port):
        if type(port) is not int or not 1 <= port <= 65535:
            return False
        with self.lock:
            if self.shutting_down:
                return False
            if self.hook_base_url and urlparse(self.hook_base_url).port == port:
                return True
            existing = self._compat_hook_servers.get(port)
            if existing is not None:
                existing["keys"].add(key)
                return True
            try:
                srv = ThreadingHTTPServer(("127.0.0.1", port), self._make_hook_handler())
            except OSError:
                return False
            srv.daemon_threads = True
            thread = threading.Thread(target=srv.serve_forever, daemon=True, name=f"LumaHookCompat-{port}")
            self._compat_hook_servers[port] = {"server": srv, "thread": thread, "keys": {key}}
            thread.start()
            return True

    def register_hook(self, key, token, callback):
        base_url = self._ensure_hook_base_url()
        with self.lock:
            self._hook_routes[key] = (token, callback)
        return f"{base_url}/hooks/{key}"

    def unregister_hook(self, key, token=None):
        to_close = []
        with self.lock:
            entry = self._hook_routes.get(key)
            removed = False
            if entry is not None and (token is None or entry[0] == token):
                self._hook_routes.pop(key, None)
                removed = True
            if removed or entry is None:
                for port in list(self._compat_hook_servers):
                    compat = self._compat_hook_servers[port]
                    compat["keys"].discard(key)
                    if not compat["keys"]:
                        to_close.append(self._compat_hook_servers.pop(port))
        for compat in to_close:
            srv = compat["server"]
            thread = compat["thread"]
            try:
                if threading.current_thread() is not thread:
                    srv.shutdown()
                srv.server_close()
            except Exception:
                pass

    def dispatch_hook(self, key, auth_header, payload):
        with self.lock:
            if self.shutting_down:
                return 200, {}
            entry = self._hook_routes.get(key)
        if entry is None:
            return 404, {"message": "Unknown hook session"}
        expected_token, callback = entry
        got = (auth_header or "").encode("utf-8", "surrogateescape")
        want = ("Bearer " + expected_token).encode("utf-8")
        if not hmac.compare_digest(got, want):
            return 401, {"message": "Authentication required"}
        try:
            result = callback(payload if isinstance(payload, dict) else {})
        except Exception:
            return 200, {}
        return 200, result if isinstance(result, dict) else {}

    def _open_and_flock(self, key, mode, retries=1, delay=0.002):
        lock_path = self.directory / f".{key}.observer"
        for _ in range(3):
            handle = open(lock_path, "a+b")
            try:
                os.chmod(lock_path, 0o600)
            except OSError:
                pass
            locked = False
            for attempt in range(max(1, retries)):
                try:
                    fcntl.flock(handle.fileno(), mode | fcntl.LOCK_NB)
                    locked = True
                    break
                except BlockingIOError:
                    if attempt + 1 < retries:
                        time.sleep(delay)
                except Exception:
                    handle.close()
                    raise
            if not locked:
                handle.close()
                return None
            try:
                if os.stat(lock_path).st_ino == os.fstat(handle.fileno()).st_ino:
                    return handle
            except OSError:
                pass
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
            handle.close()
        return None

    def _release_flock_handle(self, key, handle, unlink=False):
        lock_path = self.directory / f".{key}.observer"
        if unlink:
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
                try:
                    if lock_path.exists() and os.stat(lock_path).st_ino == os.fstat(handle.fileno()).st_ino:
                        lock_path.unlink(missing_ok=True)
                except OSError:
                    pass
            except OSError:
                pass
        try:
            fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
        except OSError:
            pass
        try:
            handle.close()
        except OSError:
            pass

    def _acquire_observer_lock(self, key):
        with self.lock:
            if self.shutting_down or key in self.destroying or key in self.retiring:
                raise Conflict(tr("会话正在关闭或销毁，请重试", "Session is closing or being destroyed; retry"))
            if key in self.observer_locks:
                return
            handle = self._open_and_flock(key, fcntl.LOCK_EX, retries=3, delay=0.002)
            if handle is None:
                raise Conflict(tr("该会话正由另一 CLI 桥服务观察", "Session is currently observed by another CLI bridge service"))
            self.observer_locks[key] = handle

    def _release_observer_lock(self, key, unlink=False):
        with self.lock:
            handle = self.observer_locks.pop(key, None)
        if handle is not None:
            self._release_flock_handle(key, handle, unlink=unlink)

    def _has_remote_observer(self, key):
        with self.lock:
            if key in self.sessions or key in self.observer_locks or key in self.destroying or key in self.retiring:
                return True
        lock_path = self.directory / f".{key}.observer"
        try:
            handle = open(lock_path, "rb")
        except OSError:
            return False
        try:
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return True
            try:
                fcntl.flock(handle.fileno(), fcntl.LOCK_UN)
            except OSError:
                pass
            return False
        finally:
            try:
                handle.close()
            except OSError:
                pass

    def touch(self):
        self.last_activity = time.monotonic()

    def connect(self, p, background=False, adopt=False):
        key = p.get("id", "")
        if not adopt:
            with self.lock: self.adopted.discard(key)
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", key): raise Rejected(tr("无效本地会话标识", "Invalid local session ID"))
        cli, cwd = p.get("cli"), p.get("cwd", "")
        if cli not in ADAPTERS: raise Rejected(tr("未知 CLI", "Unknown CLI"))
        if not os.path.isabs(cwd) or not os.path.isdir(cwd): raise Rejected(tr("会话工作目录不存在", "Session working directory does not exist"))
        native = p.get("nativeId")
        if native and not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", native): raise Rejected(tr("无效原生会话标识", "Invalid native session ID"))
        probed = None
        agy_native_capable = None
        if (cli in ("pi", "Grok Build", "Claude Code")
                and not native and not p.get("nativeProtocol")
                and not (self.directory / (key + ".json")).exists()):
            probed = default_new_protocol(cli)
        elif cli == "Antigravity" and not native and not p.get("nativeProtocol"):
            cfg_path = self.directory / (key + ".json")
            should_probe_agy = not cfg_path.exists()
            if not should_probe_agy:
                try:
                    existing_cfg = json.loads(cfg_path.read_text())
                    should_probe_agy = (
                        isinstance(existing_cfg, dict)
                        and bool(existing_cfg.get("protocolNegotiating"))
                        and not existing_cfg.get("nativeProtocol")
                        and not existing_cfg.get("nativeId")
                        and not existing_cfg.get("creationUnknown")
                    )
                except (OSError, ValueError):
                    should_probe_agy = False
            if should_probe_agy:
                from .antigravity_native_transport import probe_agy_native
                agy_native_capable = probe_agy_native()
        retire_old = None
        with self.lock:
            if self.shutting_down or key in self.destroying or key in self.retiring:
                raise Conflict(tr("会话正在关闭或销毁，请重试", "Session is closing or being destroyed; retry"))
            if p.get("nativeProtocol") and p["nativeProtocol"] not in NATIVE_PROTOCOLS.get(cli, []):
                raise Rejected(tr("未知原生协议", "Unknown native protocol"))
            old = self.sessions.get(key)
            if old:
                if (old.config["cli"], old.config["cwd"]) != (cli, cwd): raise Rejected(tr("会话归属不可变更", "Session ownership cannot be changed"))
                if native and old.config.get("nativeId") and native != old.config["nativeId"]: raise Rejected(tr("原生会话身份不匹配", "Native session identity mismatch"))
                if p.get("nativeProtocol") and p["nativeProtocol"] != old.config.get("nativeProtocol", "antigravity-acp" if cli == "Antigravity" else None):
                    raise Rejected(tr("原生协议身份不可变更", "Native protocol identity cannot be changed"))
                if not old.close_pending:
                    if not old.released and (old.data.get("connecting") or (old.data["connected"] and old.peer and not old.peer.closed)):
                        old.touch()
                        return old
                    if old.peer and old.peer.proc.poll() is None and not getattr(old.peer, "reconnectable", False):
                        raise Rejected(tr("旧 CLI 进程仍存活但协议已断开；请在终端核对，不能启动第二个执行进程", "Previous CLI process is still alive with disconnected protocol; check in terminal instead of starting a second process"))
            path = self.directory / (key + ".json")
            config = json.loads(path.read_text()) if path.exists() else dict(p)
            had_saved_protocol = bool(config.get("nativeProtocol"))
            if path.exists() and p.get("nativeProtocol") and p["nativeProtocol"] != config.get("nativeProtocol"):
                raise Rejected(tr("已有会话原生协议不可变更", "Existing session native protocol cannot be changed"))
            if not path.exists() and not native and not config.get("nativeProtocol") and cli in ("pi", "Grok Build", "Claude Code"):
                protocol, fallback_notice = probed or default_new_protocol(cli)
                config["nativeProtocol"] = protocol
                if fallback_notice:
                    config["protocolFallbackNotice"] = fallback_notice
            kimi_fallback_allowed = cli == "Kimi Code" and not p.get("nativeProtocol") and not had_saved_protocol
            agy_native_fallback_allowed = False
            if native and not path.exists() and config.get("nativeProtocol", "").endswith(("-sdk-v1", "-leader-v1")):
                raise Rejected(tr("该原生双端入口仅连接本 App 已保存的执行宿主；不能另起相同 ID 的第二个进程", "This native dual-end entry only attaches to an execution host saved by Luma; cannot launch a second process with the same ID"))
            config["ownerDirectory"] = str(self.directory / (key + ".native"))
            if cli == "Kimi Code" and config.get("nativeProtocol") in (None, KIMI_WEB_PROTOCOL):
                from .kimi_web import KimiWebSession
                adapter = KimiWebSession
            elif cli == "pi" and config.get("nativeProtocol") == "pi-native-sdk-v1":
                from .pi_native import PiNativeSession
                adapter = PiNativeSession
            elif cli == "Claude Code" and config.get("nativeProtocol") == CLAUDE_PTY_PROTOCOL:
                from .claude_pty import ClaudePtySession
                adapter = ClaudePtySession
            elif cli == "Antigravity":
                fresh_new = not path.exists() and not old and not native
                renegotiating_new = (
                    bool(config.get("protocolNegotiating"))
                    and not had_saved_protocol
                    and not native
                    and not config.get("nativeId")
                    and not config.get("creationUnknown")
                )
                agy_native_fallback_allowed = (
                    not p.get("nativeProtocol")
                    and not had_saved_protocol
                    and (fresh_new or renegotiating_new)
                    and bool(agy_native_capable)
                )
                if agy_native_fallback_allowed:
                    config["protocolNegotiating"] = True
                    from .antigravity_native import AntigravityNativeSession
                    adapter = AntigravityNativeSession
                else:
                    if fresh_new or renegotiating_new:
                        protocol = config.get("nativeProtocol") or AGY_ACP_PROTOCOL
                    else:
                        protocol = config.get("nativeProtocol") or ("antigravity-acp" if path.exists() or old or native else AGY_ACP_PROTOCOL)
                    if protocol not in (AGY_NATIVE_PROTOCOL, "antigravity-acp", AGY_PROTOCOL, AGY_ACP_PROTOCOL): raise Rejected(tr("未知 Antigravity 原生协议", "Unknown Antigravity native protocol"))
                    if p.get("nativeProtocol") and p["nativeProtocol"] != protocol: raise Rejected(tr("原生协议身份不可变更", "Native protocol identity cannot be changed"))
                    config["nativeProtocol"] = protocol
                    config.pop("protocolNegotiating", None)
                    if protocol == AGY_NATIVE_PROTOCOL:
                        from .antigravity_native import AntigravityNativeSession
                        adapter = AntigravityNativeSession
                    elif protocol == AGY_ACP_PROTOCOL:
                        from .antigravity_agy_acp import AntigravityAgyAcpSession
                        adapter = AntigravityAgyAcpSession
                    elif protocol == AGY_PROTOCOL:
                        from .antigravity_cli import AntigravityCliSession
                        adapter = AntigravityCliSession
                    else:
                        adapter = ADAPTERS[cli]
            else:
                adapter = ADAPTERS[cli]
            if (config["cli"], config["cwd"]) != (cli, cwd): raise Rejected(tr("会话索引与原有运行环境不符", "Session record does not match existing runtime environment"))
            if config.get("nativeId") and native and native != config["nativeId"]: raise Rejected(tr("原生会话身份不匹配", "Native session identity mismatch"))
            identity = config.get("nativeId") or native
            if identity: config["nativeId"] = identity
            for other_key, other in self.sessions.items():
                same_protocol = cli != "Antigravity" or other.config.get("nativeProtocol", "antigravity-acp") == config.get("nativeProtocol")
                if same_protocol and other_key != key and identity and other.config["cli"] == cli and other.config.get("nativeId") == identity:
                    if other.data.get("connecting") or (other.peer and other.peer.proc.poll() is None):
                        raise Rejected(tr("该原生会话已在此服务接入，请打开已有会话", "This native session is already attached here; open the existing session"))
            if identity:
                for other_path in self.directory.glob("*.json"):
                    if other_path == path: continue
                    try: other_config = json.loads(other_path.read_text())
                    except (OSError, ValueError): continue
                    if other_config.get("cli") != cli or other_config.get("nativeId") != identity or not other_config.get("nativeOwner"): continue
                    same_protocol = cli != "Antigravity" or other_config.get("nativeProtocol", "antigravity-acp") == config.get("nativeProtocol")
                    if same_protocol and recorded_owner_alive(other_config) is not False:
                        raise Rejected(tr("该原生会话仍由已有记录的原生宿主持有，请打开已有会话；不能启动第二个执行进程", "This native session is still held by a recorded native host; open the existing session instead of starting a second process"))
            config["browserConfig"] = p.get("browserConfig", config.get("browserConfig", ""))
            if p.get("standby") is True and cli == "Antigravity":
                self._agy_standby_enabled = True
                self._agy_standby_last_client_ts = time.monotonic()
            elif cli == "Antigravity" and self._agy_standby_enabled:
                self._agy_standby_last_client_ts = time.monotonic()
            save_lock = self.save_locks.setdefault(key, threading.RLock())
            save_token = self.save_tokens.setdefault(key, object())
            def save():
                with save_lock:
                    if self.save_tokens.get(key) is not save_token:
                        raise Conflict(tr("会话连接已失效，已拒绝写回旧状态", "Session connection is stale; refused to write back old state"))
                    _write_json_atomic(path, config)
            def _register_session_locked():
                try:
                    save()
                    created = adapter(config, save)
                    created.diag = self.diag
                    created._watch_notify = lambda sid=key: self.notify_watch(sid)
                    if hasattr(created, "attach_hook_manager"):
                        created.attach_hook_manager(self)
                    created.touch()
                    created.update(connecting=True, **({"nativeProtocol": config["nativeProtocol"]} if config.get("nativeProtocol") else {}))
                    self.sessions[key] = created
                    return created
                except Exception:
                    if key not in self.sessions:
                        self._release_observer_lock(key)
                    raise
            self._acquire_observer_lock(key)
            if old:
                self.retiring.add(key)
                retire_old = old
            else:
                session = _register_session_locked()
        if retire_old is not None:
            try:
                retire_old.retire_observer()
            except BaseException:
                with self.lock:
                    self.retiring.discard(key)
                raise
            try:
                with self.lock:
                    if self.shutting_down or key in self.destroying:
                        raise Conflict(tr("会话正在关闭或销毁，请重试", "Session is closing or being destroyed; retry"))
                    if self.sessions.get(key) is retire_old:
                        del self.sessions[key]
                    session = _register_session_locked()
            finally:
                with self.lock:
                    self.retiring.discard(key)
        is_agy_acp = cli == "Antigravity" and config.get("nativeProtocol") == "antigravity-agy-acp"
        with self.lock:
            self.active_connects += 1
            if is_agy_acp:
                self._agy_active_connects += 1
            self.touch()
        def establish():
            nonlocal session
            try:
                if kimi_fallback_allowed:
                    from .kimi_web_transport import KimiWebIncompatible
                    try:
                        session.connect()
                    except KimiWebIncompatible:
                        if session.peer:
                            try:
                                session.peer.close()
                            except Exception as close_exc:
                                session.diagnostic("connect-close-failed", close_exc)
                        notice = tr("当前 Kimi Web 协议不兼容，已自动回退到 ACP 协议。", "Current Kimi Web protocol is incompatible; automatically fell back to ACP.")
                        config["nativeProtocol"] = "kimi-acp"
                        config["protocolFallbackNotice"] = notice
                        save()
                        from .kimi import KimiSession
                        fallback = KimiSession(config, save)
                        fallback.diag = self.diag
                        fallback._watch_notify = lambda sid=key: self.notify_watch(sid)
                        fallback.touch()
                        fallback.update(connecting=True, nativeProtocol="kimi-acp", permissionNotice=notice)
                        with self.lock:
                            if self.sessions.get(key) is session:
                                self.sessions[key] = fallback
                        session = fallback
                        session.connect()
                elif agy_native_fallback_allowed:
                    from .antigravity_native_transport import AgyNativeIncompatible
                    try:
                        session.connect()
                    except AgyNativeIncompatible:
                        if session.peer:
                            try:
                                session.peer.close()
                            except Exception as close_exc:
                                session.diagnostic("connect-close-failed", close_exc)
                        notice = tr("当前 Antigravity 原生服务不可用，已自动回退到 ACP 兼容协议。", "Antigravity native server is unavailable; automatically fell back to ACP.")
                        config["nativeProtocol"] = AGY_ACP_PROTOCOL
                        config.pop("protocolNegotiating", None)
                        config["protocolFallbackNotice"] = notice
                        save()
                        from .antigravity_agy_acp import AntigravityAgyAcpSession
                        fallback = AntigravityAgyAcpSession(config, save)
                        fallback.diag = self.diag
                        fallback._watch_notify = lambda sid=key: self.notify_watch(sid)
                        fallback.touch()
                        fallback.update(connecting=True, nativeProtocol=AGY_ACP_PROTOCOL, permissionNotice=notice)
                        with self.lock:
                            if self.sessions.get(key) is session:
                                self.sessions[key] = fallback
                        session = fallback
                        try:
                            session.connect()
                        except Exception:
                            if not config.get("nativeId") and not config.get("creationUnknown"):
                                config.pop("nativeProtocol", None)
                                config.pop("protocolFallbackNotice", None)
                                config["protocolNegotiating"] = True
                                try:
                                    save()
                                except Exception:
                                    pass
                            raise
                else:
                    session.connect()
                if config.get("initialTitle") and not config.get("initialTitleApplied") and session.data["capabilities"].get("rename"):
                    session.rename(config["initialTitle"])
                    config["initialTitleApplied"] = True; save()
                session.update(connecting=False)
                session.start_delivery_worker()
            except Exception as exc:
                session.diagnostic("connect-failed", exc)
                if session.peer:
                    try:
                        session.peer.close()
                    except Exception as close_exc:
                        session.diagnostic("connect-close-failed", close_exc)
                session.update(connected=False, connecting=False, error=str(exc))
                if not background:
                    with self.lock:
                        if self.sessions.get(key) is session:
                            del self.sessions[key]
                            self._release_observer_lock(key)
                    raise
            finally:
                session.touch()
                with self.lock:
                    self.active_connects = max(0, self.active_connects - 1)
                    if is_agy_acp:
                        self._agy_active_connects = max(0, self._agy_active_connects - 1)
                    self.touch()
        if background: threading.Thread(target=establish, daemon=True, name="LumaCliConnect").start()
        else: establish()
        return session

    def adopt_orphans(self):
        for path in sorted(self.directory.glob("*.json")):
            try: cfg = json.loads(path.read_text())
            except (OSError, ValueError): continue
            if not isinstance(cfg, dict) or (cfg.get("nativeOwner") or {}).get("kind") != "grok-leader": continue
            key = path.stem
            with self.lock:
                if key in self.sessions or self._has_remote_observer(key): continue
            if recorded_owner_alive(cfg) is not True: continue
            payload = {k: cfg[k] for k in ("cli", "cwd", "nativeId", "nativeProtocol", "browserConfig") if cfg.get(k)}
            payload["id"] = key
            try:
                with self.lock:
                    if key in self.sessions: continue
                    self.adopted.add(key)
                session = self.connect(payload, background=False, adopt=True)
            except Exception:
                with self.lock: self.adopted.discard(key)
                continue
            threading.Thread(target=self.release_adopted, args=(key, session), daemon=True, name="LumaAdoptRelease").start()

    def release_adopted(self, key, session):
        time.sleep(10)
        until = time.monotonic() + 120
        while time.monotonic() < until:
            with self.lock:
                if key not in self.adopted or self.sessions.get(key) is not session:
                    return
            if session.release_blocker() is None:
                try:
                    self.release(key, {"nativeId": session.config.get("nativeId"), "nativeProtocol": session.config.get("nativeProtocol")})
                except Conflict:
                    time.sleep(10)
                    continue
                except Exception:
                    with self.lock:
                        self.adopted.discard(key)
                    return
                with self.lock:
                    self.adopted.discard(key)
                return
            time.sleep(10)
        try:
            with self.lock:
                if key not in self.adopted or self.sessions.get(key) is not session or session.data.get("running"):
                    return
            session.retire_observer()
            with self.lock:
                if self.sessions.get(key) is session:
                    del self.sessions[key]
                    self._release_observer_lock(key)
        except Conflict:
            return
        except Exception:
            with self.lock:
                self.adopted.discard(key)
        else:
            with self.lock:
                self.adopted.discard(key)

    def release_all_idle(self, deadline):
        with self.lock: candidates = list(self.sessions.items())
        def one(sess):
            try:
                if sess.release_blocker() is None:
                    sess.release_resources(sess.config.get("nativeId"), sess.config.get("nativeProtocol"))
            except Exception: pass
        threads = [threading.Thread(target=one, args=(sess,), daemon=True) for _, sess in candidates]
        for t in threads: t.start()
        for t in threads: t.join(max(0, deadline - time.monotonic()))
        if (self.directory / ".kimi-web" / "gateway.json").exists():
            from .kimi_web_transport import reap_idle_kimi_gateway
            reap_idle_kimi_gateway(self.directory, 0)
        if (self.directory / ".agy-native" / "gateway.json").exists():
            from .antigravity_native_transport import close_agy_native_gateway
            close_agy_native_gateway(self.directory)
        if self._agy_standby_enabled:
            from .antigravity_agy_acp import close_agy_standby
            close_agy_standby(self.directory)

    def reap_detached_owners(self, max_client_idle_sec):
        with self.reap_lock:
            seen_instances = set()
            for path in sorted(self.directory.glob("*.json")):
                key = path.stem
                try:
                    cfg = json.loads(path.read_text())
                except (OSError, ValueError):
                    continue
                if not isinstance(cfg, dict) or not isinstance(cfg.get("nativeOwner"), dict):
                    continue
                instance_id = cfg["nativeOwner"].get("instanceId")
                with self.lock:
                    if key in self.sessions or key in self.observer_locks or key in self.destroying or key in self.retiring:
                        if isinstance(instance_id, str) and instance_id:
                            self.detached_owner_idle.pop(instance_id, None)
                        continue
                reap_handle = self._open_and_flock(key, fcntl.LOCK_EX, retries=1)
                if reap_handle is None:
                    if isinstance(instance_id, str) and instance_id:
                        self.detached_owner_idle.pop(instance_id, None)
                    continue
                try:
                    with self.lock:
                        if key in self.sessions or key in self.observer_locks or key in self.destroying or key in self.retiring:
                            if isinstance(instance_id, str) and instance_id:
                                self.detached_owner_idle.pop(instance_id, None)
                            continue
                        save_lock = self.save_locks.setdefault(key, threading.RLock())
                    if isinstance(instance_id, str) and instance_id:
                        seen_instances.add(instance_id)
                    if not reap_recorded_owner(cfg, max_client_idle_sec, self.detached_owner_idle):
                        continue
                    with save_lock:
                        if not path.exists():
                            continue
                        try:
                            latest = json.loads(path.read_text())
                        except (OSError, ValueError):
                            continue
                        if not isinstance(latest, dict):
                            continue
                        latest_owner = latest.get("nativeOwner")
                        if not isinstance(latest_owner, dict) or latest_owner.get("instanceId") != instance_id:
                            continue
                        latest.pop("nativeOwner", None)
                        _write_json_atomic(path, latest)
                finally:
                    self._release_flock_handle(key, reap_handle, unlink=True)
            for stale in [k for k in list(self.detached_owner_idle) if k not in seen_instances]:
                self.detached_owner_idle.pop(stale, None)
            if (self.directory / ".kimi-web" / "gateway.json").exists():
                from .kimi_web_transport import reap_idle_kimi_gateway
                reap_idle_kimi_gateway(self.directory, max_client_idle_sec)
            if (self.directory / ".agy-native" / "gateway.json").exists():
                from .antigravity_native_transport import reap_idle_agy_native_gateway
                agy_ttl = 0 if max_client_idle_sec <= 0 else (max_client_idle_sec if max_client_idle_sec < 300 else None)
                reap_idle_agy_native_gateway(self.directory, agy_ttl)
            if self._agy_standby_enabled:
                from .antigravity_agy_acp import reap_idle_agy_standby
                reap_idle_agy_standby(self.directory, self._agy_standby_last_client_ts)

    def has_live_detached_owners(self):
        if self._agy_standby_enabled:
            from .antigravity_agy_acp import has_live_agy_standby
            if has_live_agy_standby(self.directory):
                return True
        if (self.directory / ".agy-native" / "gateway.json").exists():
            from .antigravity_native_transport import has_live_agy_native_gateway
            if has_live_agy_native_gateway(self.directory):
                return True
        if (self.directory / ".kimi-web" / "gateway.json").exists():
            from .kimi_web_transport import has_live_kimi_gateway
            if has_live_kimi_gateway(self.directory):
                return True
        for path in sorted(self.directory.glob("*.json")):
            key = path.stem
            if self._has_remote_observer(key):
                continue
            try:
                cfg = json.loads(path.read_text())
            except (OSError, ValueError):
                continue
            if isinstance(cfg, dict) and isinstance(cfg.get("nativeOwner"), dict) and recorded_owner_alive(cfg) is True:
                return True
        return False

    def get(self, key):
        with self.lock:
            self.touch()
            if key not in self.sessions: raise Conflict(tr("会话运行资源尚未连接，请使用原会话身份重新连接", "Session runtime resources not attached; reconnect using original session identity"))
            session = self.sessions[key]
            session.touch()
            return session

    def peek(self, key):
        with self.lock:
            if key not in self.sessions: raise Conflict(tr("会话运行资源尚未连接，请使用原会话身份重新连接", "Session runtime resources not attached; reconnect using original session identity"))
            return self.sessions[key]

    def _has_live_antigravity_acp_session(self):
        with self.lock:
            if self._agy_active_connects > 0:
                return True
            for sess in self.sessions.values():
                if (sess.config.get("cli") == "Antigravity"
                        and sess.config.get("nativeProtocol") == "antigravity-agy-acp"
                        and not sess.released
                        and not sess.close_pending):
                    return True
        return False

    def _infer_agy_standby_target(self, cwd_hint=None, skip_hint=None):
        cwd = cwd_hint if isinstance(cwd_hint, str) and cwd_hint else ""
        if isinstance(skip_hint, bool) and cwd:
            return skip_hint, cwd
        candidates = []
        for path in self.directory.glob("*.json"):
            try:
                st = path.stat()
                cfg = json.loads(path.read_text())
            except (OSError, ValueError):
                continue
            if not isinstance(cfg, dict) or cfg.get("cli") != "Antigravity":
                continue
            proto = cfg.get("nativeProtocol")
            if proto and proto != "antigravity-agy-acp":
                continue
            candidates.append((st.st_mtime_ns, cfg))
        if candidates:
            _, latest = max(candidates, key=lambda item: item[0])
            inferred_skip = bool(latest["skipPermissions"]) if "skipPermissions" in latest else (
                latest.get("selectedPermission") == "always-proceed"
                or (not latest.get("nativeId") and latest.get("permission") == "always-proceed")
            )
            inferred_cwd = cwd or (latest.get("cwd") if isinstance(latest.get("cwd"), str) and latest.get("cwd") else "/workspace")
            return (skip_hint if isinstance(skip_hint, bool) else inferred_skip), inferred_cwd
        return (bool(skip_hint) if isinstance(skip_hint, bool) else False), (cwd or "/workspace")

    def _maybe_refill_agy_standby(self, released_session):
        if released_session.config.get("cli") != "Antigravity" or released_session.config.get("nativeProtocol") != "antigravity-agy-acp":
            return
        with self.lock:
            if not self._agy_standby_enabled or self.shutting_down:
                return
            last_client_ts = self._agy_standby_last_client_ts
        if self._has_live_antigravity_acp_session():
            return
        from .antigravity_agy_acp import agy_standby_ttl_sec, prewarm_agy_standby
        ttl = agy_standby_ttl_sec()
        if ttl <= 0 or (time.monotonic() - last_client_ts) >= ttl:
            return
        skip = released_session._saved_skip_permissions() if hasattr(released_session, "_saved_skip_permissions") else False
        cwd = released_session.config.get("cwd") or "/workspace"
        prewarm_agy_standby(self.directory, cwd=cwd, skip_permissions=skip, replace=False, client_ts=last_client_ts)

    def prewarm(self, payload):
        cli = payload.get("cli") if isinstance(payload, dict) else None
        if cli != "Antigravity" or "Antigravity" not in ADAPTERS:
            return {"prewarmed": False}
        now = time.monotonic()
        if payload.get("nativeProtocol") != AGY_ACP_PROTOCOL:
            from .antigravity_native_transport import prewarm_agy_native_gateway, probe_agy_native
            if prewarm_agy_native_gateway(self.directory):
                return {"prewarmed": True, "nativeGateway": True}
            if probe_agy_native():
                return {"prewarmed": False, "nativeGateway": False}
        with self.lock:
            if self.shutting_down:
                return {"prewarmed": False}
            self._agy_standby_enabled = True
            self._agy_standby_last_client_ts = now
        replace = bool(payload.get("replace"))
        from .antigravity_agy_acp import prewarm_agy_standby, _standby_pool_for
        pool = _standby_pool_for(self.directory, create=True)
        with pool.lock:
            pool.last_client_ts = max(pool.last_client_ts, now)
        if not replace and self._has_live_antigravity_acp_session():
            return {"prewarmed": False, "reason": "session_active"}
        skip_raw = payload.get("skipPermissions")
        skip_hint = skip_raw if isinstance(skip_raw, bool) else None
        cwd_hint = payload.get("cwd") if isinstance(payload.get("cwd"), str) else None
        skip, cwd = self._infer_agy_standby_target(cwd_hint=cwd_hint, skip_hint=skip_hint)
        started = prewarm_agy_standby(self.directory, cwd=cwd, skip_permissions=skip, replace=replace, client_ts=now)
        return {"prewarmed": bool(started), "skipPermissions": skip, "cwd": cwd}

    def release(self, key, payload):
        with self.lock:
            self.touch()
            session = self.get(key)
        result = session.release_resources(payload.get("nativeId"), payload.get("nativeProtocol"))
        with self.lock:
            if self.sessions.get(key) is session:
                del self.sessions[key]
                self._release_observer_lock(key)
            self.touch()
        self._maybe_refill_agy_standby(session)
        self.notify_watch()
        return result

    @staticmethod
    def _normalize_cwd(value):
        if not isinstance(value, str):
            return ""
        text = value.strip()
        if not text:
            return ""
        collapsed = re.sub(r"/+", "/", text)
        return collapsed.rstrip("/") if len(collapsed) > 1 else collapsed

    def destroy(self, key, payload=None):
        if not re.fullmatch(r"[a-zA-Z0-9_-]{1,128}", key): raise Rejected(tr("无效本地会话标识", "Invalid local session ID"))
        body = payload if isinstance(payload, dict) else {}
        delete_state = bool(body.get("deleteState"))
        check_native = "expectedNativeId" in body
        raw_expected_native = body.get("expectedNativeId") if check_native else ""
        if check_native and raw_expected_native is not None and not isinstance(raw_expected_native, str):
            raise Rejected(tr("无效预期原生会话标识", "Invalid expected native session ID"))
        expected_native = (raw_expected_native or "") if check_native else ""
        check_cwd = "expectedCwd" in body and body.get("expectedCwd") is not None
        expected_cwd = ""
        if check_cwd:
            raw_expected_cwd = body.get("expectedCwd")
            expected_cwd = self._normalize_cwd(raw_expected_cwd) if isinstance(raw_expected_cwd, str) else ""
            if not expected_cwd:
                raise Rejected(tr("无效预期工作目录", "Invalid expected workspace"))
        reject_creation_unknown = bool(body.get("rejectCreationUnknown"))
        guarded = check_native or check_cwd or reject_creation_unknown
        path = self.directory / (key + ".json")
        reap_handle = None
        had_session = False
        removed_session = False
        destroyed = False
        session = None
        with self.lock:
            self.touch()
            if self.shutting_down or key in self.destroying or key in self.retiring:
                raise Conflict(tr("会话正在关闭或销毁，请重试", "Session is closing or being destroyed; retry"))
            self.destroying.add(key)
            session = self.sessions.get(key)
            had_session = session is not None or key in self.observer_locks
        try:
            if not had_session:
                reap_handle = self._open_and_flock(key, fcntl.LOCK_EX, retries=3, delay=0.002)
                if reap_handle is None:
                    raise Conflict(tr("该会话正由另一 CLI 桥服务观察", "Session is currently observed by another CLI bridge service"))
            @contextlib.contextmanager
            def _lock_guard_scope(sess, s_lock):
                if sess is not None:
                    with sess.lock:
                        if s_lock is not None:
                            with s_lock:
                                yield
                        else:
                            yield
                elif s_lock is not None:
                    with s_lock:
                        yield
                else:
                    yield
            def _read_recorded_state():
                try:
                    raw = path.read_text(encoding="utf-8")
                except FileNotFoundError:
                    return False, None, None
                except OSError as exc:
                    return True, None, exc
                try:
                    parsed = json.loads(raw)
                except ValueError as exc:
                    return True, None, exc
                if not isinstance(parsed, dict):
                    return True, None, ValueError("invalid session state")
                return True, parsed, None
            def _check_guard(cfg):
                if not isinstance(cfg, dict):
                    raise Conflict(tr("原会话状态文件损坏或无法读取，已拒绝销毁原会话状态", "Session state file is unreadable or corrupt; refused to destroy session state"))
                if reject_creation_unknown and bool(cfg.get("creationUnknown")):
                    raise Conflict(tr("上次原生创建结果未知，已拒绝销毁原会话状态", "Previous native creation result is unknown; refused to destroy session state"))
                if check_native:
                    raw_native = cfg.get("nativeId")
                    if raw_native is not None and not isinstance(raw_native, str):
                        raise Conflict(tr("原会话状态文件损坏或无法读取，已拒绝销毁原会话状态", "Session state file is unreadable or corrupt; refused to destroy session state"))
                    actual_native = raw_native or ""
                    if actual_native != expected_native:
                        raise Conflict(tr("原生会话身份已变化，已拒绝销毁原会话状态", "Native session identity changed; refused to destroy session state"))
                if check_cwd:
                    raw_cwd = cfg.get("cwd")
                    actual_cwd = self._normalize_cwd(raw_cwd) if isinstance(raw_cwd, str) else ""
                    if not actual_cwd or actual_cwd != expected_cwd:
                        raise Conflict(tr("原会话工作目录缺失或已变化，已拒绝销毁原会话状态", "Session workspace is missing or changed; refused to destroy session state"))
            def _verify_guarded_state():
                exists, state_cfg, read_err = _read_recorded_state()
                if exists and read_err is not None:
                    raise Conflict(tr("原会话状态文件损坏或无法读取，已拒绝销毁原会话状态", "Session state file is unreadable or corrupt; refused to destroy session state"))
                if not exists and session is None and (self.directory / (key + ".native")).exists():
                    raise Conflict(tr("仅剩原生会话残留，无法核验归属，已拒绝销毁", "Only native session residue remains and ownership cannot be verified; refused to destroy"))
                if session is not None:
                    _check_guard(session.config)
                if exists:
                    _check_guard(state_cfg)
                return exists, state_cfg
            recorded = None
            if guarded:
                with self.lock:
                    guard_lock = self.save_locks.setdefault(key, threading.RLock())
                with _lock_guard_scope(session, guard_lock):
                    _, recorded = _verify_guarded_state()
            else:
                _, recorded, _ = _read_recorded_state()
            with self.lock:
                self.save_tokens.pop(key, None)
                if session is not None and self.sessions.get(key) is session:
                    self.sessions.pop(key, None)
                    removed_session = True
                elif had_session and key in self.observer_locks and key not in self.sessions:
                    removed_session = True
            if session is not None:
                session.destroy_resources()
            elif recorded:
                stop_recorded_owner(recorded)
            with self.lock:
                save_lock = self.save_locks.get(key) if (delete_state and not guarded) else self.save_locks.setdefault(key, threading.RLock())
            if delete_state:
                with _lock_guard_scope(session if guarded else None, save_lock):
                    if guarded:
                        _verify_guarded_state()
                    path.unlink(missing_ok=True)
                    path.with_suffix(".tmp").unlink(missing_ok=True)
                    for tmp_file in self.directory.glob(f".{path.name}.*.tmp"):
                        try:
                            tmp_file.unlink(missing_ok=True)
                        except OSError:
                            pass
                with self.lock:
                    if self.save_locks.get(key) is save_lock:
                        self.save_locks.pop(key, None)
                native_dir = self.directory / (key + ".native")
                if not native_dir.is_symlink():
                    import shutil
                    shutil.rmtree(native_dir, ignore_errors=True)
            elif (guarded or isinstance(recorded, dict)) and path.exists():
                with _lock_guard_scope(session if guarded else None, save_lock):
                    if guarded:
                        exists, latest = _verify_guarded_state()
                    else:
                        exists, latest, read_err = _read_recorded_state()
                        if read_err is not None:
                            latest = None
                    if exists and isinstance(latest, dict) and "nativeOwner" in latest:
                        latest.pop("nativeOwner", None)
                        _write_json_atomic(path, latest)
            destroyed = True
            return {"destroyed": True, "id": key}
        finally:
            if removed_session:
                self._release_observer_lock(key, unlink=delete_state and destroyed)
            elif reap_handle is not None:
                self._release_flock_handle(key, reap_handle, unlink=delete_state and destroyed)
            with self.lock:
                self.destroying.discard(key)
                self.touch()

_USER_CLI_BIN_DIRS = (
    ".local/share/pnpm/bin",
    ".local/bin",
    ".kimi-code/bin",
    ".opencode/bin",
    ".grok/bin",
    ".qoder/bin",
    ".codebuddy/bin",
    ".cargo/bin",
    ".bun/bin",
)

def _ensure_user_cli_path():
    home = Path.home()
    entries = [p for p in os.environ.get("PATH", "").split(os.pathsep) if p]
    seen = set(entries)
    added = [str(home / rel) for rel in _USER_CLI_BIN_DIRS if str(home / rel) not in seen]
    if added:
        os.environ["PATH"] = os.pathsep.join([*entries, *added])

def serve(port, password_file, directory, manager=None):
    _ensure_user_cli_path()
    token = Path(password_file).read_text().strip()
    if len(token) < 32: raise ValueError("private capability token is missing")
    manager = manager or Manager(directory)
    idle_exit_sec = int(os.environ.get("LUMA_BRIDGE_IDLE_EXIT_SEC", "300"))
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        def log_message(self, *args): pass
        def reply(self, status, value):
            data = json.dumps(value, ensure_ascii=False).encode()
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            try: self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError): pass
        def handle_request(self):
            path = urlparse(self.path).path
            if self.command == "POST" and path.startswith("/hooks/"):
                if self.headers.get("Origin"):
                    self.close_connection = True; self.reply(403, {"message": "Origin rejected"}); return
                _dispatch_hook_post(self, manager, path, self.reply)
                return
            auth_header = self.headers.get("Authorization", "").encode("utf-8", "surrogateescape")
            expected_header = ("Bearer " + token).encode("utf-8")
            if self.headers.get("Origin") or not hmac.compare_digest(auth_header, expected_header):
                self.close_connection = True; self.reply(401, {"message": "Authentication required"}); return
            lang_header = self.headers.get("X-Luma-Lang")
            if lang_header:
                set_lang(lang_header)
            trace_header = diagnostics.valid_header_token(self.headers.get("X-Luma-Diag-Trace"))
            attempt_header = diagnostics.valid_header_token(self.headers.get("X-Luma-Diag-Attempt"))
            diag_ctx = diagnostics.request_context(trace_header, attempt_header)
            diag_ctx.__enter__()
            is_watch_events = self.command == "GET" and path == "/watch/events"
            is_diag_events = self.command == "GET" and path == "/diagnostics/events"
            watch_peek = (self.command == "GET" and self.headers.get("X-Luma-Watch") == "1") or is_watch_events or is_diag_events
            if not watch_peek:
                with manager.lock:
                    manager.active_requests += 1
                    manager.touch()
            try:
                if self.command == "GET" and path == "/health":
                    self.reply(200, {"protocol": 1, "deliveryProtocol": 2, "queueTakebackProtocol": 1, "conditionalDestroyProtocol": 1,
                        "deltaSyncProtocol": 1, "subagentDetailProtocol": 1,
                        "diagProtocol": diagnostics.DIAG_PROTOCOL, "bridgeRun": manager.diag_run,
                        "clis": list(ADAPTERS), "nativeProtocols": NATIVE_PROTOCOLS, "carrierRevision": carrier_revision()}); return
                if is_diag_events:
                    query = parse_qs(urlparse(self.path).query)
                    def _query_int(name, default):
                        raw = query.get(name, [None])[0]
                        if raw is None:
                            return default
                        try:
                            return int(raw)
                        except (TypeError, ValueError):
                            return default
                    after = _query_int("after", 0)
                    limit = _query_int("limit", diagnostics.DEFAULT_LIMIT)
                    self.reply(200, manager.diag.snapshot(after, limit)); return
                if is_watch_events:
                    self.close_connection = True
                    query = parse_qs(urlparse(self.path).query)
                    session_filter = query.get("session", [None])[0]
                    keepalive_interval = min(30.0, max(0.5, idle_exit_sec / 3.0)) if idle_exit_sec > 0 else 30.0
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-cache")
                    self.send_header("Connection", "close")
                    self.end_headers()
                    if session_filter:
                        manager.add_session_watcher(session_filter)
                    try:
                        self.wfile.write(b": ok\n\n")
                        self.wfile.flush()
                        with manager._watch_cond:
                            last_seq = (
                                manager._watch_session_seqs.get(session_filter, 0)
                                if session_filter
                                else manager._watch_seq
                            )
                        deadline = time.monotonic() + 300.0
                        while not manager.shutting_down and time.monotonic() < deadline:
                            with manager._watch_cond:
                                cur_seq = (
                                    manager._watch_session_seqs.get(session_filter, 0)
                                    if session_filter
                                    else manager._watch_seq
                                )
                                if cur_seq == last_seq and not manager.shutting_down:
                                    manager._watch_cond.wait(timeout=keepalive_interval)
                                    cur_seq = (
                                        manager._watch_session_seqs.get(session_filter, 0)
                                        if session_filter
                                        else manager._watch_seq
                                    )
                            if manager.shutting_down:
                                break
                            if cur_seq != last_seq:
                                last_seq = cur_seq
                                self.wfile.write(f"data: {cur_seq}\n\n".encode("ascii"))
                                self.wfile.flush()
                            elif session_filter:
                                self.wfile.write(b": keepalive\n\n")
                                self.wfile.flush()
                            if session_filter:
                                manager.touch_watched_session(session_filter)
                    except OSError:
                        pass
                    finally:
                        if session_filter:
                            manager.remove_session_watcher(session_filter)
                    return
                payload = {}
                if self.command == "POST":
                    length = int(self.headers.get("Content-Length", "0"))
                    if not 0 < length <= 32 * 1024 * 1024:
                        self.close_connection = True
                        raise Rejected(tr("请求大小无效", "Invalid request size"))
                    payload = json.loads(self.rfile.read(length))
                if path == "/prewarm" and self.command == "POST":
                    self.reply(200, manager.prewarm(payload)); return
                if path == "/sessions/connect" and self.command == "POST":
                    session = manager.connect(payload, background=True)
                    query = parse_qs(urlparse(self.path).query)
                    sub_summaries = query.get("subagentSummaries", ["0"])[0] == "1"
                    delta_flag = query.get("delta", ["0"])[0] == "1"
                    result = session.snapshot(delta=delta_flag, subagent_summaries=sub_summaries)
                else:
                    parts = path.strip("/").split("/")
                    if len(parts) not in (2, 3, 4) or parts[0] != "sessions": raise Rejected(tr("未知接口", "Unknown endpoint"))
                    if self.command == "GET" and len(parts) == 4 and parts[2] == "subagents":
                        agent_id = unquote(parts[3])
                        if not agent_id or len(agent_id) > 160 or "/" in agent_id or "\\" in agent_id:
                            raise Rejected(tr("无效子代理标识", "Invalid subagent ID"))
                        session = manager.peek(parts[1]) if watch_peek else manager.get(parts[1])
                        query = parse_qs(urlparse(self.path).query)
                        after = query.get("after", [None])[0]
                        result = session.read_subagent(agent_id, after=int(after) if after is not None else None)
                    elif len(parts) == 4:
                        raise Rejected(tr("未知接口", "Unknown endpoint"))
                    elif self.command == "POST" and len(parts) == 3 and parts[2] == "release":
                        self.reply(200, manager.release(parts[1], payload)); return
                    elif self.command == "POST" and len(parts) == 3 and parts[2] == "destroy":
                        self.reply(200, manager.destroy(parts[1], payload)); return
                    elif self.command == "GET" and len(parts) == 2:
                        session = manager.peek(parts[1]) if watch_peek else manager.get(parts[1])
                        query = parse_qs(urlparse(self.path).query)
                        after = query.get("after", [None])[0]
                        delta_flag = query.get("delta", ["0"])[0] == "1"
                        rows_after_raw = query.get("rowsAfter", [None])[0]
                        base_instance = query.get("baseInstance", [None])[0]
                        sub_summaries = query.get("subagentSummaries", ["0"])[0] == "1"
                        result = session.snapshot(
                            int(after) if after is not None else None,
                            touch=not watch_peek,
                            delta=delta_flag,
                            rows_after=int(rows_after_raw) if rows_after_raw is not None else None,
                            base_instance=base_instance,
                            subagent_summaries=sub_summaries,
                        )
                    else:
                        session = manager.get(parts[1])
                        if self.command == "POST" and len(parts) == 3:
                            try: outcome = session.action(parts[2], payload) or {}
                            except Exception as exc:
                                session.diagnostic("action-failed", exc); raise
                            query = parse_qs(urlparse(self.path).query)
                            sub_summaries = query.get("subagentSummaries", ["0"])[0] == "1"
                            result = {**session.snapshot(subagent_summaries=sub_summaries), **outcome}
                        else: raise Rejected(tr("请求方法错误", "Method not allowed"))
                self.reply(200, result)
            except Conflict as exc: self.reply(409, {"message": str(exc), "rejected": True})
            except Rejected as exc: self.reply(422, {"message": str(exc), "rejected": True})
            except Exception as exc: self.reply(500, {"message": str(exc), "rejected": False})
            finally:
                diag_ctx.__exit__(None, None, None)
                if not watch_peek:
                    with manager.lock:
                        manager.active_requests = max(0, manager.active_requests - 1)
                        manager.touch()
        do_GET = handle_request
        do_POST = handle_request
    server = ThreadingHTTPServer(("127.0.0.1", int(port)), Handler)
    server.daemon_threads = True
    manager.hook_base_url = f"http://127.0.0.1:{server.server_address[1]}"
    if idle_exit_sec > 0:
        def idle_reaper():
            while True:
                time.sleep(min(15, max(1, idle_exit_sec // 4)))
                now = time.monotonic()
                with manager.lock:
                    if manager.active_connects > 0:
                        manager.touch()
                    candidates = [(sid, sess) for sid, sess in manager.sessions.items() if now - sess.last_activity >= idle_exit_sec]
                for sid, sess in candidates:
                    if time.monotonic() - sess.last_activity < idle_exit_sec:
                        continue
                    if manager.has_session_watcher(sid) or foreground_terminal_protects(sess.config):
                        sess.touch()
                        manager.touch()
                        continue
                    if sess.release_blocker() is not None:
                        continue
                    try:
                        if (not sess.close_pending
                                and not sess.data.get("connecting")
                                and not sess.data.get("connected")
                                and (not sess.peer or sess.peer.closed or sess.peer.proc.poll() is not None)):
                            sess.retire_observer()
                        else:
                            sess.release_resources(sess.config.get("nativeId"), sess.config.get("nativeProtocol"))
                        with manager.lock:
                            if manager.sessions.get(sid) is sess:
                                del manager.sessions[sid]
                                manager._release_observer_lock(sid)
                        manager._maybe_refill_agy_standby(sess)
                    except Exception:
                        pass
                try:
                    manager.reap_detached_owners(idle_exit_sec)
                except Exception:
                    pass
                with manager.lock:
                    if manager.sessions or manager.active_connects > 0 or manager.active_requests > 0:
                        continue
                    if time.monotonic() - manager.last_activity < idle_exit_sec:
                        continue
                try:
                    if manager.has_live_detached_owners():
                        continue
                except Exception:
                    continue
                with manager.lock:
                    if manager.sessions or manager.active_connects > 0 or manager.active_requests > 0:
                        continue
                    if time.monotonic() - manager.last_activity < idle_exit_sec:
                        continue
                    manager.shutting_down = True
                manager.notify_watch()
                server.shutdown()
                return
        threading.Thread(target=idle_reaper, daemon=True, name="LumaBridgeIdleReaper").start()
    term_event = threading.Event()
    def term_shutdown():
        term_event.wait()
        with manager.lock:
            manager.shutting_down = True
        manager.notify_watch()
        server.shutdown()
    threading.Thread(target=term_shutdown, daemon=True, name="LumaTermShutdown").start()
    def on_term(signum, frame):
        signal.signal(signal.SIGTERM, signal.SIG_DFL)
        term_event.set()
    signal.signal(signal.SIGTERM, on_term)
    def startup_housekeeping():
        manager.adopt_orphans()
        if idle_exit_sec > 0:
            try:
                manager.reap_detached_owners(idle_exit_sec)
            except Exception:
                pass
    threading.Thread(target=startup_housekeeping, daemon=True, name="LumaAdoptOrphans").start()
    try:
        server.serve_forever()
    finally:
        if term_event.is_set():
            try:
                manager.release_all_idle(time.monotonic() + 4)
            except Exception:
                pass
        server.server_close()
        manager.close()
