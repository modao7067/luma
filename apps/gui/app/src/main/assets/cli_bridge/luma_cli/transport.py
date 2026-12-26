import base64
import json
import os
import queue
import subprocess
import threading
import time
import uuid
from .i18n import tr
from .diagnostics import error_type as diag_error_type

class Rejected(Exception):
    pass

class RpcRejected(Rejected):
    def __init__(self, error):
        self.code = error.get("code")
        self.data = error.get("data")
        super().__init__(error.get("message", tr("CLI 拒绝操作", "CLI rejected operation")))

class Conflict(Rejected):
    pass

_SPAWN_QUEUE = queue.Queue()

def _process_spawner():
    while True:
        call, result = _SPAWN_QUEUE.get()
        try:
            result.put((True, call()))
        except BaseException as exc:
            result.put((False, exc))

threading.Thread(target=_process_spawner, daemon=True, name="LumaProcessHost").start()

def spawn_process(*args, **kwargs):
    cwd = kwargs.get("cwd")
    if isinstance(cwd, (str, os.PathLike)):
        cwd_str = os.fspath(cwd)
        if cwd_str:
            base_env = kwargs.get("env")
            merged = dict(os.environ if base_env is None else base_env)
            merged["PWD"] = cwd_str
            kwargs = {**kwargs, "env": merged}
    result = queue.Queue(maxsize=1)
    _SPAWN_QUEUE.put((lambda: subprocess.Popen(*args, **kwargs), result))
    ok, value = result.get()
    if ok:
        return value
    raise value

def start_stderr_drain(stream, diagnostic, name):
    def drain():
        while True:
            block = stream.read1(2048)
            if not block:
                break
            diagnostic.extend(block)
            del diagnostic[:-8192]
    thread = threading.Thread(target=drain, daemon=True, name=name)
    thread.start()
    return thread

