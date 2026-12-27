import fcntl
import hashlib
import http.client
import json
import os
import re
import ssl
import subprocess
import threading
import time
import urllib.error
import urllib.request
from collections import OrderedDict
from pathlib import Path
from urllib.parse import urlparse


CONFIG_ENV = "LUMA_REASONING_TRANSLATE_CONFIG"
DEFAULT_CACHE_MAX_ENTRIES = 10000

_FENCED_CODE_RE = re.compile(r"```.*?```", re.DOTALL)
_INLINE_CODE_RE = re.compile(r"`[^`\n]+`")
_URL_RE = re.compile(r"https?://\S+")
_PATH_RE = re.compile(r"(?<![A-Za-z0-9_])(?:/[\w.@+-]+){2,}")
_CJK_RE = re.compile(r"[\u3400-\u4dbf\u4e00-\u9fff\uf900-\ufaff]")
_EN_WORD_RE = re.compile(r"[A-Za-z]{2,}")
_PARA_SPLIT_RE = re.compile(r"\n[ \t]*\n+")

DEFAULT_SYSTEM_PROMPT = (
    "把下面这段 AI 编程助手的英文思考摘要，意译成自然、通俗、简洁的简体中文。\n"
    "要求：\n"
    "- 像人话一样顺口，去掉生硬的英文报告腔和翻译腔。\n"
    "- 只输出中文译文，不要加引号、前缀、标签或任何解释。\n"
    "- 保留其中的文件路径、命令名、代码标识符、网址和 Markdown 格式。"
)

DEFAULT_CONFIG = {
    "enabled": False,
    "provider": "gemini",
    "baseUrl": "",
    "apiKey": "",
    "apiKeyEnv": "",
    "model": "",
    "targetLang": "zh-CN",
    "holdMode": "strict",
    "holdTimeoutSec": 4.0,
    "requestTimeoutSec": 8.0,
    "debounceSec": 0.45,
    "maxConcurrency": 6,
    "translateHistoryLimit": 0,
    "historyMaxAgeSec": 120.0,
    "onlyActiveViewed": True,
    "activeViewWindowSec": 45.0,
    "disableThinking": True,
    "clis": [],
    "gcpProject": "",
    "gcpLocation": "us-central1",
    "gcpAccessToken": "",
    "gcloudBin": "gcloud",
    "systemPrompt": "",
    "extraHeaders": {},
    "extraBody": {},
    "cachePath": "",
}


def is_reasoning_row(row):
    return isinstance(row, dict) and (row.get("role") == "reasoning" or row.get("kind") == "reasoning")


def split_paragraphs(text):
    raw = str(text or "").strip()
    if not raw:
        return []
    return [part.strip() for part in _PARA_SPLIT_RE.split(raw) if part.strip()]


def needs_translation(paragraph, target_lang="zh-CN"):
    raw = str(paragraph or "").strip()
    if not raw:
        return False
    cleaned = _FENCED_CODE_RE.sub(" ", raw)
    cleaned = _INLINE_CODE_RE.sub(" ", cleaned)
    cleaned = _URL_RE.sub(" ", cleaned)
    cleaned = _PATH_RE.sub(" ", cleaned)
    cleaned = cleaned.strip()
    if not cleaned:
        return False
    lang = str(target_lang or "zh-CN").lower()
    if lang.startswith("zh"):
        cjk = len(_CJK_RE.findall(cleaned))
        en_words = len(_EN_WORD_RE.findall(cleaned))
        if en_words >= 3 and cjk < en_words * 0.6:
            return True
        if en_words >= 2 and cjk == 0 and len(cleaned) >= 12:
            return True
        return False
    return len(cleaned) >= 12


def _deep_merge(base, extra):
    if not isinstance(extra, dict):
        return base
    out = dict(base)
    for key, value in extra.items():
        if isinstance(value, dict) and isinstance(out.get(key), dict):
            out[key] = _deep_merge(out[key], value)
        else:
            out[key] = value
    return out


def _is_loopback_url(url):
    if not url:
        return False
    try:
        host = (urlparse(url).hostname or "").lower()
    except ValueError:
        return False
    return host in ("127.0.0.1", "localhost", "::1")


def _positive_float(value, default, minimum=0.0):
    try:
        parsed = float(value)
    except (TypeError, ValueError):
        return default
    return parsed if parsed >= minimum else default


