import contextlib
import contextvars
import datetime as dt
import errno
import hashlib
import math
import re
import secrets
import threading
from collections import deque

DIAG_PROTOCOL = 1
RING_CAPACITY = 512
DEFAULT_LIMIT = 128
MAX_LIMIT = 128

TOKEN_RE = re.compile(r"^[a-z0-9_-]{1,32}$")
REVISION_RE = re.compile(r"^cli-bridge-v[0-9]{1,6}$")
FRAME_RE = re.compile(r"^[A-Za-z_$][A-Za-z0-9_$.]{0,119}\.[A-Za-z0-9_$<>]{1,120}\(SourceFile:[0-9]{1,7}\)$")
RUN_RE = re.compile(r"^br-[0-9a-f]{6}$")
PROTOCOL_RE = re.compile(r"^[a-z][a-z0-9_.-]{0,47}$")
SITE_RE = re.compile(r"^[A-Za-z][A-Za-z0-9_.$]{0,64}$")

EVENTS = frozenset({
    "bridge.start", "bridge.stop",
    "process.start", "process.exit",
    "submit.admitted", "submit.sent", "submit.failed", "submit.rejected", "submit.recovered",
    "stdin.write", "rpc.write", "cli.event",
    "permission.requested", "permission.written",
    "tool.started", "tool.result",
    "snapshot.emitted",
    "connect.start", "connect.end", "connect.failed",
})

CLI_EVENTS = frozenset({
    "process.start", "process.exit",
    "submit.admitted", "submit.sent", "submit.failed", "submit.rejected", "submit.recovered",
    "stdin.write", "rpc.write", "cli.event",
    "permission.requested", "permission.written",
    "tool.started", "tool.result",
})

MODULES = frozenset({"app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces"})

TOOL_NAMES = frozenset({
    "Bash", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep", "WebFetch", "WebSearch",
    "Task", "TodoWrite", "ApplyPatch", "CommandExecution", "FileChange", "McpTool",
    "DynamicTool", "ImageView", "ImageGeneration", "NotebookEdit", "AskUserQuestion", "ListDir", "other",
})

TOOL_ALIASES = {
    "bash": "Bash",
    "shell": "Bash",
    "run_command": "CommandExecution",
    "runcommand": "CommandExecution",
    "command_execution": "CommandExecution",
    "commandexecution": "CommandExecution",
    "read": "Read",
    "read_file": "Read",
    "view_file": "Read",
    "viewfile": "Read",
    "view_code_item": "Read",
    "view_file_outline": "Read",
    "write": "Write",
    "write_file": "Write",
    "write_to_file": "Write",
    "writetofile": "Write",
    "edit": "Edit",
    "edit_file": "Edit",
    "str_replace": "Edit",
    "str_replace_editor": "Edit",
    "replace_file_content": "Edit",
    "multi_edit": "MultiEdit",
    "multiedit": "MultiEdit",
    "multi_replace_file_content": "MultiEdit",
    "glob": "Glob",
    "find": "Glob",
    "find_by_name": "Glob",
    "grep": "Grep",
    "grep_search": "Grep",
    "code_search": "Grep",
    "search": "Grep",
    "webfetch": "WebFetch",
    "web_fetch": "WebFetch",
    "read_url_content": "WebFetch",
    "open_browser_url": "WebFetch",
    "websearch": "WebSearch",
    "web_search": "WebSearch",
    "search_web": "WebSearch",
    "task": "Task",
    "agent": "Task",
    "invoke_subagent": "Task",
    "subagent": "Task",
    "todowrite": "TodoWrite",
    "todo_write": "TodoWrite",
    "update_steps": "TodoWrite",
    "applypatch": "ApplyPatch",
    "apply_patch": "ApplyPatch",
    "filechange": "FileChange",
    "file_change": "FileChange",
    "patch": "FileChange",
    "mcptool": "McpTool",
    "mcp_tool": "McpTool",
    "mcp": "McpTool",
    "dynamictool": "DynamicTool",
    "dynamic_tool": "DynamicTool",
    "imageview": "ImageView",
    "image_view": "ImageView",
    "imagegeneration": "ImageGeneration",
    "image_generation": "ImageGeneration",
    "notebookedit": "NotebookEdit",
    "notebook_edit": "NotebookEdit",
    "askuserquestion": "AskUserQuestion",
    "ask_question": "AskUserQuestion",
    "askquestion": "AskUserQuestion",
    "listdir": "ListDir",
    "list_dir": "ListDir",
    "list_directory": "ListDir",
}

