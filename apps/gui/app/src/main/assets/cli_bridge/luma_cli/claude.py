import json
import mimetypes
import os
import re
import shutil
import stat
import subprocess
import threading
import time
import unicodedata
import uuid
from pathlib import Path
from .base import Session, _same_json, item, parse_ts_ms, text, user_text
from .i18n import tr
from .media import merge_media_entries
from .transport import Rejected
from .metrics import cache_ratio, claude_result, claude_context, estimate_cost, number
from .task_plan import (
    apply_claude_task_tool,
    build_task_plan,
    claude_tasks_to_entries,
    new_claude_task_state,
    parse_todo_write,
    rebind_claude_task_result,
)
from .claude_history import (_TRANSCRIPT_ENTRY_TYPES, _sanitize_path, _build_conversation_chain,
                             _is_visible_message, _is_internal_message, _is_human_turn)

_ORIG_SUBPROCESS_RUN = subprocess.run
_CLAUDE_HELP_LOCK = threading.Lock()
_CLAUDE_HELP_CACHE = {}

def _transcript_entry_text(entry):
    msg = entry.get("message")
    if not isinstance(msg, dict):
        return ""
    body = msg.get("content")
    if isinstance(body, str):
        return body.strip()
    if isinstance(body, list):
        parts = [
            block["text"]
            for block in body
            if isinstance(block, dict) and block.get("type") == "text" and isinstance(block.get("text"), str)
        ]
        return "\n".join(parts).strip()
    return ""

def _iter_lf_lines(content):
    start = 0
    length = len(content)
    idx = 0
    while start < length:
        end = content.find("\n", start)
        if end == -1:
            end = length
        yield idx, content[start:end]
        start = end + 1
        idx += 1

def _parse_claude_transcript_once(content):
    entries = []
    meta_events = []
    turn_end_events = []
    for idx, raw_line in _iter_lf_lines(content):
        line = raw_line.strip()
        if not line:
            continue
        try:
            entry = json.loads(line)
        except (ValueError, TypeError):
            continue
        if not isinstance(entry, dict):
            continue
        entry_type = entry.get("type")
        if entry_type in _TRANSCRIPT_ENTRY_TYPES and isinstance(entry.get("uuid"), str):
            entries.append(entry)
        subtype = entry.get("subtype", "")
        if (
            (entry_type == "custom-title" and isinstance(entry.get("customTitle"), str))
            or (entry_type == "system" and isinstance(subtype, str) and (subtype.startswith("task_") or subtype == "background_tasks_changed"))
            or entry_type == "summary"
            or (entry_type == "permission-mode" and isinstance(entry.get("permissionMode"), str))
        ):
            meta_events.append(entry)
        if not entry.get("isSidechain"):
            is_interrupt = entry_type == "user" and _transcript_entry_text(entry).startswith("[Request interrupted by user")
            is_turn_duration = entry_type == "system" and subtype == "turn_duration"
            if is_interrupt or is_turn_duration:
                turn_end_events.append((idx, entry, is_interrupt))
    subagent_links = [(m.group(1), m.group(2)) for m in _TASK_NOTIF_PAIR_RE.finditer(content)]
    return entries, meta_events, turn_end_events, subagent_links

def _read_claude_transcript_cached(session, path, *, check_size_limit=False, raise_on_error=False):
    try:
        st = path.stat()
    except OSError:
        session._transcript_parse_cache = None
        session._history_sync_sig = None
        if raise_on_error:
            raise
        return None, None
    if check_size_limit and st.st_size > 64 * 1024 * 1024:
        raise Rejected(tr("Claude 原生历史超过 64 MiB，请在原生 CLI 查看", "Claude native history exceeds 64 MiB; view it in the native CLI"))
    file_sig = (str(path), st.st_ino, st.st_mtime_ns, st.st_size)
    cached = getattr(session, "_transcript_parse_cache", None)
    if cached is not None and cached[0] == file_sig:
        return file_sig, cached[1]
    try:
        content = path.read_text(encoding="utf-8", errors="replace")
    except OSError:
        session._transcript_parse_cache = None
        session._history_sync_sig = None
        if raise_on_error:
            raise
        return None, None
    parsed = _parse_claude_transcript_once(content)
    session._transcript_parse_cache = (file_sig, parsed)
    return file_sig, parsed

def claude_help_output(binary=None, cwd=None):
    cmd_bin = binary or "claude"
    cache_key = None
    if subprocess.run is _ORIG_SUBPROCESS_RUN:
        resolved = cmd_bin if os.path.sep in cmd_bin else shutil.which(cmd_bin)
        if resolved:
            try:
                real = os.path.realpath(resolved)
                st = os.stat(real)
                cache_key = (real, st.st_mtime_ns, st.st_size)
            except OSError:
                cache_key = None
        if cache_key is not None:
            with _CLAUDE_HELP_LOCK:
                cached = _CLAUDE_HELP_CACHE.get(cache_key)
                if cached is not None:
                    return cached
    try:
        kwargs = {"capture_output": True, "encoding": "utf-8", "errors": "replace", "timeout": 10}
        if cwd is not None:
            kwargs["cwd"] = cwd
        result = subprocess.run([cmd_bin, "--help"], **kwargs)
        help_output = result.stdout if result.returncode == 0 else ""
    except (OSError, subprocess.TimeoutExpired):
        help_output = ""
    if cache_key is not None and help_output:
        with _CLAUDE_HELP_LOCK:
            _CLAUDE_HELP_CACHE[cache_key] = help_output
    return help_output

def _permission_modes():
    return [
        {"id": "default", "label": "Default"},
        {"id": "acceptEdits", "label": "Accept edits"},
        {"id": "auto", "label": "Auto"},
        {"id": "plan", "label": "Plan"},
        {"id": "dontAsk", "label": "Don't ask"},
        {"id": "bypassPermissions", "label": "Bypass permissions"},
    ]

def permission_options(help_output, is_root):
    modes = {"default", "acceptEdits", "plan"}
    block = re.search(r"--permission-mode\b(?:(?!\n\s+--)[\s\S])*", help_output)
    choices = re.search(r"\(choices:\s*([^)]*)\)", block[0]) if block else None
    if choices: modes.update(re.findall(r'"([^"]+)"', choices[1]))
    bypass = "bypassPermissions" in modes and "--allow-dangerously-skip-permissions" in help_output and not is_root
    return [dict(mode) for mode in _permission_modes() if mode["id"] in modes and
            (mode["id"] != "bypassPermissions" or bypass)], bypass

def canonical_permission(value):
    return "default" if value == "manual" else value

def strip_raw_answer(value):
    return value[5:] if isinstance(value, str) and value.startswith("\u0000raw:") else value

_LOCAL_CMD_STDOUT_RE = re.compile(
    r"^\s*<(?:local-command-stdout|local-command-stderr|local-command-caveat)>[\s\S]*</(?:local-command-stdout|local-command-stderr|local-command-caveat)>\s*$"
)
_LOCAL_CMD_INVOCATION_RE = re.compile(
    r"^\s*<command-name>/[^<\n]+</command-name>\s*<command-message>[\s\S]*</command-message>(?:\s*<command-args>[\s\S]*</command-args>)?\s*$"
)
_AGENT_ID_RESULT_RE = re.compile(r"\bagentId\s*[:=]\s*([A-Za-z0-9_-]{3,64})\b")
_TASK_NOTIF_PAIR_RE = re.compile(
    r"<task-id>\s*([A-Za-z0-9_-]{3,64})\s*</task-id>[\s\S]*?<tool-use-id>\s*([^<\s]+)\s*</tool-use-id>"
)

def _raw_user_text(entry):
    msg = entry.get("message")
    if not isinstance(msg, dict):
        return ""
    content = msg.get("content")
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        if any(isinstance(b, dict) and b.get("type") != "text" for b in content):
            return ""
        return "\n".join(b.get("text", "") for b in content if isinstance(b, dict) and isinstance(b.get("text"), str))
    return ""

def _is_local_command_wrapper(body_text):
    return bool(_LOCAL_CMD_STDOUT_RE.match(body_text) or _LOCAL_CMD_INVOCATION_RE.match(body_text))

def _collect_local_command_uuids(entries):
    caveat_uuids = set()
    caveat_prompts = set()
    for e in entries:
        if not isinstance(e, dict) or e.get("type") != "user" or not e.get("isMeta"):
            continue
        raw = _raw_user_text(e)
        if "<local-command-caveat>" in raw:
            if e.get("uuid"):
                caveat_uuids.add(e["uuid"])
            if e.get("promptId"):
                caveat_prompts.add(e["promptId"])
    filtered = set(caveat_uuids)
    changed = True
    while changed:
        changed = False
        for e in entries:
            if not isinstance(e, dict) or e.get("type") != "user":
                continue
            uid = e.get("uuid")
            if not uid or uid in filtered:
                continue
            raw = _raw_user_text(e)
            if not raw:
                continue
            if _is_local_command_wrapper(raw):
                filtered.add(uid)
                changed = True
            elif (e.get("parentUuid") in filtered or (e.get("promptId") and e.get("promptId") in caveat_prompts)) and (
                "<command-name>" in raw or "<local-command-" in raw
            ):
                filtered.add(uid)
                changed = True
    return filtered