def _int_value(value, default):
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def normalize_config(raw):
    cfg = dict(DEFAULT_CONFIG)
    if isinstance(raw, dict):
        for key in DEFAULT_CONFIG:
            if key in raw and raw[key] is not None:
                cfg[key] = raw[key]
    cfg["enabled"] = bool(cfg["enabled"])
    cfg["provider"] = str(cfg["provider"] or "gemini").strip().lower()
    cfg["baseUrl"] = str(cfg["baseUrl"] or "").strip()
    cfg["apiKey"] = str(cfg["apiKey"] or "").strip()
    cfg["apiKeyEnv"] = str(cfg["apiKeyEnv"] or "").strip()
    cfg["model"] = str(cfg["model"] or "").strip()
    cfg["targetLang"] = str(cfg["targetLang"] or "zh-CN").strip() or "zh-CN"
    hold_mode = str(cfg["holdMode"] or "strict").strip().lower()
    cfg["holdMode"] = hold_mode if hold_mode in ("strict", "replace") else "strict"
    cfg["holdTimeoutSec"] = _positive_float(cfg["holdTimeoutSec"], 4.0, minimum=0.05)
    cfg["requestTimeoutSec"] = _positive_float(cfg["requestTimeoutSec"], 8.0, minimum=0.2)
    cfg["debounceSec"] = _positive_float(cfg["debounceSec"], 0.45, minimum=0.0)
    cfg["maxConcurrency"] = max(1, min(16, _int_value(cfg["maxConcurrency"], 6)))
    cfg["translateHistoryLimit"] = _int_value(cfg["translateHistoryLimit"], 0)
    cfg["historyMaxAgeSec"] = _positive_float(cfg["historyMaxAgeSec"], 120.0, minimum=0.0)
    cfg["onlyActiveViewed"] = bool(cfg["onlyActiveViewed"])
    cfg["activeViewWindowSec"] = _positive_float(cfg["activeViewWindowSec"], 45.0, minimum=1.0)
    cfg["disableThinking"] = bool(cfg["disableThinking"])
    clis = cfg.get("clis")
    cfg["clis"] = [str(c).strip() for c in clis if str(c).strip()] if isinstance(clis, list) else []
    cfg["gcpProject"] = str(cfg["gcpProject"] or "").strip()
    cfg["gcpLocation"] = str(cfg["gcpLocation"] or "us-central1").strip() or "us-central1"
    cfg["gcpAccessToken"] = str(cfg["gcpAccessToken"] or "").strip()
    cfg["gcloudBin"] = str(cfg["gcloudBin"] or "gcloud").strip() or "gcloud"
    cfg["systemPrompt"] = str(cfg["systemPrompt"] or "").strip()
    cfg["extraHeaders"] = {str(k): str(v) for k, v in cfg["extraHeaders"].items()} if isinstance(cfg.get("extraHeaders"), dict) else {}
    cfg["extraBody"] = dict(cfg["extraBody"]) if isinstance(cfg.get("extraBody"), dict) else {}
    cfg["cachePath"] = str(cfg["cachePath"] or "").strip()
    return cfg


def resolve_api_key(cfg):
    if cfg["apiKey"]:
        return cfg["apiKey"]
    env_name = cfg["apiKeyEnv"]
    if env_name:
        return str(os.environ.get(env_name, "")).strip()
    return ""


def config_is_active(cfg, cli_name=""):
    if not cfg or not cfg.get("enabled"):
        return False
    clis = cfg.get("clis") or []
    if clis and cli_name and cli_name not in clis:
        return False
    provider = cfg.get("provider")
    if provider == "google_cloud_tllm":
        return bool(cfg.get("gcpProject"))
    if provider in ("gemini", "openai"):
        if not cfg.get("model"):
            return False
        key = resolve_api_key(cfg)
        if key:
            return True
        if provider == "openai" and (_is_loopback_url(cfg.get("baseUrl")) or "Authorization" in cfg.get("extraHeaders", {})):
            return True
        return False
    return False


def _cache_key(cfg, paragraph):
    provider = cfg["provider"]
    model_tag = cfg["model"] if provider != "google_cloud_tllm" else f"tllm:{cfg['gcpLocation']}"
    payload = f"{cfg['targetLang']}\0{provider}\0{model_tag}\0{paragraph}".encode("utf-8", "replace")
    return hashlib.sha256(payload).hexdigest()[:24]


def _default_cache_path(config_path):
    if config_path:
        try:
            return str(Path(config_path).parent / "reasoning-translate-cache.json")
        except Exception:
            pass
    return str(Path.home() / ".luma" / "reasoning-translate-cache.json")


class _GcloudTokenCache:
    def __init__(self):
        self._lock = threading.Lock()
        self._tokens = {}

    def get(self, gcloud_bin, force_refresh=False):
        now = time.monotonic()
        with self._lock:
            cached = self._tokens.get(gcloud_bin)
            if not force_refresh and cached and now < cached[1]:
                return cached[0]
        proc = subprocess.run(
            [gcloud_bin, "auth", "print-access-token"],
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
            timeout=10,
            check=False,
        )
        token = (proc.stdout or "").strip()
        if proc.returncode != 0 or not token:
            raise RuntimeError(f"gcloud auth print-access-token failed: {(proc.stderr or '').strip()[:160]}")
        with self._lock:
            self._tokens[gcloud_bin] = (token, time.monotonic() + 45 * 60)
        return token


_GCLOUD_TOKENS = _GcloudTokenCache()