DECISIONS = frozenset({
    "allow", "deny", "reject", "approve", "always", "once", "other", "unknown",
})

DECISION_ALIASES = {
    "allow_once": "once",
    "allow_session": "allow",
    "allow_workspace": "allow",
    "allow_always": "always",
    "deny_always": "deny",
    "cancel": "deny",
}

RESULTS = frozenset({
    "ok", "error", "success", "failed", "rejected", "cancelled", "timeout", "denied",
    "allowed", "unknown", "other", "running", "pending", "queued", "sent", "acked",
    "accepted", "recovered", "dismissed", "interrupted", "closed", "started",
    "true", "false", "local", "dispatching", "removed", "restored", "reconciled",
    "waiting", "completed",
})

PHASES = frozenset({
    "begin", "end", "success", "error", "failed", "waiting", "running", "queued",
    "sent", "acked", "rejected", "recovered", "dismissed", "apply", "received",
    "open", "close", "connect", "disconnect", "requested", "selected", "written",
    "start", "stop", "extract", "install", "mount", "rollback", "preflight",
    "chown_before", "chown_after", "foreground", "background", "startup", "flow",
    "request", "response", "stream", "snapshot", "submit", "permission", "tool",
    "fallback", "other", "stage", "prepare", "authorization", "ownership", "switch",
    "complete", "proot", "chroot", "ready",
})

SOURCES = frozenset({"live", "replay", "startup"})

MODES = frozenset({"noroot", "root", "debian-proot", "debian-chroot", "unknown"})

PROTOCOLS = frozenset({
    "claude-tui-pty-v1", "claude-stream-json", "antigravity-native",
    "antigravity-agy-acp", "antigravity-cli-stream-json", "antigravity-acp",
    "kimi-web-v1", "kimi-acp", "pi-rpc", "pi-native-sdk-v1", "grok-acp",
    "grok-private-leader-v1", "codebuddy-http-acp", "dsh-acp", "codex-app-server",
    "opencode-http", "other",
})

REASONS = frozenset({
    "other", "timeout", "unreachable", "http_error", "http_400", "http_401",
    "http_403", "http_404", "http_429", "http_500", "http_502", "http_503",
    "http_504", "queue_full", "io_error", "disk_full", "overload", "dropped",
    "permission_revoked", "directory_unavailable", "write_failed", "cancelled",
    "disconnected", "eof", "unsupported", "invalid", "reconnect", "backpressure",
    "expired", "clear", "staging", "external_unavailable", "missing", "rejected",
    "denied", "unknown",
})

ERROR_TYPES = frozenset({
    "EACCES", "EAGAIN", "EBADF", "ECONNRESET", "EEXIST", "EINVAL", "EIO", "ENOENT",
    "ENOMEM", "EPIPE", "ETIMEDOUT", "OSError", "PermissionError", "FileNotFoundError",
    "TimeoutError", "ConnectionError", "ConnectionResetError", "BrokenPipeError",
    "EOFError", "ValueError", "TypeError", "KeyError", "IndexError", "RuntimeError",
    "MemoryError", "OutOfMemoryError", "IOException", "Rejected", "Conflict",
    "RpcRejected", "AgyNativeError", "AgyNativeIncompatible", "JSONDecodeError",
    "UnicodeError", "AttributeError", "OverflowError", "Exception", "BaseException",
    "HTTP_400", "HTTP_401", "HTTP_403", "HTTP_404", "HTTP_409", "HTTP_422",
    "HTTP_429", "HTTP_500", "HTTP_502", "HTTP_503", "other",
})

