import json
import os
import signal
import subprocess
import threading
from .i18n import tr
from .transport import spawn_process, start_stderr_drain

class AgyPeer:
    def __init__(self, argv, cwd, env, event, exited):
        self.event, self.exited = event, exited
        self.closed = False
        self.expected_close = False
        self.write_lock = threading.Lock()
        self.close_lock = threading.Lock()
        self.diagnostic = bytearray()
        self.proc = spawn_process(argv, cwd=cwd, env=env, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, start_new_session=True)
        self.stderr_thread = start_stderr_drain(self.proc.stderr, self.diagnostic, "LumaAgyDiagnostic")

    def start_read(self):
        self.reader_thread = threading.Thread(target=self._read, daemon=True, name="LumaAgyRead")
        self.reader_thread.start()

    def _read(self):
        error = ConnectionError(tr("agy 输出已关闭；未确认的执行结果仍为未知", "agy stdout closed; unconfirmed execution outcome remains unknown"))
        fatal_error = False
        try:
            while True:
                line = self.proc.stdout.readline(64 * 1024 * 1024 + 1)
                if not line: break
                if len(line) > 64 * 1024 * 1024: raise ValueError(tr("agy 单帧超过 64 MiB", "agy frame exceeds 64 MiB"))
                if not line.strip(): continue
                frame = json.loads(line.decode("utf-8"))
                if not isinstance(frame, dict): raise ValueError(tr("agy 返回了非对象事件", "agy returned a non-object event"))
                self.event(frame)
        except Exception as exc:
            error = exc
            fatal_error = True
        finally:
            self.closed = True
            if fatal_error and self.proc.poll() is None:
                self._signal(signal.SIGTERM)
                try: self.proc.wait(timeout=1)
                except subprocess.TimeoutExpired:
                    self._signal(signal.SIGKILL)
                    try: self.proc.wait(timeout=2)
                    except subprocess.TimeoutExpired: pass
            else:
                try: self.proc.wait(timeout=.2)
                except subprocess.TimeoutExpired: pass
            self.exited(error)

    def send(self, frame):
        with self.write_lock:
            if self.closed or self.proc.poll() is not None: raise ConnectionError(tr("agy 已退出，请重连", "agy has exited; please reconnect"))
            self.proc.stdin.write((json.dumps(frame, ensure_ascii=False) + "\n").encode())
            self.proc.stdin.flush()

    def _signal(self, value):
        try: os.killpg(self.proc.pid, value)
        except (ProcessLookupError, PermissionError): pass

    def close(self, interrupt=False):
        close_lock = getattr(self, "close_lock", None)
        if close_lock is None:
            close_lock = threading.Lock()
            self.close_lock = close_lock
        with close_lock:
            self.expected_close = True
            self.closed = True
            write_lock = getattr(self, "write_lock", None)
            first_error = None
            eof_sent = False
            if not interrupt and self.proc.stdin and not self.proc.stdin.closed:
                if write_lock is not None:
                    if write_lock.acquire(blocking=False):
                        try:
                            if not self.proc.stdin.closed:
                                self.proc.stdin.close()
                            eof_sent = True
                        except OSError as exc: first_error = exc
                        except ValueError: pass
                        finally:
                            write_lock.release()
                else:
                    try:
                        self.proc.stdin.close()
                        eof_sent = True
                    except OSError as exc: first_error = exc
                    except ValueError: pass
            if self.proc.poll() is None:
                if interrupt: self._signal(signal.SIGINT)
                elif not eof_sent: self._signal(signal.SIGTERM)
                try: self.proc.wait(timeout=1 if (interrupt or not eof_sent) else 8)
                except subprocess.TimeoutExpired:
                    self._signal(signal.SIGTERM)
                    try: self.proc.wait(timeout=1)
                    except subprocess.TimeoutExpired:
                        self._signal(signal.SIGKILL)
                        try: self.proc.wait(timeout=5)
                        except subprocess.TimeoutExpired: pass
            if interrupt: self._signal(signal.SIGKILL)
            reader_thread = getattr(self, "reader_thread", None)
            stderr_thread = getattr(self, "stderr_thread", None)
            for thread in (reader_thread, stderr_thread):
                if thread and thread is not threading.current_thread(): thread.join(timeout=2)
            live_threads = [
                thread for thread in (reader_thread, stderr_thread)
                if thread and thread is not threading.current_thread() and thread.is_alive()
            ]
            if live_threads:
                self._signal(signal.SIGTERM)
                for thread in live_threads:
                    thread.join(timeout=1)
                still_live = [thread for thread in live_threads if thread.is_alive()]
                if still_live:
                    self._signal(signal.SIGKILL)
                    for thread in still_live:
                        thread.join(timeout=1)
            if self.proc.stdin and not self.proc.stdin.closed:
                if write_lock is not None:
                    if write_lock.acquire(timeout=2):
                        try:
                            if not self.proc.stdin.closed:
                                self.proc.stdin.close()
                        except OSError as exc:
                            if first_error is None: first_error = exc
                        except ValueError: pass
                        finally:
                            write_lock.release()
                    elif first_error is None:
                        first_error = OSError(tr("agy 输入写入线程尚未退出", "agy stdin writer thread has not exited"))
                else:
                    try: self.proc.stdin.close()
                    except OSError as exc:
                        if first_error is None: first_error = exc
                    except ValueError: pass
            for stream, thread in ((self.proc.stdout, reader_thread), (self.proc.stderr, stderr_thread)):
                if stream and not stream.closed:
                    if thread and thread is not threading.current_thread() and thread.is_alive():
                        if first_error is None:
                            first_error = OSError(tr("agy 输出读取线程尚未退出", "agy stdout reader thread has not exited"))
                        continue
                    try: stream.close()
                    except OSError as exc:
                        if first_error is None: first_error = exc
                    except ValueError: pass
            if first_error is not None:
                raise first_error