class ClaudeProjectionMixin:
    permission_modes, allow_bypass = permission_options("", False)
    permission_revision = 0
    diag_site = "claude"

    def _diag_mode(self):
        return "replay" if getattr(self, "_diag_replaying", False) else None

    def _diag_tool_started(self, tool_call_id, tool_name, submission=None, site=None):
        ident = str(tool_call_id or "")
        if not ident:
            return
        seen = getattr(self, "_diag_tool_started_ids", None)
        if seen is None:
            seen = set()
            self._diag_tool_started_ids = seen
        if ident in seen:
            return
        if len(seen) >= 512:
            seen.clear()
        seen.add(ident)
        fields = {"tool": tool_name, "tool_call": ident, "submission": submission,
                  "phase": "tool", "result": "running",
                  "site": site or self._diag_site_name("cli")}
        mode = self._diag_mode()
        if mode:
            fields["mode"] = mode
        self.diag_record("tool.started", **fields)

    def _diag_tool_result(self, tool_call_id, tool_name, result, error=None, submission=None, duration_ms=None, site=None):
        ident = str(tool_call_id or "")
        fields = {"tool": tool_name, "phase": "tool", "result": result,
                  "site": site or self._diag_site_name("cli")}
        if ident:
            fields["tool_call"] = ident
        if submission:
            fields["submission"] = submission
        if error is not None:
            fields["errorType"] = error
        if duration_ms is not None:
            fields["durationMs"] = duration_ms
        mode = self._diag_mode()
        if mode:
            fields["mode"] = mode
        self.diag_record("tool.result", **fields)

    def detect_permissions(self):
        help_output = claude_help_output(getattr(self, "_binary", None) or None, cwd=self.config["cwd"])
        self.permission_modes, self.allow_bypass = permission_options(help_output, os.geteuid() == 0)

    def validate_permission(self, value):
        if value == "bypassPermissions" and os.geteuid() == 0:
            raise Rejected(tr("Claude Code 原生禁止 Root/sudo 使用“跳过审批”（bypassPermissions）",
                              "Claude Code natively forbids `bypassPermissions` when running as root/sudo"))
        if value not in {v["id"] for v in self.permission_modes}:
            raise Rejected(tr("当前 Claude Code 未提供此原生权限模式：", "Current Claude Code does not offer this native permission mode: ") + value)

    def model_id(self, actual):
        catalog = getattr(self, "native_models", [])
        for wanted in (self.config.get("selectedModel"), self.data["model"], actual):
            if wanted and any(m.get("value") == wanted and actual in (wanted, m.get("resolvedModel")) for m in catalog):
                return wanted
        return next((m["value"] for m in catalog if m.get("resolvedModel") == actual), actual)

    @staticmethod
    def _first_non_blank(*values):
        for value in values:
            if isinstance(value, str):
                cleaned = value.strip()
                if cleaned:
                    return cleaned
        return ""

    @classmethod
    def _subagent_name(cls, args, event=None):
        a = args if isinstance(args, dict) else {}
        ev = event if isinstance(event, dict) else {}
        return cls._first_non_blank(a.get("name"), a.get("description"), ev.get("description"))

    @classmethod
    def _subagent_task(cls, args, event=None):
        a = args if isinstance(args, dict) else {}
        ev = event if isinstance(event, dict) else {}
        return cls._first_non_blank(a.get("prompt"), ev.get("prompt"), a.get("description"), ev.get("description"))

    @classmethod
    def _subagent_explicit_model(cls, args, event=None):
        a = args if isinstance(args, dict) else {}
        ev = event if isinstance(event, dict) else {}
        return cls._first_non_blank(a.get("model"), ev.get("model"))

    def _normalize_subagent_model(self, raw_model):
        cleaned = self._first_non_blank(raw_model)
        if not cleaned:
            return ""
        needle = cleaned.lower()
        catalog = getattr(self, "native_models", None) or []
        for entry in catalog:
            if not isinstance(entry, dict):
                continue
            mid = self._first_non_blank(entry.get("value"), entry.get("id"))
            if not mid or mid.lower() == "default":
                continue
            resolved = self._first_non_blank(entry.get("resolvedModel"))
            if needle == mid.lower() or (resolved and needle == resolved.lower()):
                return mid
        return cleaned

    def validate_effort(self, value, model):
        entry = next((m for m in self.data["models"] if m["id"] == model), {})
        if value not in entry.get("efforts", []):
            raise Rejected(tr("当前 Claude Code 模型未提供此思考强度：", "Current Claude Code model does not support this effort level: ") + value)

    def history_path(self):
        home = Path(unicodedata.normalize("NFC", os.environ.get("CLAUDE_CONFIG_DIR", str(Path.home() / ".claude"))))
        return home / "projects" / _sanitize_path(str(Path(self.config["cwd"]).resolve())) / (self.data["nativeId"] + ".jsonl")

    def _mapped_user_row_prefix(self, entry, body_text):
        uid = entry.get("uuid")
        if not uid:
            return None
        mapping = self.config.get("ptyUserMessages")
        if isinstance(mapping, dict) and uid in mapping:
            return mapping[uid]
        return None

    def _restore_unflushed_accepted_rows(self, prev_rows, transcript_uuids):
        receipts = self.config.get("receipts", {})
        submitted_texts = getattr(self, "submitted_user_text", {})
        deliveries = self.config.get("deliveries", {})
        mapped = self.config.get("ptyUserMessages", {})
        flushed_submissions = {
            sub_id for native_uid, sub_id in mapped.items()
            if native_uid in transcript_uuids
        } if isinstance(mapped, dict) else set()
        for uid, state in receipts.items():
            if state != "accepted" or uid in transcript_uuids or uid in flushed_submissions:
                continue
            user_row_id = f"{uid}:0"
            if user_row_id in prev_rows:
                started = False
                for rk, rv in prev_rows.items():
                    if rk == user_row_id:
                        started = True
                    if started and rk not in self.rows:
                        self.row(rv)
            else:
                body = submitted_texts.get(uid)
                payload = deliveries.get(uid, {}).get("payload", {})
                images = payload.get("images", []) if isinstance(payload, dict) else []
                if body is None and isinstance(payload, dict) and isinstance(payload.get("text"), str):
                    body = payload["text"]
                    skills = payload.get("skills") or []
                    if skills:
                        body = f"/{skills[0]} {body}".strip()
                if (body is not None or images) and user_row_id not in self.rows:
                    media = [{"source": p, "mimeType": mimetypes.guess_type(p)[0] or "image/*"} for p in images] if images else []
                    self.row(item(user_row_id, "user", body or "", media=media, status="completed", origin="native"))

    def _current_history_sync_sig(self, file_sig):
        return (
            file_sig,
            self.seq,
            bool(self.data.get("running")),
            self.data.get("nativeId"),
            tuple(sorted(getattr(self, "background_tasks", {}).items())),
            bool(getattr(self, "result_usage_authoritative", False)),
            bool(getattr(self, "usage_rows", None)),
            bool(getattr(self, "sync_permission_from_history", False)),
            bool(self.config.get("hasNativeHistory")),
            tuple(sorted(self.config.get("receipts", {}).items())),
            tuple(sorted(self.config.get("consumedSubmissions", {}).items())),
        )

    def _set_history_read_error(self, exc):
        msg = str(exc) if isinstance(exc, Rejected) else tr(
            "Claude 原生历史读取失败，请重试：",
            "Failed to read Claude native history; retry: ",
        ) + str(exc)
        self._history_read_error = msg
        self.update(historyReady=False, error=msg)

    def _clear_history_read_error(self):
        prev = getattr(self, "_history_read_error", None)
        if prev is None:
            return
        self._history_read_error = None
        updates = {"historyReady": True}
        if self.data.get("error") == prev:
            updates["error"] = None
        self.update(**updates)

    def load_history(self):
        path = self.history_path()
        if not path.is_file():
            try:
                st = path.stat()
            except FileNotFoundError:
                self._transcript_parse_cache = None
                self._history_sync_sig = None
                self._pending_subagent_links = {}
                self._clear_history_read_error()
                with self.lock:
                    self._restore_unflushed_accepted_rows(dict(self.rows), set())
                return
            except OSError as exc:
                self._transcript_parse_cache = None
                self._history_sync_sig = None
                self._set_history_read_error(exc)
                raise
            if not stat.S_ISREG(st.st_mode):
                self._transcript_parse_cache = None
                self._history_sync_sig = None
                self._pending_subagent_links = {}
                self._clear_history_read_error()
                with self.lock:
                    self._restore_unflushed_accepted_rows(dict(self.rows), set())
                return
        try:
            file_sig, parsed = _read_claude_transcript_cached(
                self, path, check_size_limit=True, raise_on_error=True,
            )
        except (OSError, Rejected) as exc:
            self._set_history_read_error(exc)
            raise
        with self.lock:
            before_sig = self._current_history_sync_sig(file_sig)
            skip_main = getattr(self, "_history_sync_sig", None) == before_sig
        if skip_main:
            discovered = self._retry_pending_history_subagents()
            synced = self._sync_subagent_transcripts()
            if discovered or synced:
                with self.lock:
                    if getattr(self, "_history_sync_sig", None) == before_sig:
                        current_sig = self._current_history_sync_sig(file_sig)
                        if (current_sig[0], before_sig[1], *current_sig[2:]) == before_sig:
                            self._history_sync_sig = current_sig
            self._clear_history_read_error()
            return
        entries, meta_events, _, subagent_links = parsed
        local_cmd_uuids = _collect_local_command_uuids(entries)
        transcript_uuids = {e.get("uuid") for e in entries if isinstance(e, dict) and e.get("uuid")}
        chain = _build_conversation_chain(entries)
        notify_watch = False
        with self.lock:
            prev_rows_obj = self.rows
            prev_rows = dict(prev_rows_obj)
            self.rows = {}
            self._suppress_row_seq = True
            self._diag_replaying = True
            try:
                self.usage_message = {}
                self._reset_claude_task_plan()
                for e in chain:
                    if _is_visible_message(e) and e.get("uuid") not in local_cmd_uuids:
                        self.project(e)
                self._restore_unflushed_accepted_rows(prev_rows, transcript_uuids)
                last_perm = None
                for e in meta_events:
                    if e.get("sessionId") not in (None, self.data["nativeId"]): continue
                    if e.get("type") == "custom-title" and isinstance(e.get("customTitle"), str): self.update(title=e["customTitle"])
                    elif e.get("type") == "system" and (e.get("subtype", "").startswith("task_") or e.get("subtype") == "background_tasks_changed"): self.task_event(e, from_history=True)
                    elif e.get("type") == "summary" and not self.data["title"]: self.update(title=e.get("summary", ""))
                    elif e.get("type") == "permission-mode" and isinstance(e.get("permissionMode"), str):
                        last_perm = canonical_permission(e["permissionMode"])
                if last_perm and getattr(self, "sync_permission_from_history", False):
                    self.update(permission=last_perm)
                if not self.data["running"]:
                    self.settle_incomplete_rows(getattr(self, "_incomplete_row_status", "unknown"))
                for tool_key in getattr(self, "background_tasks", {}).values():
                    if tool_key and tool_key in self.rows and self.rows[tool_key].get("status") in ("unknown", "cancelled", "in_progress", "pending", "completed"):
                        self.row({**self.rows[tool_key], "status": "running"})
                if not getattr(self, "result_usage_authoritative", False) or not getattr(self, "usage_rows", None):
                    by_msg = {}
                    for e in chain:
                        msg = e.get("message") if isinstance(e, dict) else None
                        if isinstance(msg, dict) and msg.get("role") == "assistant" and isinstance(msg.get("usage"), dict):
                            mid = msg.get("id") or e.get("uuid")
                            if mid:
                                by_msg[mid] = (msg.get("model"), msg["usage"])
                    if by_msg:
                        tot_in = sum(number(u.get("input_tokens")) or 0 for _, u in by_msg.values())
                        tot_read = sum(number(u.get("cache_read_input_tokens")) or 0 for _, u in by_msg.values())
                        tot_write = 0
                        tot_write_1h = 0
                        for _, u in by_msg.values():
                            cc = u.get("cache_creation") if isinstance(u.get("cache_creation"), dict) else {}
                            w1h = number(cc.get("ephemeral_1h_input_tokens")) or 0
                            w5m = number(cc.get("ephemeral_5m_input_tokens")) or 0
                            w_tot = max(number(u.get("cache_creation_input_tokens")) or 0, w1h + w5m)
                            tot_write += w_tot
                            tot_write_1h += min(w_tot, w1h)
                        tot_out = sum(number(u.get("output_tokens")) or 0 for _, u in by_msg.values())
                        last_m = next((m for m, _ in reversed(list(by_msg.values())) if m), self.data.get("model"))
                        self.usage_rows = (
                            cache_ratio(tot_read, tot_in + tot_read + tot_write, tr("累计输入缓存命中", "Total input cache hit"))
                            + estimate_cost(
                                last_m,
                                uncached_input=tot_in,
                                cache_read=tot_read,
                                cache_write=tot_write,
                                output=tot_out,
                                cache_write_1h=tot_write_1h,
                                event_count=len(by_msg),
                            )
                        )
                self.publish_usage()
                staged = dict(self.rows)
                rows_changed = list(staged.keys()) != list(prev_rows.keys()) or not _same_json(staged, prev_rows)
                self.rows = prev_rows_obj
                if rows_changed:
                    self.replace_rows(staged)
                    if not self.data.get("running") or self.data.get("requests"):
                        notify_watch = True
                    self.touch()
                    self.seq += 1
            except Exception:
                self.rows = prev_rows_obj
                raise
            finally:
                self._suppress_row_seq = False
                self._diag_replaying = False
        if notify_watch:
            self._emit_watch()
        self._discover_history_subagents(subagent_links)
        self._sync_subagent_transcripts()
        if chain:
            if not self.config.get("hasNativeHistory"):
                self.config["hasNativeHistory"] = True
                self.save()
        self._clear_history_read_error()
        with self.lock:
            self._history_sync_sig = self._current_history_sync_sig(file_sig)

    def _subagent_transcript_path(self, agent_id):
        if not agent_id or not isinstance(agent_id, str):
            return None
        mapped = getattr(self, "_subagent_transcript_paths", {}).get(agent_id)
        if mapped:
            return Path(mapped)
        base = self.history_path()
        if not base:
            return None
        return base.with_suffix("") / "subagents" / f"agent-{agent_id}.jsonl"

    def _register_history_subagent(self, aid, tkey, rv):
        try:
            args = json.loads(rv.get("input", "{}"))
        except (ValueError, TypeError):
            args = {}
        if not isinstance(args, dict):
            args = {}
        t_status = rv.get("status", "completed")
        st = "running" if t_status in ("running", "in_progress", "pending") else ("failed" if t_status == "failed" else "succeeded")
        fields = {
            "itemId": tkey,
            "name": self._subagent_name(args),
            "role": self._first_non_blank(args.get("subagent_type")),
            "task": self._subagent_task(args),
            "status": st,
            "nativeStatus": "running" if st == "running" else "completed",
        }
        explicit_model = self._normalize_subagent_model(self._subagent_explicit_model(args))
        if explicit_model:
            fields["model"] = explicit_model
        self.subagent(aid, **fields)

    def _discover_history_subagents(self, content_or_links):
        base = self.history_path()
        if not base:
            self._pending_subagent_links = {}
            return
        links = {}
        with self.lock:
            tool_rows = {k: dict(v) for k, v in self.rows.items() if k.startswith("tool-") and v.get("toolName") in ("Agent", "Task")}
        if not tool_rows:
            self._pending_subagent_links = {}
            return
        for rk, rv in tool_rows.items():
            outcome = rv.get("outcome") or ""
            m = _AGENT_ID_RESULT_RE.search(outcome)
            if m:
                links[m.group(1)] = rk
        pairs = (
            [(m.group(1), m.group(2)) for m in _TASK_NOTIF_PAIR_RE.finditer(content_or_links)]
            if isinstance(content_or_links, str)
            else content_or_links
        )
        for aid, tid in pairs:
            tkey = "tool-" + tid
            if tkey in tool_rows and aid not in links:
                links[aid] = tkey
        sub_dir = base.with_suffix("") / "subagents"
        sub_dir_exists = sub_dir.is_dir()
        pending = {}
        for aid, tkey in links.items():
            if aid in self.subagents:
                continue
            path = sub_dir / f"agent-{aid}.jsonl"
            if not sub_dir_exists or not path.is_file():
                pending[aid] = tkey
                continue
            self._register_history_subagent(aid, tkey, tool_rows.get(tkey, {}))
        self._pending_subagent_links = pending

    def _retry_pending_history_subagents(self):
        pending = getattr(self, "_pending_subagent_links", None)
        if not pending:
            return False
        base = self.history_path()
        if not base:
            self._pending_subagent_links = {}
            return False
        sub_dir = base.with_suffix("") / "subagents"
        if not sub_dir.is_dir():
            return False
        with self.lock:
            tool_rows = {k: dict(v) for k, v in self.rows.items() if k.startswith("tool-") and v.get("toolName") in ("Agent", "Task")}
        remaining = {}
        registered_any = False
        for aid, tkey in list(pending.items()):
            if aid in self.subagents:
                continue
            path = sub_dir / f"agent-{aid}.jsonl"
            if not path.is_file():
                remaining[aid] = tkey
                continue
            self._register_history_subagent(aid, tkey, tool_rows.get(tkey, {}))
            registered_any = True
        self._pending_subagent_links = remaining
        return registered_any

    def _project_subagent_jsonl(self, path, agent_id):
        try:
            st = path.stat()
        except OSError:
            return None, ""
        cache = getattr(self, "_subagent_jsonl_cache", None)
        if cache is None:
            cache = {}
            self._subagent_jsonl_cache = cache
        cached = cache.get(agent_id)
        if cached and cached[0] == st.st_mtime_ns and cached[1] == st.st_size:
            return cached[2], cached[3]
        if st.st_size > 16 * 1024 * 1024:
            return None, ""
        try:
            raw = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            return None, ""
        rows = {}
        handback_ids = set()
        sub_model = ""
        for idx, line in _iter_lf_lines(raw):
            if not line.strip():
                continue
            try:
                e = json.loads(line)
            except (ValueError, TypeError):
                continue
            if not isinstance(e, dict) or e.get("isMeta"):
                continue
            etype = e.get("type")
            if etype not in ("user", "assistant"):
                continue
            msg = e.get("message")
            if not isinstance(msg, dict):
                continue
            role = msg.get("role", etype)
            if role == "assistant" and isinstance(msg.get("model"), str) and msg["model"]:
                sub_model = msg["model"]
            body = msg.get("content", [])
            if isinstance(body, str):
                body = [{"type": "text", "text": body}]
            if not isinstance(body, list):
                continue
            prefix = e.get("uuid") or msg.get("id") or f"{agent_id}:{idx}"
            ts = parse_ts_ms(e.get("timestamp"))
            if role == "user" and not any(isinstance(b, dict) and b.get("type") == "tool_result" for b in body):
                body_text = user_text(body)
                if not body_text.strip() or _is_local_command_wrapper(body_text):
                    continue
                rows[f"{prefix}:0"] = item(f"{prefix}:0", "user", body_text, status="completed", timestampMs=ts)
                continue
            for bidx, b in enumerate(body):
                if not isinstance(b, dict):
                    continue
                kind = b.get("type")
                if kind in ("text", "thinking"):
                    body_text = text(b)
                    if not body_text.strip():
                        continue
                    key = f"{prefix}:{bidx}"
                    rows[key] = item(
                        key,
                        "reasoning" if kind == "thinking" else role,
                        body_text,
                        kind="reasoning" if kind == "thinking" else "",
                        status="completed",
                        timestampMs=ts,
                        completedAtMs=ts if kind == "thinking" else 0,
                    )
                elif kind == "tool_use" and b.get("id"):
                    tname = b.get("name", "")
                    tinput = b.get("input", {}) if isinstance(b.get("input"), dict) else {}
                    if tname == "SubagentHandback" and isinstance(tinput.get("message"), str) and tinput["message"].strip():
                        handback_ids.add(b["id"])
                        key = f"{prefix}:{bidx}"
                        rows[key] = item(key, "assistant", tinput["message"].strip(), status="completed", timestampMs=ts)
                        continue
                    key = "tool-" + b["id"]
                    old = rows.get(key, {})
                    rows[key] = item(
                        key,
                        "tool",
                        tname or tr("工具", "Tool"),
                        kind="tool",
                        toolName=tname,
                        input=json.dumps(tinput, ensure_ascii=False),
                        status=old.get("status", "running"),
                        outcome=old.get("outcome", ""),
                        timestampMs=old.get("timestampMs") or ts,
                        completedAtMs=old.get("completedAtMs", 0),
                    )
                elif kind == "tool_result" and b.get("tool_use_id"):
                    if b["tool_use_id"] in handback_ids:
                        continue
                    key = "tool-" + b["tool_use_id"]
                    old = rows.get(key, item(key, "tool", tr("工具", "Tool"), kind="tool"))
                    next_status = "failed" if b.get("is_error") else "completed"
                    updates = {"outcome": text(b.get("content", "")), "status": next_status}
                    sub_media = self.media(b.get("content"))
                    if sub_media:
                        updates["media"] = sub_media
                    if not old.get("timestampMs") and ts:
                        updates["timestampMs"] = ts
                    if ts:
                        updates["completedAtMs"] = ts
                    rows[key] = {**old, **updates}
        msgs = list(rows.values())
        cache[agent_id] = (st.st_mtime_ns, st.st_size, msgs, sub_model)
        return msgs, sub_model

    def _sync_subagent_transcripts(self, agent_ids=None):
        with self.lock:
            if agent_ids is None:
                target_ids = list(self.subagents.keys())
            else:
                target_ids = list(dict.fromkeys(
                    aid for aid in agent_ids if isinstance(aid, str) and aid in self.subagents
                ))
        hook_tools_map = getattr(self, "_subagent_hook_tools", {})
        updated_any = False
        for aid in target_ids:
            path = self._subagent_transcript_path(aid)
            disk_msgs, sub_model = self._project_subagent_jsonl(path, aid) if (path and path.is_file()) else (None, "")
            with self.lock:
                live_tools = dict(hook_tools_map.get(aid) or {})
                agent = self.subagents.get(aid)
                if agent is None:
                    continue
                is_done = agent.get("status") in ("succeeded", "completed", "failed", "cancelled")
            merged = {}
            if disk_msgs:
                for m in disk_msgs:
                    entry = dict(m)
                    if is_done and entry.get("role") == "tool" and entry.get("status") in ("running", "in_progress", "pending"):
                        entry["status"] = "completed" if entry.get("outcome") else "unknown"
                    merged[entry["id"]] = entry
            for tk, tv in live_tools.items():
                if tk not in merged:
                    entry = dict(tv)
                    if is_done and entry.get("status") in ("running", "in_progress", "pending"):
                        entry["status"] = "unknown"
                    merged[tk] = entry
                elif merged[tk].get("status") == "running" and tv.get("status") in ("completed", "failed", "cancelled"):
                    merged[tk] = {**merged[tk], "status": tv["status"]}
            fields = {}
            if merged:
                msgs_list = list(merged.values())
                if agent.get("messages") != msgs_list:
                    fields["messages"] = msgs_list
                if agent.get("messageCount") != len(msgs_list):
                    fields["messageCount"] = len(msgs_list)
            norm_model = self._normalize_subagent_model(sub_model)
            if norm_model and agent.get("model") != norm_model:
                fields["model"] = norm_model
            if fields:
                self.subagent(aid, **fields)
                updated_any = True
        return updated_any

    def read_subagent(self, agent_id, after=None):
        self._sync_subagent_transcripts(agent_ids=(agent_id,))
        return super().read_subagent(agent_id, after=after)

    def _reset_claude_task_plan(self):
        self._claude_task_state = new_claude_task_state()
        self.set_task_plan(None)

    def _apply_claude_plan_tool(self, tool_name, raw_input, key, tool_use_id=""):
        if tool_name == "TodoWrite":
            ok, entries = parse_todo_write(raw_input, allow_description=False)
            if not ok:
                return False
            self.set_task_plan(
                build_task_plan(
                    "claudeTodo",
                    entries,
                    self.current_user_turn_ordinal(),
                    source_item_id=key,
                )
            )
            return True
        if tool_name in ("TaskCreate", "TaskUpdate"):
            state = getattr(self, "_claude_task_state", None)
            if state is None:
                state = new_claude_task_state()
                self._claude_task_state = state
            if not apply_claude_task_tool(state, tool_name, raw_input, tool_use_id=tool_use_id):
                return False
            entries = claude_tasks_to_entries(state)
            self.set_task_plan(
                build_task_plan(
                    "claudeTask",
                    entries,
                    self.current_user_turn_ordinal(),
                    source_item_id=key,
                )
            )
            return True
        return False

    def _handle_claude_plan_result(self, key, tool_use_id, outcome_text, is_error):
        old = self.rows.get(key)
        if not old:
            return
        if is_error:
            if old.get("kind") == "task_plan":
                self.row({**old, "kind": "tool"})
            return
        if old.get("toolName") == "TaskCreate":
            state = getattr(self, "_claude_task_state", None)
            if state is not None and rebind_claude_task_result(state, tool_use_id, outcome_text):
                entries = claude_tasks_to_entries(state)
                self.set_task_plan(
                    build_task_plan(
                        "claudeTask",
                        entries,
                        self.current_user_turn_ordinal(),
                        source_item_id=key,
                    )
                )

    def _resource_links_media(self, links):
        if not isinstance(links, list) or not links:
            return []
        resources = []
        for entry in links:
            if not isinstance(entry, dict):
                continue
            block = entry if entry.get("type") else {**entry, "type": "resource_link"}
            desc = entry.get("description").strip() if isinstance(entry.get("description"), str) else ""
            for resource in self.media(block):
                if desc and not resource.get("description"):
                    resource = {**resource, "description": desc}
                if all(existing.get("source") != resource.get("source") for existing in resources):
                    resources.append(resource)
        return resources

    def _merge_media_list(self, existing, additions):
        return merge_media_entries(existing, additions, upgrade_mime=False)

    def project(self, e):
        if _is_internal_message(e): return
        message = e.get("message", {})
        if not isinstance(message, dict): return
        role = message.get("role", e.get("type", "assistant"))
        if role == "assistant" and isinstance(message.get("usage"), dict) and message.get("model"):
            self.usage_message = message
            self.publish_usage()
        body = message.get("content", [])
        if isinstance(body, str): body = [{"type": "text", "text": body}]
        prefix = e.get("uuid", message.get("id", str(uuid.uuid4())))
        ts = parse_ts_ms(e.get("timestamp"))
        if role == "user" and _is_human_turn(e) and not any(b.get("type") == "tool_result" for b in body):
            body_text = user_text(body)
            if _is_local_command_wrapper(body_text):
                return
            mapped_prefix = self._mapped_user_row_prefix(e, body_text)
            self.row(item(f"{mapped_prefix or prefix}:0", "user", body_text, media=self.media(body), status="completed", timestampMs=ts))
            return
        for index, b in enumerate(body):
            kind = b.get("type")
            if kind in ("text", "thinking"):
                if role == "user" and not _is_human_turn(e): continue
                body_text = text(b)
                if kind == "thinking" and not body_text.strip(): continue
                key = f"{prefix}:{index}"
                self.row(item(key, "reasoning" if kind == "thinking" else role, body_text,
                              kind="reasoning" if kind == "thinking" else "", status="completed",
                              timestampMs=ts, completedAtMs=ts if kind == "thinking" else 0))
            elif kind == "tool_use":
                key = "tool-" + b["id"]
                old = self.rows.get(key, {})
                tname = b.get("name", "")
                tinput = b.get("input", {})
                row_kind = "tool"
                if old.get("status") != "failed" and self._apply_claude_plan_tool(tname, tinput, key, tool_use_id=b["id"]):
                    row_kind = "task_plan"
                self.row(item(key, "tool", tname or tr("工具", "Tool"), kind=row_kind, toolName=tname,
                              input=json.dumps(tinput, ensure_ascii=False),
                              status=old.get("status", "running"), outcome=old.get("outcome", ""), media=old.get("media", []),
                              timestampMs=old.get("timestampMs") or ts, completedAtMs=old.get("completedAtMs", 0)))
                self._diag_tool_started(b.get("id"), tname, getattr(self, "current_submission", None))
            elif kind == "tool_result":
                key = "tool-" + b["tool_use_id"]
                old = self.rows.get(key, item(key, "tool", tr("工具", "Tool"), kind="tool"))
                keep_bg = not b.get("is_error") and key in getattr(self, "background_tasks", {}).values()
                next_status = "failed" if b.get("is_error") else ("running" if keep_bg else "completed")
                outcome_text = text(b.get("content", ""))
                result_meta = e.get("tool_use_result") if isinstance(e.get("tool_use_result"), dict) else (e.get("toolUseResult") if isinstance(e.get("toolUseResult"), dict) else None)
                link_media = self._resource_links_media(result_meta.get("resourceLinks")) if result_meta else []
                media_items = self._merge_media_list(self.media(b.get("content")), link_media)
                updates = {
                    "outcome": outcome_text,
                    "media": media_items,
                    "status": next_status,
                }
                if b.get("is_error") and old.get("kind") == "task_plan":
                    updates["kind"] = "tool"
                if not old.get("timestampMs") and ts:
                    updates["timestampMs"] = ts
                if ts and next_status != "running":
                    updates["completedAtMs"] = ts
                self.row({**old, **updates})
                self._handle_claude_plan_result(key, b["tool_use_id"], outcome_text, bool(b.get("is_error")))
                result_label = "failed" if b.get("is_error") else ("pending" if keep_bg else "ok")
                started_ms = old.get("timestampMs")
                duration = ts - started_ms if ts and isinstance(started_ms, int) and next_status != "running" else None
                self._diag_tool_result(b["tool_use_id"], old.get("toolName") or b.get("name") or "", result_label,
                                       submission=getattr(self, "current_submission", None), duration_ms=duration)

            elif kind in ("image", "document"):
                if role != "user" or _is_human_turn(e):
                    self.row(item(f"{prefix}:{index}", role, "", media=self.media(b), status="completed", timestampMs=ts))

    def publish_usage(self):
        fallback_model = getattr(self, "_session_model", None) or self.data.get("model")
        self.update(metrics=claude_context(getattr(self, "usage_message", {}), getattr(self, "usage_models", {}), fallback_model=fallback_model) + getattr(self, "usage_rows", []))

    def task_event(self, e, from_history=False):
        subtype = e.get("subtype")
        if subtype == "background_tasks_changed":
            bg = getattr(self, "background_tasks", None)
            if bg is None:
                bg = {}
                self.background_tasks = bg
            raw_tasks = e.get("tasks") if isinstance(e.get("tasks"), list) else []
            live = {}
            for entry in raw_tasks:
                if isinstance(entry, str) and entry:
                    live[entry] = bg.get(entry, "")
                elif isinstance(entry, dict):
                    tid = entry.get("task_id") or entry.get("id")
                    if not isinstance(tid, str) or not tid:
                        continue
                    if entry.get("task_type") == "local_agent" or entry.get("type") == "local_agent":
                        continue
                    tuid = entry.get("tool_use_id")
                    live[tid] = ("tool-" + tuid) if isinstance(tuid, str) and tuid else bg.get(tid, "")
            removed = [tid for tid in list(bg) if tid not in live]
            for tid in removed:
                tool_key = bg.pop(tid, "")
                if not from_history:
                    self.last_task_completed_at = time.monotonic()
                if tool_key and tool_key in self.rows and self.rows[tool_key].get("status") == "running":
                    self.row({**self.rows[tool_key], "status": "completed"})
            for tid, tool_key in live.items():
                bg[tid] = tool_key
                if tool_key and tool_key in self.rows and (not from_history or self.rows[tool_key].get("status") != "failed"):
                    if self.rows[tool_key].get("status") != "running":
                        self.row({**self.rows[tool_key], "status": "running"})
            if removed and not from_history:
                self.seq += 1
            return
        ident = e.get("task_id")
        if not ident: return
        old = self.subagents.get(ident, {})
        if subtype == "task_started":
            if e.get("task_type") != "local_agent":
                if e.get("is_backgrounded") is False:
                    return
                tool_key = "tool-" + e["tool_use_id"] if e.get("tool_use_id") else ""
                bg = getattr(self, "background_tasks", None)
                if bg is None:
                    bg = {}
                    self.background_tasks = bg
                bg[ident] = tool_key
                if tool_key and tool_key in self.rows:
                    if not from_history or self.rows[tool_key].get("status") != "failed":
                        self.row({**self.rows[tool_key], "status": "running"})
                elif not from_history:
                    self.seq += 1
                return
            tool = e.get("tool_use_id", "")
            row = self.rows.get("tool-" + tool, {})
            try: args = json.loads(row.get("input", "{}"))
            except (ValueError, TypeError): args = {}
            if not isinstance(args, dict):
                args = {}
            fields = {
                "itemId": "tool-" + tool if tool else "",
                "name": self._subagent_name(args, e),
                "task": self._subagent_task(args, e),
                "role": self._first_non_blank(e.get("subagent_type"), args.get("subagent_type")),
                "status": "running",
                "nativeStatus": "started",
            }
            explicit_model = self._normalize_subagent_model(self._subagent_explicit_model(args, e))
            if explicit_model:
                fields["model"] = explicit_model
            self.subagent(ident, **fields)
        elif not old and subtype in ("task_progress", "task_notification", "task_updated"):
            patch = e.get("patch") if isinstance(e.get("patch"), dict) else {}
            bg = getattr(self, "background_tasks", None)
            if bg is None:
                bg = {}
                self.background_tasks = bg
            if subtype == "task_updated" and "is_backgrounded" in patch:
                if patch.get("is_backgrounded") is True and ident not in bg:
                    tool_key = "tool-" + e["tool_use_id"] if e.get("tool_use_id") else ""
                    bg[ident] = tool_key
                    if tool_key and tool_key in self.rows and (not from_history or self.rows[tool_key].get("status") != "failed"):
                        self.row({**self.rows[tool_key], "status": "running"})
                    elif not from_history:
                        self.seq += 1
                elif patch.get("is_backgrounded") is False and ident in bg:
                    bg.pop(ident, None)
                    if not from_history:
                        self.seq += 1
            link_media = self._resource_links_media(e.get("resourceLinks")) if subtype == "task_notification" else []
            direct_tool_key = ("tool-" + e["tool_use_id"]) if isinstance(e.get("tool_use_id"), str) and e.get("tool_use_id") else ""
            if ident in bg:
                native = e.get("status") if subtype == "task_notification" else patch.get("status")
                if native in ("completed", "failed", "stopped", "killed"):
                    tool_key = bg.pop(ident, "") or direct_tool_key
                    if not from_history:
                        self.last_task_completed_at = time.monotonic()
                    if tool_key and tool_key in self.rows:
                        done_status = "completed" if native == "completed" else ("failed" if native == "failed" else "cancelled")
                        updates = {"status": done_status}
                        if e.get("summary") and not self.rows[tool_key].get("outcome"):
                            updates["outcome"] = e["summary"]
                        if link_media:
                            updates["media"] = self._merge_media_list(self.rows[tool_key].get("media"), link_media)
                        self.row({**self.rows[tool_key], **updates})
                    else:
                        self.seq += 1
                elif link_media and (bg.get(ident) or direct_tool_key):
                    target = bg.get(ident) or direct_tool_key
                    if target in self.rows:
                        self.row({**self.rows[target], "media": self._merge_media_list(self.rows[target].get("media"), link_media)})
            elif link_media and direct_tool_key and direct_tool_key in self.rows:
                self.row({**self.rows[direct_tool_key], "media": self._merge_media_list(self.rows[direct_tool_key].get("media"), link_media)})
            return
        elif old and subtype in ("task_progress", "task_notification", "task_updated"):
            patch = e.get("patch") if isinstance(e.get("patch"), dict) else {}
            native = e.get("status") if subtype == "task_notification" else patch.get("status")
            fields = {}
            if native is not None:
                fields.update(nativeStatus=native, status={"pending":"pending", "running":"running", "completed":"succeeded",
                              "failed":"failed", "stopped":"cancelled", "killed":"cancelled"}.get(native, "unknown"))
            if subtype == "task_progress":
                if patch.get("error") is not None:
                    fields["detail"] = str(patch["error"])
            else:
                if e.get("summary") is not None:
                    fields["detail"] = e["summary"]
                elif patch.get("error") is not None:
                    fields["detail"] = str(patch["error"])
                if not old.get("task"):
                    desc = self._first_non_blank(e.get("description"))
                    if desc:
                        fields["task"] = desc
            if fields:
                self.subagent(ident, **fields)
            if not from_history:
                if subtype == "task_notification":
                    sync_times = getattr(self, "_subagent_progress_sync_at", None)
                    if isinstance(sync_times, dict):
                        sync_times.pop(ident, None)
                    self._sync_subagent_transcripts(agent_ids=(ident,))
                elif subtype == "task_progress":
                    sync_times = getattr(self, "_subagent_progress_sync_at", None)
                    if sync_times is None:
                        sync_times = {}
                        self._subagent_progress_sync_at = sync_times
                    now = time.monotonic()
                    last_sync = sync_times.get(ident)
                    if last_sync is None or now - last_sync >= 0.5:
                        sync_times[ident] = now
                        self._sync_subagent_transcripts(agent_ids=(ident,))

    def _permission_request_spec(self, tool_name, args, title="", description="", allow_auto_mode=False):
        args = args if isinstance(args, dict) else {}
        if tool_name == "AskUserQuestion":
            questions = [{"id": str(i), "header": q.get("header", ""), "prompt": q["question"],
                          "options": [o["label"] for o in q.get("options", [])], "multiple": q.get("multiSelect", False)}
                         for i, q in enumerate(args.get("questions", [])) if isinstance(q, dict) and q.get("question")]
            return ("Answer", description,
                    [{"id": "allow", "label": tr("提交", "Submit")}, {"id": "deny", "label": tr("取消", "Cancel")}],
                    questions, "allow", "deny")
        if tool_name == "ExitPlanMode":
            body_parts = []
            plan_path = args.get("planFilePath") or args.get("plan_file_path") or ""
            plan_text = args.get("plan") if isinstance(args.get("plan"), str) else ""
            if isinstance(plan_path, str) and plan_path.strip():
                body_parts.append(f"`{plan_path.strip()}`")
            if plan_text.strip():
                body_parts.append(plan_text)
            elif description:
                body_parts.append(description)
            body = "\n\n".join(body_parts) or tr("请审阅当前计划", "Please review the current plan")
            opt_labels = [tr("批准计划", "Approve plan")]
            opt_values = ["allow"]
            if allow_auto_mode:
                opt_labels.append(tr("批准并进入自动模式", "Approve & enter auto mode"))
                opt_values.append("allow_auto")
            opt_labels.append(tr("拒绝计划", "Reject plan"))
            opt_values.append("deny")
            questions = [{
                "id": "decision",
                "header": "Plan",
                "prompt": tr("选择计划审阅结果（或输入修改意见）", "Choose a plan review action (or enter feedback)"),
                "options": opt_labels,
                "optionValues": opt_values,
                "multiple": False,
                "allowOther": True,
                "required": True,
            }]
            return (tr("计划审阅 (Plan Review)", "Plan Review"),
                    body,
                    [{"id": "allow", "label": tr("提交", "Submit")}, {"id": "deny", "label": tr("拒绝", "Reject")}],
                    questions, "allow", "deny")
        return (title or tool_name or tr("工具授权", "Tool permission"),
                json.dumps(args, ensure_ascii=False),
                [{"id": "allow", "label": tr("允许一次", "Allow once")}, {"id": "deny", "label": tr("拒绝", "Deny")}],
                None, None, None)

    def _resolve_plan_review_answer(self, payload):
        choice = payload.get("choice", "")
        if choice == "deny":
            return ("deny", "User denied this request", None)
        if choice != "allow":
            raise Rejected(tr("无效审批选项", "Invalid approval choice"))
        answers = payload.get("answers")
        vals = answers.get("decision") if isinstance(answers, dict) else None
        if not isinstance(vals, list) or len(vals) != 1 or not isinstance(vals[0], str) or not strip_raw_answer(vals[0]).strip():
            raise Rejected(tr("请选择计划审阅结果或输入意见", "Choose a plan review action or enter feedback"))
        val = vals[0]
        if val in ("allow", "批准计划", "Approve plan"):
            return ("allow", "", None)
        if val in ("allow_auto", "批准并进入自动模式", "Approve & enter auto mode"):
            return ("allow", "", [{"type": "setMode", "mode": "auto", "destination": "session"}])
        if val in ("deny", "拒绝计划", "Reject plan"):
            return ("deny", "User denied this request", None)
        return ("deny", strip_raw_answer(val).strip() or "User denied this request", None)

    def _resolve_question_answers(self, args, payload):
        answers = {}
        for i, q in enumerate(args.get("questions", [])):
            raw_values = payload.get("answers", {}).get(str(i), [])
            values = [strip_raw_answer(v) for v in raw_values if isinstance(v, str) and strip_raw_answer(v)]
            if not values: raise Rejected(tr("请回答：", "Please answer: ") + q["question"])
            if not q.get("multiSelect") and len(values) != 1: raise Rejected(tr("此问题只允许一个回答", "Only one answer is allowed for this question"))
            answers[q["question"]] = ", ".join(values)
        return {**args, "answers": answers}

    def _ensure_claude_session_identity(self):
        native = self.config.get("nativeId")
        if native and not re.fullmatch(r"[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}", native):
            raise Rejected(tr("Claude Code 会话 ID 必须是原生 UUID", "Claude Code session ID must be a native UUID"))
        if not native:
            native = str(uuid.uuid4())
            self.update(nativeId=native)
        path = self.history_path()
        if not path.exists() and self.config.get("hasNativeHistory"):
            raise Rejected(tr(
                "Claude Code 原生会话文件缺失，无法恢复；请在终端核对，不能自动建立替代会话",
                "Claude Code native session file is missing and cannot be resumed; check in terminal instead of creating a replacement session",
            ))
        return native, path

    @staticmethod
    def _project_native_models(raw_models, include_efforts=True):
        return [
            {
                "id": m["value"],
                "label": m.get("displayName", m["value"]),
                "supportsImages": False,
                "efforts": list(dict.fromkeys(e for e in m.get("supportedEffortLevels", []) if isinstance(e, str)))
                if include_efforts and m.get("supportsEffort") is not False
                else [],
            }
            for m in raw_models
            if isinstance(m, dict) and m.get("value")
        ]

    @staticmethod
    def _allows_auto_mode_suggestion(payload):
        suggestions = payload.get("permission_suggestions") if isinstance(payload.get("permission_suggestions"), list) else []
        return bool(
            payload.get("can_enter_auto_mode")
            or payload.get("canEnterAutoMode")
            or payload.get("offerAutoMode")
            or any(isinstance(s, dict) and s.get("type") == "setMode" and s.get("mode") == "auto" for s in suggestions)
        )

    @staticmethod
    def _override_tool_blocker_for_bg(blocker, has_bg_tasks):
        if blocker in ("工具状态尚未确认结束", "Tool status has not been confirmed finished") and has_bg_tasks:
            return tr("后台任务尚未确认结束", "Background task has not been confirmed finished")
        return blocker

    def _clear_transcript_caches(self):
        self._transcript_parse_cache = None
        self._history_sync_sig = None
        self._pending_subagent_links = {}
        self._subagent_progress_sync_at = {}

    def destroy_resources(self):
        self._clear_transcript_caches()
        super().destroy_resources()

    def finish_observer_close(self):
        self._clear_transcript_caches()
        super().finish_observer_close()

    def validate_prompt(self, p):
        super().validate_prompt(p)
        if len(p.get("skills", [])) > 1:
            raise Rejected(tr("Claude Code 每条消息最多选择一个 Skill", "Claude Code allows at most one skill per message"))
        if any(k not in {s["id"] for s in self.data["skills"]} for k in p.get("skills", [])):
            raise Rejected(tr("Skill 不在原生目录中", "Skill is not in the native catalog"))
        if not p.get("skills") and p.get("text", "").lstrip().split(maxsplit=1)[0] in ("/clear", "/reset", "/new"):
            raise Rejected(tr(
                "此原生命令会更换会话 ID；请使用 GUI 新建会话，保留当前会话的身份与历史",
                "This native command replaces the session ID; start a new session in GUI to preserve current identity and history",
            ))