ERROR_MAP = {
    "PermissionError": "EACCES",
    "FileNotFoundError": "ENOENT",
    "TimeoutError": "ETIMEDOUT",
    "MemoryError": "OutOfMemoryError",
    "IOError": "OSError",
}

METRIC_KEYS = frozenset({
    "rows", "messages", "pending", "subagents", "receipts", "queue", "active",
    "bytes", "durationMs", "count", "revision",
})

TOP_LEVEL_KEYS = frozenset({
    "v", "ts", "seq", "run", "module", "event", "phase", "session", "trace", "span",
    "parent", "attempt", "source", "mode", "protocol", "revision", "visibility",
    "durationMs", "result", "errorType", "exitCode", "httpStatus", "bytes", "site",
    "tool", "decision", "incident", "dropped", "reason", "metrics", "frames",
})

_CURRENT_TRACE = contextvars.ContextVar("luma_bridge_diag_trace", default=None)
_CURRENT_ATTEMPT = contextvars.ContextVar("luma_bridge_diag_attempt", default=None)


def valid_header_token(value):
    if not isinstance(value, str):
        return None
    if not TOKEN_RE.fullmatch(value):
        return None
    return value


def map_tool_name(value):
    if isinstance(value, str):
        if value in TOOL_NAMES:
            return value
        mapped = TOOL_ALIASES.get(value.strip().lower())
        if mapped:
            return mapped
    return "other"


def error_type(value):
    if value is None:
        return None
    if isinstance(value, str):
        return value if value in ERROR_TYPES else "other"
    if isinstance(value, BaseException):
        code = getattr(value, "errno", None)
        if isinstance(code, int) and code in errno.errorcode:
            mapped = errno.errorcode[code]
            if mapped in ERROR_TYPES:
                return mapped
        name = type(value).__name__
        mapped = ERROR_MAP.get(name, name)
        if mapped in ERROR_TYPES:
            return mapped
        return "other"
    return "other"


class IdMapper:
    def __init__(self, capacity=4096):
        self.capacity = capacity
        self.lock = threading.Lock()
        self.maps = {"session": {}, "submission": {}, "tool": {}}
        self.counters = {"session": 0, "submission": 0, "tool": 0}
        self.order = deque()

    def map(self, namespace, raw):
        if namespace == "request":
            namespace = "tool"
        if namespace not in self.maps:
            return None
        if raw is None or isinstance(raw, bool):
            return None
        text = raw if isinstance(raw, str) else str(raw)
        if not text:
            return None
        key = text if len(text) <= 256 else "#" + hashlib.sha256(text.encode("utf-8", "replace")).hexdigest()
        with self.lock:
            mapping = self.maps[namespace]
            existing = mapping.get(key)
            if existing is not None:
                return existing
            if len(mapping) >= self.capacity:
                while self.order:
                    old_ns, old_key = self.order.popleft()
                    old_map = self.maps.get(old_ns)
                    if old_map is not None and old_key in old_map:
                        old_map.pop(old_key, None)
                        break
            self.counters[namespace] += 1
            prefix = {"session": "s", "submission": "t", "tool": "w"}.get(namespace, "x")
            value = f"{prefix}{self.counters[namespace]}"
            mapping[key] = value
            self.order.append((namespace, key))
            return value


def _clone(entry):
    return {
        key: (dict(value) if key == "metrics" else list(value) if key == "frames" else value)
        for key, value in entry.items()
    }


def _clean_mapping(value, allowed, default=None):
    if value is None:
        return default
    if isinstance(value, str) and value in allowed:
        return value
    return default


def _clean_number(value, low=0, high=10**12):
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    if isinstance(value, float):
        if not math.isfinite(value):
            return None
        value = int(value)
    if value < low or value > high:
        return None
    return value


def _clean_attempt(value):
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value if 0 <= value <= 1_000_000 else None
    if isinstance(value, str) and TOKEN_RE.fullmatch(value):
        if value.isdigit() and len(value) <= 7:
            return int(value)
        return value
    return None


