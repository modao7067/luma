import base64
from collections import deque
import copy
import datetime as dt
import fcntl
import gc
import hashlib
import json
import math
import mimetypes
import os
import re
import stat
import sys
import threading
import uuid
import time
from pathlib import Path
from .i18n import lang_code, tr
from .transport import Peer, Rejected, Conflict
from .diagnostics import DEFAULT as DIAGNOSTICS, current_trace, current_attempt, error_type as diag_error_type
from .media import media_blocks
from .native_owner import non_mcp_background_child_alive
from .task_plan import copy_task_plan

_GLIBC_LOCK = threading.Lock()
_GLIBC_TUNED = False
_LIBC = None

def _load_glibc():
    global _LIBC
    if _LIBC is not None:
        return _LIBC or None
    if not sys.platform.startswith("linux"):
        _LIBC = False
        return None
    try:
        import ctypes
        lib = ctypes.CDLL("libc.so.6")
        mallopt = getattr(lib, "mallopt", None)
        if mallopt is not None:
            mallopt.argtypes = [ctypes.c_int, ctypes.c_int]
            mallopt.restype = ctypes.c_int
        trim = getattr(lib, "malloc_trim", None)
        if trim is not None:
            trim.argtypes = [ctypes.c_size_t]
            trim.restype = ctypes.c_int
        _LIBC = lib
        return lib
    except Exception:
        _LIBC = False
        return None

def _configure_glibc_allocator():
    global _GLIBC_TUNED
    if _GLIBC_TUNED:
        return
    with _GLIBC_LOCK:
        if _GLIBC_TUNED:
            return
        _GLIBC_TUNED = True
        lib = _load_glibc()
        if lib is None:
            return
        mallopt = getattr(lib, "mallopt", None)
        if mallopt is None:
            return
        for param, val in ((-3, 131072), (-1, 131072), (-8, 2)):
            try:
                mallopt(param, val)
            except Exception:
                pass

def reclaim_memory():
    gc.collect()
    lib = _load_glibc()
    if lib is None:
        return
    trim = getattr(lib, "malloc_trim", None)
    if trim is None:
        return
    try:
        trim(0)
    except Exception:
        pass

_MEDIA_CACHE_LOCK = threading.Lock()
_IMAGE_EXTENSIONS = {
    "image/webp": ".webp",
    "image/jpeg": ".jpg",
    "image/jpg": ".jpg",
    "image/png": ".png",
    "image/gif": ".gif",
    "image/svg+xml": ".svg",
}

def _media_extension(mime_type):
    mime = (mime_type or "").split(";", 1)[0].strip().lower()
    return _IMAGE_EXTENSIONS.get(mime) or mimetypes.guess_extension(mime) or ".bin"

def _fchmod_fchown_file(dir_fd, name, mode, uid, gid):
    fd = None
    try:
        fd = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=dir_fd)
        if not stat.S_ISREG(os.fstat(fd).st_mode):
            return
        os.fchmod(fd, mode)
        os.fchown(fd, uid, gid)
    except OSError:
        pass
    finally:
        if fd is not None:
            try:
                os.close(fd)
            except OSError:
                pass

def ensure_root_media_cache_access(sessions_dir, file_path=None):
    if os.geteuid() != 0:
        return None
    sessions_dir = Path(sessions_dir)
    try:
        parent_stat = os.lstat(sessions_dir.parent)
    except OSError:
        return None
    if not stat.S_ISDIR(parent_stat.st_mode):
        return None
    app_uid, app_gid = parent_stat.st_uid, parent_stat.st_gid
    if app_uid == 0:
        return None
    sessions_fd = None
    cache_fd = None
    try:
        sessions_fd = os.open(os.fspath(sessions_dir), os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY)
        try:
            os.fchmod(sessions_fd, 0o711)
        except OSError:
            pass
        try:
            cache_fd = os.open("media-cache", os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY, dir_fd=sessions_fd)
        except OSError:
            return (app_uid, app_gid)
        try:
            os.fchmod(cache_fd, 0o700)
            os.fchown(cache_fd, app_uid, app_gid)
        except OSError:
            pass
        if file_path is not None:
            fp = Path(file_path)
            if fp.parent == sessions_dir / "media-cache" and fp.name not in ("", ".", ".."):
                _fchmod_fchown_file(cache_fd, fp.name, 0o600, app_uid, app_gid)
        else:
            try:
                names = os.listdir(cache_fd)
            except OSError:
                names = []
            for name in names:
                _fchmod_fchown_file(cache_fd, name, 0o600, app_uid, app_gid)
    except OSError:
        pass
    finally:
        if cache_fd is not None:
            try:
                os.close(cache_fd)
            except OSError:
                pass
        if sessions_fd is not None:
            try:
                os.close(sessions_fd)
            except OSError:
                pass
    return (app_uid, app_gid)

def text(value):
    if isinstance(value, str):
        return value
    if isinstance(value, list):
        return "\n".join(text(v) for v in value if isinstance(v, (dict, str)))
    if isinstance(value, dict):
        return value.get("text", value.get("thinking", ""))
    return ""

def user_text(value):
    if isinstance(value, list):
        return "\n".join(text(v) for v in value if isinstance(v, str) or isinstance(v, dict) and v.get("type") == "text")
    return text(value)

_TS_MICRO_LIMIT = 10_000_000_000_000

def parse_ts_ms(val):
    if isinstance(val, (int, float)) and not isinstance(val, bool) and math.isfinite(val):
        if val < 1_000_000_000:
            return 0
        if val < 10_000_000_000:
            return int(val * 1000)
        n = int(val)
        return n // 1000 if n > _TS_MICRO_LIMIT else n
    if isinstance(val, str):
        s = val.strip()
        if not s:
            return 0
        if s.isdigit():
            return parse_ts_ms(int(s))
        if re.fullmatch(r"\d+\.\d+", s):
            try:
                return parse_ts_ms(float(s))
            except ValueError:
                return 0
        try:
            if s.endswith("Z"):
                s = s[:-1] + "+00:00"
            s = re.sub(r"\.(\d{6})\d+", r".\1", s)
            parsed = dt.datetime.fromisoformat(s)
            if parsed.tzinfo is None:
                parsed = parsed.replace(tzinfo=dt.timezone.utc)
            return max(0, int(parsed.timestamp() * 1000))
        except Exception:
            return 0
    return 0

def item(ident, role, body="", **extra):
    if not extra.get("timestampMs"):
        extra.pop("timestampMs", None)
    if not extra.get("completedAtMs"):
        extra.pop("completedAtMs", None)
    return {"id": str(ident), "role": role, "text": body, **extra}

def image_blocks(paths):
    result = []
    for name in paths:
        path = Path(name)
        mime = mimetypes.guess_type(name)[0]
        if mime not in ("image/png", "image/jpeg", "image/webp", "image/gif"):
            raise Rejected(tr("不支持的图片类型", "Unsupported image type"))
        if not path.is_file() or path.stat().st_size > 20 * 1024 * 1024:
            raise Rejected(tr("图片不可读或超过 20 MiB", "Image is unreadable or exceeds 20 MiB"))
        result.append({"type": "image", "data": base64.b64encode(path.read_bytes()).decode(), "mimeType": mime})
    return result

_SIMPLE_JSON_TYPES = (str, int, bool, type(None))

def _same_json(a, b):
    if a is b:
        return type(a) is not float or a == b
    ta = type(a)
    if ta is not type(b):
        return False
    if ta in _SIMPLE_JSON_TYPES or ta is float:
        return a == b
    if ta is dict or isinstance(a, dict):
        if len(a) != len(b):
            return False
        for k, v in a.items():
            if k not in b:
                return False
            bv = b[k]
            if v is not bv:
                if not _same_json(v, bv):
                    return False
            elif type(v) is float and v != bv:
                return False
        return True
    if ta is list or isinstance(a, list):
        if len(a) != len(b):
            return False
        for x, y in zip(a, b):
            if x is not y:
                if not _same_json(x, y):
                    return False
            elif type(x) is float and x != y:
                return False
        return True
    return a == b