class ClaudeSession(ClaudeProjectionMixin, Session):
    def __init__(self, config, save):
        super().__init__(config, save)
        self.permission_modes, self.allow_bypass = permission_options("", False)
        self.background_tasks = {}
        self.autonomous_running = False
        self.last_task_completed_at = None
        self.result_usage_authoritative = False
        self._user_interrupt_pending = False

    def _consume_user_interrupt(self):
        with self.lock:
            pending = bool(getattr(self, "_user_interrupt_pending", False))
            self._user_interrupt_pending = False
            return pending

    def _settle_result_turn(self, e):
        user_interrupted = self._consume_user_interrupt()
        is_error = bool(e.get("is_error"))
        error_msg = None if (not is_error or user_interrupted) else (
            "\n".join(e.get("errors", [])) or e.get("result", tr("Claude 原生回合失败", "Claude native turn failed"))
        )
        settle_status = "cancelled" if (is_error and user_interrupted) else "unknown"
        self.update(running=False, error=error_msg)
        self._incomplete_row_status = settle_status
        try:
            self.load_history()
        finally:
            self._incomplete_row_status = "unknown"
            if is_error:
                self.settle_incomplete_rows(settle_status)

    def release_mode(self):
        return "process" if self.data.get("nativeId") and self.history_path().is_file() else None

    def has_background_work_locked(self):
        if not self.data.get("connected"):
            return False
        if getattr(self, "background_tasks", None) or getattr(self, "autonomous_running", False):
            return True
        return any(a.get("status") in ("running", "in_progress", "pending") for a in self.subagents.values())

    def fast_release_blocker(self):
        with self.lock:
            has_bg = bool(getattr(self, "background_tasks", None))
            blocker = self._override_tool_blocker_for_bg(super().fast_release_blocker(), has_bg)
            if blocker:
                return blocker
            last_completed = getattr(self, "last_task_completed_at", None)
            if getattr(self, "autonomous_running", False) or (last_completed is not None and time.monotonic() - last_completed < 5.0):
                return tr("后台唤醒回合尚未结算", "Background wake-up turn has not settled")
            if has_bg:
                return tr("后台任务尚未确认结束", "Background task has not been confirmed finished")
            return None

    def exited(self, error):
        with self.lock:
            self._user_interrupt_pending = False
        getattr(self, "background_tasks", {}).clear()
        was_auto = getattr(self, "autonomous_running", False) and getattr(self, "current_submission", None) is None
        self.autonomous_running = False
        self.last_task_completed_at = None
        super().exited(error)
        if was_auto:
            self.update(running=False)

    def destroy_resources(self):
        with self.lock:
            self._user_interrupt_pending = False
        super().destroy_resources()

    def finish_observer_close(self):
        with self.lock:
            self._user_interrupt_pending = False
        getattr(self, "background_tasks", {}).clear()
        self.autonomous_running = False
        self.last_task_completed_at = None
        super().finish_observer_close()

    input_evidence_protocol = 1
    dialect = "claude"

    def set_native_permission(self, value):
        result = self.call("set_permission_mode", {"mode": value})
        actual = canonical_permission(result.get("mode", value))
        if actual != value:
            self.update(permission=actual)
            raise Rejected(tr("Claude Code 未切换到所选权限模式；原生当前值：", "Claude Code did not switch to the selected permission mode; native value: ") + str(actual))
        return actual

    def read_settings(self, optional=False):
        try:
            result = self.call("get_settings")
        except Rejected as exc:
            if optional and any(word in str(exc).lower() for word in ("unknown", "unsupported", "not supported", "unrecognized")):
                return False
            raise
        applied = result.get("applied")
        if not isinstance(applied, dict): return False
        fields = {}
        if isinstance(applied.get("model"), str): fields["model"] = self.model_id(applied["model"])
        if "effort" in applied: fields["effort"] = applied["effort"] or ""
        self.update(**fields)
        return "effort" in applied

    def set_native_effort(self, value):
        self.call("apply_flag_settings", {"settings": {"effortLevel": value}})
        if not self.read_settings() or self.data["effort"] != value:
            raise Rejected(tr("Claude Code 未应用所选思考强度；原生当前值：", "Claude Code did not apply the selected effort level; native value: ") + self.data["effort"])

    def connect(self):
        self.usage_message = {}
        self.usage_models = {}
        self.usage_rows = []
        self.result_usage_authoritative = False
        self.current_submission = None
        self.stream_id = None
        self.stream_blocks = {}
        self.finalized_blocks = set()
        self.commands = set()
        self.submitted_user_text = {}
        self.background_tasks = {}
        self.autonomous_running = False
        self.last_task_completed_at = None
        with self.lock:
            self._user_interrupt_pending = False
        native, path = self._ensure_claude_session_identity()
        self.detect_permissions()
        selected_permission = self.config.get("selectedPermission")
        if selected_permission: self.validate_permission(selected_permission)
        argv = ["claude", "--print", "--input-format", "stream-json", "--output-format", "stream-json", "--verbose",
                "--permission-prompt-tool", "stdio", "--include-partial-messages", "--replay-user-messages"]
        if self.allow_bypass: argv += ["--allow-dangerously-skip-permissions"]
        argv += ["--resume" if path.exists() else "--session-id", native]
        for key, flag in (("selectedModel", "--model"), ("selectedPermission", "--permission-mode")):
            if self.config.get(key): argv += [flag, self.config[key]]
        self.load_history()
        self.start(argv)
        info = self.call("initialize", {"hooks": None})
        current_permission = canonical_permission(info.get("current_permission_mode", ""))
        if selected_permission and current_permission != selected_permission:
            current_permission = self.set_native_permission(selected_permission)
        self.commands = {c["name"] for c in info.get("commands", []) if c.get("name")}
        self.native_models = info.get("models", [])
        supports_settings = self.read_settings(optional=True)
        models = self._project_native_models(self.native_models, include_efforts=supports_settings)
        self.update(models=models)
        selected_effort = self.config.get("selectedEffort")
        if selected_effort:
            self.validate_effort(selected_effort, self.data["model"])
            self.set_native_effort(selected_effort)
        self.update(connected=True, models=models, permission=current_permission,
                    permissions=self.permission_modes, capabilities={"queue": False, "steer": False, "stop": True,
                    "images": False, "skills": bool(self.data["skills"]), "maxSkills": 1,
                    "compact": "compact" in self.commands},
                    **({"permissionNotice": self.config["protocolFallbackNotice"]} if self.config.get("protocolFallbackNotice") else {}))
        self.refresh_mcp()

    def result_usage(self, result):
        usage = result.get("usage") or {}
        placeholder = (result.get("subtype") == "error_during_execution" and
                       not any((number(v) or 0) > 0 for v in usage.values()) and
                       not (number(result.get("total_cost_usd")) or 0) and not result.get("modelUsage"))
        if not placeholder:
            self.result_usage_authoritative = True
            self.usage_models = result.get("modelUsage") or {}
            self.usage_rows = claude_result(result)
        self.publish_usage()

    def stream(self, event):
        kind = event.get("type")
        if kind == "message_start":
            self.stream_id = event["message"]["id"]
            self.stream_blocks = {}
            self.finalized_blocks = set()
        elif kind == "content_block_start" and self.stream_id:
            b = event["content_block"]; index = event["index"]
            self.stream_blocks[index] = {**b, "partial": ""}
            self.stream_row(index)
        elif kind == "content_block_delta" and self.stream_id:
            index = event["index"]; b = self.stream_blocks.get(index)
            if b is None: return
            delta = event["delta"]; typ = delta.get("type")
            if typ == "text_delta": b["text"] = b.get("text", "") + delta.get("text", "")
            elif typ == "thinking_delta": b["thinking"] = b.get("thinking", "") + delta.get("thinking", "")
            elif typ == "input_json_delta": b["partial"] += delta.get("partial_json", "")
            else: return
            self.stream_row(index)
        elif kind == "content_block_stop" and event.get("index") in self.stream_blocks:
            self.stream_row(event["index"], completed=True)

    def stream_row(self, index, completed=False):
        if index in self.finalized_blocks: return
        b = self.stream_blocks[index]; typ = b.get("type")
        if typ in ("text", "thinking"):
            self.row(item(f"{self.stream_id}:{index}", "reasoning" if typ == "thinking" else "assistant", text(b),
                          kind="reasoning" if typ == "thinking" else "", status="completed" if completed else "running"))
        elif typ == "tool_use":
            key = "tool-" + b["id"]; old = self.rows.get(key, {})
            self.row(item(key, "tool", b.get("name", tr("工具", "Tool")), kind="tool", toolName=b.get("name", ""),
                          input=b.get("partial") or json.dumps(b.get("input", {}), ensure_ascii=False),
                          status=old.get("status", "running"), outcome=old.get("outcome", ""), media=old.get("media", [])))

        elif typ in ("image", "document"):
            self.row(item(f"{self.stream_id}:{index}", "assistant", "", media=self.media(b), status="completed" if completed else "running"))

    def event(self, e):
        native = e.get("session_id")
        if native and self.data["nativeId"] and native != self.data["nativeId"]:
            self.update(error=tr("Claude Code 返回了不同会话身份，已拒绝同步", "Claude Code returned a different session identity; sync refused"))
            return
        typ = e.get("type")
        if typ == "system" and (e.get("subtype", "").startswith("task_") or e.get("subtype") == "background_tasks_changed"):
            self.task_event(e)
            return
        if e.get("parent_tool_use_id") and typ in ("stream_event", "assistant", "user"):
            return
        if typ == "control_request":
            req = e.get("request", {})
            if req.get("subtype") == "can_use_tool": self.permission_request(e)
            else: self.peer.send({"type": "control_response", "response": {"subtype": "error", "request_id": e["request_id"], "error": "Unsupported client control request"}})
        elif typ == "control_cancel_request": self.answered(e["request_id"])
        elif typ == "system" and e.get("subtype") == "compact_boundary":
            self.usage_message = {}; self.publish_usage()
        elif typ == "stream_event":
            ev = e.get("event", {})
            if ev.get("type") == "message_start" and self.current_submission is None:
                self.autonomous_running = True
                self.last_task_completed_at = None
                if not self.data["running"]:
                    self.update(running=True)
            self.stream(ev)
        elif typ in ("assistant", "user"):
            if typ == "assistant" and e.get("message", {}).get("id") == self.stream_id:
                for block in e["message"].get("content", []):
                    for index, partial in self.stream_blocks.items():
                        same_type = block.get("type") == partial.get("type")
                        same_content = (block.get("type") in ("text", "thinking") and text(block) == text(partial) or
                                        block.get("type") in ("image", "document") and block.get("source") == partial.get("source") and block.get("data") == partial.get("data"))
                        if same_type and same_content:
                            with self.lock:
                                self.rows.pop(f"{self.stream_id}:{index}", None)
                                self.finalized_blocks.add(index)
            self.project(e)
            ident = e.get("uuid")
            if typ == "user" and _is_human_turn(e) and ident in self.config.get("receipts", {}):
                self.receipt(ident, "accepted"); self.consumed(ident)
                self.config["hasNativeHistory"] = True; self.save()
        elif typ == "system" and e.get("subtype") == "init":
            skills = [{"id": name, "name": name, "path": ""} for name in e.get("skills", []) if isinstance(name, str)]
            self.permission_revision += 1
            self.update(model=self.model_id(e.get("model", self.data["model"])),
                        **({"effort": e["effort"] or ""} if "effort" in e else {}), permission=canonical_permission(e.get("permissionMode", self.data["permission"])), skills=skills,
                        capabilities={**self.data["capabilities"], "skills": bool(skills), "maxSkills": 1})
        elif typ == "system" and e.get("subtype") == "status" and e.get("permissionMode"):
            self.permission_revision += 1
            self.update(permission=canonical_permission(e["permissionMode"]))
        elif typ == "result":
            if not _is_human_turn(e):
                self.result_usage(e)
                if self.current_submission is None and getattr(self, "autonomous_running", False):
                    self.autonomous_running = False
                    self.last_task_completed_at = None
                    self._settle_result_turn(e)
                return
            was_autonomous = self.current_submission is None
            if self.current_submission:
                self.receipt(self.current_submission, "accepted"); self.consumed(self.current_submission)
                self.current_submission = None
            if was_autonomous:
                self.autonomous_running = False
                self.last_task_completed_at = None
            self.result_usage(e)
            self._settle_result_turn(e)

    def permission_request(self, e):
        p = e["request"]; args = p.get("input", {})
        allow_auto = self._allows_auto_mode_suggestion(p)
        title, body, choices, questions, submit_choice, skip_choice = self._permission_request_spec(
            p.get("tool_name", ""), args, p.get("title", ""), p.get("description", ""), allow_auto_mode=allow_auto,
        )
        self.request(e["request_id"], e, title, body, choices, questions,
                     submit_choice=submit_choice, skip_choice=skip_choice)
        self.diag_record("permission.requested", tool=p.get("tool_name", ""), request=e["request_id"],
                         submission=getattr(self, "current_submission", None), phase="requested", result="pending",
                         site=self._diag_site_name("cli"))

    def answer(self, p):
        raw = self.pending_requests.get(p["id"])
        if not raw: return super().answer(p)
        choice = p["choice"]
        if choice not in ("allow", "deny"): raise Rejected(tr("无效审批选项", "Invalid approval choice"))
        request = raw["request"]; args = request.get("input", {})
        tool_name = request.get("tool_name")
        if tool_name == "ExitPlanMode":
            behavior, reason, updated_perms = self._resolve_plan_review_answer(p)
            if behavior == "allow":
                response = {"behavior": "allow", "updatedInput": args}
                if updated_perms:
                    response["updatedPermissions"] = updated_perms
            else:
                response = {"behavior": "deny", "message": reason}
        elif choice == "allow":
            if tool_name == "AskUserQuestion":
                args = self._resolve_question_answers(args, p)
            response = {"behavior": "allow", "updatedInput": args}
        else: response = {"behavior": "deny", "message": "User denied this request"}
        self.peer.send({"type": "control_response", "response": {"subtype": "success", "request_id": raw["request_id"], "response": response}})
        self.answered(p["id"])
        self.diag_record("permission.written", tool=tool_name or "", request=raw.get("request_id", p.get("id")),
                         submission=getattr(self, "current_submission", None), phase="written", result="ok",
                         decision="allow" if choice == "allow" else "deny", site=self._diag_site_name("cli"))
        return {}

    def prompt(self, p):
        body = p["text"]
        if p.get("skills"): body = "/" + p["skills"][0] + " " + body
        if not hasattr(self, "submitted_user_text"):
            self.submitted_user_text = {}
        with self.lock:
            self._user_interrupt_pending = False
        self.submitted_user_text[p["submissionId"]] = body
        self.current_submission = p["submissionId"]
        self.update(running=True, error=None)
        self.peer.send({"type": "user", "uuid": p["submissionId"], "session_id": self.data["nativeId"],
                        "message": {"role": "user", "content": [{"type": "text", "text": body}]}})
        return False

    def configure(self, p):
        if self.data["running"]: raise Rejected(tr("请等待回合结束再更改设置", "Wait for the current turn to finish before changing settings"))
        if p.get("speed"): raise Rejected(tr("此 stream-json 适配没有原生速度设置接口；保留 CLI 配置", "This stream-json adapter has no native speed setting; CLI config is preserved"))
        if p.get("effort"): self.validate_effort(p["effort"], p.get("model") or self.data["model"])
        if p.get("model"):
            value = p["model"]
            if value not in {m["id"] for m in self.data["models"]}: raise Rejected(tr("模型不在原生目录中", "Model is not in the native catalog"))
            if value != self.data["model"]:
                reply = self.call("set_model", {"model": value})
                self.config["selectedModel"] = value
                self.update(model=self.model_id(reply.get("model", value)))
                self.read_settings(optional=True)
                entry = next(m for m in self.data["models"] if m["id"] == value)
                if self.config.get("selectedEffort") and self.config["selectedEffort"] not in entry["efforts"] and not p.get("effort"):
                    self.call("apply_flag_settings", {"settings": {"effortLevel": None}})
                    if not self.read_settings(): raise RuntimeError(tr("Claude Code 思考强度重置未获确认", "Claude Code effort reset was not confirmed"))
                    self.config.pop("selectedEffort", None)
                self.save()
        if p.get("effort"):
            try:
                self.set_native_effort(p["effort"])
            except Rejected:
                raise
            except Exception:
                self.update(effort="")
                raise
            previous = self.config.get("selectedEffort")
            self.config["selectedEffort"] = p["effort"]
            try:
                self.save()
            except Exception as exc:
                if previous is None: self.config.pop("selectedEffort", None)
                else: self.config["selectedEffort"] = previous
                raise RuntimeError(tr("思考强度已生效，但会话选择保存失败", "Effort level took effect, but saving session selection failed")) from exc
        if p.get("permission"):
            value = p["permission"]
            self.validate_permission(value)
            revision = self.permission_revision
            try:
                actual = self.set_native_permission(value)
            except Rejected:
                raise
            except Exception:
                if revision == self.permission_revision: self.update(permission="")
                raise
            self.update(permission=actual)
            previous = self.config.get("selectedPermission")
            self.config["selectedPermission"] = actual
            try:
                self.save()
            except Exception as exc:
                if previous is None: self.config.pop("selectedPermission", None)
                else: self.config["selectedPermission"] = previous
                raise RuntimeError(tr("权限已在当前 Claude 进程生效，但会话选择保存失败；重启仍使用上次保存值",
                                      "Permission took effect in the current Claude process, but saving session selection failed; restart will use previous value")) from exc
        return {}

    def stop(self):
        with self.lock:
            was_running = bool(self.data.get("running"))
            if was_running:
                self._user_interrupt_pending = True
        try:
            self.call("interrupt")
        except Exception:
            with self.lock:
                self._user_interrupt_pending = False
            raise
        return {}

    def compact(self):
        if "compact" not in self.commands: return super().compact()
        return self.submit({"submissionId": str(uuid.uuid4()), "text": "/compact"})

    def refresh_mcp(self):
        result = self.call("mcp_status")
        self.update(mcpAvailable=True, mcp=[{"name": m["name"], "detail": m.get("status", "")}
                    for m in result.get("mcpServers", []) if m.get("name")])

    def refresh(self):
        if not self.data["running"]:
            self.load_history()
            self.read_settings(optional=True)
        self.refresh_mcp()
        return {}