class _KeepAlivePool:

    def __init__(self, max_per_host=4, idle_ttl=55.0):
        self._lock = threading.Lock()
        self._max_per_host = max_per_host
        self._idle_ttl = idle_ttl
        self._pool = {}
        self._ssl_ctx = ssl.create_default_context()

    def _has_env_proxy(self, scheme):
        for key in (f"{scheme}_proxy", f"{scheme.upper()}_PROXY", "all_proxy", "ALL_PROXY"):
            if os.environ.get(key):
                return True
        return False

    def _acquire(self, key, timeout):
        now = time.monotonic()
        with self._lock:
            bucket = self._pool.get(key)
            while bucket:
                conn, ts = bucket.pop()
                if now - ts <= self._idle_ttl:
                    conn.timeout = timeout
                    return conn
                try:
                    conn.close()
                except Exception:
                    pass
        scheme, host, port = key
        if scheme == "https":
            return http.client.HTTPSConnection(host, port, timeout=timeout, context=self._ssl_ctx)
        return http.client.HTTPConnection(host, port, timeout=timeout)

    def _release(self, key, conn):
        now = time.monotonic()
        with self._lock:
            bucket = self._pool.setdefault(key, [])
            if len(bucket) < self._max_per_host:
                bucket.append((conn, now))
                return
        try:
            conn.close()
        except Exception:
            pass

    def post_json(self, url, payload, headers, timeout):
        parsed = urlparse(url)
        scheme = (parsed.scheme or "https").lower()
        if scheme not in ("http", "https") or self._has_env_proxy(scheme):
            body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            req = urllib.request.Request(url, data=body, headers=headers, method="POST")
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return json.loads(resp.read().decode("utf-8", "replace"))

        host = parsed.hostname
        port = parsed.port or (443 if scheme == "https" else 80)
        path = parsed.path or "/"
        if parsed.query:
            path = f"{path}?{parsed.query}"
        body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req_headers = {"Connection": "keep-alive", **headers}
        key = (scheme, host, port)

        last_err = None
        for attempt in range(2):
            conn = self._acquire(key, timeout)
            try:
                conn.request("POST", path, body=body, headers=req_headers)
                resp = conn.getresponse()
                raw = resp.read()
                status = resp.status
                reusable = (not resp.will_close) and (200 <= status < 500)
                if reusable:
                    self._release(key, conn)
                else:
                    try:
                        conn.close()
                    except Exception:
                        pass
                if status >= 400:
                    raise urllib.error.HTTPError(url, status, resp.reason, resp.headers, None)
                return json.loads(raw.decode("utf-8", "replace"))
            except (http.client.RemoteDisconnected, http.client.BadStatusLine, ConnectionResetError, BrokenPipeError) as exc:
                last_err = exc
                try:
                    conn.close()
                except Exception:
                    pass
                if attempt == 0:
                    continue
                raise
            except Exception:
                try:
                    conn.close()
                except Exception:
                    pass
                raise
        raise last_err


_HTTP_POOL = _KeepAlivePool()


def _http_post_json(url, payload, headers, timeout):
    return _HTTP_POOL.post_json(url, payload, headers, timeout)


def _extract_gemini_text(data):
    candidates = data.get("candidates")
    if not isinstance(candidates, list) or not candidates:
        return ""
    content = candidates[0].get("content") if isinstance(candidates[0], dict) else None
    parts = content.get("parts") if isinstance(content, dict) else None
    if not isinstance(parts, list):
        return ""
    out = []
    for part in parts:
        if not isinstance(part, dict):
            continue
        if part.get("thought") is True:
            continue
        text = part.get("text")
        if isinstance(text, str) and text:
            out.append(text)
    return "".join(out).strip()


def _extract_openai_text(data):
    choices = data.get("choices")
    if not isinstance(choices, list) or not choices:
        return ""
    message = choices[0].get("message") if isinstance(choices[0], dict) else None
    if not isinstance(message, dict):
        return ""
    content = message.get("content")
    if isinstance(content, str):
        return content.strip()
    if isinstance(content, list):
        parts = []
        for item in content:
            if isinstance(item, dict) and isinstance(item.get("text"), str):
                parts.append(item["text"])
        return "".join(parts).strip()
    return ""


def _gemini_thinking_config(model_name):
    lower = str(model_name or "").lower()
    if "gemini-2.5" in lower or "gemini-2.0" in lower:
        return {"thinkingBudget": 0}
    return {"thinkingLevel": "MINIMAL"}


def _build_system_prompt(cfg):
    if cfg.get("systemPrompt"):
        return cfg["systemPrompt"]
    lang = cfg.get("targetLang", "zh-CN")
    if lang.lower().startswith("zh"):
        return DEFAULT_SYSTEM_PROMPT
    return (
        f"Translate the following AI coding assistant's thinking summary into natural, concise {lang}.\n"
        "Output ONLY the translation. Preserve file paths, code identifiers, CLI commands, URLs, and Markdown formatting."
    )


def translate_paragraph(cfg, paragraph, transport=None):
    post_json = transport or _http_post_json
    provider = cfg["provider"]
    timeout = cfg["requestTimeoutSec"]
    extra_headers = dict(cfg.get("extraHeaders") or {})
    extra_body = dict(cfg.get("extraBody") or {})

    if provider == "gemini":
        api_key = resolve_api_key(cfg)
        base = (cfg["baseUrl"] or "https://generativelanguage.googleapis.com/v1beta").rstrip("/")
        model = cfg["model"]
        if not model.startswith("models/"):
            url = f"{base}/models/{model}:generateContent"
        else:
            url = f"{base}/{model}:generateContent"
        headers = {
            "Content-Type": "application/json",
            "x-goog-api-key": api_key,
            **extra_headers,
        }
        gen_cfg = {"temperature": 0.1}
        if cfg.get("disableThinking", True):
            gen_cfg["thinkingConfig"] = _gemini_thinking_config(model)
        payload = {
            "systemInstruction": {"parts": [{"text": _build_system_prompt(cfg)}]},
            "contents": [{"role": "user", "parts": [{"text": paragraph}]}],
            "generationConfig": gen_cfg,
        }
        payload = _deep_merge(payload, extra_body)
        data = post_json(url, payload, headers, timeout)
        return _extract_gemini_text(data)

    if provider == "google_cloud_tllm":
        base = (cfg["baseUrl"] or "https://translation.googleapis.com/v3").rstrip("/")
        project = cfg["gcpProject"]
        location = cfg["gcpLocation"] or "us-central1"
        url = f"{base}/projects/{project}/locations/{location}:translateText"
        model_path = cfg["model"] or f"projects/{project}/locations/{location}/models/general/translation-llm"
        payload = {
            "contents": [paragraph],
            "mimeType": "text/plain",
            "targetLanguageCode": cfg["targetLang"] or "zh-CN",
            "model": model_path,
        }
        payload = _deep_merge(payload, extra_body)

        def call_tllm(force_refresh=False):
            token = cfg["gcpAccessToken"] or _GCLOUD_TOKENS.get(cfg["gcloudBin"], force_refresh=force_refresh)
            headers = {
                "Content-Type": "application/json; charset=utf-8",
                "Authorization": f"Bearer {token}",
                "x-goog-user-project": project,
                **extra_headers,
            }
            return post_json(url, payload, headers, timeout)

        try:
            data = call_tllm(force_refresh=False)
        except urllib.error.HTTPError as err:
            if err.code == 401 and not cfg["gcpAccessToken"]:
                data = call_tllm(force_refresh=True)
            else:
                raise
        translations = data.get("translations")
        if isinstance(translations, list) and translations and isinstance(translations[0], dict):
            return str(translations[0].get("translatedText") or "").strip()
        return ""

    if provider == "openai":
        base = (cfg["baseUrl"] or "https://api.openai.com/v1").rstrip("/")
        url = base if base.endswith("/chat/completions") else f"{base}/chat/completions"
        headers = {"Content-Type": "application/json", **extra_headers}
        key = resolve_api_key(cfg)
        if key and "Authorization" not in headers:
            headers["Authorization"] = f"Bearer {key}"
        payload = {
            "model": cfg["model"],
            "messages": [
                {"role": "system", "content": _build_system_prompt(cfg)},
                {"role": "user", "content": paragraph},
            ],
            "temperature": 0.1,
            "stream": False,
        }
        payload = _deep_merge(payload, extra_body)
        data = post_json(url, payload, headers, timeout)
        return _extract_openai_text(data)

    raise ValueError(f"Unsupported translation provider: {provider}")