class _TrackedRows(dict):
    def __init__(self, initial=None, max_log=512):
        super().__init__()
        self.version = 0
        self.reset_version = 0
        self.floor_version = 0
        self.max_log = max_log
        self.changed_log = deque()
        self.removed_log = deque()
        self.recently_removed = set()
        if initial:
            for k, v in initial.items():
                super().__setitem__(k, v)
            self.version = 1
            self.reset_version = 1

    def _append_log(self, log, ver, key):
        if len(log) >= self.max_log:
            oldest_ver, _ = log.popleft()
            if oldest_ver > self.floor_version:
                self.floor_version = oldest_ver
        log.append((ver, key))

    def __setitem__(self, key, value):
        existed = super().__contains__(key)
        super().__setitem__(key, value)
        self.version += 1
        if not existed and key in self.recently_removed:
            self.reset_version = self.version
            self.recently_removed.discard(key)
        self._append_log(self.changed_log, self.version, key)

    def _record_delete(self, key):
        self.version += 1
        self.recently_removed.add(key)
        if len(self.recently_removed) > self.max_log:
            self.recently_removed.clear()
            self.reset_version = self.version
        self._append_log(self.removed_log, self.version, key)

    def __delitem__(self, key):
        super().__delitem__(key)
        self._record_delete(key)

    def pop(self, key, *args):
        existed = super().__contains__(key)
        result = super().pop(key, *args)
        if existed:
            self._record_delete(key)
        return result

    def popitem(self):
        key, value = super().popitem()
        self._record_delete(key)
        return key, value

    def clear(self):
        if len(self) == 0:
            return
        super().clear()
        self.version += 1
        self.reset_version = self.version
        self.changed_log.clear()
        self.removed_log.clear()
        self.recently_removed.clear()

    def replace_all(self, mapping):
        super().clear()
        if mapping:
            for k, v in mapping.items():
                super().__setitem__(k, v)
        self.version += 1
        self.reset_version = self.version
        self.changed_log.clear()
        self.removed_log.clear()
        self.recently_removed.clear()

    def update(self, other=(), **kwargs):
        if hasattr(other, "items"):
            for k, v in other.items():
                self[k] = v
        else:
            for k, v in other:
                self[k] = v
        for k, v in kwargs.items():
            self[k] = v

    def delta_since(self, since):
        if since is None or not isinstance(since, int):
            return None
        if since < self.reset_version or since < self.floor_version or since > self.version:
            return None
        if since == self.version:
            return [], []
        upsert_keys = []
        seen_upserts = set()
        for ver, key in self.changed_log:
            if ver > since and key not in seen_upserts and super().__contains__(key):
                seen_upserts.add(key)
                upsert_keys.append(key)
        remove_keys = []
        seen_removed = set()
        for ver, key in self.removed_log:
            if ver > since and key not in seen_removed and not super().__contains__(key):
                seen_removed.add(key)
                remove_keys.append(key)
        return upsert_keys, remove_keys

class DeliveryPersistenceError(OSError):
    def __init__(self, phase, cause):
        self.phase = phase
        super().__init__(tr(f"发送账本保存失败（{type(cause).__name__}），待发已暂停", f"Failed to save delivery ledger ({type(cause).__name__}); pending messages paused"))