def _clean_metrics(value):
    if not isinstance(value, dict):
        return None
    cleaned = {}
    for key, item in value.items():
        if key not in METRIC_KEYS:
            continue
        if isinstance(item, bool) or not isinstance(item, (int, float)):
            continue
        if isinstance(item, float):
            if not math.isfinite(item) or item < 0:
                continue
            item = int(item)
        if item < 0 or item > 10**12:
            continue
        cleaned[key] = item
    return cleaned or None


def _clean_frames(value):
    if not isinstance(value, (list, tuple)):
        return None
    frames = []
    for item in value[:64]:
        if isinstance(item, str) and FRAME_RE.fullmatch(item.strip()):
            frames.append(item.strip())
    return frames or None


def request_context(trace=None, attempt=None):
    return _RequestContext(valid_header_token(trace), _clean_attempt(attempt))


class _RequestContext:
    def __init__(self, trace, attempt):
        self.trace = trace
        self.attempt = attempt
        self.trace_token = None
        self.attempt_token = None

    def __enter__(self):
        self.trace_token = _CURRENT_TRACE.set(self.trace)
        self.attempt_token = _CURRENT_ATTEMPT.set(self.attempt)
        return self

    def __exit__(self, *args):
        if self.trace_token is not None:
            _CURRENT_TRACE.reset(self.trace_token)
        if self.attempt_token is not None:
            _CURRENT_ATTEMPT.reset(self.attempt_token)
        return False


def current_trace():
    return _CURRENT_TRACE.get()


def current_attempt():
    return _CURRENT_ATTEMPT.get()