class _DiskCache:
    def __init__(self, max_entries=DEFAULT_CACHE_MAX_ENTRIES):
        self._lock = threading.Lock()
        self._max_entries = max_entries
        self._path = None
        self._mtime_ns = 0
        self._last_stat_at = 0.0
        self._entries = OrderedDict()
        self._dirty = False
        self._flush_timer = None

    def _read_disk_entries(self, path):
        try:
            raw = json.loads(Path(path).read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return {}
        if not isinstance(raw, dict):
            return {}
        return {k: v for k, v in raw.items() if isinstance(k, str) and isinstance(v, str) and v.strip()}

    def _ensure_loaded_locked(self, path, check_mtime=False):
        if not path:
            return
        if path != self._path:
            self._path = path
            self._entries = OrderedDict()
            self._dirty = False
            self._mtime_ns = 0
            try:
                self._mtime_ns = os.stat(path).st_mtime_ns
            except OSError:
                return
            for k, v in self._read_disk_entries(path).items():
                self._entries[k] = v
            while len(self._entries) > self._max_entries:
                self._entries.popitem(last=False)
            return
        if check_mtime:
            now = time.monotonic()
            if now - self._last_stat_at < 2.0:
                return
            self._last_stat_at = now
            try:
                mtime_ns = os.stat(path).st_mtime_ns
            except OSError:
                return
            if mtime_ns != self._mtime_ns:
                self._mtime_ns = mtime_ns
                for k, v in self._read_disk_entries(path).items():
                    if k not in self._entries:
                        self._entries[k] = v
                while len(self._entries) > self._max_entries:
                    self._entries.popitem(last=False)

    def get(self, path, key):
        with self._lock:
            self._ensure_loaded_locked(path, check_mtime=False)
            value = self._entries.get(key)
            if value is None and path:
                self._ensure_loaded_locked(path, check_mtime=True)
                value = self._entries.get(key)
            if value is not None:
                self._entries.move_to_end(key)
            return value

    def put(self, path, key, value):
        if not value:
            return
        with self._lock:
            self._ensure_loaded_locked(path)
            self._entries[key] = value
            self._entries.move_to_end(key)
            while len(self._entries) > self._max_entries:
                self._entries.popitem(last=False)
            self._dirty = True
            if path and self._flush_timer is None:
                timer = threading.Timer(1.0, self.flush)
                timer.daemon = True
                self._flush_timer = timer
                timer.start()

    def flush(self):
        with self._lock:
            self._flush_timer = None
            if not self._dirty or not self._path:
                return
            path = Path(self._path)
            snapshot = dict(self._entries)
            self._dirty = False
        try:
            path.parent.mkdir(parents=True, exist_ok=True)
            lock_path = path.with_name(f".{path.name}.lock")
            with lock_path.open("a+b") as lock_file:
                try:
                    os.chmod(lock_path, 0o600)
                except OSError:
                    pass
                fcntl.flock(lock_file.fileno(), fcntl.LOCK_EX)
                merged = OrderedDict()
                for k, v in self._read_disk_entries(str(path)).items():
                    merged[k] = v
                for k, v in snapshot.items():
                    merged[k] = v
                    merged.move_to_end(k)
                while len(merged) > self._max_entries:
                    merged.popitem(last=False)
                tmp = path.with_name(f".{path.name}.{os.getpid()}.{threading.get_ident()}.tmp")
                tmp.write_text(json.dumps(dict(merged), ensure_ascii=False), encoding="utf-8")
                try:
                    os.chmod(tmp, 0o600)
                except OSError:
                    pass
                os.replace(tmp, path)
                try:
                    new_mtime = os.stat(path).st_mtime_ns
                except OSError:
                    new_mtime = 0
            with self._lock:
                if self._path == str(path):
                    self._mtime_ns = new_mtime
        except OSError:
            pass


class _RowTrack:
    __slots__ = (
        "raw_text",
        "status",
        "eligible",
        "first_seen",
        "timed_out",
        "debounce_timer",
        "debounce_para",
        "hold_timer",
        "hold_deadline",
        "target_kind",
        "target_id",
    )

    def __init__(self, target_kind="row", target_id=""):
        self.raw_text = ""
        self.status = ""
        self.eligible = True
        self.first_seen = {}
        self.timed_out = set()
        self.debounce_timer = None
        self.debounce_para = None
        self.hold_timer = None
        self.hold_deadline = 0.0
        self.target_kind = target_kind
        self.target_id = target_id


class ReasoningTranslator:

    def __init__(self, transport=None):
        self._transport = transport
        self._lock = threading.Lock()
        self._cache = _DiskCache()
        self._cfg_lock = threading.Lock()
        self._cfg_checked_at = 0.0
        self._cfg_sig = None
        self._cfg_path = None
        self._cfg = dict(DEFAULT_CONFIG)
        self._inflight = {}
        self._sessions = {}
        self._sem_limit = DEFAULT_CONFIG["maxConcurrency"]
        self._sem = threading.Semaphore(self._sem_limit)

    def _candidate_config_paths(self, session=None):
        env_val = os.environ.get(CONFIG_ENV)
        if env_val is not None:
            stripped = env_val.strip()
            if not stripped or stripped.lower() in ("0", "false", "off", "none"):
                return []
            return [stripped]
        paths = []
        if session is not None:
            owner_dir = session.config.get("ownerDirectory") if isinstance(getattr(session, "config", None), dict) else ""
            if owner_dir:
                try:
                    parent_runtime = Path(owner_dir).parent.parent
                    paths.append(str(parent_runtime / "reasoning-translate.json"))
                except Exception:
                    pass
        try:
            paths.append(str(Path.home() / ".luma" / "reasoning-translate.json"))
        except Exception:
            pass
        return paths

    def load_config(self, session=None, force=False):
        now = time.monotonic()
        with self._cfg_lock:
            if not force and now - self._cfg_checked_at < 1.5:
                return self._cfg, self._cfg_path
            self._cfg_checked_at = now
            chosen = None
            chosen_sig = None
            for candidate in self._candidate_config_paths(session):
                try:
                    st = os.stat(candidate)
                except OSError:
                    continue
                chosen = candidate
                chosen_sig = (candidate, st.st_mtime_ns, st.st_size)
                break
            if chosen is None:
                if self._cfg_sig is not None:
                    self._cfg_sig = None
                    self._cfg_path = None
                    self._cfg = dict(DEFAULT_CONFIG)
                return self._cfg, self._cfg_path
            if chosen_sig == self._cfg_sig:
                return self._cfg, self._cfg_path
            try:
                raw = json.loads(Path(chosen).read_text(encoding="utf-8"))
                cfg = normalize_config(raw)
            except (OSError, ValueError):
                cfg = dict(DEFAULT_CONFIG)
            self._cfg_sig = chosen_sig
            self._cfg_path = chosen
            self._cfg = cfg
            if cfg["maxConcurrency"] != self._sem_limit:
                self._sem_limit = cfg["maxConcurrency"]
                self._sem = threading.Semaphore(self._sem_limit)
            return self._cfg, self._cfg_path

    def _cache_file(self, cfg, cfg_path):
        return cfg["cachePath"] or _default_cache_path(cfg_path)

    def _is_active(self, session):
        cfg, cfg_path = self.load_config(session)
        cli_name = session.data.get("cli", "") if isinstance(getattr(session, "data", None), dict) else ""
        if not config_is_active(cfg, cli_name):
            return None, None
        return cfg, cfg_path

    def _session_tracks_locked(self, session):
        sid = id(session)
        entry = self._sessions.get(sid)
        if entry is None:
            entry = (session, {})
            self._sessions[sid] = entry
        return entry[1]

    def mark_viewed(self, session):
        setattr(session, "_rt_last_viewed_at", time.monotonic())

    def _is_session_actively_viewed(self, session, cfg):
        if not cfg.get("onlyActiveViewed", True):
            return True
        last_viewed = getattr(session, "_rt_last_viewed_at", 0.0)
        if not last_viewed:
            return False
        return (time.monotonic() - last_viewed) <= cfg.get("activeViewWindowSec", 45.0)

    def _is_stale_history_row(self, session, row, cfg):
        status = str(row.get("status") or "")
        if status in ("running", "in_progress", "pending"):
            return False
        max_age = cfg.get("historyMaxAgeSec", 120.0)
        ts_ms = 0
        for field in ("completedAtMs", "timestampMs"):
            val = row.get(field)
            if isinstance(val, (int, float)) and val > 0:
                ts_ms = int(val)
                break
        if ts_ms > 0:
            if max_age <= 0:
                return False
            age_sec = (time.time() * 1000.0 - ts_ms) / 1000.0
            return age_sec > max_age
        running = bool(session.data.get("running")) if isinstance(getattr(session, "data", None), dict) else False
        return not running

    def observe_row(self, session, row_id, row, eligible=True):
        if not is_reasoning_row(row):
            return
        cfg, cfg_path = self._is_active(session)
        if cfg is None:
            return
        if not self._is_session_actively_viewed(session, cfg):
            return
        is_eligible = bool(eligible) and not self._is_stale_history_row(session, row, cfg)
        self._observe_target(session, f"row:{row_id}", "row", row_id, row, cfg, cfg_path, eligible=is_eligible)

    def observe_bulk(self, session, rows_map):
        cfg, cfg_path = self._is_active(session)
        if cfg is None or not rows_map:
            return
        if not self._is_session_actively_viewed(session, cfg):
            return
        reasoning_items = [(rid, row) for rid, row in rows_map.items() if is_reasoning_row(row)]
        if not reasoning_items:
            return
        limit = cfg["translateHistoryLimit"]
        if limit < 0:
            eligible_ids = {rid for rid, row in reasoning_items if not self._is_stale_history_row(session, row, cfg)}
        elif limit == 0:
            eligible_ids = {
                rid for rid, row in reasoning_items
                if str(row.get("status") or "") in ("running", "in_progress", "pending")
            }
        else:
            cache_file = self._cache_file(cfg, cfg_path)
            uncached_ids = []
            for rid, row in reasoning_items:
                if self._is_stale_history_row(session, row, cfg):
                    continue
                paras = split_paragraphs(row.get("text", ""))
                if any(needs_translation(p, cfg["targetLang"]) and self._cache.get(cache_file, _cache_key(cfg, p)) is None for p in paras):
                    uncached_ids.append(rid)
            eligible_ids = set(uncached_ids[-limit:])
        for rid, row in reasoning_items:
            self._observe_target(
                session,
                f"row:{rid}",
                "row",
                rid,
                row,
                cfg,
                cfg_path,
                eligible=(rid in eligible_ids),
            )

    def observe_subagent(self, session, agent_id, messages):
        if not agent_id or not isinstance(messages, list):
            return
        cfg, cfg_path = self._is_active(session)
        if cfg is None:
            return
        if not self._is_session_actively_viewed(session, cfg):
            return
        for idx, msg in enumerate(messages):
            if not is_reasoning_row(msg):
                continue
            mid = msg.get("id") or f"idx-{idx}"
            is_eligible = not self._is_stale_history_row(session, msg, cfg)
            self._observe_target(
                session,
                f"sub:{agent_id}:{mid}",
                "subagent",
                agent_id,
                msg,
                cfg,
                cfg_path,
                eligible=is_eligible,
            )

    def observe_viewed_rows(self, session, rows):
        cfg, cfg_path = self._is_active(session)
        if cfg is None or not rows:
            return
        if not self._is_session_actively_viewed(session, cfg):
            return
        with self._lock:
            entry = self._sessions.get(id(session))
            existing_tracks = set(entry[1].keys()) if entry is not None else set()
        for row in rows:
            if not is_reasoning_row(row):
                continue
            rid = row.get("id")
            if not rid or f"row:{rid}" in existing_tracks:
                continue
            if self._is_stale_history_row(session, row, cfg):
                continue
            self._observe_target(session, f"row:{rid}", "row", rid, row, cfg, cfg_path, eligible=True)

    def _observe_target(self, session, track_key, target_kind, target_id, row, cfg, cfg_path, eligible=True):
        raw_text = str(row.get("text") or "")
        status = str(row.get("status") or "")
        paras = split_paragraphs(raw_text)
        if not paras:
            return
        is_running = status in ("running", "in_progress", "pending")
        cache_file = self._cache_file(cfg, cfg_path)
        now = time.monotonic()

        to_submit = []
        debounce_para = None
        debounce_key = None

        with self._lock:
            tracks = self._session_tracks_locked(session)
            track = tracks.get(track_key)
            if track is None:
                track = _RowTrack(target_kind=target_kind, target_id=target_id)
                track.eligible = bool(eligible)
                tracks[track_key] = track
            elif eligible:
                track.eligible = True
            track.raw_text = raw_text
            track.status = status

            if not track.eligible:
                return

            active_keys = set()
            earliest_pending_ts = None

            for idx, para in enumerate(paras):
                if not needs_translation(para, cfg["targetLang"]):
                    continue
                key = _cache_key(cfg, para)
                active_keys.add(key)
                if self._cache.get(cache_file, key) is not None:
                    continue
                first_ts = track.first_seen.setdefault(key, now)
                if key not in track.timed_out:
                    if earliest_pending_ts is None or first_ts < earliest_pending_ts:
                        earliest_pending_ts = first_ts

                is_trailing_live = is_running and idx == len(paras) - 1
                if is_trailing_live and cfg["debounceSec"] > 0:
                    debounce_para = para
                    debounce_key = key
                else:
                    to_submit.append((key, para))

            if len(track.first_seen) > 32:
                for old_k in list(track.first_seen):
                    if old_k not in active_keys:
                        track.first_seen.pop(old_k, None)
                        track.timed_out.discard(old_k)

            if debounce_para is None:
                if track.debounce_timer is not None:
                    track.debounce_timer.cancel()
                    track.debounce_timer = None
                    track.debounce_para = None
            elif track.debounce_para != debounce_para:
                if track.debounce_timer is not None:
                    track.debounce_timer.cancel()
                track.debounce_para = debounce_para
                timer = threading.Timer(
                    cfg["debounceSec"],
                    self._on_debounce_fire,
                    args=(session, track_key, debounce_key, debounce_para, cfg, cfg_path),
                )
                timer.daemon = True
                track.debounce_timer = timer
                timer.start()

            if cfg["holdMode"] == "strict" and earliest_pending_ts is not None:
                deadline = earliest_pending_ts + cfg["holdTimeoutSec"]
                if track.hold_timer is None or deadline < track.hold_deadline - 0.05:
                    if track.hold_timer is not None:
                        track.hold_timer.cancel()
                    delay = max(0.01, deadline - now)
                    htimer = threading.Timer(
                        delay,
                        self._on_hold_timeout,
                        args=(session, track_key, cfg, cfg_path),
                    )
                    htimer.daemon = True
                    track.hold_timer = htimer
                    track.hold_deadline = deadline
                    htimer.start()

        for key, para in to_submit:
            self._submit_paragraph(session, track_key, key, para, cfg, cfg_path)

    def _on_debounce_fire(self, session, track_key, key, para, cfg, cfg_path):
        with self._lock:
            entry = self._sessions.get(id(session))
            if entry is None:
                return
            track = entry[1].get(track_key)
            if track is None or track.debounce_para != para:
                return
            track.debounce_timer = None
        self._submit_paragraph(session, track_key, key, para, cfg, cfg_path)

    def _on_hold_timeout(self, session, track_key, cfg, cfg_path):
        notify_target = None
        cache_file = self._cache_file(cfg, cfg_path)
        now = time.monotonic()
        with self._lock:
            entry = self._sessions.get(id(session))
            if entry is None:
                return
            track = entry[1].get(track_key)
            if track is None:
                return
            track.hold_timer = None
            track.hold_deadline = 0.0
            paras = split_paragraphs(track.raw_text)
            changed = False
            next_deadline = None
            for para in paras:
                if not needs_translation(para, cfg["targetLang"]):
                    continue
                key = _cache_key(cfg, para)
                if self._cache.get(cache_file, key) is not None or key in track.timed_out:
                    continue
                first_ts = track.first_seen.get(key, now)
                deadline = first_ts + cfg["holdTimeoutSec"]
                if now >= deadline - 0.01:
                    track.timed_out.add(key)
                    changed = True
                elif next_deadline is None or deadline < next_deadline:
                    next_deadline = deadline
            if next_deadline is not None:
                htimer = threading.Timer(
                    max(0.01, next_deadline - now),
                    self._on_hold_timeout,
                    args=(session, track_key, cfg, cfg_path),
                )
                htimer.daemon = True
                track.hold_timer = htimer
                track.hold_deadline = next_deadline
                htimer.start()
            if changed:
                notify_target = (track.target_kind, track.target_id)
        if notify_target is not None:
            self._notify_session(session, notify_target[0], notify_target[1])

    def _submit_paragraph(self, session, track_key, key, para, cfg, cfg_path):
        cache_file = self._cache_file(cfg, cfg_path)
        if self._cache.get(cache_file, key) is not None:
            return
        start_worker = False
        with self._lock:
            waiters = self._inflight.get(key)
            if waiters is None:
                self._inflight[key] = {(id(session), session, track_key)}
                start_worker = True
            else:
                waiters.add((id(session), session, track_key))
        if start_worker:
            t = threading.Thread(
                target=self._run_translate,
                args=(key, para, cfg, cfg_path),
                daemon=True,
                name="LumaReasoningTranslate",
            )
            t.start()

    def _run_translate(self, key, para, cfg, cfg_path):
        translated = ""
        sem = self._sem
        sem.acquire()
        try:
            translated = translate_paragraph(cfg, para, transport=self._transport)
        except Exception:
            translated = ""
        finally:
            sem.release()

        cache_file = self._cache_file(cfg, cfg_path)
        if translated:
            self._cache.put(cache_file, key, translated)

        notify_list = []
        with self._lock:
            waiters = self._inflight.pop(key, set())
            for sid, session, track_key in waiters:
                entry = self._sessions.get(sid)
                if entry is None:
                    continue
                track = entry[1].get(track_key)
                if track is None:
                    continue
                if translated:
                    track.timed_out.discard(key)
                else:
                    track.timed_out.add(key)
                notify_list.append((session, track.target_kind, track.target_id))

        seen_targets = set()
        for session, target_kind, target_id in notify_list:
            sig = (id(session), target_kind, target_id)
            if sig in seen_targets:
                continue
            seen_targets.add(sig)
            self._notify_session(session, target_kind, target_id)

    def _notify_session(self, session, target_kind, target_id):
        cb = getattr(session, "_on_reasoning_translation_update", None)
        if cb is not None:
            try:
                cb(target_kind, target_id)
            except Exception:
                pass

    def render_row(self, session, row, track_key=None):
        if not is_reasoning_row(row):
            return dict(row)
        cfg, cfg_path = self._is_active(session)
        if cfg is None:
            return dict(row)
        raw_text = str(row.get("text") or "")
        paras = split_paragraphs(raw_text)
        if not paras:
            return dict(row)
        if track_key is None:
            track_key = f"row:{row.get('id', '')}"
        cache_file = self._cache_file(cfg, cfg_path)
        now = time.monotonic()

        with self._lock:
            entry = self._sessions.get(id(session))
            track = entry[1].get(track_key) if entry is not None else None
            eligible = track.eligible if track is not None else False
            timed_out = set(track.timed_out) if track is not None else set()
            first_seen = dict(track.first_seen) if track is not None else {}

        rendered_parts = []
        for para in paras:
            if not needs_translation(para, cfg["targetLang"]):
                rendered_parts.append(para)
                continue
            key = _cache_key(cfg, para)
            cached = self._cache.get(cache_file, key)
            if cached is not None:
                rendered_parts.append(cached)
                continue
            if cfg["holdMode"] == "strict" and eligible and key not in timed_out:
                seen_at = first_seen.get(key)
                if seen_at is not None and (now - seen_at) < cfg["holdTimeoutSec"]:
                    continue
            rendered_parts.append(para)

        rendered = "\n\n".join(rendered_parts)
        if rendered == raw_text:
            return dict(row)
        return {**row, "text": rendered}

    def cleanup_session(self, session):
        sid = id(session)
        with self._lock:
            entry = self._sessions.pop(sid, None)
            if entry is not None:
                for track in entry[1].values():
                    if track.debounce_timer is not None:
                        track.debounce_timer.cancel()
                    if track.hold_timer is not None:
                        track.hold_timer.cancel()
            for key, waiters in list(self._inflight.items()):
                waiters = {w for w in waiters if w[0] != sid}
                if waiters:
                    self._inflight[key] = waiters
                else:
                    self._inflight.pop(key, None)


TRANSLATOR = ReasoningTranslator()


def _project_subagent_messages(session, translator, agent_id, messages):
    out = []
    for idx, msg in enumerate(messages):
        mid = msg.get("id") or f"idx-{idx}"
        out.append(translator.render_row(session, msg, track_key=f"sub:{agent_id}:{mid}"))
    return out


def install_hook(base_module=None, translator=None):
    if base_module is None:
        import luma_cli.base as base_module
    Session = base_module.Session
    same_json = getattr(base_module, "_same_json", None)
    default_tr = translator or TRANSLATOR

    if getattr(Session, "_rt_reasoning_hooked", False):
        if translator is not None:
            Session._rt_default_translator = translator
        return True

    Session._rt_default_translator = default_tr
    orig_init = Session.__init__
    orig_row = Session.row
    orig_replace_rows = Session.replace_rows
    orig_subagent = Session.subagent
    orig_read_subagent = Session.read_subagent
    orig_snapshot = Session.snapshot
    orig_build_snapshot = Session._build_snapshot_locked
    orig_finalize = Session._finalize_closed_state

    def _get_tr(self):
        tr = getattr(self, "_reasoning_translator", None)
        return tr if tr is not None else getattr(type(self), "_rt_default_translator", default_tr)

    def _on_reasoning_translation_update(self, target_kind, target_id):
        notify = False
        with self.lock:
            if target_kind == "row":
                if target_id in self.rows:
                    self.rows[target_id] = dict(self.rows[target_id])
                    self.seq += 1
                    notify = True
            elif target_kind == "subagent":
                if target_id in self.subagents:
                    self.seq += 1
                    self._subagent_msg_rev[target_id] = self.seq
                    notify = True
        if notify:
            self._emit_watch()

    def wrapped_init(self, *args, **kwargs):
        orig_init(self, *args, **kwargs)
        if not hasattr(self, "_reasoning_translator"):
            self._reasoning_translator = getattr(type(self), "_rt_default_translator", default_tr)

    def wrapped_row(self, value):
        tr = _get_tr(self)
        if tr is not None and is_reasoning_row(value):
            with self.lock:
                old = self.rows.get(value["id"])
                if old is None or not (same_json(old, value) if same_json else old == value):
                    tr.observe_row(self, value["id"], value, eligible=True)
        return orig_row(self, value)

    def wrapped_replace_rows(self, new_rows):
        tr = _get_tr(self)
        with self.lock:
            if tr is not None:
                tr.observe_bulk(self, new_rows)
            return orig_replace_rows(self, new_rows)

    def wrapped_subagent(self, ident, **fields):
        tr = _get_tr(self)
        msgs = fields.get("messages")
        if tr is not None and ident and isinstance(msgs, list):
            tr.observe_subagent(self, ident, msgs)
        return orig_subagent(self, ident, **fields)

    def wrapped_read_subagent(self, agent_id, after=None):
        tr = _get_tr(self)
        if tr is not None:
            tr.mark_viewed(self)
        res = orig_read_subagent(self, agent_id, after=after)
        if tr is not None and isinstance(res, dict) and isinstance(res.get("messages"), list):
            tr.observe_subagent(self, agent_id, res["messages"])
            res["messages"] = _project_subagent_messages(self, tr, agent_id, res["messages"])
        return res

    def wrapped_snapshot(self, since=None, touch=True, delta=False, rows_after=None, base_instance=None, subagent_summaries=False):
        tr = _get_tr(self)
        if tr is not None and touch:
            tr.mark_viewed(self)
        return orig_snapshot(
            self,
            since=since,
            touch=touch,
            delta=delta,
            rows_after=rows_after,
            base_instance=base_instance,
            subagent_summaries=subagent_summaries,
        )

    def wrapped_build_snapshot(self, *args, **kwargs):
        res = orig_build_snapshot(self, *args, **kwargs)
        tr = _get_tr(self)
        if tr is None or not isinstance(res, dict) or res.get("unchanged"):
            return res
        if isinstance(res.get("upsertRows"), list):
            tr.observe_viewed_rows(self, res["upsertRows"])
            res["upsertRows"] = [tr.render_row(self, r) for r in res["upsertRows"]]
        if isinstance(res.get("messages"), list):
            tr.observe_viewed_rows(self, res["messages"])
            res["messages"] = [tr.render_row(self, r) for r in res["messages"]]
        if isinstance(res.get("subAgents"), list):
            projected_subs = []
            for a in res["subAgents"]:
                if isinstance(a, dict) and isinstance(a.get("messages"), list):
                    tr.observe_subagent(self, a.get("id", ""), a["messages"])
                    projected_subs.append({
                        **a,
                        "messages": _project_subagent_messages(self, tr, a.get("id", ""), a["messages"]),
                    })
                else:
                    projected_subs.append(a)
            res["subAgents"] = projected_subs
        return res

    def wrapped_finalize(self, *args, **kwargs):
        tr = _get_tr(self)
        if tr is not None:
            tr.cleanup_session(self)
        return orig_finalize(self, *args, **kwargs)

    Session._on_reasoning_translation_update = _on_reasoning_translation_update
    Session.__init__ = wrapped_init
    Session.row = wrapped_row
    Session.replace_rows = wrapped_replace_rows
    Session.subagent = wrapped_subagent
    Session.read_subagent = wrapped_read_subagent
    Session.snapshot = wrapped_snapshot
    Session._build_snapshot_locked = wrapped_build_snapshot
    Session._finalize_closed_state = wrapped_finalize
    Session._rt_reasoning_hooked = True
    return True