class Session:
    input_evidence_protocol = 0
    dialect = "rpc"
    correlated_delivery = False
    busy_default_steer = True
    check_peer_background_children = True
    diag_site = "base"
    diag = DIAGNOSTICS
    def __init__(self, config, save):
        _configure_glibc_allocator()
        self.config, self.save = config, save
        self.lock = threading.RLock()
        self.operation = threading.RLock()
        self.answer_lock = threading.Lock()
        self.peer = None
        self.pending_requests = {}
        self.rows = _TrackedRows()
        self.media_files = {}
        self.subagents = {}
        self.seq = 0
        self._snapshot_instance_id = uuid.uuid4().hex
        self._subagent_msg_rev = {}
        self._last_stream_watch = 0.0
        self._stream_watch_interval = 0.03
        self._diag_submission_contexts = {}
        self.delivery_wake = threading.Event()
        self.delivery_worker = None
        self.delivery_storage_error = None
        self.released = False
        self.close_pending = False
        self.close_error = None
        self.terminate_on_close = False
        self.action_leases = 0
        self.last_activity = time.monotonic()
        self.release_snapshot_state = (False, False, False, False, bool(config.get("creationUnknown")))
        self._probe_lock = threading.Lock()
        self._probe_cache = {}
        self._snapshot_probe_tls = threading.local()
        self._watch_notify = None
        for delivery in config.get("deliveries", {}).values():
            if delivery["state"] == "dispatching": delivery["state"] = "unknown"
        self.data = {"cli": config["cli"], "cwd": config.get("cwd", ""), "nativeId": config.get("nativeId", ""), "title": "",
                     "connected": False, "running": False, "model": config.get("model", ""), "effort": "",
                     "models": [], "permissions": [], "permission": "", "presets": [], "preset": "", "presetChangeable": False,
                     "queue": [], "requests": [],
                     "metrics": [], "skills": [], "mcp": [], "capabilities": {}, "notice": "",
                     "permissionNotice": None, "planModeSupported": False, "planMode": False,
                     "skipPermissionsActive": False, "taskPlan": None, "error": None}

    def touch(self):
        self.last_activity = time.monotonic()

    def _diag_site_name(self, suffix):
        return f"{getattr(self, 'diag_site', 'base')}.{suffix}"

    def _capture_diag_context(self, ident):
        if not ident:
            return
        pair = (current_trace(), current_attempt())
        with self.lock:
            contexts = getattr(self, "_diag_submission_contexts", None)
            if contexts is None:
                contexts = {}
                self._diag_submission_contexts = contexts
            contexts[ident] = pair
            while len(contexts) > 512:
                contexts.pop(next(iter(contexts)))

    def _diag_context_for_submission(self, submission):
        contexts = getattr(self, "_diag_submission_contexts", None)
        if not contexts or submission is None:
            return None
        return contexts.get(submission)

    def diag_record(self, event, **fields):
        recorder = getattr(self, "diag", None) or DIAGNOSTICS
        fields.setdefault("session", self.config.get("id") or self.data.get("nativeId"))
        submission = fields.get("submission")
        if submission is not None:
            pair = self._diag_context_for_submission(submission)
            if "trace" not in fields:
                fields["trace"] = pair[0] if pair is not None else None
            if "attempt" not in fields:
                fields["attempt"] = pair[1] if pair is not None else None
        else:
            if "trace" not in fields:
                fields["trace"] = current_trace()
            if "attempt" not in fields:
                fields["attempt"] = current_attempt()
        if "protocol" not in fields:
            protocol = self.config.get("nativeProtocol") or self.data.get("nativeProtocol")
            if protocol:
                fields["protocol"] = protocol
        fields.setdefault("site", getattr(self, "diag_site", "base"))
        fields.setdefault("visibility", "full")
        try:
            return recorder.record(event, **fields)
        except Exception:
            return None

    def _emit_watch(self):
        cb = self._watch_notify
        if cb:
            try: cb()
            except Exception: pass

    def current_user_turn_ordinal(self):
        with self.lock:
            receipts = self.config.get("receipts", {})
            return sum(
                1 for row in self.rows.values()
                if row.get("role") == "user" and receipts.get(row.get("id")) != "rejected"
            )

    def set_task_plan(self, plan):
        self.update(taskPlan=copy_task_plan(plan) if plan is not None else None)

    def _bind_native_id(self, ident):
        had_creation_unknown = False
        with self.lock:
            had_creation_unknown = bool(self.config.get("creationUnknown"))
            self.config["creationUnknown"] = False
            if had_creation_unknown and self.config.get("nativeId") == ident:
                try:
                    self.save()
                except Exception:
                    self.config["creationUnknown"] = True
                    raise
        try:
            self.update(nativeId=ident)
        except Exception:
            if had_creation_unknown:
                with self.lock:
                    if self.config.get("nativeId") != ident:
                        self.config["creationUnknown"] = True
            raise

    def update(self, **fields):
        if not fields: return
        notify_watch = False
        with self.lock:
            if fields.get("running") or self.data.get("running"):
                self.touch()
            changed = any(k not in self.data or not _same_json(self.data[k], v) for k, v in fields.items())
            if fields.get("nativeId") and self.config.get("nativeId") != fields["nativeId"]:
                had_native = "nativeId" in self.config
                prev_native = self.config.get("nativeId")
                self.config["nativeId"] = fields["nativeId"]
                try:
                    self.save()
                except Exception:
                    if had_native:
                        self.config["nativeId"] = prev_native
                    else:
                        self.config.pop("nativeId", None)
                    raise
                changed = True
            if not changed:
                return
            notify_watch = any(
                k in fields and (k not in self.data or not _same_json(self.data[k], fields[k]))
                for k in ("running", "requests", "connected", "connecting", "error", "queue")
            )
            self.data.update(fields)
            self.touch()
            self.seq += 1
            self.delivery_wake.set()
        if notify_watch:
            self._emit_watch()

    def media(self, content):
        resources = media_blocks(content)
        directory = self.config.get("ownerDirectory")
        if not directory or not any(r["source"].startswith("data:") for r in resources): return resources
        with _MEDIA_CACHE_LOCK:
            lock = Path(directory).parent / "media-cache.lock"
            try:
                with lock.open("a+b") as handle:
                    os.chmod(lock, 0o600)
                    fcntl.flock(handle, fcntl.LOCK_EX)
                    return self._media(content, resources=[dict(r) for r in resources])
            except OSError:
                return [{**r, "source": "luma-error:" + tr("无法保存会话附件", "Unable to save session attachment")} if r["source"].startswith("data:") else r for r in resources]

    def _evict_media_cache(self, target, keep_path):
        entries = []
        for candidate in target.glob("*"):
            if candidate.name.startswith("."):
                continue
            try:
                st = candidate.stat()
            except OSError:
                continue
            entries.append((st.st_mtime, st.st_size, candidate))
        entries.sort(key=lambda entry: entry[0])
        size = sum(entry[1] for entry in entries)
        for _, old_size, old_file in entries:
            if size <= 192 * 1024 * 1024:
                break
            if old_file == keep_path:
                continue
            try:
                old_file.unlink()
                size -= old_size
            except OSError:
                pass

    def _record_media_cache_entry(self, cache_key, path_str):
        self.media_files[cache_key] = path_str
        while len(self.media_files) > 128:
            self.media_files.pop(next(iter(self.media_files)))

    def cache_media_file(self, src_path, mime_type, max_bytes=20 * 1024 * 1024):
        directory = self.config.get("ownerDirectory")
        if not directory:
            return None
        p = Path(src_path)
        try:
            st = p.stat()
            if not stat.S_ISREG(st.st_mode) or st.st_size <= 0 or st.st_size > max_bytes:
                return None
            hasher = hashlib.sha256()
            total = 0
            with p.open("rb") as src:
                while True:
                    chunk = src.read(65536)
                    if not chunk:
                        break
                    total += len(chunk)
                    if total > max_bytes:
                        return None
                    hasher.update(chunk)
            if total <= 0:
                return None
        except OSError:
            return None
        digest = hasher.hexdigest()
        cache_key = f"file:{mime_type}:{digest}"
        with _MEDIA_CACHE_LOCK:
            lock = Path(directory).parent / "media-cache.lock"
            try:
                with lock.open("a+b") as handle:
                    os.chmod(lock, 0o600)
                    fcntl.flock(handle, fcntl.LOCK_EX)
                    old = self.media_files.get(cache_key)
                    if old and Path(old).is_file():
                        return {"source": old, "name": "", "mimeType": mime_type, "sizeBytes": Path(old).stat().st_size}
                    target = Path(directory).parent / "media-cache"
                    target.mkdir(mode=0o700, parents=True, exist_ok=True)
                    ext = _media_extension(mime_type)
                    path = target / f"sha256-{digest[:32]}{ext}"
                    if path.is_symlink():
                        path = target / (str(uuid.uuid4()) + ext)
                    elif path.is_file():
                        try:
                            os.utime(path, None)
                        except OSError:
                            pass
                        ensure_root_media_cache_access(target.parent, path)
                        self._record_media_cache_entry(cache_key, str(path))
                        return {"source": str(path), "name": "", "mimeType": mime_type, "sizeBytes": path.stat().st_size}
                    tmp_path = target / f".{uuid.uuid4()}.tmp"
                    written = 0
                    try:
                        with p.open("rb") as src, tmp_path.open("xb") as out:
                            os.chmod(tmp_path, 0o600)
                            while True:
                                chunk = src.read(65536)
                                if not chunk:
                                    break
                                written += len(chunk)
                                if written > max_bytes:
                                    raise ValueError(tr("附件过大", "Attachment too large"))
                                out.write(chunk)
                        if written <= 0:
                            raise ValueError(tr("内嵌附件损坏或不可保存", "Embedded attachment is corrupted or cannot be saved"))
                        os.replace(tmp_path, path)
                        ensure_root_media_cache_access(target.parent, path)
                        self._record_media_cache_entry(cache_key, str(path))
                        self._evict_media_cache(target, path)
                        return {"source": str(path), "name": "", "mimeType": mime_type, "sizeBytes": written}
                    except (OSError, ValueError):
                        tmp_path.unlink(missing_ok=True)
                        return None
            except OSError:
                return {"source": "luma-error:" + tr("无法保存会话附件", "Unable to save session attachment"), "name": "", "mimeType": mime_type}

    def _media(self, content, resources=None):
        if resources is None:
            resources = media_blocks(content)
        directory = self.config.get("ownerDirectory")
        if not directory: return resources
        for resource in resources:
            source = resource["source"]
            if not source.startswith("data:"): continue
            cache_key = hashlib.sha256(source.encode("utf-8", "replace")).hexdigest()
            old = self.media_files.get(cache_key)
            if old and Path(old).is_file():
                resource["source"] = old; resource["sizeBytes"] = Path(old).stat().st_size
                continue
            header, separator, data = source.partition(",")
            if not separator or ";base64" not in header: continue
            target = Path(directory).parent / "media-cache"
            target.mkdir(mode=0o700, parents=True, exist_ok=True)
            path = target / (str(uuid.uuid4()) + _media_extension(resource["mimeType"]))
            try:
                raw = base64.b64decode(data, validate=True)
                if len(raw) > 64 * 1024 * 1024: raise ValueError(tr("附件过大", "Attachment too large"))
                with path.open("xb") as out:
                    os.chmod(path, 0o600); out.write(raw)
                ensure_root_media_cache_access(target.parent, path)
                self._record_media_cache_entry(cache_key, str(path))
                self._evict_media_cache(target, path)
                resource["source"] = str(path); resource["sizeBytes"] = len(raw)
            except (OSError, ValueError):
                path.unlink(missing_ok=True)
                resource["source"] = "luma-error:" + tr("内嵌附件损坏或不可保存", "Embedded attachment is corrupted or cannot be saved")
        return resources

    def row(self, value):
        notify_watch = False
        with self.lock:
            if value.get("role") == "user" and not value.get("media"):
                delivery = self.config.get("deliveries", {}).get(value["id"], {})
                paths = delivery.get("payload", {}).get("images", [])
                if paths: value = {**value, "media": [{"source": p, "mimeType": mimetypes.guess_type(p)[0] or "image/*"} for p in paths]}
            old = self.rows.get(value["id"])
            if old is not None and _same_json(old, value):
                return
            self.rows[value["id"]] = value
            if getattr(self, "_suppress_row_seq", False):
                return
            now = time.monotonic()
            if not self.data.get("running") or self.data.get("requests"):
                notify_watch = True
                self._last_stream_watch = now
            elif now - self._last_stream_watch >= self._stream_watch_interval:
                notify_watch = True
                self._last_stream_watch = now
            self.touch()
            self.seq += 1
        if notify_watch:
            self._emit_watch()

    def replace_rows(self, new_rows):
        with self.lock:
            if isinstance(self.rows, _TrackedRows):
                self.rows.replace_all(new_rows)
            else:
                self.rows = _TrackedRows(new_rows)
                self._snapshot_instance_id = uuid.uuid4().hex

    def settle_incomplete_rows(self, status):
        with self.lock:
            for key, row in list(self.rows.items()):
                if row.get("status") in ("running", "in_progress", "pending"):
                    self.row({**row, "status": status})

    def subagent(self, ident, **fields):
        if not ident: return
        notify_watch = False
        with self.lock:
            existing = self.subagents.get(ident)
            old = existing if existing is not None else {"id": ident}
            for key in ("itemId", "turnId"):
                if old.get(key): fields[key] = old[key]
            nxt = {**old, **fields}
            if existing is not None and _same_json(existing, nxt):
                return
            status_changed = existing is None or old.get("status") != nxt.get("status")
            count_changed = old.get("messageCount") != nxt.get("messageCount")
            if status_changed or (not self.data.get("running") and (count_changed or old.get("detail") != nxt.get("detail"))):
                notify_watch = True
            elif count_changed or old.get("detail") != nxt.get("detail"):
                now = time.monotonic()
                if now - self._last_stream_watch >= self._stream_watch_interval:
                    notify_watch = True
                    self._last_stream_watch = now
            msgs_changed = existing is None or count_changed or not _same_json(existing.get("messages"), nxt.get("messages"))
            self.subagents[ident] = nxt
            self.touch()
            self.seq += 1
            if msgs_changed or ident not in self._subagent_msg_rev:
                self._subagent_msg_rev[ident] = self.seq
        if notify_watch:
            self._emit_watch()

    def _save_delivery_state(self, phase):
        try:
            self.save()
        except Exception as cause:
            error = DeliveryPersistenceError(phase, cause)
            self.delivery_storage_error = str(error)
            self.data["error"] = str(error)
            self.seq += 1
            self.diagnostic("delivery-save-failed-" + phase, cause)
            self.delivery_wake.set()
            raise error from cause
        if self.delivery_storage_error is not None:
            if self.data.get("error") == self.delivery_storage_error: self.data["error"] = None
            self.delivery_storage_error = None
            self.seq += 1
            self.diagnostic("delivery-save-recovered")
            self.delivery_wake.set()

    def _checkpoint_native_evidence(self, phase):
        if self.delivery_storage_error is not None: return
        try: self._save_delivery_state(phase)
        except DeliveryPersistenceError: pass

    def _is_settled_uncertain(self, ident):
        if self.config.get("settledUnknown", {}).get(ident):
            return True
        delivery = self.config.get("deliveries", {}).get(ident)
        return bool(delivery and delivery.get("settled"))

    def settle_uncertain(self, ident):
        with self.lock:
            if not ident:
                return
            receipts = self.config.setdefault("receipts", {})
            if receipts.get(ident) in ("accepted", "rejected"):
                return
            if ident in receipts:
                self.config.setdefault("settledUnknown", {})[ident] = True
            delivery = self.config.get("deliveries", {}).get(ident)
            if delivery and delivery.get("state") in ("dispatching", "unknown"):
                delivery["settled"] = True
            try:
                self._checkpoint_native_evidence("settle-uncertain")
            finally:
                self.seq += 1
                self.delivery_wake.set()

    def receipt(self, ident, value, *, require_durable=False, config_dirty=False, defer_save=False):
        with self.lock:
            receipts = self.config.setdefault("receipts", {})
            if receipts.get(ident) == "accepted" and value != "accepted": return
            settled = self.config.get("settledUnknown")
            delivery = self.config.get("deliveries", {}).get(ident)
            settled_dirty = value in ("accepted", "rejected") and isinstance(settled, dict) and ident in settled
            delivery_dirty = bool(
                delivery and value in ("accepted", "rejected")
                and (delivery.get("state") != value or "settled" in delivery)
            )
            if not require_durable and not config_dirty and receipts.get(ident) == value and not settled_dirty and not delivery_dirty:
                return
            receipts[ident] = value
            if ident in self.rows:
                self.rows[ident] = dict(self.rows[ident])
            if settled_dirty:
                settled.pop(ident, None)
            if delivery and value in ("accepted", "rejected"):
                delivery["state"] = value
                delivery.pop("settled", None)
            try:
                if defer_save and not require_durable:
                    pass
                elif require_durable:
                    self._save_delivery_state("receipt")
                else:
                    self._checkpoint_native_evidence("receipt")
            finally:
                self.seq += 1
                self.delivery_wake.set()

    def is_snapshot_probe(self):
        return bool(getattr(self._snapshot_probe_tls, "active", False))

    def cached_snapshot_probe(self, key, probe_fn, ttl=1.0, cold_timeout=0.2, pending_value=None):
        if not self.is_snapshot_probe():
            return probe_fn()
        now = time.monotonic()
        with self._probe_lock:
            if len(self._probe_cache) > 8:
                self._probe_cache.clear()
            entry = self._probe_cache.get(key)
            if entry is not None and not entry["running"] and entry["ts"] is not None and now - entry["ts"] < ttl:
                return entry["value"]
            if entry is not None and entry["ts"] is not None:
                if not entry["running"] and now - entry["ts"] >= ttl:
                    self._start_snapshot_probe_locked(key, probe_fn)
                return entry["value"]
            if entry is None:
                entry = {"ts": None, "value": pending_value, "running": False, "done": threading.Event()}
                self._probe_cache[key] = entry
            if not entry["running"]:
                self._start_snapshot_probe_locked(key, probe_fn)
            done = entry["done"]
        done.wait(cold_timeout)
        with self._probe_lock:
            cur = self._probe_cache.get(key)
            if cur is not None and cur["ts"] is not None:
                return cur["value"]
            return pending_value

    def _start_snapshot_probe_locked(self, key, probe_fn):
        entry = self._probe_cache.get(key)
        if entry is None:
            entry = {"ts": None, "value": None, "running": False, "done": threading.Event()}
            self._probe_cache[key] = entry
        entry["running"] = True
        done = entry["done"]
        def run():
            try:
                value = probe_fn()
            except Exception:
                value = entry["value"]
            now = time.monotonic()
            changed = False
            with self._probe_lock:
                cur = self._probe_cache.get(key)
                if cur is entry:
                    changed = entry["ts"] is not None and entry["value"] != value
                    entry["ts"] = now
                    entry["value"] = value
                    entry["running"] = False
            done.set()
            if changed:
                with self.lock:
                    self.seq += 1
        threading.Thread(target=run, daemon=True, name="LumaReleaseProbe").start()

    def read_subagent(self, agent_id, after=None):
        with self.lock:
            self.touch()
            agent = self.subagents.get(agent_id)
            if agent is None:
                raise Rejected(tr("子代理不存在", "Subagent not found"))
            rev = self._subagent_msg_rev.get(agent_id, self.seq)
            if after is not None and after == rev:
                return {"unchanged": True, "revision": rev}
            summary = {k: v for k, v in agent.items() if k != "messages"}
            messages = [dict(m) for m in agent["messages"]] if isinstance(agent.get("messages"), list) else []
            return {
                "agent": summary,
                "messages": messages,
                "revision": rev,
                "cli": self.data.get("cli", ""),
                "receipts": dict(self.config.get("receipts", {})),
                "inputEvidenceProtocol": self.input_evidence_protocol,
            }

    def _build_snapshot_locked(self, since, mode, releasable, delta=False, rows_after=None, base_instance=None, subagent_summaries=False):
        if not isinstance(self.rows, _TrackedRows):
            self.rows = _TrackedRows(self.rows)
            self._snapshot_instance_id = uuid.uuid4().hex
        creation_unknown = bool(self.config.get("creationUnknown"))
        background_busy = bool(self.has_background_work_locked())
        release_state = (bool(mode), releasable, self.released, self.close_pending, creation_unknown, background_busy)
        if release_state != self.release_snapshot_state:
            self.release_snapshot_state = release_state
            self.seq += 1
        instance_mismatch = bool(delta and base_instance and base_instance != self._snapshot_instance_id)
        rows_stale = bool(delta and rows_after is not None and rows_after != self.rows.version)
        if since == self.seq and not instance_mismatch and not rows_stale:
            if delta or subagent_summaries:
                return {"unchanged": True, "revision": self.seq, "snapshotInstanceId": self._snapshot_instance_id, "rowsRevision": self.rows.version}
            return {"unchanged": True, "revision": self.seq}
        observer = {"connected": False, "connecting": False, "canOpenTui": False} if self.close_pending else {}
        data_copy = {
            k: (copy_task_plan(v) if k == "taskPlan"
                else [dict(x) if isinstance(x, dict) else x for x in v] if isinstance(v, list)
                else dict(v) if isinstance(v, dict) else v)
            for k, v in self.data.items()
        }
        delta_fields = {}
        use_delta = False
        if delta and base_instance == self._snapshot_instance_id and rows_after is not None:
            row_delta = self.rows.delta_since(rows_after)
            if row_delta is not None:
                upsert_keys, remove_keys = row_delta
                delta_fields = {
                    "deltaMode": "delta",
                    "baseRowsRevision": rows_after,
                    "rowsRevision": self.rows.version,
                    "snapshotInstanceId": self._snapshot_instance_id,
                    "upsertRows": [dict(self.rows[k]) for k in upsert_keys],
                    "removeRowIds": remove_keys,
                }
                use_delta = True
        if not use_delta:
            messages_copy = [dict(r) for r in self.rows.values()]
            if delta or subagent_summaries:
                delta_fields = {
                    "deltaMode": "full",
                    "rowsRevision": self.rows.version,
                    "snapshotInstanceId": self._snapshot_instance_id,
                }
        if subagent_summaries:
            subagents_copy = [
                {
                    **{k: v for k, v in a.items() if k != "messages"},
                    "messageCount": len(a["messages"]) if isinstance(a.get("messages"), list) and a["messages"] else int(a.get("messageCount") or 0),
                    "messagesRevision": self._subagent_msg_rev.get(a.get("id", ""), 0),
                }
                for a in self.subagents.values()
            ]
        else:
            subagents_copy = [
                {**a, "messages": [dict(m) for m in a["messages"]]} if isinstance(a.get("messages"), list) else dict(a)
                for a in self.subagents.values()
            ]
        deliveries = self.config.get("deliveries", {})
        result = {
            **data_copy, **observer,
            "capabilities": {**self.data["capabilities"], "release": bool(mode)},
            "releasable": releasable, "released": self.released, "releasePending": self.close_pending,
            "backgroundBusy": background_busy,
            "creationUnknown": creation_unknown,
            "error": self.delivery_storage_error or self.close_error or self.data.get("error"),
            "subAgents": subagents_copy, "revision": self.seq,
            "receipts": dict(self.config.get("receipts", {})),
            "inputEvidenceProtocol": self.input_evidence_protocol,
            "consumedSubmissions": dict(self.config.get("consumedSubmissions", {})),
            "admittedDisplaySubmissions": dict(self.config.get("admittedDisplaySubmissions", {})),
            "deliveries": {key: {"state": value["state"]} for key, value in deliveries.items()},
            "takebacks": {key: {"operationId": value["takebackId"], "payload": dict(value["payload"])}
                          for key, value in deliveries.items()
                          if value.get("takebackId") and value["state"] == "cancelled"},
            "hostQueue": [{"id": key, "text": value["payload"]["text"],
                           "status": tr("插话 · 等待接收", "Steer · Waiting") if value["payload"].get("steer") else tr("待发", "Queued"),
                           "clientUserMessageId": key,
                           "canRemove": not bool(value["payload"].get("steer")),
                           "canSteer": bool(self.data["running"] and not value["payload"].get("steer") and self.can_steer(value["payload"])),
                           "canEdit": not bool(value["payload"].get("steer")), "hostOwned": True}
                          for key, value in deliveries.items() if value["state"] == "queued"] + self.extra_host_queue(),
            **delta_fields,
        }
        if not use_delta:
            result["messages"] = messages_copy
        return result

    def snapshot(self, since=None, touch=True, delta=False, rows_after=None, base_instance=None, subagent_summaries=False):
        result = self._snapshot(since=since, touch=touch, delta=delta, rows_after=rows_after, base_instance=base_instance, subagent_summaries=subagent_summaries)
        self._record_snapshot_diag(result)
        return result

    def _record_snapshot_diag(self, result):
        if not isinstance(result, dict):
            return
        fields = {"phase": "snapshot", "result": "unknown" if result.get("unchanged") else "ok",
                  "site": self._diag_site_name("snapshot")}
        metrics = {}
        revision = result.get("revision")
        if isinstance(revision, int) and not isinstance(revision, bool):
            metrics["revision"] = revision
        messages = result.get("messages")
        if isinstance(messages, list):
            metrics["messages"] = len(messages)
        upserts = result.get("upsertRows")
        if isinstance(upserts, list):
            metrics["rows"] = len(upserts)
        requests = result.get("requests")
        if isinstance(requests, list):
            metrics["pending"] = len(requests)
        subagents = result.get("subAgents")
        if isinstance(subagents, list):
            metrics["subagents"] = len(subagents)
        if metrics:
            fields["metrics"] = metrics
        self.diag_record("snapshot.emitted", **fields)

    def _snapshot(self, since=None, touch=True, delta=False, rows_after=None, base_instance=None, subagent_summaries=False):
        with self.lock:
            if touch:
                self.touch()
            mode = self.release_mode()
            mem_blocker = self.fast_release_blocker()
            if not mode or mem_blocker is not None:
                return self._build_snapshot_locked(since, mode, False, delta=delta, rows_after=rows_after, base_instance=base_instance, subagent_summaries=subagent_summaries)
            if (
                "release_blocker" not in self.__dict__
                and type(self).release_blocker is Session.release_blocker
                and (not self.check_peer_background_children or self.peer is None)
            ):
                return self._build_snapshot_locked(since, mode, True, delta=delta, rows_after=rows_after, base_instance=base_instance, subagent_summaries=subagent_summaries)
        prev_probe = getattr(self._snapshot_probe_tls, "active", False)
        self._snapshot_probe_tls.active = True
        try:
            external_blocker = self.release_blocker()
        finally:
            self._snapshot_probe_tls.active = prev_probe
        with self.lock:
            mode = self.release_mode()
            mem_blocker = self.fast_release_blocker()
            releasable = bool(mode) and mem_blocker is None and external_blocker is None
            return self._build_snapshot_locked(since, mode, releasable, delta=delta, rows_after=rows_after, base_instance=base_instance, subagent_summaries=subagent_summaries)

    def extra_host_queue(self):
        return []

    def start(self, argv, env_overrides=None):
        env = os.environ.copy()
        env["LUMA_LANG"] = lang_code()
        if self.config.get("browserConfig"):
            env["LUMA_BROWSER_CONFIG"] = self.config["browserConfig"]
        if env_overrides: env.update(env_overrides)
        self.peer = Peer(argv, self.config["cwd"], self.event, self.exited, env, lambda: bool(self.pending_requests), diag_sink=self.diag_record, diag_site=getattr(self, "diag_site", "base"))
        self.peer.start_read()

    def consumed(self, ident, *, defer_save=False):
        with self.lock:
            if not ident or self.config.get("consumedSubmissions", {}).get(ident): return
            self.config.setdefault("consumedSubmissions", {})[ident] = True
            row = self.rows.get(ident)
            if row: self.row({**row, "origin": "native"})
            try:
                if not defer_save:
                    self._checkpoint_native_evidence("consumed")
            finally: self.seq += 1

    def call(self, method, params=None, timeout=45, pause_for_user=True, on_uncertain=None):
        options = {"pause_for_user": False} if not pause_for_user else {}
        if on_uncertain is not None: options["on_uncertain"] = on_uncertain
        return self.peer.call(method, params, self.dialect, timeout, **options)

    def diagnostic(self, event, error=None):
        directory = self.config.get("ownerDirectory")
        if not directory: return
        try:
            target = Path(directory); target.mkdir(mode=0o700, parents=True, exist_ok=True)
            file = target / "native-owner.log"
            with self.lock:
                if file.exists() and file.stat().st_size > 64 * 1024:
                    file.write_bytes(file.read_bytes()[-32 * 1024:])
                with file.open("a") as out:
                    os.chmod(file, 0o600)
                    out.write(json.dumps({"time":time.time(), "event":event, "cause":type(error).__name__ if error else ""}) + "\n")
        except OSError: pass

    def exited(self, error):
        self.diagnostic("observer-disconnected", error)
        self.update(connected=False, requests=[], error=str(error))

    def request(self, key, raw, title, body, choices=None, questions=None, external_url=None, submit_choice=None, skip_choice=None):
        with self.lock:
            self.pending_requests[str(key)] = raw
            requests = [r for r in self.data["requests"] if r["id"] != str(key)]
            requests.append({"id": str(key), "title": title, "body": body,
                             "choices": choices or [], "questions": questions or [],
                             **({"submitChoice": submit_choice, "skipChoice": skip_choice} if questions else {}),
                             **({"externalUrl": external_url} if external_url else {})})
            self.update(requests=requests)

    def answered(self, key):
        with self.lock:
            self.pending_requests.pop(key, None)
            self.update(requests=[r for r in self.data["requests"] if r["id"] != key])

    def submit(self, payload):
        ident = payload["submissionId"]
        with self.operation:
            with self.lock: self.require_observer()
            receipts = self.config.setdefault("receipts", {})
            if ident in receipts:
                return {"receipt": receipts[ident]}
            self.validate_prompt(payload)
            self._capture_diag_context(ident)
            self.receipt(ident, "unknown", require_durable=True)
            self.diag_record("submit.admitted", submission=ident, phase="submit", result="ok", site=self._diag_site_name("submit"))
            try:
                accepted = self.prompt(payload)
            except Rejected as exc:
                self.diag_record("submit.rejected", submission=ident, phase="rejected", result="rejected",
                                 errorType=diag_error_type(exc), site=self._diag_site_name("submit"))
                self.receipt(ident, "rejected")
                raise
            if accepted:
                self.receipt(ident, "accepted")
            return {"receipt": receipts[ident]}

    def can_steer(self, payload):
        return bool(self.data["capabilities"].get("steer"))

    def can_dispatch_queued(self):
        return True

    def validate_prompt(self, payload):
        if not self.data["connected"]:
            raise Rejected(tr("CLI 未连接", "CLI is not connected"))
        if not payload.get("text", "").strip() and not payload.get("images"):
            raise Rejected(tr("请输入消息或图片", "Enter a message or attach an image"))
        caps = self.data["capabilities"]
        if payload.get("images") and not caps.get("images"):
            raise Rejected(tr("此 CLI 协议当前不支持图片", "This CLI protocol does not support images"))
        if payload.get("skills") and not caps.get("skills"):
            raise Rejected(tr("此 CLI 未提供逐消息 Skill 选择", "This CLI does not support per-message skill selection"))
        if payload.get("steer") and not self.can_steer(payload):
            raise Rejected(tr("此 CLI 未提供运行中引导", "This CLI does not support steering while running"))
        if self.data["running"] and not caps.get("queue") and not payload.get("steer"):
            raise Rejected(tr("此 CLI 没有原生待发队列，请等待当前回合结束", "This CLI has no native pending queue; wait for the current turn to finish"))

    def admit(self, payload):
        ident = payload["submissionId"]
        if not isinstance(ident, str) or not ident or len(ident) > 160: raise Rejected(tr("无效发送标识", "Invalid submission ID"))
        payload = copy.deepcopy(payload)
        with self.lock:
            self.require_observer()
            deliveries = self.config.setdefault("deliveries", {})
            old = deliveries.get(ident)
            if old:
                if old["payload"] != payload: raise Rejected(tr("发送标识已用于不同内容", "Submission ID was already used for different content"))
                return {"hostAdmitted": True, "deliveryState": old["state"]}
            if ident in self.config.get("receipts", {}):
                return {"hostAdmitted": True, "deliveryState": self.config["receipts"][ident]}
            if not payload.get("text", "").strip() and not payload.get("images"):
                raise Rejected(tr("请输入消息或图片", "Enter a message or attach an image"))
            deliveries[ident] = {"state": "queued", "payload": payload,
                "settings": {k: self.data.get(k, "") for k in ("model", "effort", "permission", "speed", "preset")}}
            try: self._save_delivery_state("admission")
            except DeliveryPersistenceError:
                del deliveries[ident]
                raise
            self._capture_diag_context(ident)
            self.seq += 1
            self.start_delivery_worker()
            self.delivery_wake.set()
            self.diag_record("submit.admitted", submission=ident, phase="submit", result="ok", site=self._diag_site_name("submit"))
            return {"hostAdmitted": True, "deliveryState": "queued"}

    def start_delivery_worker(self):
        with self.lock:
            if self.released or self.close_pending or not any(d["state"] == "queued" for d in self.config.get("deliveries", {}).values()): return
            if self.delivery_worker and self.delivery_worker.is_alive(): return
            self.delivery_worker = threading.Thread(target=self.deliver_pending, daemon=True, name="LumaDelivery")
            self.delivery_worker.start()
            self.delivery_wake.set()

    def deliver_pending(self):
        while True:
            with self.lock:
                if self.released or self.close_pending or not any(d["state"] == "queued" for d in self.config.get("deliveries", {}).values()):
                    self.delivery_worker = None
                    return
            self.delivery_wake.wait()
            self.delivery_wake.clear()
            with self.operation:
                with self.lock:
                    if self.released or self.close_pending: continue
                    deliveries = self.config.get("deliveries", {})
                    if self.delivery_storage_error is not None: continue
                    if not self.data["connected"] or self.data.get("connecting"): continue
                    if not self.correlated_delivery and any(
                        v in ("unknown", "pending") and not (v == "unknown" and self._is_settled_uncertain(k))
                        for k, v in self.config.get("receipts", {}).items()
                    ): continue
                    caps = self.data["capabilities"]
                    def runnable(value):
                        if value["state"] != "queued": return False
                        if not self.data["running"]:
                            return bool(self.can_dispatch_queued())
                        can_steer = self.can_steer(value["payload"])
                        want_steer = bool(value["payload"].get("steer")) or self.busy_default_steer
                        return (want_steer and can_steer) or bool(caps.get("queue"))
                    candidate = next(((key, value) for key, value in deliveries.items() if runnable(value)), None)
                    if not candidate: continue
                    ident, delivery = candidate
                    can_steer = self.can_steer(delivery["payload"])
                    want_steer = bool(delivery["payload"].get("steer")) or self.busy_default_steer
                    payload = copy.deepcopy(delivery["payload"])
                    payload["steer"] = bool(self.data["running"] and want_steer and can_steer)
                    previous = copy.deepcopy(delivery)
                    receipts = self.config.setdefault("receipts", {})
                    had_receipt = ident in receipts
                    previous_receipt = receipts.get(ident)
                    def restore_before_dispatch():
                        delivery.clear(); delivery.update(previous)
                        if had_receipt: receipts[ident] = previous_receipt
                        else: receipts.pop(ident, None)
                        self.seq += 1
                    try:
                        if any(self.data.get(k, "") != v for k, v in delivery["settings"].items()):
                            raise Rejected(tr("待发消息的会话设置已改变", "Session settings changed while message was queued"))
                        self.validate_prompt(payload)
                    except Rejected as exc:
                        delivery["error"] = str(exc)
                        try: self.receipt(ident, "rejected", require_durable=True)
                        except DeliveryPersistenceError: restore_before_dispatch()
                        else: self.update(error=str(exc))
                        continue
                    delivery["state"] = "dispatching"
                    receipts[ident] = "unknown"
                    try: self._save_delivery_state("claim")
                    except DeliveryPersistenceError:
                        restore_before_dispatch()
                        continue
                    self.seq += 1
                try:
                    if self.prompt(payload): self.receipt(ident, "accepted")
                    self.diag_record("submit.sent", submission=ident, phase="sent", result="ok", site=self._diag_site_name("submit"))
                except DeliveryPersistenceError:
                    pass
                except Rejected as exc:
                    self.diag_record("submit.failed", submission=ident, phase="failed", result="failed",
                                     errorType=diag_error_type(exc), site=self._diag_site_name("submit"))
                    try: self.receipt(ident, "rejected")
                    except DeliveryPersistenceError: pass
                    else: self.update(error=str(exc))
                except Exception as exc:
                    self.diag_record("submit.failed", submission=ident, phase="failed", result="failed",
                                     errorType=diag_error_type(exc), site=self._diag_site_name("submit"))
                    self.update(error=str(exc))
                finally:
                    with self.lock:
                        if delivery["state"] == "dispatching":
                            delivery["state"] = "unknown"
                            if self.delivery_storage_error is None:
                                try: self._save_delivery_state("settlement")
                                except DeliveryPersistenceError: pass
                            self.seq += 1
                        if self.delivery_storage_error is None: self.delivery_wake.set()

    def steer_pending(self, ident):
        with self.lock:
            self.require_observer()
            if not self.data["running"]: raise Rejected(tr("当前任务已结束，消息将按队列顺序发送", "Current turn has ended; message will be sent in queue order"))
            delivery = self.config.get("deliveries", {}).get(ident)
            if not delivery or delivery["state"] != "queued": raise Rejected(tr("消息已离开待发队列", "Message is no longer in the pending queue"))
            if not self.can_steer(delivery["payload"]): raise Rejected(tr("此消息不支持在运行中插话", "This message cannot steer while running"))
            if delivery["payload"].get("steer"): return {"steered": True}
            delivery["payload"]["steer"] = True
            try: self._save_delivery_state("steer")
            except DeliveryPersistenceError:
                delivery["payload"]["steer"] = False
                raise
            self.seq += 1
            self.start_delivery_worker()
            self.delivery_wake.set()
            return {"steered": True}

    def cancel_pending(self, ident):
        with self.lock:
            self.require_observer()
            delivery = self.config.get("deliveries", {}).get(ident)
            if not delivery or delivery["state"] != "queued": raise Rejected(tr("消息已离开待发队列", "Message is no longer in the pending queue"))
            delivery["state"] = "cancelled"
            try: self._save_delivery_state("cancellation")
            except DeliveryPersistenceError:
                delivery["state"] = "queued"
                raise
            self.seq += 1
            self.delivery_wake.set()
            return {"cancelled": True}

    def take_back(self, ident, operation_id, expected):
        if not isinstance(operation_id, str) or not 0 < len(operation_id) <= 160:
            raise Rejected(tr("无效取回标识", "Invalid take-back ID"))
        with self.lock:
            self.require_observer()
            delivery = self.config.get("deliveries", {}).get(ident)
            if not delivery: raise Rejected(tr("消息已离开待发队列", "Message is no longer in the pending queue"))
            payload = delivery["payload"]
            actual = {key: payload.get(key, [] if key != "text" else "") for key in ("text", "images", "skills")}
            if actual != expected: raise Rejected(tr("取回内容与原待发身份不一致", "Take-back payload does not match queued item"))
            if delivery.get("takebackId") == operation_id and delivery["state"] == "cancelled":
                return {"takenBack": True}
            if delivery["state"] != "queued" or delivery.get("takebackId") or ident in self.config.get("receipts", {}):
                raise Rejected(tr("消息已开始投递，不能返回输入框", "Message dispatch has started and cannot be returned to composer"))
            delivery["state"] = "cancelled"
            delivery["takebackId"] = operation_id
            try: self._save_delivery_state("takeback")
            except DeliveryPersistenceError:
                delivery["state"] = "queued"
                delivery.pop("takebackId", None)
                raise
            self.seq += 1
            self.delivery_wake.set()
            return {"takenBack": True}

    def action(self, name, data):
        with self.lock:
            self.require_observer()
            self.touch()
            self.action_leases += 1
        try: return self._action(name, data)
        finally:
            with self.lock:
                self.action_leases -= 1
                self.touch()

    def _action(self, name, data):
        if name == "submit": return self.admit(data)
        if name == "steer-pending": return self.steer_pending(data["id"])
        if name == "cancel-pending": return self.cancel_pending(data["id"])
        if name == "take-back": return self.take_back(data["id"], data["operationId"], data["expectedPayload"])
        if name == "send":
            return self.submit(data)
        if name == "answer":
            with self.answer_lock: return self.answer(data)
        if name == "stop": return self.stop()
        if name == "terminal": return {"terminal": self.terminal()}
        with self.operation:
            if name == "refresh":
                result = self.refresh()
                with self.lock:
                    if self.delivery_storage_error is not None: self._save_delivery_state("recovery")
                return result
            if name == "configure":
                if any(
                    d["state"] in ("queued", "dispatching", "unknown") and not (d["state"] == "unknown" and self._is_settled_uncertain(k))
                    for k, d in self.config.get("deliveries", {}).items()
                ):
                    raise Rejected(tr("请等待已提交消息结算后修改设置", "Wait for submitted messages to settle before changing settings"))
                return self.configure(data)
            if name == "rename": return self.rename(data["title"])
            if name == "compact": return self.compact()
            if name == "queue": return self.queue_change(data)
        raise Rejected(tr("不支持的操作：", "Unsupported action: ") + name)

    def require_observer(self):
        if self.close_pending: raise Conflict(tr("会话资源正在释放，请使用原会话身份重新连接完成清理", "Session resources are being released; reconnect with original session identity to finish cleanup"))
        if self.released: raise Conflict(tr("会话运行资源已释放，请使用原会话身份重新连接", "Session runtime resources have been released; reconnect with original session identity"))

    def release_mode(self):
        return None

    def has_background_work_locked(self):
        return False

    def fast_release_blocker(self):
        with self.lock:
            if self.released: return tr("会话运行资源已释放", "Session runtime resources already released")
            if self.close_pending: return tr("会话资源释放尚未完成", "Session resource release is still in progress")
            if not self.release_mode(): return tr("此原生入口尚不支持安全释放后恢复", "This native entry does not support safe release and resume")
            if not self.config.get("nativeId"): return tr("原生会话身份尚未确认", "Native session identity has not been confirmed")
            if self.action_leases: return tr("会话操作仍在进行", "Session action is still in progress")
            if not self.data["connected"] or self.data.get("connecting") or not self.peer or self.peer.closed:
                return tr("原生连接状态尚未确认", "Native connection state has not been confirmed")
            if self.data["running"] or getattr(self, "current_submission", None): return tr("原生回合尚未结算", "Native turn has not settled")
            if self.pending_requests or self.data["requests"]: return tr("原生请求等待处理", "Native request is awaiting user action")
            if self.data["queue"] or self.data.get("nativeQueuePending"): return tr("原生队列尚未清空", "Native queue is not empty")
            if self.delivery_storage_error is not None: return tr("发送账本尚未可靠保存", "Delivery ledger has not been reliably saved")
            if any(
                d["state"] in ("queued", "dispatching", "unknown", "pending") and not (d["state"] == "unknown" and self._is_settled_uncertain(k))
                for k, d in self.config.get("deliveries", {}).items()
            ):
                return tr("后台消息尚未结算", "Background messages have not settled")
            if any(
                r in ("unknown", "pending", "dispatching", "queued") and not (r == "unknown" and self._is_settled_uncertain(k))
                for k, r in self.config.get("receipts", {}).items()
            ):
                return tr("原生送达尚未确认", "Native delivery receipt has not been confirmed")
            terminal = {"succeeded", "completed", "failed", "cancelled", "closed", "aborted"}
            if any(a.get("status") not in terminal for a in self.subagents.values()): return tr("子代理尚未确认结束", "Subagent has not been confirmed finished")
            if any(r.get("role") == "tool" and r.get("status") in ("running", "in_progress", "pending", "unknown") for r in self.rows.values()):
                return tr("工具状态尚未确认结束", "Tool status has not been confirmed finished")
            if getattr(self.peer, "pending", {}): return tr("原生协议请求尚未结束", "Native protocol request is still pending")
            return None

    def release_blocker(self):
        with self.lock:
            blocker = self.fast_release_blocker()
            if blocker is not None:
                return blocker
            pid = None
            if self.check_peer_background_children:
                proc = getattr(self.peer, "proc", None) if self.peer else None
                cand = getattr(proc, "pid", None)
                if isinstance(cand, int) and cand > 0:
                    pid = cand
        if pid is None:
            return None
        return self.cached_snapshot_probe(
            ("peer-bg", pid),
            lambda: tr("后台子进程仍在运行", "Background subprocess is still running") if non_mcp_background_child_alive(pid) else None,
            pending_value=tr("正在确认后台子进程状态", "Checking background subprocess status"),
        )

    def release_resources(self, native, protocol=None):
        if not self.operation.acquire(blocking=False): raise Conflict(tr("会话操作仍在进行", "Session action is still in progress"))
        try:
            self.terminate_on_close = True
            with self.lock:
                if not native or native != self.config.get("nativeId"): raise Conflict(tr("原生会话身份不匹配", "Native session identity mismatch"))
                if protocol is not None and protocol != self.config.get("nativeProtocol"): raise Conflict(tr("原生协议身份不匹配", "Native protocol identity mismatch"))
                already_pending = self.close_pending
                if not already_pending:
                    blocker = self.fast_release_blocker()
                    if blocker: raise Conflict(blocker)
            if not already_pending:
                blocker = self.release_blocker()
                if blocker: raise Conflict(blocker)
                with self.lock:
                    if not native or native != self.config.get("nativeId"): raise Conflict(tr("原生会话身份不匹配", "Native session identity mismatch"))
                    if protocol is not None and protocol != self.config.get("nativeProtocol"): raise Conflict(tr("原生协议身份不匹配", "Native protocol identity mismatch"))
                    if not self.close_pending:
                        blocker = self.fast_release_blocker()
                        if blocker: raise Conflict(blocker)
                        self.save()
                        self.close_pending = True
                        self.seq += 1
                        self.delivery_wake.set()
            self.finish_observer_close()
            original_protocol = self.config.get("nativeProtocol")
            return {"released": True, "nativeId": native, **({"nativeProtocol": original_protocol} if original_protocol is not None else {})}
        finally:
            self.terminate_on_close = False
            self.operation.release()

    def destroy_resources(self):
        with self.lock:
            self.close_pending = True
            self.released = True
            self.seq += 1
            self.delivery_wake.set()
            peer = self.peer
            self.peer = None
        tail_stop = getattr(self, "tail_stop", None)
        if tail_stop is not None:
            try: tail_stop.set()
            except Exception: pass
        if peer is not None:
            try: peer.close()
            except Exception: pass
        browser = getattr(self, "auth_browser", None)
        if browser is not None:
            try: browser.close()
            except Exception: pass
        owner = getattr(self, "owner", None)
        if owner is not None:
            try: owner.stop(force=True)
            except Exception: pass
        self._unlink_permission_module()
        self._finalize_closed_state(set_released_attr=False)

    def _owner_bg_release_blocker(self, probe_tag, child_alive_fn=non_mcp_background_child_alive):
        with self.lock:
            owner = getattr(self, "owner", None)
            cand = owner.handle.get("pid") if owner else None
            pid = cand if isinstance(cand, int) and cand > 0 else None
        if pid is None:
            return None
        return self.cached_snapshot_probe(
            (probe_tag, pid),
            lambda: tr("后台子进程仍在运行", "Background subprocess is still running")
            if child_alive_fn(pid) else None,
            pending_value=tr("正在确认后台子进程状态", "Checking background subprocess status"),
        )

    def _rollback_launched_owner(self, launched=True, proc=None, save=True):
        owner = getattr(self, "owner", None)
        if not launched or owner is None or self.config.get("creationUnknown"):
            return False
        try:
            owner.stop(force=True)
            if save:
                self.save()
        except Exception:
            pass
        if proc is not None:
            try:
                proc.wait(timeout=1)
            except Exception:
                pass
        return True

    def _unlink_permission_module(self):
        temp_mod = getattr(self, "permission_module", None)
        if temp_mod is not None:
            try: temp_mod.unlink(missing_ok=True)
            except OSError: pass
            self.permission_module = None

    def _finalize_closed_state(self, set_released_attr=False):
        with self._probe_lock:
            self._probe_cache.clear()
        with self.lock:
            if set_released_attr:
                self.released = True
                self.peer = None
            self.close_pending = False
            self.close_error = None
            self.pending_requests.clear()
            self.rows.clear(); self.subagents.clear(); self.media_files.clear()
            self.data.update(connected=False, released=True, models=[], skills=[], mcp=[], metrics=[], taskPlan=None)
            self.seq += 1
        reclaim_memory()

    def retire_observer(self):
        if not self.operation.acquire(blocking=False): raise Conflict(tr("旧会话操作仍在进行", "Previous session action is still in progress"))
        try:
            with self.lock:
                if self.action_leases: raise Conflict(tr("旧会话操作仍在进行", "Previous session action is still in progress"))
                self.close_pending = True
                self.seq += 1
                self.delivery_wake.set()
            self.finish_observer_close()
        finally: self.operation.release()

    def finish_observer_close(self):
        try:
            if self.peer: self.peer.close()
            owner = getattr(self, "owner", None)
            if getattr(self, "terminate_on_close", False) and owner is not None:
                owner.stop()
            self._unlink_permission_module()
        except Exception as exc:
            with self.lock:
                self.close_error = tr("会话资源释放未完成，请重试释放或使用原记录重新连接完成清理", "Session resource release incomplete; retry release or reconnect with original record to finish cleanup")
                self.seq += 1
            self.diagnostic("observer-close-failed", exc)
            raise OSError(self.close_error) from exc
        self._finalize_closed_state(set_released_attr=True)

    def event(self, frame): pass
    def refresh(self): return {}
    def configure(self, data): raise Rejected(tr("此原生协议未提供当前设置接口", "This native protocol does not support changing settings"))
    def rename(self, title): raise Rejected(tr("此原生协议未提供改名接口", "This native protocol does not support renaming"))
    def compact(self): raise Rejected(tr("此原生协议未提供压缩接口", "This native protocol does not support compaction"))
    def stop(self): raise Rejected(tr("此原生协议未提供中断接口", "This native protocol does not support stopping"))
    def queue_change(self, data): raise Rejected(tr("此原生队列没有该操作", "This native queue does not support that action"))
    def answer(self, data): raise Rejected(tr("审批不存在或已过期", "Approval request does not exist or has expired"))
    def terminal(self): raise Rejected(tr("此原生入口尚未提供共享 TUI", "This native entry does not support shared TUI"))