class Diagnostics:
    def __init__(self, capacity=RING_CAPACITY, run=None):
        self.capacity = capacity if isinstance(capacity, int) and capacity > 0 else RING_CAPACITY
        self.run = run if isinstance(run, str) and RUN_RE.fullmatch(run) else "br-" + secrets.token_hex(3)
        self.lock = threading.Lock()
        self.buffer = deque(maxlen=self.capacity)
        self.seq = 0
        self.dropped = 0
        self.ids = IdMapper()

    def _timestamp(self):
        return dt.datetime.now(dt.timezone.utc).isoformat(timespec="milliseconds").replace("+00:00", "Z")

    def _build(self, event, values):
        if event not in EVENTS:
            return None
        if not isinstance(values, dict):
            return None
        module_value = values.get("module")
        if module_value in MODULES:
            module = module_value
        else:
            module = "cli" if event in CLI_EVENTS else "bridge"
        entry = {
            "v": 1,
            "ts": self._timestamp(),
            "run": self.run,
            "module": module,
            "event": event,
        }
        raw_mode = values.get("mode")
        trace = valid_header_token(values.get("trace")) if "trace" in values else current_trace()
        if trace:
            entry["trace"] = trace
        attempt_value = values.get("attempt") if "attempt" in values else current_attempt()
        attempt = _clean_attempt(attempt_value)
        if attempt is not None:
            entry["attempt"] = attempt
        session_raw = values.get("session")
        if session_raw is not None:
            mapped_session = self.ids.map("session", session_raw)
            if mapped_session:
                entry["session"] = mapped_session
        submission = values.get("submission")
        tool_call = values.get("tool_call")
        request = values.get("request")
        explicit_span = valid_header_token(values.get("span"))
        if explicit_span:
            entry["span"] = explicit_span
        elif request is not None:
            mapped = self.ids.map("request", request)
            if mapped:
                entry["span"] = mapped
        elif tool_call is not None:
            mapped = self.ids.map("tool", tool_call)
            if mapped:
                entry["span"] = mapped
        elif submission is not None:
            mapped = self.ids.map("submission", submission)
            if mapped:
                entry["span"] = mapped
        explicit_parent = valid_header_token(values.get("parent"))
        if explicit_parent:
            entry["parent"] = explicit_parent
        elif submission is not None and (request is not None or tool_call is not None or explicit_span):
            mapped_parent = self.ids.map("submission", submission)
            if mapped_parent:
                entry["parent"] = mapped_parent
        phase = _clean_mapping(values.get("phase"), PHASES)
        if phase:
            entry["phase"] = phase
        source = _clean_mapping(values.get("source"), SOURCES)
        if source is None:
            if raw_mode in SOURCES:
                source = raw_mode
            else:
                source = "live"
        entry["source"] = source
        mode = _clean_mapping(raw_mode, MODES)
        if mode:
            entry["mode"] = mode
        protocol = values.get("protocol")
        if protocol is not None:
            if protocol in PROTOCOLS:
                entry["protocol"] = protocol
            elif isinstance(protocol, str) and PROTOCOL_RE.fullmatch(protocol):
                entry["protocol"] = protocol
            else:
                entry["protocol"] = "other"
        revision = values.get("revision")
        if isinstance(revision, str) and REVISION_RE.fullmatch(revision):
            entry["revision"] = revision
        visibility = values.get("visibility")
        entry["visibility"] = visibility if visibility in ("full", "client_only") else "full"
        duration = _clean_number(values.get("durationMs"), 0, 10**9)
        if duration is not None:
            entry["durationMs"] = duration
        result = _clean_mapping(values.get("result"), RESULTS)
        if result:
            entry["result"] = result
        if "errorType" in values and values.get("errorType") is not None:
            clean_error = error_type(values.get("errorType"))
            if clean_error:
                entry["errorType"] = clean_error
        exit_code = values.get("exitCode")
        if isinstance(exit_code, int) and not isinstance(exit_code, bool) and -255 <= exit_code <= 255:
            entry["exitCode"] = exit_code
        http_status = values.get("httpStatus")
        if isinstance(http_status, int) and not isinstance(http_status, bool) and 100 <= http_status <= 599:
            entry["httpStatus"] = http_status
        byte_count = _clean_number(values.get("bytes"), 0, 1 << 40)
        if byte_count is not None:
            entry["bytes"] = byte_count
        if "site" in values and values.get("site") is not None:
            site_value = values.get("site")
            entry["site"] = site_value if isinstance(site_value, str) and SITE_RE.fullmatch(site_value) else "other"
        if "tool" in values and values.get("tool") is not None:
            entry["tool"] = map_tool_name(values.get("tool"))
        decision_value = values.get("decision")
        if decision_value is not None:
            if isinstance(decision_value, str):
                decision_value = DECISION_ALIASES.get(decision_value, decision_value)
                decision = _clean_mapping(decision_value, DECISIONS)
            else:
                decision = None
            if decision:
                entry["decision"] = decision
        incident = _clean_number(values.get("incident"), 0, 10**9)
        if incident is not None:
            entry["incident"] = incident
        dropped = _clean_number(values.get("dropped"), 0, 10**9)
        if dropped is not None:
            entry["dropped"] = dropped
        reason = _clean_mapping(values.get("reason"), REASONS)
        if reason:
            entry["reason"] = reason
        metrics = _clean_metrics(values.get("metrics"))
        if metrics:
            entry["metrics"] = metrics
        frames = _clean_frames(values.get("frames"))
        if frames:
            entry["frames"] = frames
        return entry

    def record(self, event, **fields):
        with self.lock:
            entry = self._build(event, fields)
            if entry is None:
                self.dropped += 1
                return None
            if len(self.buffer) >= self.capacity:
                self.dropped += 1
            self.seq += 1
            entry["seq"] = self.seq
            self.buffer.append(entry)
            return _clone(entry)

    def snapshot(self, after=0, limit=DEFAULT_LIMIT):
        if isinstance(after, bool) or not isinstance(after, int):
            after = 0
        if after < 0:
            after = 0
        if isinstance(limit, bool) or not isinstance(limit, int):
            limit = DEFAULT_LIMIT
        if limit < 0:
            limit = 0
        if limit > MAX_LIMIT:
            limit = MAX_LIMIT
        with self.lock:
            events = [_clone(entry) for entry in self.buffer if entry["seq"] > after]
            return {
                "bridgeRun": self.run,
                "latestSeq": self.seq,
                "dropped": self.dropped,
                "events": events[:limit],
            }


DEFAULT = Diagnostics()


def record(event, **fields):
    return DEFAULT.record(event, **fields)


def snapshot(after=0, limit=DEFAULT_LIMIT):
    return DEFAULT.snapshot(after, limit)


def bridge_run():
    return DEFAULT.run