class Peer:
    def __init__(self, argv, cwd, event, exited, env=None, waiting_for_user=lambda: False, diag_sink=None, diag_site=None):
        self.event, self.exited = event, exited
        self.waiting_for_user = waiting_for_user
        self.pending = {}
        self.lock = threading.RLock()
        self.write_lock = threading.Lock()
        self.chunks = None
        self.closed = False
        self.diag_sink = diag_sink
        self.diag_site = diag_site or "transport"
        self._diag_exit_recorded = False
        self.proc = spawn_process(argv, cwd=cwd, env=env, stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        self.diagnostic = bytearray()
        self._diag("process.start", phase="start", result="ok", site=self._diag_site_name("process"))
        self.stderr_thread = start_stderr_drain(self.proc.stderr, self.diagnostic, "LumaCliDiagnostic")

    def _diag_site_name(self, channel):
        return f"{getattr(self, 'diag_site', 'transport')}.{channel}"

    def _diag(self, event, **fields):
        sink = getattr(self, "diag_sink", None)
        if sink is None:
            return
        try:
            sink(event, **fields)
        except Exception:
            pass

    def _diag_process_exit(self, code):
        if getattr(self, "_diag_exit_recorded", False):
            return
        self._diag_exit_recorded = True
        fields = {"phase": "stop", "site": self._diag_site_name("process")}
        if isinstance(code, int):
            fields["exitCode"] = code
            fields["result"] = "ok" if code == 0 else "failed"
        else:
            fields["result"] = "unknown"
        self._diag("process.exit", **fields)

    def start_read(self):
        self.reader_thread = threading.Thread(target=self._read, daemon=True, name="LumaCliRead")
        self.reader_thread.start()

    def send(self, frame, channel="stdin"):
        data = (json.dumps(frame, ensure_ascii=False, separators=(",", ":")) + "\n").encode()
        event = "rpc.write" if channel == "rpc" else "stdin.write"
        site = self._diag_site_name(channel)
        with self.write_lock:
            if self.closed or self.proc.poll() is not None:
                error = ConnectionError(tr("CLI 进程已退出，请重新连接", "CLI process has exited; please reconnect"))
                self._diag(event, phase="written", result="failed", errorType=diag_error_type(error), site=site)
                raise error
            try:
                self.proc.stdin.write(data)
                self.proc.stdin.flush()
            except Exception as exc:
                self._diag(event, phase="written", result="failed", errorType=diag_error_type(exc), site=site)
                raise
            self._diag(event, phase="written", result="ok", bytes=len(data), site=site)

    def call(self, method, params=None, dialect="rpc", timeout=45, pause_for_user=True, on_uncertain=None):
        key = str(uuid.uuid4())
        waiter = queue.Queue(maxsize=1)
        with self.lock:
            if self.closed:
                raise ConnectionError(tr("CLI 进程已退出，请重新连接", "CLI process has exited; please reconnect"))
            self.pending[key] = waiter
        try:
            if dialect == "pi":
                frame = {"id": key, "type": method, **(params or {})}
            elif dialect == "claude":
                frame = {"type": "control_request", "request_id": key,
                         "request": {"subtype": method, **(params or {})}}
            else:
                frame = {"jsonrpc": "2.0", "id": key, "method": method, "params": params or {}}
            remaining = timeout
            try:
                self.send(frame, channel="rpc")
            except OSError as error:
                if on_uncertain is None or self.closed or self.proc.poll() is not None: raise
                on_uncertain(error)
                remaining = None
            while True:
                started = time.monotonic()
                try:
                    wait_timeout = min(remaining, 0.25) if remaining is not None else 1.0
                    response = waiter.get(timeout=wait_timeout)
                    break
                except queue.Empty:
                    if remaining is None:
                        if self.closed or self.proc.poll() is not None:
                            raise ConnectionError(tr("CLI 进程已退出，请重新连接", "CLI process has exited; please reconnect")) from None
                        continue
                    if not pause_for_user or not self.waiting_for_user(): remaining -= time.monotonic() - started
                    if remaining <= 0:
                        error = TimeoutError(f"{method} " + tr("未收到确认；不要自动重发", "did not receive acknowledgment; do not resend automatically"))
                        if on_uncertain is None: raise error from None
                        on_uncertain(error)
                        remaining = None
            if isinstance(response, Exception):
                raise response
            if response.get("error") or response.get("success") is False:
                error = response.get("error", tr("CLI 拒绝操作", "CLI rejected operation"))
                if isinstance(error, dict): raise RpcRejected(error)
                raise Rejected(str(error))
            return response.get("data", {}) if dialect == "pi" else response.get("result", {})
        finally:
            with self.lock:
                self.pending.pop(key, None)

    def _frame(self, frame):
        if frame.get("type") == "rpc_chunk":
            if self.chunks is None:
                if frame.get("index") != 0 or not 0 < frame.get("byteLength", 0) <= 64 * 1024 * 1024:
                    raise ValueError(tr("RPC 分块起点或长度无效", "Invalid RPC chunk start or byte length"))
                self.chunks = [frame["chunkId"], frame["count"], frame["byteLength"], []]
            ident, count, size, blocks = self.chunks
            if (frame.get("chunkId"), frame.get("count"), frame.get("byteLength"), frame.get("index")) != (ident, count, size, len(blocks)):
                raise ValueError(tr("RPC 分块顺序冲突", "RPC chunk sequence mismatch"))
            blocks.append(base64.b64decode(frame["data"], validate=True))
            if sum(map(len, blocks)) > size:
                raise ValueError(tr("RPC 分块超过声明长度", "RPC chunk exceeds declared length"))
            if len(blocks) < count:
                return None
            raw = b"".join(blocks)
            self.chunks = None
            if len(raw) != size:
                raise ValueError(tr("RPC 分块不完整", "Incomplete RPC chunk"))
            return json.loads(raw.decode("utf-8"))
        if self.chunks is not None:
            raise ValueError(tr("RPC 分块被其他帧打断", "RPC chunk interrupted by another frame"))
        return frame

    def _read(self):
        error = ConnectionError(tr("CLI 输出已关闭；执行结果需重新同步", "CLI stdout closed; resync required"))
        try:
            while True:
                line = self.proc.stdout.readline(64 * 1024 * 1024 + 1)
                if not line:
                    break
                if len(line) > 64 * 1024 * 1024:
                    raise ValueError(tr("CLI 单帧超过 64 MiB", "CLI frame exceeds 64 MiB"))
                if not line.strip():
                    continue
                frame = self._frame(json.loads(line.decode("utf-8")))
                if frame is None:
                    continue
                if frame.get("type") == "control_response":
                    response = frame["response"]
                    frame = {"id": response["request_id"], **(
                        {"error": response.get("error", tr("Claude Code 拒绝操作", "Claude Code rejected operation"))}
                        if response.get("subtype") == "error" else {"result": response.get("response", {})})}
                key = frame.get("id")
                response = (not frame.get("type") and ("result" in frame or "error" in frame)) or frame.get("type") == "response"
                if not response:
                    self._diag("cli.event", phase="received", result="ok", site=self._diag_site_name("cli"))
                with self.lock:
                    waiter = self.pending.get(key) if response else None
                if waiter is not None:
                    if waiter.empty(): waiter.put_nowait(frame)
                elif not response:
                    self.event(frame)
        except Exception as exc:
            error = exc
        finally:
            with self.lock:
                self.closed = True
                for waiter in self.pending.values():
                    if waiter.empty():
                        waiter.put_nowait(error)
            code = self.proc.poll()
            if code is not None:
                self._diag_process_exit(code)
                error = ConnectionError(tr(f"CLI 进程退出（{code}），请在终端检查安装、模型与登录配置", f"CLI process exited ({code}); check installation, model, and sign-in config in terminal"))
            self.exited(error)

    def close(self):
        self.closed = True
        if self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=5)

        for thread in (getattr(self, "reader_thread", None), self.stderr_thread):
            if thread and thread is not threading.current_thread(): thread.join(timeout=2)
        first_error = None
        write_lock = getattr(self, "write_lock", None)
        if self.proc.stdin and not self.proc.stdin.closed:
            if write_lock is not None:
                if write_lock.acquire(timeout=2):
                    try:
                        if not self.proc.stdin.closed:
                            self.proc.stdin.close()
                    except OSError as exc:
                        first_error = exc
                    finally:
                        write_lock.release()
                else:
                    first_error = OSError(tr("CLI 输入写入线程尚未退出", "CLI stdin writer thread has not exited"))
            else:
                try:
                    self.proc.stdin.close()
                except OSError as exc:
                    first_error = exc
        for stream, thread in ((self.proc.stdout, getattr(self, "reader_thread", None)), (self.proc.stderr, self.stderr_thread)):
            if stream and not stream.closed:
                if thread and thread is not threading.current_thread() and thread.is_alive():
                    if first_error is None:
                        first_error = OSError(tr("CLI 输出读取线程尚未退出", "CLI stdout reader thread has not exited"))
                    continue
                try:
                    stream.close()
                except OSError as exc:
                    if first_error is None:
                        first_error = exc
        self._diag_process_exit(self.proc.poll())
        if first_error is not None:
            raise first_error
