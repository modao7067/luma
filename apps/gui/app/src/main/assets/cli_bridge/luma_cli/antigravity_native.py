import base64
import hashlib
import json
import mimetypes
import os
import pathlib
import threading
import time
import urllib.parse
from .antigravity_cli import (
    _PARENT_TOOL_TEXT_LIMIT,
    _artifact_media_from_params,
    _merge_media_entries,
    AgyChildTailMixin,
    clean_agy_tool_output,
    compact_tool_input,
    invoke_child,
    read_agy_bg_log_tail,
    truncate_tool_text,
)
from .antigravity_native_transport import (
    AGY_NATIVE_PROTOCOL,
    AgyNativeError,
    AgyNativeIncompatible,
    AgyNativePeer,
    CONV_SERVICE,
    gateway_for,
)
from .base import Session, item, parse_ts_ms
from .diagnostics import error_type as diag_error_type
from .i18n import lang_code, tr
from .metrics import (
    _estimated_cost_rows,
    _lookup_model_rate,
    _price_record,
    agy_model_context_window,
    cache_ratio,
    context,
    number,
)
from .task_plan import build_task_plan, parse_agy_steps
from .transport import Rejected

FULL_ACCESS = "always-proceed"
_TERMINAL_STEP_STATUSES = {
    "CORTEX_STEP_STATUS_DONE",
    "CORTEX_STEP_STATUS_ERROR",
    "CORTEX_STEP_STATUS_CANCELED",
    "CORTEX_STEP_STATUS_CLEARED",
    "CORTEX_STEP_STATUS_INVALID",
    "CORTEX_STEP_STATUS_INTERRUPTED",
}
_RUNNING_RUN_STATUSES = {
    "CASCADE_RUN_STATUS_RUNNING",
    "CASCADE_RUN_STATUS_BUSY",
    "CASCADE_RUN_STATUS_CANCELING",
}
_SUBAGENT_FAILED_REASONS = {
    "EXECUTOR_TERMINATION_REASON_ERROR",
    "EXECUTOR_TERMINATION_REASON_MAX_INVOCATIONS",
    "EXECUTOR_TERMINATION_REASON_MAX_FORCED_INVOCATIONS",
    "EXECUTOR_TERMINATION_REASON_MAX_TOKEN_BUDGET_EXCEEDED",
    "EXECUTOR_TERMINATION_REASON_HALTED_STEP",
}
_SUBAGENT_CANCELED_REASONS = {
    "EXECUTOR_TERMINATION_REASON_USER_CANCELED",
}
_EFFORT_ORDER = {"none": 0, "low": 1, "medium": 2, "high": 3, "xhigh": 4, "max": 5}
_SCOPE_TO_CHOICE = {
    "PERMISSION_SCOPE_ONCE": ("allow_once", "允许一次", "Allow once"),
    "PERMISSION_SCOPE_CONVERSATION": ("allow_conversation", "本会话始终允许", "Allow for session"),
    "PERMISSION_SCOPE_WORKSPACE": ("allow_workspace", "工作区始终允许", "Allow for workspace"),
    "PERMISSION_SCOPE_GLOBAL": ("allow_always", "始终允许", "Always allow"),
}


def _strip_file_uri(uri):
    if not isinstance(uri, str) or not uri:
        return ""
    if uri.startswith("file://"):
        parsed = urllib.parse.urlparse(uri)
        return urllib.parse.unquote(parsed.path)
    return uri


def _normalize_cwd(cwd):
    target = "/workspace" if not isinstance(cwd, str) or not cwd.strip() else cwd.strip()
    return os.path.realpath(target)


def _step_status(raw_status):
    s = str(raw_status or "")
    if s == "CORTEX_STEP_STATUS_DONE":
        return "completed"
    if s in ("CORTEX_STEP_STATUS_ERROR", "CORTEX_STEP_STATUS_INVALID"):
        return "failed"
    if s in ("CORTEX_STEP_STATUS_CANCELED", "CORTEX_STEP_STATUS_INTERRUPTED", "CORTEX_STEP_STATUS_CLEARED"):
        return "cancelled"
    if s in ("CORTEX_STEP_STATUS_PENDING", "CORTEX_STEP_STATUS_QUEUED", "CORTEX_STEP_STATUS_WAITING"):
        return "pending"
    return "running"


def _step_timestamps(step):
    meta = step.get("metadata") if isinstance(step.get("metadata"), dict) else {}
    start_ms = parse_ts_ms(meta.get("startedAt") or meta.get("viewableAt") or meta.get("createdAt"))
    end_ms = parse_ts_ms(meta.get("completedAt") or meta.get("finishedGeneratingAt"))
    return start_ms, end_ms


def _parse_tool_call_args(step):
    meta = step.get("metadata") if isinstance(step.get("metadata"), dict) else {}
    tc = meta.get("toolCall") if isinstance(meta.get("toolCall"), dict) else {}
    name = str(tc.get("name") or "")
    raw_args = tc.get("argumentsJson")
    args = {}
    if isinstance(raw_args, str) and raw_args.strip():
        try:
            parsed = json.loads(raw_args)
            if isinstance(parsed, dict):
                args = parsed
        except ValueError:
            args = {}
    return name, args, str(tc.get("id") or "")


def _tool_kind_for_name(tool_name, step_type=""):
    low = (tool_name or "").lower()
    if step_type == "CORTEX_STEP_TYPE_RUN_COMMAND" or low in ("run_command", "command_status", "send_command_input", "bash", "shell"):
        return "execute"
    if step_type in ("CORTEX_STEP_TYPE_CODE_ACTION", "CORTEX_STEP_TYPE_WRITE_TO_FILE") or low in ("edit_file", "write_file", "write_to_file", "replace_file_content", "multi_replace_file_content", "notebook_edit"):
        return "edit"
    if step_type in ("CORTEX_STEP_TYPE_VIEW_FILE", "CORTEX_STEP_TYPE_LIST_DIRECTORY", "CORTEX_STEP_TYPE_VIEW_CODE_ITEM", "CORTEX_STEP_TYPE_VIEW_FILE_OUTLINE") or low in ("read_file", "view_file", "list_dir", "view_code_item", "view_file_outline"):
        return "read"
    if step_type in ("CORTEX_STEP_TYPE_GREP_SEARCH", "CORTEX_STEP_TYPE_FIND", "CORTEX_STEP_TYPE_CODE_SEARCH") or low in ("grep_search", "find_by_name", "find", "code_search", "search"):
        return "search"
    if step_type in ("CORTEX_STEP_TYPE_SEARCH_WEB", "CORTEX_STEP_TYPE_READ_URL_CONTENT") or low in ("search_web", "read_url_content", "open_browser_url"):
        return "fetch"
    return ""


def _format_agy_diff_block(diff_block, path="", file_created=False, context_lines=3):
    if not isinstance(diff_block, dict):
        return ""
    ud = diff_block.get("unifiedDiff") if isinstance(diff_block.get("unifiedDiff"), dict) else {}
    raw_lines = ud.get("lines") if isinstance(ud.get("lines"), list) else []
    if not raw_lines:
        return ""
    base_line = int(diff_block.get("startLine") or 0) + 1
    old_cur = base_line
    new_cur = base_line
    entries = []
    changed_indices = []
    for raw in raw_lines:
        if not isinstance(raw, dict):
            continue
        ltype = str(raw.get("type") or "")
        text = str(raw.get("text") or "")
        if ltype == "UNIFIED_DIFF_LINE_TYPE_DELETE":
            changed_indices.append(len(entries))
            entries.append(("-", old_cur, new_cur, text))
            old_cur += 1
        elif ltype == "UNIFIED_DIFF_LINE_TYPE_INSERT":
            changed_indices.append(len(entries))
            entries.append(("+", old_cur, new_cur, text))
            new_cur += 1
        else:
            entries.append((" ", old_cur, new_cur, text))
            old_cur += 1
            new_cur += 1
    if not changed_indices:
        return ""
    spans = []
    for idx in changed_indices:
        lo = max(0, idx - context_lines)
        hi = min(len(entries) - 1, idx + context_lines)
        if spans and lo <= spans[-1][1] + 1:
            spans[-1] = (spans[-1][0], max(spans[-1][1], hi))
        else:
            spans.append((lo, hi))
    from_lbl = "/dev/null" if file_created else (path or "a")
    to_lbl = path or "b"
    out = [f"--- {from_lbl}", f"+++ {to_lbl}"]
    for lo, hi in spans:
        chunk = entries[lo : hi + 1]
        old_items = [e for e in chunk if e[0] != "+"]
        new_items = [e for e in chunk if e[0] != "-"]
        old_start = old_items[0][1] if old_items else (chunk[0][1] if chunk else 1)
        new_start = new_items[0][2] if new_items else (chunk[0][2] if chunk else 1)
        out.append(f"@@ -{old_start},{len(old_items)} +{new_start},{len(new_items)} @@")
        for kind, _, _, text in chunk:
            out.append(f"{kind}{text}")
    return "\n".join(out)


def _tool_summary_label(tool_name, args, step, step_type=""):
    meta = step.get("metadata") if isinstance(step.get("metadata"), dict) else {}
    if step_type == "CORTEX_STEP_TYPE_RUN_COMMAND":
        rc = step.get("runCommand") if isinstance(step.get("runCommand"), dict) else {}
        cmd = rc.get("commandLine") or rc.get("proposedCommandLine") or args.get("CommandLine") or ""
        if cmd:
            return str(cmd).strip().splitlines()[0][:140]
    for key in ("Path", "AbsolutePath", "TargetFile", "FilePath", "DirectoryPath", "SearchPath", "CommandLine", "Query", "Pattern", "Url", "Role", "Prompt"):
        val = args.get(key)
        if isinstance(val, str) and val.strip():
            return val.strip().splitlines()[0][:140]
    if step_type == "CORTEX_STEP_TYPE_VIEW_FILE":
        vf = step.get("viewFile") if isinstance(step.get("viewFile"), dict) else {}
        p = _strip_file_uri(vf.get("absolutePathUri"))
        if p:
            return p
    if step_type == "CORTEX_STEP_TYPE_WRITE_TO_FILE":
        wf = step.get("writeToFile") if isinstance(step.get("writeToFile"), dict) else {}
        p = _strip_file_uri(wf.get("targetFileUri"))
        if p:
            return p
    if step_type == "CORTEX_STEP_TYPE_CODE_ACTION":
        ca = step.get("codeAction") if isinstance(step.get("codeAction"), dict) else {}
        spec = ca.get("actionSpec") if isinstance(ca.get("actionSpec"), dict) else {}
        desc = ca.get("description") or ""
        for k in ("targetFileUri", "fileUri", "absolutePathUri", "path"):
            v = ca.get(k) or spec.get(k)
            if isinstance(v, str) and v:
                return _strip_file_uri(v)
        if desc:
            return str(desc)[:140]
    summary = meta.get("toolSummary")
    if isinstance(summary, str) and summary.strip():
        return summary.strip()[:140]
    return tool_name or step_type.replace("CORTEX_STEP_TYPE_", "").lower()


def _permission_options():
    return [
        {
            "id": "default",
            "label": "Default",
            "description": tr("工具与命令按规则请求确认", "Prompts for confirmation on tools and commands per rules"),
        },
        {
            "id": "accept-edits",
            "label": "Accept edits",
            "description": tr("自动允许工作区内文件读写，命令仍请求确认", "Auto-allows workspace file edits; shell commands still prompt"),
        },
        {
            "id": FULL_ACCESS,
            "label": "Always proceed",
            "description": tr("自动放行全部工具与命令确认", "Auto-approves all tool and command confirmations"),
        },
    ]


def _extract_model_catalog(data):
    configs = data.get("clientModelConfigs") if isinstance(data.get("clientModelConfigs"), list) else []
    grouped = data.get("groupedModels") if isinstance(data.get("groupedModels"), dict) else {}
    default_moa = (data.get("defaultOverrideModelConfig") or {}).get("modelOrAlias") or {}
    by_model_id = {}
    placeholder_to_id = {}
    for cfg in configs:
        if not isinstance(cfg, dict):
            continue
        mid = str(cfg.get("modelId") or "").strip()
        moa = cfg.get("modelOrAlias") if isinstance(cfg.get("modelOrAlias"), dict) else {}
        if mid:
            by_model_id[mid] = cfg
        enum_val = moa.get("model") or moa.get("alias")
        if isinstance(enum_val, str) and enum_val and mid:
            placeholder_to_id[enum_val] = mid

    models = []
    alias_map = {}
    used_ids = set()
    for base_id, group in grouped.items():
        if not isinstance(group, dict):
            continue
        levels = group.get("supportedThinkingLevels") if isinstance(group.get("supportedThinkingLevels"), list) else []
        efforts = []
        supports_images = False
        for lv in levels:
            if not isinstance(lv, dict):
                continue
            suffix = str(lv.get("thinkingSuffix") or "").strip().lower()
            if not suffix:
                continue
            full_id = f"{base_id}-{suffix}"
            cfg = by_model_id.get(full_id)
            if cfg is None:
                continue
            used_ids.add(full_id)
            efforts.append(suffix)
            alias_map[(base_id, suffix)] = cfg.get("modelOrAlias") or {}
            if cfg.get("supportsImages"):
                supports_images = True
        if efforts:
            efforts.sort(key=lambda e: _EFFORT_ORDER.get(e, 99))
            models.append({
                "id": base_id,
                "label": str(group.get("displayName") or base_id),
                "efforts": efforts,
                "supportsImages": supports_images,
            })

    for cfg in configs:
        if not isinstance(cfg, dict):
            continue
        mid = str(cfg.get("modelId") or "").strip()
        if not mid or mid in used_ids:
            continue
        moa = cfg.get("modelOrAlias") if isinstance(cfg.get("modelOrAlias"), dict) else {}
        alias_map[(mid, "")] = moa
        models.append({
            "id": mid,
            "label": str(cfg.get("label") or mid),
            "efforts": [],
            "supportsImages": bool(cfg.get("supportsImages")),
        })

    default_model = ""
    default_effort = ""
    default_enum = default_moa.get("model") or default_moa.get("alias")
    if isinstance(default_enum, str) and default_enum:
        for (m_id, eff), moa in alias_map.items():
            if (moa.get("model") or moa.get("alias")) == default_enum:
                default_model = m_id
                default_effort = eff
                break
    if not default_model and models:
        default_model = models[0]["id"]
        effs = models[0]["efforts"]
        default_effort = "high" if "high" in effs else (effs[0] if effs else "")
    return models, alias_map, placeholder_to_id, default_model, default_effort


def _plan_tool_kind(name, title=""):
    for candidate in (name, title):
        if candidate in ("exit_plan_mode", "enter_plan_mode"):
            return candidate
    return ""


def _plan_tool_title(plan_kind):
    if plan_kind == "exit_plan_mode":
        return tr("退出规划 · 交由执行模型", "Exit plan · Hand off to executor")
    if plan_kind == "enter_plan_mode":
        return tr("回交规划模型复盘", "Hand back to planner")
    return ""


def _plan_tool_outcome(plan_kind, params, cleaned_outcome, status=""):
    params = params if isinstance(params, dict) else {}
    stripped = (cleaned_outcome or "").strip()
    if status == "failed" and stripped:
        return cleaned_outcome
    if plan_kind == "exit_plan_mode":
        plan_body = params.get("plan")
        if isinstance(plan_body, str) and plan_body.strip():
            if stripped == "Plan mode is off." or (status in ("completed", "succeeded") and not stripped):
                return plan_body.strip()
    elif plan_kind == "enter_plan_mode":
        reason = params.get("reason")
        if isinstance(reason, str) and reason.strip() and stripped in ("", "Plan mode is on."):
            return reason.strip()
    return cleaned_outcome


def _read_proto_varint(buf, pos, end):
    val = 0
    shift = 0
    while pos < end and shift < 64:
        b = buf[pos]
        pos += 1
        val |= (b & 0x7F) << shift
        if not (b & 0x80):
            return val, pos
        shift += 7
    return None, end


def _scan_proto_known_id(buf, start, end, target_bytes, depth=0, budget=None):
    if budget is None:
        budget = [4096]
    pos = start
    while pos < end and budget[0] > 0:
        budget[0] -= 1
        tag, next_pos = _read_proto_varint(buf, pos, end)
        if tag is None or tag == 0:
            return ""
        pos = next_pos
        wire = tag & 7
        if wire == 0:
            val, pos = _read_proto_varint(buf, pos, end)
            if val is None:
                return ""
        elif wire == 1:
            if pos + 8 > end:
                return ""
            pos += 8
        elif wire == 5:
            if pos + 4 > end:
                return ""
            pos += 4
        elif wire == 2:
            length, next_pos = _read_proto_varint(buf, pos, end)
            if length is None or length < 0 or next_pos + length > end:
                return ""
            seg_start = next_pos
            seg_end = next_pos + length
            pos = seg_end
            if 0 < length <= 256:
                seg = buf[seg_start:seg_end]
                matched = target_bytes.get(seg)
                if matched:
                    return matched
            if depth < 3 and length >= 2:
                found = _scan_proto_known_id(buf, seg_start, seg_end, target_bytes, depth=depth + 1, budget=budget)
                if found:
                    return found
        else:
            return ""
    return ""


def _extract_proto_known_id(raw_b64, known_ids):
    if not isinstance(raw_b64, str) or not raw_b64 or not known_ids:
        return ""
    target_bytes = {k.encode("utf-8"): k for k in known_ids if isinstance(k, str) and k}
    if not target_bytes:
        return ""
    try:
        raw = base64.b64decode(raw_b64, validate=False)
    except Exception:
        return ""
    if not raw:
        return ""
    return _scan_proto_known_id(raw, 0, len(raw), target_bytes)


class AntigravityNativeSession(AgyChildTailMixin, Session):
    input_evidence_protocol = 1
    correlated_delivery = True
    busy_default_steer = True
    check_peer_background_children = False
    diag_site = "antigravity_native"

    def __init__(self, config, save):
        super().__init__(config, save)
        self.gateway = None
        self._diag_process_started = False
        self._diag_process_exited = False
        self._diag_step_tool_state = {}
        self._trajectory_id = ""
        self._steps = {}
        self._step_usages = {}
        self._context_usage = None
        self._fully_idle = False
        self._open_elsewhere = False
        self._background_tasks = {}
        self._bg_tasks_by_index = {}
        self._bg_log_state = {}
        self._bg_tailed_rows = set()
        self._waiting_steps = {}
        self._answered_waiting_ids = set()
        self._model_aliases = {}
        self._placeholder_to_model_id = {}
        self._current_turn_id = ""
        self._user_step_turns = {}
        self._task_plan_step_index = -1
        self._subagent_cache = {}
        self._allow_native_fallback = False
        self._pending_agent_messages = {}
        self._in_flight_user_messages = {}
        self._submitted_payloads = {}
        self._stop_requested_at = 0.0
        self._pending_stop_drain_armed = False
        self._pending_drain_timer = None
        self._pending_drain_deadline = 0.0
        self._pending_drain_attempts = {}
        self._pending_drain_failed = {}
        self._pending_drain_error = None
        self._uncertain_redelivery_ids = set()
        self._redelivered_pending_ids = set()
        self._pending_drain_active = False
        self._subagent_registered_at = {}
        self._subagent_revived_at = {}
        self._subagent_live_status = {}
        self._step_row_ids = {}
        self._step_subagent_ids = {}
        self._stream_seq = 0
        self._last_stream_running = None
        self._observed_submissions = set()
        self._external_hydrated_ids = set()
        self._hydrating_history = False
        self._defer_evidence_save = False
        self._evidence_dirty = False
        self._metrics_dirty = False
        self._usage_price_cache = {}
        self._subagent_force_poll = threading.Event()
        self._last_subagent_poll = 0.0
        self.tail_stop = threading.Event()
        self.tail_wake = threading.Event()
        self.tail_thread = None

    def _record_rpc_write(self, started, result, error=None, submission=None):
        fields = {
            "phase": "written",
            "result": result,
            "durationMs": max(0, int((time.monotonic() - started) * 1000)),
            "site": self._diag_site_name("rpc"),
        }
        if submission:
            fields["submission"] = submission
        if error is not None:
            fields["errorType"] = diag_error_type(error)
        self.diag_record("rpc.write", **fields)

    def _record_process_exit(self, result="unknown", error=None, exit_code=None):
        if not getattr(self, "_diag_process_started", False) or getattr(self, "_diag_process_exited", False):
            return
        self._diag_process_exited = True
        fields = {"phase": "stop", "result": result, "site": self._diag_site_name("gateway")}
        if error is not None:
            fields["errorType"] = diag_error_type(error)
        if exit_code is not None:
            fields["exitCode"] = exit_code
        self.diag_record("process.exit", **fields)

    def _diag_tool_event_locked(self, idx, tool_name, status, call_id, completed_row=None, submission=None):
        if self._hydrating_history:
            return
        state = self._diag_step_tool_state.get(idx)
        if not isinstance(state, dict):
            state = {"call": call_id or f"step-{idx}", "name": tool_name, "started": False, "finished": False}
            self._diag_step_tool_state[idx] = state
            if len(self._diag_step_tool_state) > 2048:
                self._diag_step_tool_state.pop(next(iter(self._diag_step_tool_state)), None)
        else:
            if call_id:
                state["call"] = call_id
            if tool_name:
                state["name"] = tool_name
        ident = state.get("call") or f"step-{idx}"
        label = state.get("name") or tool_name or ""
        site = self._diag_site_name("cli")
        if not state.get("started") and status in ("running", "pending", "in_progress", "waiting", "completed", "failed", "cancelled", "ok"):
            state["started"] = True
            self.diag_record("tool.started", tool=label, tool_call=ident, phase="tool", result="running",
                             site=site, submission=submission)
        if status in ("completed", "failed", "cancelled", "ok") and not state.get("finished"):
            state["finished"] = True
            result_label = {"completed": "ok", "failed": "failed", "cancelled": "cancelled"}.get(status, "ok")
            fields = {"tool": label, "phase": "tool", "result": result_label, "site": site}
            if submission:
                fields["submission"] = submission
            if ident:
                fields["tool_call"] = ident
            if completed_row:
                started_ms = completed_row.get("timestampMs")
                ended_ms = completed_row.get("completedAtMs")
                if isinstance(started_ms, int) and isinstance(ended_ms, int) and ended_ms >= started_ms:
                    fields["durationMs"] = ended_ms - started_ms
            self.diag_record("tool.result", **fields)

    def release_mode(self):
        return True

    def _cancel_pending_drain_locked(self):
        timer = self._pending_drain_timer
        self._pending_drain_timer = None
        self._pending_drain_deadline = 0.0
        if timer is not None:
            try:
                timer.cancel()
            except Exception:
                pass

    def _stop_subagent_poller(self):
        with self.lock:
            self._cancel_pending_drain_locked()
        self.tail_stop.set()
        self.tail_wake.set()

    def _has_non_daemon_bg_locked(self):
        return any(not bool(t.get("isDaemon")) for t in self._background_tasks.values())

    def _active_bg_row_ids_locked(self):
        return {
            f"step-{snap['stepIndex']}"
            for snap in self._background_tasks.values()
            if not bool(snap.get("isDaemon")) and isinstance(snap.get("stepIndex"), int)
        }

    def _has_tailable_bg_locked(self):
        return any(
            not bool(t.get("isDaemon"))
            and isinstance(t.get("stepIndex"), int)
            and bool(_strip_file_uri(t.get("logUri") or ""))
            for t in self._background_tasks.values()
        )

    def _settle_incomplete_except_locked(self, status, protected_ids):
        for key, row in list(self.rows.items()):
            if key in protected_ids:
                continue
            if row.get("status") in ("running", "in_progress", "pending"):
                self.row({**row, "status": status})

    def _has_user_pending_agent_messages_locked(self):
        return any(
            self._is_user_pending_agent_message(pm)
            for pm in self._pending_agent_messages.values()
        )

    def _find_local_steered_pending_locked(self):
        known_ids = tuple(self._submitted_payloads.keys())
        if not known_ids:
            return None
        for idx_m in sorted(self._pending_agent_messages):
            pm = self._pending_agent_messages[idx_m]
            if not self._is_user_pending_agent_message(pm):
                continue
            pm_id = str(pm.get("id") or "").strip()
            if not pm_id or pm_id in self._redelivered_pending_ids:
                continue
            client_id = self._extract_pending_client_id(pm, known_ids=known_ids)
            if not client_id:
                continue
            saved = self._submitted_payloads.get(client_id)
            if not isinstance(saved, dict) or not saved.get("steer"):
                continue
            if client_id in self._observed_submissions or client_id in self.rows:
                self._redelivered_pending_ids.add(pm_id)
                continue
            return idx_m, pm_id, client_id, dict(saved)
        return None

    def _has_local_steered_pending_locked(self):
        return self._find_local_steered_pending_locked() is not None

    def can_dispatch_queued(self):
        return (
            not self._pending_drain_active
            and not self._uncertain_redelivery_ids
            and not self._has_user_pending_agent_messages_locked()
        )

    def can_steer(self, payload):
        if not super().can_steer(payload):
            return False
        if not self.data.get("running"):
            return False
        if self.data.get("requests"):
            return False
        if self._pending_drain_active or self._uncertain_redelivery_ids or self._pending_drain_failed:
            return False
        txt = (payload.get("text") or "").strip()
        if txt.startswith("/"):
            return False
        return True

    def validate_prompt(self, p):
        super().validate_prompt(p)
        raw = (p.get("text") or "").strip()
        command = raw.split(maxsplit=1)[0].lower() if raw else ""
        if command in ("/clear", "/reset", "/new"):
            raise Rejected(tr("请使用新建会话；此命令会清空当前原生会话历史", "Start a new session instead; this command clears the current native session history"))

    def exited(self, error):
        self._stop_subagent_poller()
        self._record_process_exit(result="failed", error=error)
        super().exited(error)

    def finish_observer_close(self):
        self._stop_subagent_poller()
        super().finish_observer_close()
        self._record_process_exit()

    def destroy_resources(self):
        super().destroy_resources()
        self._record_process_exit()

    def has_background_work_locked(self):
        if not self.data.get("connected"):
            return False
        if self._has_non_daemon_bg_locked() or self._has_active_subagent_locked():
            return True
        if self._last_stream_running is not None and not self._fully_idle:
            return True
        return False

    def fast_release_blocker(self):
        with self.lock:
            blocker = super().fast_release_blocker()
            if blocker:
                return blocker
            if not self._fully_idle:
                return tr("原生会话尚未完全空闲", "Native session is not fully idle")
            if any(not bool(t.get("isDaemon")) for t in self._background_tasks.values()):
                return tr("后台任务尚未确认结束", "Background task has not been confirmed finished")
            if self._has_active_subagent_locked():
                return tr("子代理仍在运行", "Subagent is still running")
            return None

    def _active_subagent_ids_locked(self):
        return {
            cid for cid, agent in self.subagents.items()
            if agent.get("status") in ("running", "in_progress", "pending")
        }

    def _has_active_subagent_locked(self):
        return bool(self._active_subagent_ids_locked())

    def _has_live_swarm_worker_locked(self):
        _, worker_set, _, _, _ = self._swarm_state()
        for cid, agent in self.subagents.items():
            if agent.get("nativeStatus") == "swarm:killed" or agent.get("status") in ("closed", "cancelled"):
                continue
            if cid in worker_set or str(agent.get("nativeStatus") or "").startswith("swarm:") or self._is_swarm_subagent(cid, agent):
                return True
        return False

    def _needs_subagent_slow_poll_locked(self):
        if not self.subagents:
            return False
        if self._has_live_swarm_worker_locked():
            return True
        return not self._fully_idle and any(
            agent.get("nativeStatus") != "swarm:killed" and agent.get("status") not in ("closed", "cancelled")
            for agent in self.subagents.values()
        )

    def _ensure_subagent_poller(self, force=False, wake=False):
        with self.lock:
            if self.close_pending or self.released or self.tail_stop.is_set():
                return
            if force:
                self._subagent_force_poll.set()
            if self.tail_thread is not None and self.tail_thread.is_alive():
                if force or wake:
                    self.tail_wake.set()
                return
            self.tail_thread = threading.Thread(
                target=self._poll_subagents_loop,
                daemon=True,
                name="LumaAgyNativeSubagents",
            )
            self.tail_thread.start()

    def _apply_subagent_summary_locked(self, cid, summary, worker_set=None, now=None):
        agent = self.subagents.get(cid)
        if agent is None or agent.get("nativeStatus") == "swarm:killed":
            return None
        if now is None:
            now = time.monotonic()
        is_swarm = (
            (worker_set is not None and cid in worker_set)
            or str(agent.get("nativeStatus") or "").startswith("swarm:")
            or self._is_swarm_subagent(cid, agent)
        )
        if not isinstance(summary, dict):
            if agent.get("status") in ("running", "in_progress", "pending"):
                reg_at = self._subagent_registered_at.get(cid, 0.0)
                rev_entry = self._subagent_revived_at.get(cid)
                rev_active = rev_entry is not None and (now - rev_entry[0]) < 5.0
                if (reg_at > 0.0 and (now - reg_at) < 5.0) or rev_active:
                    return "running"
                self._subagent_revived_at.pop(cid, None)
                self.subagent(
                    cid,
                    status="succeeded",
                    nativeStatus="swarm:waiting" if is_swarm else "CASCADE_RUN_STATUS_IDLE",
                )
                return "succeeded"
            return agent.get("status")
        raw_status = str(summary.get("status") or "")
        step_count = int(summary.get("stepCount") or 0)
        killed = bool(summary.get("killed"))
        term_reason = str(summary.get("latestExecutorTerminationReason") or "")
        waiting = bool(summary.get("waitingSteps"))
        not_fully_idle = bool(summary.get("notFullyIdle"))
        has_running_sub = bool(summary.get("hasRunningSubagents"))
        bg_count = int(summary.get("backgroundTaskCount") or 0)
        active_summary = (
            raw_status in _RUNNING_RUN_STATUSES
            or waiting
            or not_fully_idle
            or has_running_sub
            or bg_count > 0
        )
        self._subagent_live_status[cid] = (raw_status, term_reason, killed, active_summary)
        rev_entry = self._subagent_revived_at.get(cid)
        if rev_entry is not None and (
            active_summary
            or killed
            or term_reason in _SUBAGENT_CANCELED_REASONS
            or term_reason in _SUBAGENT_FAILED_REASONS
            or step_count > rev_entry[1]
            or (now - rev_entry[0]) >= 5.0
        ):
            self._subagent_revived_at.pop(cid, None)
            rev_entry = None
        if is_swarm:
            if killed or term_reason in _SUBAGENT_CANCELED_REASONS:
                child_status = "closed"
                native_st = "swarm:killed"
            elif active_summary:
                child_status = "running"
                native_st = "swarm:working"
            elif term_reason in _SUBAGENT_FAILED_REASONS:
                child_status = "failed"
                native_st = term_reason
            elif raw_status == "CASCADE_RUN_STATUS_IDLE":
                reg_at = self._subagent_registered_at.get(cid, 0.0)
                if (step_count == 0 and not term_reason and reg_at > 0.0 and (now - reg_at) < 5.0) or rev_entry is not None:
                    child_status = "running"
                    native_st = "swarm:working"
                else:
                    child_status = "succeeded"
                    native_st = "swarm:waiting"
            else:
                existing_st = agent.get("status")
                child_status = existing_st if existing_st not in (None, "", "unknown") else "running"
                native_st = str(agent.get("nativeStatus") or "swarm:working")
        else:
            if killed or term_reason in _SUBAGENT_CANCELED_REASONS:
                child_status = "cancelled"
            elif active_summary:
                child_status = "running"
            elif term_reason in _SUBAGENT_FAILED_REASONS:
                child_status = "failed"
            elif raw_status == "CASCADE_RUN_STATUS_IDLE":
                reg_at = self._subagent_registered_at.get(cid, 0.0)
                if (step_count == 0 and not term_reason and reg_at > 0.0 and (now - reg_at) < 5.0) or rev_entry is not None:
                    child_status = "running"
                else:
                    child_status = "succeeded"
            else:
                existing_st = agent.get("status")
                child_status = existing_st if existing_st not in (None, "", "unknown") else "running"
            native_st = (
                term_reason
                if child_status in ("failed", "cancelled") and term_reason
                else (raw_status or ("killed" if killed else "CASCADE_RUN_STATUS_IDLE"))
            )
        prev_count = int(agent.get("messageCount") or 0)
        updates = {
            "status": child_status,
            "nativeStatus": native_st,
        }
        if step_count > prev_count:
            updates["messageCount"] = step_count
        self.subagent(cid, **updates)
        return child_status

    def _poll_subagents_once(self, force=False, min_interval=0.35):
        if self.gateway is None or self.gateway.api is None:
            return False
        _, worker_set, _, _, _ = self._swarm_state()
        with self.lock:
            if self.close_pending or self.released:
                return False
            tracked = [
                cid for cid, agent in self.subagents.items()
                if agent.get("nativeStatus") != "swarm:killed"
            ]
        if not tracked:
            return False
        summaries = self.gateway.get_trajectory_summaries(min_interval=min_interval, force=force, timeout=5.0)
        if not isinstance(summaries, dict):
            return True
        now = time.monotonic()
        self._last_subagent_poll = now
        any_active = False
        with self.lock:
            if self.close_pending or self.released:
                return False
            for cid in tracked:
                child_status = self._apply_subagent_summary_locked(cid, summaries.get(cid), worker_set=worker_set, now=now)
                if child_status in ("running", "in_progress", "pending"):
                    any_active = True
        return any_active

    def _apply_bg_log_targets(self, targets):
        for tid, rid, log_path in targets:
            with self.lock:
                if self.close_pending or self.released or tid not in self._background_tasks:
                    continue
                prev_stat = self._bg_log_state.get(tid)
            tailed, next_stat = read_agy_bg_log_tail(log_path, prev_stat=prev_stat)
            if tailed is None:
                continue
            with self.lock:
                if self.close_pending or self.released or tid not in self._background_tasks:
                    continue
                self._bg_log_state[tid] = next_stat
                cur = self.rows.get(rid)
                if cur and cur.get("status") in ("running", "pending", "in_progress") and tailed:
                    self._bg_tailed_rows.add(rid)
                    if cur.get("outcome") != tailed or cur.get("detail") != tailed:
                        self.row({**cur, "outcome": tailed, "detail": tailed})

    def _tail_background_logs_once(self):
        with self.lock:
            if self.close_pending or self.released:
                return False
            targets = []
            for tid, snap in self._background_tasks.items():
                if bool(snap.get("isDaemon")):
                    continue
                step_idx = snap.get("stepIndex")
                log_uri = _strip_file_uri(snap.get("logUri") or "")
                if isinstance(step_idx, int) and log_uri:
                    targets.append((tid, f"step-{step_idx}", log_uri))
        if not targets:
            return False
        self._apply_bg_log_targets(targets)
        return True

    def _poll_subagents_loop(self):
        while not self.tail_stop.is_set():
            with self.lock:
                if self.close_pending or self.released:
                    return
                peer_closed = self.peer is not None and self.peer.closed
                fast_mode = self._has_active_subagent_locked() or self._has_tailable_bg_locked()
            if peer_closed:
                return
            force = self._subagent_force_poll.is_set()
            self._subagent_force_poll.clear()
            elapsed = time.monotonic() - self._last_subagent_poll
            min_gap = 0.05 if force else (0.35 if fast_mode else 1.5)
            if elapsed < min_gap:
                self.tail_wake.wait(timeout=min_gap - elapsed)
                self.tail_wake.clear()
                continue
            subs_active = self._poll_subagents_once(force=force, min_interval=0.35 if fast_mode else 1.2)
            bg_active = self._tail_background_logs_once()
            with self.lock:
                slow_poll = not (subs_active or bg_active) and self._needs_subagent_slow_poll_locked()
            wait_timeout = 0.35 if (subs_active or bg_active) else (1.5 if slow_poll else None)
            self.tail_wake.wait(timeout=wait_timeout)
            self.tail_wake.clear()

    def register_swarm_child(self, child_id, ident, turn, worker, params=None, siblings=None, step_index=None):
        if not child_id:
            return
        worker = worker if isinstance(worker, dict) else {}
        start_poll = False
        with self.lock:
            if isinstance(step_index, int):
                self._step_subagent_ids.setdefault(step_index, set()).add(child_id)
            old = self.subagents.get(child_id, {})
            wname = str(worker.get("name") or old.get("name") or child_id)
            group = str(worker.get("group") or "")
            wrole = f"swarm · {group}" if group else (old.get("role") or "swarm")
            task = str(worker.get("task") or (params or {}).get("brief") or old.get("task") or "")
            model_str = str(worker.get("model") or (params or {}).get("model") or old.get("model") or "inherit")
            fields = {
                "name": wname,
                "role": wrole,
                "task": task,
                "itemId": ident or old.get("itemId", ""),
                "turnId": turn or old.get("turnId", ""),
                "model": model_str,
                "nativeStatus": old.get("nativeStatus") or "swarm:working",
            }
            if old.get("status", "unknown") == "unknown":
                fields["status"] = "running"
            self._subagent_registered_at.setdefault(child_id, time.monotonic() if self.data.get("historyReady") else 0.0)
            self.subagent(child_id, **fields)
            start_poll = not self._hydrating_history and (
                self.subagents.get(child_id, {}).get("status") in ("running", "in_progress", "pending")
                or self._needs_subagent_slow_poll_locked()
            )
        if start_poll:
            self._ensure_subagent_poller(force=True)

    def _resolve_step_media(self, step):
        resolved = []
        seen = set()

        def append_item(entry):
            src = entry.get("source") if isinstance(entry, dict) else ""
            if src and src not in seen:
                seen.add(src)
                resolved.append(entry)

        containers = []
        for container_key in ("userInput", "plannerResponse", "mcpTool", "viewFile"):
            sub = step.get(container_key)
            if isinstance(sub, dict):
                containers.append(sub)
        gen = step.get("generic")
        if isinstance(gen, dict) and isinstance(gen.get("result"), dict):
            containers.append(gen["result"])
        for sub in containers:
            for m in sub.get("media") or ():
                if not isinstance(m, dict):
                    continue
                raw_uri = _strip_file_uri(m.get("uri") or "")
                raw_mime = str(m.get("mimeType") or m.get("mime_type") or "").split(";", 1)[0].strip().lower()
                if not raw_mime and raw_uri:
                    raw_mime = (mimetypes.guess_type(raw_uri)[0] or "").split(";", 1)[0].strip().lower()
                norm_mime = "image/jpeg" if raw_mime == "image/jpg" else raw_mime
                inline = m.get("inlineData")
                if raw_uri:
                    p = pathlib.Path(raw_uri)
                    try:
                        is_img_file = norm_mime in ("image/png", "image/jpeg", "image/webp", "image/gif") and p.is_file()
                    except (OSError, ValueError):
                        is_img_file = False
                    if is_img_file:
                        if self.config.get("ownerDirectory"):
                            cached = self.cache_media_file(p, norm_mime)
                            if cached is not None:
                                if not cached.get("name"):
                                    cached = {**cached, "name": p.name}
                                append_item(cached)
                                continue
                        else:
                            try:
                                size = p.stat().st_size
                                if 0 < size <= 20 * 1024 * 1024:
                                    b64 = base64.b64encode(p.read_bytes()).decode("ascii")
                                    for res in self.media([{"type": "image", "data": b64, "mimeType": norm_mime, "name": p.name}]):
                                        append_item(res)
                                    continue
                            except OSError:
                                pass
                    append_item({"source": raw_uri, "name": p.name, "mimeType": norm_mime or "application/octet-stream"})
                elif isinstance(inline, str) and inline:
                    kind = "image" if norm_mime.startswith("image/") else "document"
                    for res in self.media([{"type": kind, "data": inline, "mimeType": norm_mime or "application/octet-stream"}]):
                        append_item(res)
            for img in sub.get("images") or ():
                if not isinstance(img, dict):
                    continue
                raw_mime = str(img.get("mimeType") or img.get("mime_type") or "image/png").split(";", 1)[0].strip().lower()
                norm_mime = "image/jpeg" if raw_mime == "image/jpg" else raw_mime
                b64 = img.get("base64Data")
                if isinstance(b64, str) and b64:
                    for res in self.media([{"type": "image", "data": b64, "mimeType": norm_mime}]):
                        append_item(res)
        return resolved

    def _is_user_pending_agent_message(self, pm):
        if not isinstance(pm, dict):
            return False
        if pm.get("hideFromUser"):
            return False
        sender = str(pm.get("sender") or "").strip()
        if sender and sender.lower() != "user":
            return False
        src_meta = pm.get("sourceMetadata")
        if isinstance(src_meta, dict) and src_meta:
            if any(src_meta.get(k) for k in ("tool", "subagent", "task", "swarm", "backgroundTask", "system")):
                return False
            src_cid = str(src_meta.get("conversationId") or "").strip()
            native_id = str(self.config.get("nativeId") or "").strip()
            if src_cid and native_id and src_cid != native_id:
                return False
        raw_txt = str(pm.get("text") or pm.get("content") or "").lstrip()
        if raw_txt.startswith(("[Message]", "<SYSTEM_MESSAGE>", 'Task id "', "[swarm]", 'Cron schedule "')):
            return False
        return True

    @staticmethod
    def _extract_pending_client_id(pm, known_ids=None):
        if not isinstance(pm, dict):
            return ""
        direct = str(pm.get("clientMessageId") or "").strip()
        if direct:
            return direct
        for container_key in ("stepPayload", "payload"):
            sub = pm.get(container_key)
            if isinstance(sub, dict):
                cid = str(sub.get("clientMessageId") or "").strip()
                if cid:
                    return cid
                ui = sub.get("userInput")
                if isinstance(ui, dict):
                    cid = str(ui.get("clientMessageId") or "").strip()
                    if cid:
                        return cid
            elif isinstance(sub, str) and sub and known_ids:
                matched = _extract_proto_known_id(sub, known_ids)
                if matched:
                    return matched
        return ""

    @staticmethod
    def _extract_pending_agent_message_text(pm):
        txt = str(pm.get("text") or pm.get("content") or "").strip()
        if txt:
            return txt
        rd = pm.get("renderDetails")
        if isinstance(rd, dict):
            title = str(rd.get("messageTitle") or "").strip()
            if title:
                return title
        return ""

    def _rebuild_queue_locked(self):
        queue_entries = []
        seen_ids = set()
        in_flight_texts = set()
        known_ids = tuple(set(self._submitted_payloads.keys()) | set(self._in_flight_user_messages.keys()))
        for sub_id, entry in self._in_flight_user_messages.items():
            seen_ids.add(sub_id)
            for key in ("text", "wireText"):
                norm_txt = (entry.get(key) or "").strip()
                if norm_txt:
                    in_flight_texts.add(norm_txt)
            is_steer = bool(entry.get("steer"))
            queue_entries.append({
                "id": sub_id,
                "text": entry.get("text") or "",
                "status": tr("插话 · 等待接收", "Steer · Waiting") if is_steer else tr("待发", "Queued"),
                "clientUserMessageId": sub_id,
                "canRemove": False,
                "canSteer": False,
                "canEdit": False,
                "hostOwned": False,
            })
        for idx_m in sorted(self._pending_agent_messages):
            pm = self._pending_agent_messages[idx_m]
            if not self._is_user_pending_agent_message(pm):
                continue
            client_id = self._extract_pending_client_id(pm, known_ids=known_ids)
            cid = client_id or str(pm.get("id") or f"pending-{idx_m}")
            txt = self._extract_pending_agent_message_text(pm)
            if not txt:
                continue
            if cid in seen_ids or (client_id and client_id in seen_ids) or (not client_id and txt in in_flight_texts):
                continue
            seen_ids.add(cid)
            is_steer = pm.get("deliveryStrategy") == "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION"
            queue_entries.append({
                "id": cid,
                "text": txt,
                "status": tr("插话 · 等待接收", "Steer · Waiting") if is_steer else tr("待发", "Queued"),
                "clientUserMessageId": client_id or None,
                "canRemove": False,
                "canSteer": False,
                "canEdit": False,
                "hostOwned": False,
            })
        self.update(queue=queue_entries, nativeQueuePending=bool(queue_entries))

    def _schedule_pending_drain_locked(self, delay_sec, shorten=False):
        if self.close_pending or self.released or self._pending_drain_active:
            return
        now = time.monotonic()
        target_deadline = now + max(0.01, float(delay_sec))
        if self._pending_drain_timer is not None:
            if not shorten or target_deadline >= self._pending_drain_deadline:
                return
            try:
                self._pending_drain_timer.cancel()
            except Exception:
                pass
        timer = threading.Timer(max(0.01, float(delay_sec)), self._drain_stranded_pending_message)
        timer.daemon = True
        self._pending_drain_timer = timer
        self._pending_drain_deadline = target_deadline
        timer.start()

    def _drain_stranded_pending_message(self):
        with self.lock:
            self._pending_drain_timer = None
            self._pending_drain_deadline = 0.0
            if (
                self.close_pending
                or self.released
                or not (self._pending_stop_drain_armed or self._fully_idle)
                or not self.data.get("connected")
                or self.data.get("running")
                or self.pending_requests
                or self._pending_drain_active
                or self.gateway is None
                or self.gateway.api is None
            ):
                return
            cascade_id = self.config.get("nativeId")
            if not cascade_id:
                return
            target = self._find_local_steered_pending_locked()
            if target is None:
                self._pending_stop_drain_armed = False
                return
            idx_m, pm_id, client_id, saved = target
            if self._pending_drain_attempts.get(pm_id, 0) >= 2:
                return
            self._pending_drain_active = True
            self._pending_drain_attempts[pm_id] = self._pending_drain_attempts.get(pm_id, 0) + 1
            pre_stream_seq = self._stream_seq

        emit_watch = False
        try:
            try:
                self.gateway.api.unary(
                    "DeleteAgentMessage",
                    {"recipient": cascade_id, "messageId": pm_id},
                    timeout=10,
                )
            except AgyNativeError as exc:
                msg_low = str(exc).lower()
                if "already been delivered" in msg_low or exc.status in (400, 404):
                    with self.lock:
                        self._redelivered_pending_ids.add(pm_id)
                        self._pending_drain_failed.pop(pm_id, None)
                else:
                    self.diagnostic("pending-drain-delete", exc)
                    with self.lock:
                        if self._pending_drain_attempts.get(pm_id, 0) < 2 and not self.data.get("running") and (self._pending_stop_drain_armed or self._fully_idle):
                            self._pending_drain_active = False
                            self._schedule_pending_drain_locked(0.5)
                            return
                        self._pending_drain_failed[pm_id] = str(exc)
                        self._pending_drain_error = tr(
                            "停止后无法重发待发消息，请刷新重试：",
                            "Failed to resend pending message after stop; refresh to retry: ",
                        ) + str(exc)
                    self.update(error=self._pending_drain_error)
                return
            except Exception as exc:
                self.diagnostic("pending-drain-delete", exc)
                with self.lock:
                    if self._pending_drain_attempts.get(pm_id, 0) < 2 and not self.data.get("running") and (self._pending_stop_drain_armed or self._fully_idle):
                        self._pending_drain_active = False
                        self._schedule_pending_drain_locked(0.5)
                        return
                    self._pending_drain_failed[pm_id] = str(exc)
                    self._pending_drain_error = tr(
                        "停止后无法重发待发消息，请刷新重试：",
                        "Failed to resend pending message after stop; refresh to retry: ",
                    ) + str(exc)
                self.update(error=self._pending_drain_error)
                return

            cascade_cfg, agent_spec = self._build_cascade_config()
            items = list(saved.get("items") or [])
            media = list(saved.get("media") or [])
            req_body = {
                "cascadeId": cascade_id,
                "items": items,
                "cascadeConfig": cascade_cfg,
                "customAgentSpec": agent_spec,
                "clientMessageId": client_id,
            }
            if media:
                req_body["media"] = media

            with self.lock:
                self._redelivered_pending_ids.add(pm_id)
                self._pending_drain_failed.pop(pm_id, None)
                if len(self._redelivered_pending_ids) > 128:
                    self._redelivered_pending_ids = set(list(self._redelivered_pending_ids)[-64:])
                if client_id in self._in_flight_user_messages:
                    self._in_flight_user_messages[client_id]["steer"] = False
                    self._in_flight_user_messages[client_id]["sentAt"] = time.monotonic()
                if self._pending_agent_messages.get(idx_m, {}).get("id") == pm_id:
                    self._pending_agent_messages.pop(idx_m, None)
                    self._rebuild_queue_locked()

            drain_rpc_started = time.monotonic()
            try:
                self.gateway.api.unary("SendUserCascadeMessage", req_body, timeout=30)
            except Exception as exc:
                self._record_rpc_write(drain_rpc_started, "failed", exc, submission=client_id)
                self.diagnostic("pending-drain-resend", exc)
                with self.lock:
                    self._pending_stop_drain_armed = False
                    if client_id in self._observed_submissions or self.config.get("consumedSubmissions", {}).get(client_id):
                        return
                    self._in_flight_user_messages.pop(client_id, None)
                    self._rebuild_queue_locked()
                    if isinstance(exc, AgyNativeError) and exc.status in (400, 404, 422):
                        self._submitted_payloads.pop(client_id, None)
                        delivery = self.config.get("deliveries", {}).get(client_id)
                        if isinstance(delivery, dict):
                            delivery["error"] = str(exc)
                        self.update(error=str(exc))
                        self.receipt(client_id, "rejected")
                    else:
                        self._uncertain_redelivery_ids.add(client_id)
                        self._pending_drain_error = tr(
                            "停止后补发结果待确认，请刷新核对：",
                            "Resend result after stop is uncertain; refresh to verify: ",
                        ) + str(exc)
                        self.update(error=self._pending_drain_error)
                return

            self._record_rpc_write(drain_rpc_started, "ok", submission=client_id)
            with self.lock:
                self._pending_stop_drain_armed = False
                if self._pending_drain_error and self.data.get("error") == self._pending_drain_error:
                    self._pending_drain_error = None
                    self.data["error"] = None
                already_observed = bool(client_id in self._observed_submissions or client_id in self.rows)
                already_settled = (
                    already_observed
                    and self._stream_seq > pre_stream_seq
                    and self._last_stream_running is False
                    and self._fully_idle
                )
                if not already_settled and not self.data.get("running"):
                    self.data["running"] = True
                    self.touch()
                    self.seq += 1
                    self.delivery_wake.set()
                    emit_watch = True
        finally:
            with self.lock:
                self._pending_drain_active = False
                if not self.data.get("running"):
                    self.delivery_wake.set()
        if emit_watch:
            self._emit_watch()

    def _saved_permission(self):
        perm = self.config.get("selectedPermission")
        if perm in ("default", "accept-edits", FULL_ACCESS):
            return perm
        if self.config.get("skipPermissions"):
            return FULL_ACCESS
        return "default"

    def _saved_plan_mode(self):
        return bool(self.config.get("selectedPlanMode", False))

    def _apply_initial_permission(self):
        if self.config.get("nativeId"):
            return
        if any(k in self.config for k in ("selectedPermission", "skipPermissions")):
            return
        initial = self.config.get("permission")
        if not isinstance(initial, str):
            return
        initial = initial.strip()
        if initial in ("default", "accept-edits", FULL_ACCESS):
            self.config["selectedPermission"] = initial
            self.config["skipPermissions"] = initial == FULL_ACCESS
            self.save()

    def _load_catalog(self):
        mc = self.gateway.api.unary("GetCascadeModelConfigData", {}, timeout=15)
        if mc.get("errorMessage") and not mc.get("clientModelConfigs"):
            raise AgyNativeIncompatible(str(mc["errorMessage"]))
        models, alias_map, ph_map, def_model, def_effort = _extract_model_catalog(mc)
        if not models:
            raise AgyNativeIncompatible(tr("原生服务未返回可用模型目录", "Native server returned an empty model catalog"))
        self._model_aliases = alias_map
        self._placeholder_to_model_id = ph_map
        self._metrics_dirty = True

        wanted_model = self.config.get("selectedModel") or self.config.get("model") or def_model
        model_ids = {m["id"]: m for m in models}
        if wanted_model not in model_ids:
            if "-" in wanted_model:
                base, maybe_eff = wanted_model.rsplit("-", 1)
                if base in model_ids and maybe_eff in model_ids[base]["efforts"]:
                    wanted_model = base
                    if not self.config.get("selectedEffort"):
                        self.config["selectedEffort"] = maybe_eff
            if wanted_model not in model_ids:
                wanted_model = def_model

        wanted_effort = self.config.get("selectedEffort") or (def_effort if wanted_model == def_model else "")
        effs = model_ids.get(wanted_model, {}).get("efforts", [])
        if effs:
            if wanted_effort not in effs:
                wanted_effort = "high" if "high" in effs else effs[0]
        else:
            wanted_effort = ""

        skills = []
        try:
            sk_resp = self.gateway.api.unary("GetAllSkills", {}, timeout=8)
            for sk in sk_resp.get("skills") or ():
                if isinstance(sk, dict) and sk.get("name"):
                    skills.append({
                        "id": str(sk["name"]),
                        "name": str(sk["name"]),
                        "path": str(sk.get("path") or ""),
                    })
        except Exception:
            pass

        perm = self._saved_permission()
        plan_mode = self._saved_plan_mode()
        self.update(
            models=models,
            model=wanted_model,
            effort=wanted_effort,
            skills=skills,
            permissions=_permission_options(),
            permission=perm,
            planModeSupported=True,
            planMode=plan_mode,
            skipPermissionsActive=(perm == FULL_ACCESS),
            catalogState="ready",
        )

    def _verify_auth(self):
        try:
            ht = self.gateway.api.unary("HasAuthToken", {}, timeout=10)
            if ht.get("hasToken"):
                return
            auth = self.gateway.api.unary("GetAuthStatus", {}, timeout=10)
            if (auth.get("authResult") or {}).get("hasValidAuth"):
                return
        except AgyNativeError as exc:
            raise AgyNativeIncompatible(str(exc)) from exc
        raise AgyNativeIncompatible(tr("agy 尚未登录；请在终端运行 agy login 或使用兼容模式登录。", "agy is not signed in; run `agy login` in terminal or sign in via compatibility mode."))

    def connect(self):
        explicit_proto = self.config.get("nativeProtocol")
        if explicit_proto and explicit_proto != AGY_NATIVE_PROTOCOL:
            raise Rejected(tr("原生协议身份不匹配", "Native protocol identity mismatch"))
        if self.config.get("creationUnknown") and not self.config.get("nativeId"):
            raise Rejected(tr("上次原生创建结果未知；请从 CLI 会话列表取得原 ID 后接入，不能自动再建", "Previous native session creation result is unknown; attach using the original ID instead of recreating"))
        self._diag_process_started = False
        self._diag_process_exited = False

        self.gateway = gateway_for(self)
        try:
            self._verify_auth()
            self._apply_initial_permission()
            self._load_catalog()

            cwd = _normalize_cwd(self.config.get("cwd"))
            native_id = self.config.get("nativeId")
            expected_steps = 0
            if native_id:
                try:
                    meta_resp = self.gateway.api.unary("GetConversationMetadata", {"conversationId": native_id}, timeout=15)
                except AgyNativeError as exc:
                    raise Rejected(tr(f"无法读取原 Antigravity 会话：{exc}", f"Failed to load existing Antigravity session: {exc}")) from exc
                self._trajectory_id = str(meta_resp.get("trajectoryId") or "")
                expected_steps = int(meta_resp.get("numSteps") or 0)
                workspaces = (meta_resp.get("metadata") or {}).get("workspaces") or []
                ws_paths = [_normalize_cwd(_strip_file_uri(w.get("workspaceFolderAbsoluteUri") or "")) for w in workspaces if isinstance(w, dict) and w.get("workspaceFolderAbsoluteUri")]
                if ws_paths and cwd not in ws_paths:
                    raise Rejected(tr("原生会话工作区目录与记录不一致，已拒绝接入", "Native session workspace directory does not match record; attach refused"))
                try:
                    conv_info = self.gateway.api.unary("GetConversation", {"conversationId": native_id}, service=CONV_SERVICE, timeout=10)
                    title = ((conv_info.get("annotations") or {}).get("title") or (conv_info.get("state") or {}).get("summary") or "").strip()
                    if title:
                        self.update(title=title)
                except Exception:
                    pass
                loaded_steps = []
                offset = 0
                pages = 0
                try:
                    while pages < 64:
                        req_steps = {"cascadeId": native_id}
                        if offset > 0:
                            req_steps["stepOffset"] = offset
                        steps_resp = self.gateway.api.unary("GetCascadeTrajectorySteps", req_steps, timeout=20)
                        batch = steps_resp.get("steps") or []
                        if not isinstance(batch, list) or not batch:
                            break
                        loaded_steps.extend(batch)
                        offset = len(loaded_steps)
                        pages += 1
                        if expected_steps <= 0 or offset >= expected_steps:
                            break
                    with self.lock:
                        self._hydrating_history = True
                        try:
                            for idx, step in enumerate(loaded_steps):
                                if isinstance(step, dict):
                                    self._steps[idx] = step
                                    self._project_step_locked(idx, step)
                        finally:
                            self._hydrating_history = False
                    if self.subagents:
                        self._poll_subagents_once(force=True)
                except Exception:
                    if expected_steps > 200:
                        raise
            else:
                self.config["nativeProtocol"] = AGY_NATIVE_PROTOCOL
                self.config.pop("protocolNegotiating", None)
                self.config["creationUnknown"] = True
                self.save()
                try:
                    created = self.gateway.api.unary(
                        "StartCascade",
                        {
                            "source": "CORTEX_TRAJECTORY_SOURCE_CLI",
                            "workspaceUris": [f"file://{cwd}"],
                        },
                        timeout=20,
                    )
                except AgyNativeError as exc:
                    if exc.status in (400, 422):
                        self.config["creationUnknown"] = False
                        self.save()
                        raise Rejected(str(exc)) from exc
                    raise
                cascade_id = str(created.get("cascadeId") or "").strip()
                if not cascade_id:
                    raise RuntimeError(tr("原生服务未返回会话 ID", "Native server did not return a cascade ID"))
                self._bind_native_id(cascade_id)

            self.config["nativeProtocol"] = AGY_NATIVE_PROTOCOL
            self.config.pop("protocolNegotiating", None)
            self.save()
            self.peer = AgyNativePeer(self.gateway, self, self._on_state_update, self.exited)
            self.peer.start_read()
            ready_ok = self.peer.ready.wait(timeout=6.0)
            if not ready_ok or self.peer.closed or not self.peer.has_initial_state:
                raise (
                    self.peer.first_error
                    or ConnectionError(tr("Antigravity 原生状态流建立失败", "Failed to establish Antigravity native state stream"))
                )
            self._diag_process_started = True
            self.diag_record("process.start", phase="start", result="ok", site=self._diag_site_name("gateway"))
            if expected_steps > 200:
                with self.lock:
                    loaded_count = len(self._steps)
                if loaded_count < expected_steps:
                    raise ConnectionError(tr("Antigravity 原生历史恢复不完整，请重连", "Antigravity native history recovery incomplete; reconnect"))
            if self._metrics_dirty:
                self._refresh_metrics()
            self.update(
                connected=True,
                connecting=False,
                historyReady=True,
                canOpenTui=True,
                nativeProtocol=AGY_NATIVE_PROTOCOL,
                capabilities={
                    "queue": False,
                    "steer": True,
                    "stop": True,
                    "images": True,
                    "skills": True,
                    "maxSkills": 20,
                    "rename": True,
                    "compact": False,
                    "diff": False,
                },
            )
            if self._has_active_subagent_locked() or self._has_tailable_bg_locked() or self._needs_subagent_slow_poll_locked():
                self._ensure_subagent_poller(force=True)
        except Exception:
            if self.peer is not None:
                try:
                    self.peer.close()
                except Exception:
                    pass
                self.peer = None
            elif self.gateway is not None:
                self.gateway.detach(self.config["id"])
            raise

    def _recompute_current_turn_id_locked(self):
        self._user_step_turns.clear()
        latest_turn = ""
        for idx in sorted(self._steps.keys()):
            st = self._steps[idx]
            if isinstance(st, dict) and st.get("type") == "CORTEX_STEP_TYPE_USER_INPUT":
                ui = st.get("userInput") if isinstance(st.get("userInput"), dict) else {}
                client_id = str(ui.get("clientMessageId") or "").strip()
                tid = client_id or f"step-{idx}-user"
                self._user_step_turns[idx] = tid
                latest_turn = tid
        self._current_turn_id = latest_turn

    def _turn_id_for_step_locked(self, idx):
        best_idx = -1
        best_turn = ""
        for u_idx, u_turn in self._user_step_turns.items():
            if u_idx <= idx and u_idx > best_idx:
                best_idx = u_idx
                best_turn = u_turn
        return best_turn or self._current_turn_id

    def _turn_ordinal_for_step_locked(self, idx):
        receipts = self.config.get("receipts", {})
        return sum(
            1 for u_idx, rid in self._user_step_turns.items()
            if u_idx <= idx and receipts.get(rid) != "rejected"
        )

    def _recompute_task_plan_locked(self):
        latest_plan = None
        latest_idx = -1
        receipts = self.config.get("receipts", {})
        user_ordinal = 0
        for idx in sorted(self._steps.keys()):
            st = self._steps[idx]
            if not isinstance(st, dict):
                continue
            stype = str(st.get("type") or "")
            if stype == "CORTEX_STEP_TYPE_USER_INPUT":
                tid = self._user_step_turns.get(idx)
                if not tid:
                    ui = st.get("userInput") if isinstance(st.get("userInput"), dict) else {}
                    tid = str(ui.get("clientMessageId") or "").strip() or f"step-{idx}-user"
                if receipts.get(tid) != "rejected":
                    user_ordinal += 1
                continue
            tool_name, args, _ = _parse_tool_call_args(st)
            if tool_name == "update_steps" and _step_status(st.get("status")) != "failed":
                ok, entries = parse_agy_steps(args)
                if ok:
                    latest_idx = idx
                    latest_plan = build_task_plan(
                        "agySteps",
                        entries,
                        user_ordinal,
                        turn_id=self._turn_id_for_step_locked(idx),
                        source_item_id=f"step-{idx}",
                    )
        self._task_plan_step_index = latest_idx
        self.set_task_plan(latest_plan)

    def _on_state_update(self, upd):
        if not self.close_pending and not self.released:
            self.diag_record("cli.event", phase="received", result="ok", site=self._diag_site_name("cli"))
        bg_to_tail = []
        start_poller = False
        force_poller = False
        wake_poller = False
        refresh_metrics_now = False
        emit_watch = False
        checkpoint_evidence = False
        with self.lock:
            if self.close_pending or self.released:
                return
            self._stream_seq += 1
            queue_dirty = False
            metrics_dirty = False
            waiting_dirty = False
            rows_deleted = False
            prev_active_subs = self._active_subagent_ids_locked()
            self._defer_evidence_save = True
            self._evidence_dirty = False
            try:
                traj_id = upd.get("trajectoryId")
                if isinstance(traj_id, str) and traj_id:
                    self._trajectory_id = traj_id

                if "openElsewhere" in upd or "status" in upd:
                    prev_elsewhere = self._open_elsewhere
                    self._open_elsewhere = bool(upd.get("openElsewhere", False))
                    if self._open_elsewhere != prev_elsewhere:
                        notice = tr("该会话当前也在其它客户端打开", "This session is also open in another client") if self._open_elsewhere else None
                        self.update(permissionNotice=notice)

                if isinstance(upd.get("contextWindowUsage"), dict):
                    if upd["contextWindowUsage"] != self._context_usage:
                        self._context_usage = upd["contextWindowUsage"]
                        metrics_dirty = True

                mtu = upd.get("mainTrajectoryUpdate") if isinstance(upd.get("mainTrajectoryUpdate"), dict) else {}
                su = mtu.get("stepsUpdate") if isinstance(mtu.get("stepsUpdate"), dict) else {}
                indices = su.get("indices") or []
                steps_list = su.get("steps") or []
                total_len = su.get("totalLength")
                if isinstance(total_len, int) and total_len >= 0:
                    stale = [k for k in self._steps if k >= total_len]
                    if stale:
                        for k in stale:
                            self._steps.pop(k, None)
                            if self._step_usages.pop(f"step-{k}", None) is not None:
                                metrics_dirty = True
                            prefix = f"step-{k}-"
                            self._answered_waiting_ids = {aid for aid in self._answered_waiting_ids if not aid.startswith(prefix)}
                            if self._remove_step_rows_locked(k):
                                rows_deleted = True
                        self._recompute_current_turn_id_locked()
                        self._recompute_task_plan_locked()
                        waiting_dirty = True

                for idx, step in sorted(
                    ((i, st) for i, st in zip(indices, steps_list) if isinstance(i, int) and isinstance(st, dict)),
                    key=lambda pair: pair[0],
                ):
                    prev_step = self._steps.get(idx)
                    if step.get("status") != "CORTEX_STEP_STATUS_WAITING":
                        prefix = f"step-{idx}-"
                        self._answered_waiting_ids = {aid for aid in self._answered_waiting_ids if not aid.startswith(prefix)}
                    if step.get("status") == "CORTEX_STEP_STATUS_WAITING" or (
                        isinstance(prev_step, dict) and prev_step.get("status") == "CORTEX_STEP_STATUS_WAITING"
                    ):
                        waiting_dirty = True
                    stype_i = str(step.get("type") or "")
                    tname_i, _, _ = _parse_tool_call_args(step)
                    if stype_i in ("CORTEX_STEP_TYPE_INVOKE_SUBAGENT", "CORTEX_STEP_TYPE_SYSTEM_MESSAGE") or tname_i in (
                        "invoke_subagent",
                        "manage_subagents",
                        "send_message",
                        "swarm",
                        "post_message",
                    ):
                        start_poller = True
                        force_poller = True
                    self._steps[idx] = step
                    prev_usage = self._step_usages.get(f"step-{idx}")
                    try:
                        if self._project_step_locked(idx, step):
                            rows_deleted = True
                    except Exception as exc:
                        self.diagnostic(f"project-step-{idx}", exc)
                    if self._step_usages.get(f"step-{idx}") != prev_usage:
                        metrics_dirty = True

                gmu = mtu.get("generatorMetadatasUpdate") if isinstance(mtu.get("generatorMetadatasUpdate"), dict) else {}
                gm_total = gmu.get("totalLength")
                if isinstance(gm_total, int) and gm_total >= 0:
                    stale_gms = [
                        k for k in list(self._step_usages)
                        if k.startswith("gm-") and k[3:].isdigit() and int(k[3:]) >= gm_total
                    ]
                    for gk in stale_gms:
                        self._step_usages.pop(gk, None)
                        metrics_dirty = True
                for g_idx, gm in zip(gmu.get("indices") or (), gmu.get("generatorMetadatas") or ()):
                    if isinstance(gm, dict):
                        chat_model = gm.get("chatModel") if isinstance(gm.get("chatModel"), dict) else {}
                        usage = chat_model.get("usage") if isinstance(chat_model.get("usage"), dict) else None
                        if usage and usage != self._step_usages.get(f"gm-{g_idx}"):
                            self._step_usages[f"gm-{g_idx}"] = usage
                            metrics_dirty = True

                if "backgroundTasksUpdate" in upd:
                    prev_bg_ids = set(self._background_tasks.keys())
                    had_tailable_bg = self._has_tailable_bg_locked()
                    btu = upd.get("backgroundTasksUpdate") if isinstance(upd.get("backgroundTasksUpdate"), dict) else {}
                    bt_indices = btu.get("indices") or []
                    bt_items = btu.get("backgroundTasks") or []
                    bt_total = btu.get("totalLength")
                    if bt_total == 0:
                        self._bg_tasks_by_index.clear()
                        self._background_tasks.clear()
                    else:
                        if isinstance(bt_total, int) and bt_total >= 0:
                            for old_k in [k for k in self._bg_tasks_by_index if k >= bt_total]:
                                self._bg_tasks_by_index.pop(old_k, None)
                        pairs = (
                            zip(bt_indices, bt_items)
                            if bt_indices
                            else enumerate(bt_items)
                        )
                        if not bt_indices and bt_total is None:
                            self._bg_tasks_by_index.clear()
                        for b_idx, b_item in pairs:
                            if not isinstance(b_idx, int) or not isinstance(b_item, dict):
                                continue
                            snap = b_item.get("taskSnapshot") if isinstance(b_item.get("taskSnapshot"), dict) else {}
                            tid = str(snap.get("taskId") or "")
                            if not tid:
                                continue
                            self._bg_tasks_by_index[b_idx] = snap
                            step_idx = snap.get("stepIndex")
                            log_uri = _strip_file_uri(snap.get("logUri") or "")
                            if isinstance(step_idx, int) and log_uri:
                                bg_to_tail.append((tid, f"step-{step_idx}", log_uri))
                        rebuilt_bg = {}
                        for b_idx in sorted(self._bg_tasks_by_index):
                            snap = self._bg_tasks_by_index[b_idx]
                            tid = str(snap.get("taskId") or "")
                            if tid:
                                rebuilt_bg[tid] = snap
                        self._background_tasks = rebuilt_bg
                    self._bg_log_state = {k: v for k, v in self._bg_log_state.items() if k in self._background_tasks}
                    self._bg_tailed_rows &= self._active_bg_row_ids_locked()
                    cur_bg_ids = set(self._background_tasks.keys())
                    if self._has_tailable_bg_locked():
                        start_poller = True
                        if not had_tailable_bg or bool(cur_bg_ids - prev_bg_ids):
                            wake_poller = True

                if "pendingAgentMessagesUpdate" in upd:
                    pmu = upd.get("pendingAgentMessagesUpdate") if isinstance(upd.get("pendingAgentMessagesUpdate"), dict) else {}
                    pm_indices = pmu.get("indices") or []
                    pm_list = pmu.get("pendingAgentMessages") or []
                    pm_total = pmu.get("totalLength")
                    if pm_total == 0:
                        self._pending_agent_messages.clear()
                    elif isinstance(pm_total, int) and pm_total >= 0:
                        for old_k in [k for k in self._pending_agent_messages if k >= pm_total]:
                            self._pending_agent_messages.pop(old_k, None)
                        if pm_indices:
                            for i_m, pm in zip(pm_indices, pm_list):
                                if isinstance(i_m, int) and isinstance(pm, dict):
                                    self._pending_agent_messages[i_m] = pm
                        else:
                            self._pending_agent_messages = {i_m: pm for i_m, pm in enumerate(pm_list) if isinstance(pm, dict)}
                    else:
                        self._pending_agent_messages = {i_m: pm for i_m, pm in enumerate(pm_list) if isinstance(pm, dict)}
                    live_pm_ids = {
                        str(pm.get("id") or "").strip()
                        for pm in self._pending_agent_messages.values()
                        if isinstance(pm, dict) and pm.get("id")
                    }
                    self._pending_drain_failed = {k: v for k, v in self._pending_drain_failed.items() if k in live_pm_ids}
                    self._pending_drain_attempts = {k: v for k, v in self._pending_drain_attempts.items() if k in live_pm_ids}
                    if not self._pending_drain_failed and not self._uncertain_redelivery_ids and self._pending_drain_error and self.data.get("error") == self._pending_drain_error:
                        self._pending_drain_error = None
                        self.update(error=None)
                    queue_dirty = True

                if waiting_dirty or self.pending_requests:
                    self._sync_waiting_requests_locked()

                has_status_snapshot = any(
                    k in upd for k in ("status", "executableStatus", "executorLoopStatus", "fullyIdle")
                )
                status = str(upd.get("status") or "")
                exec_status = str(upd.get("executableStatus") or "")
                loop_status = str(upd.get("executorLoopStatus") or "")
                prev_running = bool(self.data.get("running"))
                prev_fully_idle = bool(self._fully_idle)
                has_non_daemon_bg = self._has_non_daemon_bg_locked()
                if has_status_snapshot:
                    running = (
                        status in _RUNNING_RUN_STATUSES
                        or exec_status in _RUNNING_RUN_STATUSES
                        or loop_status in _RUNNING_RUN_STATUSES
                    )
                    raw_fully_idle = bool(upd.get("fullyIdle", False))
                    self._fully_idle = raw_fully_idle and not running and not has_non_daemon_bg
                else:
                    running = prev_running
                    if has_non_daemon_bg:
                        self._fully_idle = False
                self._last_stream_running = running
                active_bg_row_ids = self._active_bg_row_ids_locked()
                if prev_fully_idle != self._fully_idle:
                    self.touch()
                    self.seq += 1
                    emit_watch = True
                if prev_fully_idle and not self._fully_idle and self.subagents:
                    start_poller = True
                    force_poller = True
                if not running and self._fully_idle:
                    self._settle_incomplete_except_locked("completed", active_bg_row_ids)
                    if self._has_active_subagent_locked():
                        start_poller = True
                        force_poller = True
                if not running and self._in_flight_user_messages and not self._has_user_pending_agent_messages_locked():
                    now_ts = time.monotonic()
                    stale_ids = [
                        sid for sid, entry in self._in_flight_user_messages.items()
                        if prev_running or (now_ts - float(entry.get("sentAt") or 0.0)) >= 1.5
                    ]
                    if stale_ids:
                        for sid in stale_ids:
                            self._in_flight_user_messages.pop(sid, None)
                        queue_dirty = True
                if queue_dirty:
                    self._rebuild_queue_locked()
                if running:
                    if not prev_running:
                        self._pending_stop_drain_armed = False
                    self._cancel_pending_drain_locked()
                elif self._pending_stop_drain_armed and not self.pending_requests and self._has_local_steered_pending_locked():
                    self._schedule_pending_drain_locked(0.2, shorten=True)
                elif self._fully_idle and not self.pending_requests and self._has_local_steered_pending_locked():
                    self._schedule_pending_drain_locked(1.0)
                else:
                    self._cancel_pending_drain_locked()
                    if not self._has_local_steered_pending_locked() and not self._in_flight_user_messages:
                        self._pending_stop_drain_armed = False
                cur_active_subs = self._active_subagent_ids_locked()
                if cur_active_subs - prev_active_subs:
                    start_poller = True
                    force_poller = True
                elif (cur_active_subs or self._has_tailable_bg_locked() or self._needs_subagent_slow_poll_locked()) and (self.tail_thread is None or not self.tail_thread.is_alive()):
                    start_poller = True
                self.update(running=running)
                if rows_deleted:
                    self.touch()
                    self.seq += 1
                    emit_watch = True
                if metrics_dirty or self._metrics_dirty:
                    self._metrics_dirty = False
                    refresh_metrics_now = True
                checkpoint_evidence = self._evidence_dirty
            finally:
                self._defer_evidence_save = False
                self._evidence_dirty = False

        if refresh_metrics_now:
            self._refresh_metrics()

        if emit_watch:
            self._emit_watch()

        if checkpoint_evidence:
            self._checkpoint_native_evidence("stream-evidence")

        if start_poller:
            self._ensure_subagent_poller(force=force_poller, wake=wake_poller)

        if bg_to_tail:
            self._apply_bg_log_targets(bg_to_tail)

    def _remove_step_rows_locked(self, idx):
        removed = False
        self._user_step_turns.pop(idx, None)
        tracked = self._step_row_ids.pop(idx, ())
        for rid in set(tracked) | {f"step-{idx}", f"step-{idx}-user", f"step-{idx}-thought", f"step-{idx}-reply", f"step-{idx}-err"}:
            if self.rows.pop(rid, None) is not None:
                removed = True
        dropped_cids = self._step_subagent_ids.pop(idx, set())
        for cid in dropped_cids:
            if any(cid in cids for cids in self._step_subagent_ids.values()):
                continue
            if self.subagents.pop(cid, None) is not None:
                removed = True
            self._subagent_msg_rev.pop(cid, None)
            self._subagent_cache.pop(cid, None)
            self._subagent_registered_at.pop(cid, None)
            self._subagent_revived_at.pop(cid, None)
            self._subagent_live_status.pop(cid, None)
        return removed

    def _project_step_locked(self, idx, step, out_rows=None, is_child=False):
        prev_ids = set(self._step_row_ids.get(idx, ())) if (out_rows is None and not is_child) else set()
        emitted_ids = set()

        def emit(row_obj):
            if out_rows is not None:
                out_rows[row_obj["id"]] = row_obj
            else:
                emitted_ids.add(row_obj["id"])
                self.row(row_obj)

        self._project_step_body_locked(idx, step, emit, out_rows=out_rows, is_child=is_child)
        if out_rows is not None or is_child:
            return False
        if emitted_ids:
            self._step_row_ids[idx] = emitted_ids
        else:
            self._step_row_ids.pop(idx, None)
        removed = False
        for old_id in prev_ids - emitted_ids:
            if any(old_id in ids for other_idx, ids in self._step_row_ids.items() if other_idx != idx):
                continue
            if self.rows.pop(old_id, None) is not None:
                removed = True
        return removed

    def _project_step_body_locked(self, idx, step, emit, out_rows=None, is_child=False):
        stype = str(step.get("type") or "")
        status = _step_status(step.get("status"))
        start_ms, end_ms = _step_timestamps(step)
        meta = step.get("metadata") if isinstance(step.get("metadata"), dict) else {}
        if not is_child and isinstance(meta.get("modelUsage"), dict):
            self._step_usages[f"step-{idx}"] = meta["modelUsage"]

        if stype == "CORTEX_STEP_TYPE_USER_INPUT":
            ui = step.get("userInput") if isinstance(step.get("userInput"), dict) else {}
            user_text = str(ui.get("userResponse") or ui.get("query") or "")
            if not user_text:
                parts = [str(it.get("text") or "") for it in (ui.get("items") or ()) if isinstance(it, dict) and it.get("text")]
                user_text = "\n".join(parts)
            client_id = str(ui.get("clientMessageId") or "").strip()
            rid = client_id or f"step-{idx}-user"
            if not is_child:
                prev_user_rid = self._user_step_turns.get(idx)
                self._user_step_turns[idx] = rid
                self._current_turn_id = self._user_step_turns[max(self._user_step_turns)]
                if out_rows is None and (
                    (prev_user_rid is None and self._task_plan_step_index >= 0 and idx <= self._task_plan_step_index)
                    or idx == self._task_plan_step_index
                ):
                    self._recompute_task_plan_locked()
                if client_id:
                    self._observed_submissions.add(client_id)
                    self._submitted_payloads.pop(client_id, None)
                    self._uncertain_redelivery_ids.discard(client_id)
                    if not self._uncertain_redelivery_ids and not self._pending_drain_failed and self._pending_drain_error and self.data.get("error") == self._pending_drain_error:
                        self._pending_drain_error = None
                        self.update(error=None)
                    tracked_local = (
                        client_id in self.config.get("deliveries", {})
                        or client_id in self.config.get("receipts", {})
                        or client_id in self._in_flight_user_messages
                    )
                    if self._hydrating_history or (self._stream_seq == 1 and not tracked_local):
                        if tracked_local:
                            if self.config.get("receipts", {}).get(client_id) != "accepted" or not self.config.get("consumedSubmissions", {}).get(client_id):
                                self._evidence_dirty = True
                            self.receipt(client_id, "accepted", defer_save=True)
                            self.consumed(client_id, defer_save=True)
                        else:
                            self._external_hydrated_ids.add(client_id)
                    elif tracked_local or client_id not in self._external_hydrated_ids:
                        if self._defer_evidence_save:
                            if self.config.get("receipts", {}).get(client_id) != "accepted" or not self.config.get("consumedSubmissions", {}).get(client_id):
                                self._evidence_dirty = True
                            self.receipt(client_id, "accepted", defer_save=True)
                            self.consumed(client_id, defer_save=True)
                        else:
                            self.receipt(client_id, "accepted")
                            self.consumed(client_id)
                popped_in_flight = False
                if client_id and client_id in self._in_flight_user_messages:
                    self._in_flight_user_messages.pop(client_id, None)
                    popped_in_flight = True
                elif not client_id and self._in_flight_user_messages:
                    norm_text = user_text.strip()
                    for cand_id, cand in list(self._in_flight_user_messages.items()):
                        if norm_text in ((cand.get("text") or "").strip(), (cand.get("wireText") or "").strip()):
                            self._in_flight_user_messages.pop(cand_id, None)
                            self._submitted_payloads.pop(cand_id, None)
                            self._uncertain_redelivery_ids.discard(cand_id)
                            if self._defer_evidence_save:
                                if self.config.get("receipts", {}).get(cand_id) != "accepted" or not self.config.get("consumedSubmissions", {}).get(cand_id):
                                    self._evidence_dirty = True
                                self.receipt(cand_id, "accepted", defer_save=True)
                                self.consumed(cand_id, defer_save=True)
                            else:
                                self.receipt(cand_id, "accepted")
                                self.consumed(cand_id)
                            popped_in_flight = True
                            break
                if popped_in_flight:
                    self._rebuild_queue_locked()
            media = self._resolve_step_media(step)
            emit({
                **item(rid, "user", user_text, status="completed", media=media, turnId=rid, timestampMs=start_ms),
                "origin": "native",
            })
            return

        if not is_child:
            was_user = self._user_step_turns.pop(idx, None) is not None
            if out_rows is None and was_user and self._task_plan_step_index >= 0 and idx <= self._task_plan_step_index:
                self._recompute_task_plan_locked()
        turn_id = self._turn_id_for_step_locked(idx) if not is_child else ""

        if stype in (
            "CORTEX_STEP_TYPE_PLANNER_RESPONSE",
            "CORTEX_STEP_TYPE_ERROR_MESSAGE",
            "CORTEX_STEP_TYPE_SYSTEM_MESSAGE",
            "CORTEX_STEP_TYPE_CHECKPOINT",
            "CORTEX_STEP_TYPE_DUMMY",
            "CORTEX_STEP_TYPE_CONVERSATION_HISTORY",
            "CORTEX_STEP_TYPE_KNOWLEDGE_ARTIFACTS",
        ) and not is_child and out_rows is None and idx == self._task_plan_step_index:
            self._recompute_task_plan_locked()

        if stype == "CORTEX_STEP_TYPE_PLANNER_RESPONSE":
            pr = step.get("plannerResponse") if isinstance(step.get("plannerResponse"), dict) else {}
            thinking = str(pr.get("thinking") or pr.get("rawThinking") or "").strip()
            response = str(pr.get("modifiedResponse") or pr.get("response") or "")
            if thinking:
                emit({
                    **item(
                        f"step-{idx}-thought", "reasoning", thinking, kind="reasoning",
                        status=status, turnId=turn_id, timestampMs=start_ms, completedAtMs=end_ms,
                    ),
                    "origin": "native",
                })
            media = self._resolve_step_media(step)
            if response or media:
                emit({
                    **item(
                        f"step-{idx}-reply", "assistant", response, status=status,
                        media=media, turnId=turn_id, timestampMs=start_ms, completedAtMs=end_ms,
                    ),
                    "origin": "native",
                })
            return

        if stype == "CORTEX_STEP_TYPE_ERROR_MESSAGE":
            em = step.get("errorMessage") if isinstance(step.get("errorMessage"), dict) else {}
            err = em.get("error") if isinstance(em.get("error"), dict) else {}
            msg = str(err.get("userErrorMessage") or err.get("shortError") or err.get("fullError") or "").strip()
            if msg and em.get("shouldShowUser", True):
                emit({
                    **item(f"step-{idx}-err", "assistant", msg, status="failed", turnId=turn_id, timestampMs=start_ms),
                    "origin": "native",
                })
            return

        if stype in ("CORTEX_STEP_TYPE_SYSTEM_MESSAGE", "CORTEX_STEP_TYPE_CHECKPOINT", "CORTEX_STEP_TYPE_DUMMY", "CORTEX_STEP_TYPE_CONVERSATION_HISTORY", "CORTEX_STEP_TYPE_KNOWLEDGE_ARTIFACTS"):
            return

        tool_name, args, tool_call_id = _parse_tool_call_args(step)
        if not tool_name:
            tool_name = stype.replace("CORTEX_STEP_TYPE_", "").lower()
        plan_kind = _plan_tool_kind(tool_name)
        tool_kind = _tool_kind_for_name(tool_name, stype)
        summary = _plan_tool_title(plan_kind) if plan_kind else _tool_summary_label(tool_name, args, step, stype)
        input_str = json.dumps(args, ensure_ascii=False) if (plan_kind and args) else (compact_tool_input(args, _PARENT_TOOL_TEXT_LIMIT) if args else "")
        outcome = self._extract_step_outcome(stype, step)
        cleaned_outcome = clean_agy_tool_output(outcome) if outcome else ""
        if plan_kind:
            outcome = _plan_tool_outcome(plan_kind, args, cleaned_outcome, status)
        elif cleaned_outcome:
            outcome = truncate_tool_text(cleaned_outcome, _PARENT_TOOL_TEXT_LIMIT)
        else:
            outcome = ""
        rid = f"step-{idx}"
        row_kind = "tool"
        media = []

        if not is_child and tool_name in ("write_file", "edit_file", "write_to_file"):
            media = _artifact_media_from_params(args)
        else:
            media = self._resolve_step_media(step)

        plan_updated = False
        if not is_child and tool_name == "update_steps":
            if status != "failed":
                ok, entries = parse_agy_steps(args)
                if ok:
                    row_kind = "task_plan"
                    if out_rows is None and idx >= self._task_plan_step_index:
                        self._task_plan_step_index = idx
                        self.set_task_plan(
                            build_task_plan(
                                "agySteps",
                                entries,
                                self._turn_ordinal_for_step_locked(idx),
                                turn_id=turn_id,
                                source_item_id=rid,
                            )
                        )
                        plan_updated = True
        if not is_child and out_rows is None and idx == self._task_plan_step_index and not plan_updated:
            self._recompute_task_plan_locked()

        if not is_child and (stype == "CORTEX_STEP_TYPE_INVOKE_SUBAGENT" or tool_name == "invoke_subagent"):
            inv = step.get("invokeSubagent") if isinstance(step.get("invokeSubagent"), dict) else {}
            specs = inv.get("subagents") if isinstance(inv.get("subagents"), list) else []
            results = inv.get("results") if isinstance(inv.get("results"), list) else []

            def register_sub(cid, spec):
                self._step_subagent_ids.setdefault(idx, set()).add(cid)
                existing_sa = self.subagents.get(cid)
                if status == "failed":
                    child_status = "failed"
                    child_native_status = str(step.get("status") or "CORTEX_STEP_STATUS_ERROR")
                elif status == "cancelled":
                    child_status = "cancelled"
                    child_native_status = str(step.get("status") or "CORTEX_STEP_STATUS_CANCELED")
                elif existing_sa and existing_sa.get("status") not in (None, "", "unknown"):
                    child_status = existing_sa["status"]
                    child_native_status = str(existing_sa.get("nativeStatus") or "CASCADE_RUN_STATUS_RUNNING")
                else:
                    child_status = "running"
                    child_native_status = "CASCADE_RUN_STATUS_RUNNING"
                self._subagent_registered_at.setdefault(cid, time.monotonic() if self.data.get("historyReady") else 0.0)
                role = str(spec.get("role") or args.get("Role") or inv.get("subagentName") or spec.get("typeName") or args.get("TypeName") or "Subagent")
                type_name = str(spec.get("typeName") or args.get("TypeName") or role)
                task = str(spec.get("initialPrompt") or args.get("Prompt") or inv.get("prompt") or "")
                model_str = str(spec.get("modelOption") or args.get("Model") or "")
                self.subagent(
                    cid,
                    name=role,
                    role=type_name,
                    itemId=rid,
                    turnId=turn_id,
                    task=task,
                    status=child_status,
                    nativeStatus=child_native_status,
                    model=model_str,
                )

            registered = False
            for r_idx, res in enumerate(results):
                if not isinstance(res, dict):
                    continue
                cid = str(res.get("conversationId") or "").strip()
                if not cid:
                    continue
                spec = specs[r_idx] if r_idx < len(specs) and isinstance(specs[r_idx], dict) else {}
                register_sub(cid, spec)
                registered = True
            if not registered:
                child_id = str(inv.get("conversationId") or "").strip()
                if not child_id and outcome:
                    parsed_cid, _ = invoke_child(outcome)
                    child_id = parsed_cid or ""
                if child_id:
                    spec0 = specs[0] if specs and isinstance(specs[0], dict) else {}
                    register_sub(child_id, spec0)

        if not is_child and tool_name == "swarm" and status in ("completed", "succeeded"):
            self.note_swarm_tool(rid, turn_id, args, outcome, allow_live=True, step_index=idx)
        elif not is_child and tool_name == "post_message" and status in ("completed", "succeeded"):
            if self.note_post_message(args, outcome, allow_revive=not self._hydrating_history) and not self._hydrating_history:
                now_rev = time.monotonic()
                for cid, agent in self.subagents.items():
                    if agent.get("nativeStatus") == "revived":
                        self._subagent_revived_at[cid] = (now_rev, int(agent.get("messageCount") or 0))
        elif not is_child and tool_name == "send_message" and status in ("completed", "succeeded") and not self._hydrating_history:
            recipient = str(args.get("Recipient") or "").strip()
            target_sa = self.subagents.get(recipient) if recipient else None
            if target_sa is not None and target_sa.get("status") not in ("closed", "cancelled") and target_sa.get("nativeStatus") != "swarm:killed":
                self._subagent_revived_at[recipient] = (time.monotonic(), int(target_sa.get("messageCount") or 0))
                self.subagent(recipient, status="running", nativeStatus="revived")

        existing = (out_rows or self.rows).get(rid, {})
        existing_outcome = existing.get("outcome") or ""
        if not is_child and out_rows is None:
            if status in ("running", "pending", "in_progress"):
                if existing_outcome and (
                    not outcome
                    or rid in self._bg_tailed_rows
                    or (
                        rid in self._active_bg_row_ids_locked()
                        and "Tool is running as a background task" in outcome
                    )
                ):
                    outcome = existing_outcome
            else:
                self._bg_tailed_rows.discard(rid)
                if not outcome and existing_outcome:
                    outcome = existing_outcome
        merged_media = _merge_media_entries(existing.get("media"), media) if media else (existing.get("media") or [])
        row_obj = item(
            rid,
            "tool",
            summary,
            kind=row_kind,
            status=status,
            input=input_str,
            detail=outcome,
            outcome=outcome,
            toolName=tool_name,
            toolKind=tool_kind,
            turnId=turn_id,
            media=merged_media,
            timestampMs=start_ms,
            completedAtMs=end_ms,
        )
        emit(row_obj)
        if out_rows is None and not is_child:
            self._diag_tool_event_locked(idx, tool_name, status, tool_call_id or rid, row_obj, submission=turn_id or None)

    @staticmethod
    def _extract_step_outcome(stype, step):
        if stype == "CORTEX_STEP_TYPE_RUN_COMMAND":
            rc = step.get("runCommand") if isinstance(step.get("runCommand"), dict) else {}
            co = rc.get("combinedOutput") if isinstance(rc.get("combinedOutput"), dict) else {}
            snap = rc.get("combinedOutputSnapshot") if isinstance(rc.get("combinedOutputSnapshot"), dict) else {}
            text_out = co.get("full") or snap.get("full") or rc.get("stdout") or ""
            err_out = rc.get("stderr") or ""
            if text_out and err_out:
                return f"{text_out}\n{err_out}"
            return str(text_out or err_out or "")
        if stype == "CORTEX_STEP_TYPE_GENERIC":
            g = step.get("generic") if isinstance(step.get("generic"), dict) else {}
            res = g.get("result") if isinstance(g.get("result"), dict) else {}
            for key_name in ("result", "output"):
                val = res.get(key_name)
                if isinstance(val, str) and val:
                    return val
            for key_name in ("resultStruct", "resultValue"):
                val = res.get(key_name)
                if val not in (None, "", {}, []):
                    return val if isinstance(val, str) else json.dumps(val, ensure_ascii=False)
            return ""
        if stype == "CORTEX_STEP_TYPE_MCP_TOOL":
            m = step.get("mcpTool") if isinstance(step.get("mcpTool"), dict) else {}
            return str(m.get("resultString") or "")
        if stype == "CORTEX_STEP_TYPE_CODE_ACTION":
            ca = step.get("codeAction") if isinstance(step.get("codeAction"), dict) else {}
            spec = ca.get("actionSpec") if isinstance(ca.get("actionSpec"), dict) else {}
            cmd = spec.get("command") if isinstance(spec.get("command"), dict) else {}
            file_obj = cmd.get("file") if isinstance(cmd.get("file"), dict) else {}
            path = _strip_file_uri(
                file_obj.get("absoluteUri")
                or ca.get("targetFileUri")
                or spec.get("targetFileUri")
                or ca.get("fileUri")
                or ""
            )
            ar = ca.get("actionResult") if isinstance(ca.get("actionResult"), dict) else {}
            ed = ar.get("edit") if isinstance(ar.get("edit"), dict) else {}
            diff_text = _format_agy_diff_block(ed.get("diff"), path=path)
            if diff_text:
                return diff_text
            desc = str(ca.get("description") or "").strip()
            if desc:
                return desc
            return ""
        if stype == "CORTEX_STEP_TYPE_WRITE_TO_FILE":
            wf = step.get("writeToFile") if isinstance(step.get("writeToFile"), dict) else {}
            path = _strip_file_uri(wf.get("targetFileUri") or "")
            created = bool(wf.get("fileCreated"))
            diff_text = _format_agy_diff_block(wf.get("diff"), path=path, file_created=created)
            if diff_text:
                return diff_text
            code_content = wf.get("codeContent")
            if isinstance(code_content, str) and code_content:
                code_lines = code_content.splitlines()
                header = [f"--- {'/dev/null' if created else (path or 'a')}", f"+++ {path or 'b'}", f"@@ -0,0 +1,{len(code_lines)} @@"]
                return "\n".join(header + [f"+{ln}" for ln in code_lines])
            return ""
        if stype == "CORTEX_STEP_TYPE_VIEW_FILE":
            vf = step.get("viewFile") if isinstance(step.get("viewFile"), dict) else {}
            content = vf.get("content")
            if isinstance(content, str) and content:
                return content
            lines = vf.get("numLines")
            if lines:
                return f"{lines} lines"
            return ""
        if stype == "CORTEX_STEP_TYPE_INVOKE_SUBAGENT":
            inv = step.get("invokeSubagent") if isinstance(step.get("invokeSubagent"), dict) else {}
            parts = []
            for res in inv.get("results") or ():
                if isinstance(res, dict):
                    summary = res.get("summary") or res.get("output") or res.get("conversationId")
                    if summary:
                        parts.append(str(summary))
            return "\n".join(parts)
        return ""

    @staticmethod
    def _build_approval_descriptor(idx, step, stype, tool_name, args, req_inter):
        is_run_cmd_only = "runCommand" in req_inter and "permission" not in req_inter and "filePermission" not in req_inter
        is_file_perm = "filePermission" in req_inter and "permission" not in req_inter
        perm_spec = req_inter.get("permission") if isinstance(req_inter.get("permission"), dict) else {}
        fp_spec = req_inter.get("filePermission") if isinstance(req_inter.get("filePermission"), dict) else {}
        resource = perm_spec.get("resource") if isinstance(perm_spec.get("resource"), dict) else {}
        res_action = str(resource.get("action") or "").strip()
        res_target = str(resource.get("target") or "")
        action_desc = str(perm_spec.get("actionDescription") or "").strip()
        rc = step.get("runCommand") if isinstance(step.get("runCommand"), dict) else {}
        cmd_line = str(
            rc.get("proposedCommandLine")
            or rc.get("commandLine")
            or (res_target if res_action == "command" else "")
            or args.get("CommandLine")
            or ""
        )
        cwd = str(rc.get("cwd") or args.get("Cwd") or "")
        target_path = _strip_file_uri(
            fp_spec.get("absolutePathUri")
            or (res_target if res_action in ("read_file", "write_file", "edit_file") else "")
            or args.get("Path")
            or args.get("AbsolutePath")
            or args.get("TargetFile")
            or ""
        )
        display_obj = dict(args) if isinstance(args, dict) else {}
        if cmd_line:
            display_obj["CommandLine"] = cmd_line
        if cwd:
            display_obj["Cwd"] = cwd
        if target_path and "Path" not in display_obj:
            display_obj["Path"] = target_path
        if res_action and not cmd_line and not target_path:
            display_obj.setdefault("Action", res_action)
        if res_target and not cmd_line and not target_path:
            display_obj.setdefault("Target", res_target)
        if action_desc and "toolSummary" not in display_obj:
            display_obj["toolSummary"] = action_desc
        title = tool_name or stype.replace("CORTEX_STEP_TYPE_", "").lower()
        body = json.dumps(display_obj, ensure_ascii=False, indent=2) if display_obj else action_desc
        if is_run_cmd_only:
            choices = [
                {"id": "allow_once", "label": tr("允许一次", "Allow once")},
                {"id": "deny", "label": tr("拒绝", "Deny")},
            ]
        else:
            active_spec = perm_spec if perm_spec else fp_spec
            persist_blocked = active_spec.get("persistSuggestionType") == "PERSIST_SUGGESTION_TYPE_BLOCKED"
            raw_filter = active_spec.get("approvalScopeFilter")
            if isinstance(raw_filter, list) and raw_filter:
                choices = []
                seen_choices = set()
                for sc in raw_filter:
                    mapped = _SCOPE_TO_CHOICE.get(str(sc or ""))
                    if mapped is None:
                        continue
                    cid, zh, en = mapped
                    if persist_blocked and cid in ("allow_workspace", "allow_always"):
                        continue
                    if cid not in seen_choices:
                        seen_choices.add(cid)
                        choices.append({"id": cid, "label": tr(zh, en)})
                if not choices:
                    choices.append({"id": "allow_once", "label": tr("允许一次", "Allow once")})
                choices.append({"id": "deny", "label": tr("拒绝", "Deny")})
            else:
                choices = [
                    {"id": "allow_once", "label": tr("允许一次", "Allow once")},
                    {"id": "allow_conversation", "label": tr("本会话始终允许", "Allow for session")},
                ]
                if not persist_blocked:
                    choices.append({"id": "allow_always", "label": tr("始终允许", "Always allow")})
                choices.append({"id": "deny", "label": tr("拒绝", "Deny")})
        choice_ids = tuple(c["id"] for c in choices)
        fingerprint = (
            stype,
            is_run_cmd_only,
            is_file_perm,
            cmd_line,
            cwd,
            target_path,
            res_action,
            res_target,
            choice_ids,
        )
        fp_hash = hashlib.sha256(
            json.dumps(fingerprint, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        ).hexdigest()[:8]
        req_id = f"step-{idx}-{fp_hash}"
        return {
            "reqId": req_id,
            "title": title,
            "body": body,
            "choices": choices,
            "validChoices": set(choice_ids),
            "commandLine": cmd_line,
            "cwd": cwd,
            "targetPath": target_path,
            "isRunCommandOnly": is_run_cmd_only,
            "isFilePermission": is_file_perm,
            "fingerprint": fingerprint,
        }

    def _sync_waiting_requests_locked(self):
        active_req_ids = set()
        for idx, step in sorted(self._steps.items()):
            if step.get("status") != "CORTEX_STEP_STATUS_WAITING":
                continue
            turn_submission = self._turn_id_for_step_locked(idx) or None
            stype = str(step.get("type") or "")
            tool_name, args, _ = _parse_tool_call_args(step)
            req_inter = step.get("requestedInteraction") if isinstance(step.get("requestedInteraction"), dict) else {}
            is_ask = (
                "askQuestion" in req_inter
                or stype == "CORTEX_STEP_TYPE_ASK_QUESTION"
                or tool_name == "ask_question"
            )
            if is_ask:
                req_aq = req_inter.get("askQuestion") if isinstance(req_inter.get("askQuestion"), dict) else {}
                aq = step.get("askQuestion") if isinstance(step.get("askQuestion"), dict) else {}
                raw_qs = req_aq.get("questions") or aq.get("questions") or args.get("questions") or []
                questions = []
                question_meta = []
                for q_idx, q in enumerate(raw_qs):
                    if not isinstance(q, dict):
                        continue
                    qid = str(q.get("id") or f"q-{q_idx}")
                    q_text = str(q.get("question") or q.get("prompt") or "")
                    q_multi = bool(q.get("isMultiSelect") or q.get("is_multi_select") or q.get("multiple"))
                    opt_labels = []
                    opt_values = []
                    proto_opts = []
                    for o_idx, o in enumerate(q.get("options") or ()):
                        if o is None:
                            continue
                        if isinstance(o, dict):
                            oid = str(o.get("id") or o.get("value") or o.get("text") or f"opt-{o_idx}")
                            otext = str(o.get("text") or o.get("label") or oid)
                            opt_labels.append(otext)
                            opt_values.append(oid)
                            proto_opts.append({"id": oid, "text": otext})
                        else:
                            s = str(o)
                            opt_labels.append(s)
                            opt_values.append(s)
                            proto_opts.append({"id": s, "text": s})
                    questions.append({
                        "id": qid,
                        "header": str(q.get("header") or ""),
                        "prompt": q_text,
                        "options": opt_labels,
                        "optionValues": opt_values,
                        "multiple": q_multi,
                        "allowOther": True,
                        "required": True,
                    })
                    question_meta.append({
                        "id": qid,
                        "question": q_text,
                        "isMultiSelect": q_multi,
                        "options": proto_opts,
                        "optionIds": set(opt_values),
                    })
                aq_hash = hashlib.sha256(
                    json.dumps(questions, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
                ).hexdigest()[:8]
                req_id = f"step-{idx}-{aq_hash}"
                if req_id in self._answered_waiting_ids:
                    continue
                active_req_ids.add(req_id)
                if req_id in self.pending_requests:
                    continue
                raw_meta = {
                    "stepIndex": idx,
                    "trajectoryId": self._trajectory_id,
                    "stepType": stype,
                    "step": step,
                    "requestedInteraction": req_inter,
                    "isAskQuestion": True,
                    "questionMeta": question_meta,
                }
                choices = [
                    {"id": "submit", "label": tr("提交回答", "Submit")},
                    {"id": "cancel", "label": tr("取消", "Cancel")},
                ]
                self.request(req_id, raw_meta, "Answer", "", choices, questions=questions, submit_choice="submit", skip_choice="cancel")
                self.diag_record("permission.requested", tool="AskUserQuestion", request=req_id,
                                 submission=turn_submission, phase="requested", result="pending",
                                 site=self._diag_site_name("cli"))
            else:
                desc = self._build_approval_descriptor(idx, step, stype, tool_name, args, req_inter)
                req_id = desc["reqId"]
                if req_id in self._answered_waiting_ids:
                    continue
                active_req_ids.add(req_id)
                if req_id in self.pending_requests:
                    continue
                raw_meta = {
                    "stepIndex": idx,
                    "trajectoryId": self._trajectory_id,
                    "stepType": stype,
                    "step": step,
                    "requestedInteraction": req_inter,
                    "isAskQuestion": False,
                    "commandLine": desc["commandLine"],
                    "fingerprint": desc["fingerprint"],
                    "validChoices": desc["validChoices"],
                }
                self.request(req_id, raw_meta, desc["title"], desc["body"], desc["choices"])
                self.diag_record("permission.requested", tool=tool_name, request=req_id,
                                 submission=turn_submission, phase="requested", result="pending",
                                 site=self._diag_site_name("cli"))
        for existing_id in list(self.pending_requests):
            if existing_id.startswith("step-") and existing_id not in active_req_ids:
                self.answered(existing_id)

    def _build_cascade_config(self):
        cwd = _normalize_cwd(self.config.get("cwd"))
        model = self.data.get("model") or ""
        effort = self.data.get("effort") or ""
        moa = self._model_aliases.get((model, effort)) or self._model_aliases.get((model, "")) or {}
        perm = self.data.get("permission") or self._saved_permission()
        plan_mode = bool(self.data.get("planMode"))
        browser_cfg = self.config.get("browserConfig") or ""

        if perm == FULL_ACCESS:
            preset = "AGENT_PERMISSION_PRESET_TURBO"
            auto_exec = "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER"
            grants = {
                "allow": [
                    "read_file(*)", "write_file(*)", "command(*)", "unsandboxed(*)",
                    "mcp(*)", "read_url(*)", "download_url(*)", "execute_url(*)",
                ],
            }
        elif perm == "accept-edits":
            preset = "AGENT_PERMISSION_PRESET_DEFAULT"
            auto_exec = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
            grants = {
                "allow": [f"read_file({cwd})", f"write_file({cwd})"],
                "ask": ["command(*)"],
            }
        else:
            preset = "AGENT_PERMISSION_PRESET_REQUEST_REVIEW"
            auto_exec = "CASCADE_COMMANDS_AUTO_EXECUTION_OFF"
            grants = {
                "allow": [f"read_file({cwd})"],
                "ask": ["command(*)", "write_file(*)"],
            }

        planner = {
            "requestedModel": moa,
            "toolConfig": {
                "autoAllowAllInteractions": False,
                "permissionConfig": {
                    "permissionsV2": True,
                    "effectivePermissionPreset": preset,
                    "effectiveGrants": grants,
                },
                "runCommand": {
                    "enableTerminalSandbox": False,
                    "autoCommandConfig": {
                        "autoExecutionPolicy": auto_exec,
                    },
                },
            },
        }
        if plan_mode:
            planner["agenticModeConfig"] = {"useSlashPlan": True}
        cfg = {"plannerConfig": planner}
        agent_spec = {
            "builtinAgent": {
                "defaultAgent": {
                    "isInteractive": True,
                    "surface": "AGENT_SURFACE_CLI",
                    "planExecute": plan_mode,
                }
            }
        }
        return cfg, agent_spec

    def _build_media_items(self, image_paths):
        media_list = []
        for path_str in image_paths or ():
            p = pathlib.Path(path_str)
            if not p.is_file():
                continue
            mime = mimetypes.guess_type(str(p))[0] or "image/png"
            raw = p.read_bytes()
            media_list.append({
                "mimeType": mime,
                "inlineData": base64.b64encode(raw).decode("ascii"),
                "uri": f"file://{p}",
            })
        return media_list

    def prompt(self, p):
        cascade_id = self.config.get("nativeId")
        if not cascade_id:
            raise Rejected(tr("原生会话尚未建立", "Native session not established"))
        text_body = str(p.get("text") or "")
        skills = p.get("skills") or []
        if skills:
            skill_prefix = " ".join(f"/{s}" for s in skills if isinstance(s, str) and s.strip())
            if skill_prefix:
                text_body = f"{skill_prefix}\n{text_body}" if text_body else skill_prefix
        items = [{"text": text_body}] if text_body else []
        media = self._build_media_items(p.get("images"))
        cascade_cfg, agent_spec = self._build_cascade_config()
        steer = bool(p.get("steer"))
        running = bool(self.data.get("running"))
        req_body = {
            "cascadeId": cascade_id,
            "items": items,
            "cascadeConfig": cascade_cfg,
            "customAgentSpec": agent_spec,
            "clientMessageId": p["submissionId"],
        }
        if media:
            req_body["media"] = media
        if running:
            req_body["deliveryStrategy"] = (
                "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION" if steer else "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE"
            )
        sub_id = str(p.get("submissionId") or "").strip()
        display_text = str(p.get("text") or "").strip() or (tr("[图片]", "[Image]") if p.get("images") else text_body.strip())
        with self.lock:
            pre_stream_seq = self._stream_seq
            if sub_id:
                self._submitted_payloads[sub_id] = {
                    "items": list(items),
                    "media": list(media),
                    "text": display_text,
                    "wireText": text_body.strip(),
                    "steer": steer,
                    "clientMessageId": sub_id,
                }
                while len(self._submitted_payloads) > 32:
                    self._submitted_payloads.pop(next(iter(self._submitted_payloads)))
        prompt_rpc_started = time.monotonic()
        try:
            self.gateway.api.unary("SendUserCascadeMessage", req_body, timeout=30)
        except AgyNativeError as exc:
            self._record_rpc_write(prompt_rpc_started, "failed", exc, submission=sub_id)
            if exc.status in (400, 404, 422):
                with self.lock:
                    if sub_id:
                        self._submitted_payloads.pop(sub_id, None)
                raise Rejected(str(exc)) from exc
            raise
        except Exception as exc:
            self._record_rpc_write(prompt_rpc_started, "failed", exc, submission=sub_id)
            raise
        self._record_rpc_write(prompt_rpc_started, "ok", submission=sub_id)
        emit_watch = False
        accepted_now = True
        with self.lock:
            already_observed = bool(sub_id and (sub_id in self._observed_submissions or sub_id in self.rows))
            already_settled = (
                already_observed
                and self._stream_seq > pre_stream_seq
                and self._last_stream_running is False
                and self._fully_idle
            )
            if running and sub_id and not already_observed:
                accepted_now = False
                self._in_flight_user_messages[sub_id] = {
                    "id": sub_id,
                    "text": display_text,
                    "wireText": text_body.strip(),
                    "steer": steer,
                    "sentAt": time.monotonic(),
                }
                self._rebuild_queue_locked()
            if not already_settled and not self.data.get("running"):
                self.data["running"] = True
                self.touch()
                self.seq += 1
                self.delivery_wake.set()
                emit_watch = True
        if emit_watch:
            self._emit_watch()
        return accepted_now

    def answer(self, p):
        req_id = str(p.get("id") or "")
        choice = str(p.get("choice") or "")
        with self.lock:
            raw = self.pending_requests.get(req_id)
            if not isinstance(raw, dict):
                raise Rejected(tr("审批不存在或已过期", "Approval request does not exist or has expired"))
            if not raw.get("isAskQuestion"):
                valid_choices = raw.get("validChoices") or set()
                if valid_choices and choice not in valid_choices:
                    raise Rejected(tr("审批选项不被当前策略允许", "Selected approval choice is not allowed by current policy"))
            step_index = raw["stepIndex"]
            answer_submission = self._turn_id_for_step_locked(step_index) or None
            live_step = self._steps.get(step_index)
            if not isinstance(live_step, dict) or live_step.get("status") != "CORTEX_STEP_STATUS_WAITING":
                self._sync_waiting_requests_locked()
                raise Rejected(tr("审批不存在或已过期", "Approval request does not exist or has expired"))
            if not raw.get("isAskQuestion") and raw.get("fingerprint") is not None:
                l_stype = str(live_step.get("type") or "")
                l_tool, l_args, _ = _parse_tool_call_args(live_step)
                l_inter = live_step.get("requestedInteraction") if isinstance(live_step.get("requestedInteraction"), dict) else {}
                l_desc = self._build_approval_descriptor(step_index, live_step, l_stype, l_tool, l_args, l_inter)
                if l_desc["reqId"] != req_id:
                    self._sync_waiting_requests_locked()
                    raise Rejected(tr("审批目标已变化，请重新确认", "Approval target changed; please review again"))
        traj_id = raw.get("trajectoryId") or self._trajectory_id
        stype = raw.get("stepType") or ""
        step = raw.get("step") if isinstance(raw.get("step"), dict) else {}
        answers = p.get("answers") if isinstance(p.get("answers"), dict) else {}
        cascade_id = self.config.get("nativeId")

        req_inter = raw.get("requestedInteraction") if isinstance(raw.get("requestedInteraction"), dict) else {}
        interaction = {"trajectoryId": traj_id, "stepIndex": step_index}
        if raw.get("isAskQuestion") or stype == "CORTEX_STEP_TYPE_ASK_QUESTION":
            if choice == "cancel":
                interaction["askQuestion"] = {"cancelled": True}
            else:
                q_metas = raw.get("questionMeta") or []
                responses = []
                if q_metas:
                    for qm in q_metas:
                        qid = qm["id"]
                        raw_vals = answers.get(qid)
                        vals = raw_vals if isinstance(raw_vals, list) else ([] if raw_vals is None else [raw_vals])
                        selected_ids = []
                        write_in_parts = []
                        known_ids = qm.get("optionIds") or set()
                        for v in vals:
                            s = str(v)
                            if s.startswith("\u0000raw:"):
                                write_in_parts.append(s[5:])
                            elif known_ids and s not in known_ids:
                                write_in_parts.append(s)
                            elif s:
                                selected_ids.append(s)
                        write_in = "\n".join(p for p in write_in_parts if p)
                        entry = {
                            "question": qm["question"],
                            "isMultiSelect": bool(qm.get("isMultiSelect")),
                            "selectedOptionIds": selected_ids,
                            "writeInResponse": write_in,
                            "skipped": not selected_ids and not write_in,
                        }
                        if qm.get("options"):
                            entry["options"] = qm["options"]
                        responses.append(entry)
                else:
                    for q_id, vals in answers.items():
                        selected_ids = []
                        write_in_parts = []
                        for v in (vals if isinstance(vals, list) else [vals]):
                            s = str(v)
                            if s.startswith("\u0000raw:"):
                                write_in_parts.append(s[5:])
                            elif s:
                                selected_ids.append(s)
                        write_in = "\n".join(p for p in write_in_parts if p)
                        responses.append({
                            "question": str(q_id),
                            "selectedOptionIds": selected_ids,
                            "writeInResponse": write_in,
                            "skipped": not selected_ids and not write_in,
                        })
                interaction["askQuestion"] = {"responses": responses, "cancelled": False}
        elif "runCommand" in req_inter and "permission" not in req_inter and "filePermission" not in req_inter:
            allow = choice in ("allow_once", "allow_conversation", "allow_workspace", "allow_always", "allow", "accept", "approve")
            cmd = str(raw.get("commandLine") or "")
            if allow and not cmd:
                raise Rejected(tr("缺少完整命令内容，拒绝确认", "Full command text is missing; refusing approval"))
            interaction["runCommand"] = {
                "confirm": allow,
                "proposedCommandLine": cmd,
                "submittedCommandLine": cmd,
            }
        else:
            allow = choice in ("allow_once", "allow_conversation", "allow_workspace", "allow_always", "allow", "accept", "approve")
            scope_map = {
                "allow_always": "PERMISSION_SCOPE_GLOBAL",
                "allow_workspace": "PERMISSION_SCOPE_WORKSPACE",
                "allow_conversation": "PERMISSION_SCOPE_CONVERSATION",
            }
            scope = scope_map.get(choice, "PERMISSION_SCOPE_ONCE")
            is_file_perm = "filePermission" in req_inter and "permission" not in req_inter
            key = "filePermission" if is_file_perm else "permission"
            payload = {"allow": allow, "scope": scope}
            if is_file_perm:
                fp_spec = req_inter.get("filePermission") if isinstance(req_inter.get("filePermission"), dict) else {}
                abs_uri = fp_spec.get("absolutePathUri")
                if isinstance(abs_uri, str) and abs_uri:
                    payload["absolutePathUri"] = abs_uri
            interaction[key] = payload

        answer_rpc_started = time.monotonic()
        try:
            self.gateway.api.unary(
                "HandleCascadeUserInteraction",
                {"cascadeId": cascade_id, "interaction": interaction},
                timeout=20,
            )
        except AgyNativeError as exc:
            unsupported_kind = exc.status in (400, 422) or str(exc.code or "").lower() in ("invalid_argument", "unimplemented")
            cmd = str(raw.get("commandLine") or "")
            if unsupported_kind and "runCommand" in step and "permission" in interaction and (cmd or not interaction["permission"]["allow"]):
                fallback_inter = {
                    "trajectoryId": traj_id,
                    "stepIndex": step_index,
                    "runCommand": {
                        "confirm": bool(interaction["permission"]["allow"]),
                        "proposedCommandLine": cmd,
                        "submittedCommandLine": cmd,
                    },
                }
                try:
                    self.gateway.api.unary(
                        "HandleCascadeUserInteraction",
                        {"cascadeId": cascade_id, "interaction": fallback_inter},
                        timeout=20,
                    )
                except Exception as fallback_exc:
                    self._record_rpc_write(answer_rpc_started, "failed", fallback_exc, submission=answer_submission)
                    raise
            else:
                self._record_rpc_write(answer_rpc_started, "failed", exc, submission=answer_submission)
                raise Rejected(str(exc)) from exc
        except Exception as exc:
            self._record_rpc_write(answer_rpc_started, "failed", exc, submission=answer_submission)
            raise
        self._record_rpc_write(answer_rpc_started, "ok", submission=answer_submission)
        with self.lock:
            self._answered_waiting_ids.add(req_id)
        self.answered(req_id)
        answer_tool = "AskUserQuestion" if raw.get("isAskQuestion") else ""
        if not answer_tool:
            raw_step = raw.get("step") if isinstance(raw.get("step"), dict) else {}
            if raw_step:
                answer_tool, _, _ = _parse_tool_call_args(raw_step)
        allow_choice = choice in ("allow_once", "allow_conversation", "allow_workspace", "allow_always", "allow", "accept", "approve", "submit")
        if choice in ("cancel", "deny", "reject"):
            answer_decision = "deny"
        elif choice == "allow_always":
            answer_decision = "allow_always"
        elif choice == "allow_workspace":
            answer_decision = "allow_workspace"
        elif choice == "allow_conversation":
            answer_decision = "allow_session"
        else:
            answer_decision = "allow" if allow_choice else "deny"
        self.diag_record("permission.written", tool=answer_tool, request=req_id,
                         submission=answer_submission, phase="written", result="ok",
                         decision=answer_decision, site=self._diag_site_name("cli"))
        return {}

    def configure(self, p):
        if self.data.get("running"):
            raise Rejected(tr("请等待回合结束再更改设置", "Wait for the current turn to finish before changing settings"))
        models_by_id = {m["id"]: m for m in self.data.get("models") or ()}
        next_model = self.data.get("model") or ""
        next_effort = self.data.get("effort") or ""
        next_perm = self.data.get("permission") or self._saved_permission()
        next_plan = bool(self.data.get("planMode"))

        if p.get("model"):
            if p["model"] not in models_by_id:
                raise Rejected(tr("选项不在原生目录中", "Option is not in the native catalog"))
            next_model = p["model"]
            effs = models_by_id[next_model].get("efforts") or []
            if p.get("effort"):
                if p["effort"] not in effs:
                    raise Rejected(tr("选项不在原生目录中", "Option is not in the native catalog"))
                next_effort = p["effort"]
            elif effs:
                if next_effort not in effs:
                    next_effort = "high" if "high" in effs else effs[0]
            else:
                next_effort = ""
        elif p.get("effort"):
            effs = models_by_id.get(next_model, {}).get("efforts") or []
            if p["effort"] not in effs:
                raise Rejected(tr("选项不在原生目录中", "Option is not in the native catalog"))
            next_effort = p["effort"]

        if p.get("permission"):
            if p["permission"] not in ("default", "accept-edits", FULL_ACCESS):
                raise Rejected(tr("选项不在原生目录中", "Option is not in the native catalog"))
            next_perm = p["permission"]

        if "planMode" in p:
            if not isinstance(p["planMode"], bool):
                raise Rejected(tr("无效规划模式参数", "Invalid plan mode value"))
            next_plan = p["planMode"]

        self.config["selectedModel"] = next_model
        if next_effort:
            self.config["selectedEffort"] = next_effort
        else:
            self.config.pop("selectedEffort", None)
        self.config["selectedPermission"] = next_perm
        self.config["skipPermissions"] = next_perm == FULL_ACCESS
        self.config["selectedPlanMode"] = next_plan
        self.save()
        self.update(
            model=next_model,
            effort=next_effort,
            permission=next_perm,
            planMode=next_plan,
            skipPermissionsActive=(next_perm == FULL_ACCESS),
        )
        self._refresh_metrics()
        return {}

    def stop(self):
        cascade_id = self.config.get("nativeId")
        if not cascade_id:
            return {}
        try:
            self.gateway.api.unary(
                "CancelCascadeInvocation",
                {"cascadeId": cascade_id, "killBackgroundTasks": False},
                timeout=15,
            )
        except AgyNativeError as exc:
            raise Rejected(str(exc)) from exc
        with self.lock:
            self._stop_requested_at = time.monotonic()
            self._pending_drain_attempts.clear()
            self._pending_drain_failed.clear()
            if self.data.get("running") or self._has_local_steered_pending_locked() or self._in_flight_user_messages:
                self._pending_stop_drain_armed = True
            if not self.data.get("running") and not self.pending_requests and self._has_local_steered_pending_locked():
                self._schedule_pending_drain_locked(0.2, shorten=True)
        return {}

    def rename(self, title):
        cascade_id = self.config.get("nativeId")
        clean = str(title or "").strip()
        if not cascade_id or not clean:
            raise Rejected(tr("标题不能为空", "Title cannot be empty"))
        try:
            self.gateway.api.unary(
                "UpdateConversationAnnotations",
                {"cascadeId": cascade_id, "annotations": {"title": clean}},
                timeout=15,
            )
        except AgyNativeError as exc:
            raise Rejected(str(exc)) from exc
        self.update(title=clean)
        return {}

    def refresh(self):
        try:
            self._load_catalog()
        except Exception:
            pass
        cascade_id = self.config.get("nativeId")
        with self.lock:
            need_reconcile = bool(self._uncertain_redelivery_ids)
            step_offset = (max(self._steps.keys()) + 1) if self._steps else 0
        if need_reconcile and cascade_id and self.gateway is not None and self.gateway.api is not None:
            try:
                req = {"cascadeId": cascade_id}
                if step_offset > 0:
                    req["stepOffset"] = step_offset
                resp = self.gateway.api.unary("GetCascadeTrajectorySteps", req, timeout=15)
                batch = resp.get("steps") if isinstance(resp, dict) else None
                if isinstance(batch, list) and batch:
                    with self.lock:
                        for offset_i, step in enumerate(batch):
                            if isinstance(step, dict):
                                idx = step_offset + offset_i
                                self._steps[idx] = step
                                self._project_step_locked(idx, step)
            except Exception:
                pass
        with self.lock:
            if (self._pending_stop_drain_armed or self._fully_idle) and self._pending_drain_failed and not self.data.get("running") and not self.pending_requests:
                target = self._find_local_steered_pending_locked()
                if target and target[1] in self._pending_drain_failed:
                    self._pending_drain_attempts.pop(target[1], None)
                    self._pending_drain_failed.pop(target[1])
                    self._schedule_pending_drain_locked(0.05, shorten=True)
            wake_subs = self._has_active_subagent_locked() or self._needs_subagent_slow_poll_locked()
            self.delivery_wake.set()
        if wake_subs:
            self._ensure_subagent_poller(force=True)
        self._refresh_metrics()
        return {}

    def terminal(self):
        native_id = self.config.get("nativeId")
        if not native_id:
            raise Rejected(tr("原生会话尚未建立", "Native session not established"))
        if self.gateway is None or not self.gateway.alive():
            raise Rejected(tr("原生执行宿主已退出", "Native execution host has exited"))
        cwd = _normalize_cwd(self.config.get("cwd"))
        with self.lock:
            model = str(self.data.get("model") or "").strip()
            effort = str(self.data.get("effort") or "").strip()
            perm = self.data.get("permission") or self._saved_permission()
            plan_mode = bool(self.data.get("planMode"))
            has_effort_alias = bool(model and effort and (model, effort) in self._model_aliases)
        argv = ["agy", "--server", "-r", native_id]
        if model:
            cli_model = f"{model}-{effort}" if has_effort_alias else model
            argv.extend(["--model", cli_model])
        if effort:
            argv.extend(["--effort", effort])
        if plan_mode:
            argv.extend(["--mode", "plan"])
        elif perm == "accept-edits":
            argv.extend(["--mode", "accept-edits"])
        if perm == FULL_ACCESS:
            argv.append("--dangerously-skip-permissions")
        instance_id = hashlib.sha256(f"{AGY_NATIVE_PROTOCOL}:{native_id}".encode("utf-8")).hexdigest()[:32]
        return {
            "argv": argv,
            "cwd": cwd,
            "nativeId": native_id,
            "instanceId": instance_id,
        }

    def read_subagent(self, agent_id, after=None):
        with self.lock:
            self.touch()
            agent = self.subagents.get(agent_id)
            if agent is None:
                raise Rejected(tr("子代理不存在", "Subagent not found"))
            summary = {k: v for k, v in agent.items() if k != "messages"}
            cached = self._subagent_cache.get(agent_id)

        summary_sig = None
        expected_steps = 0
        wake_poller = False
        if self.gateway is not None and self.gateway.api is not None:
            summaries = self.gateway.get_trajectory_summaries(min_interval=0.35, force=(after is None), timeout=5.0)
            s_info = summaries.get(agent_id) if isinstance(summaries, dict) else None
            if isinstance(s_info, dict):
                _, worker_set, _, _, _ = self._swarm_state()
                with self.lock:
                    child_st = self._apply_subagent_summary_locked(agent_id, s_info, worker_set=worker_set, now=time.monotonic())
                    fresh_agent = self.subagents.get(agent_id)
                    if fresh_agent is not None:
                        summary = {k: v for k, v in fresh_agent.items() if k != "messages"}
                    wake_poller = child_st in ("running", "in_progress", "pending") or self._needs_subagent_slow_poll_locked()
                expected_steps = int(s_info.get("stepCount") or 0)
                last_mod = str(s_info.get("lastModifiedTime") or "")
                if last_mod:
                    summary_sig = (
                        str(s_info.get("status") or ""),
                        expected_steps,
                        last_mod,
                        bool(s_info.get("killed")),
                        str(s_info.get("latestExecutorTerminationReason") or ""),
                        bool(s_info.get("waitingSteps")),
                        bool(s_info.get("notFullyIdle")),
                        bool(s_info.get("hasRunningSubagents")),
                        int(s_info.get("backgroundTaskCount") or 0),
                    )
        if wake_poller:
            self._ensure_subagent_poller(wake=True)

        agent_status = (summary.get("status"), summary.get("nativeStatus"))
        if (
            cached is not None
            and cached.get("complete")
            and summary_sig is not None
            and cached.get("summary_sig") == summary_sig
        ):
            with self.lock:
                entry = self._subagent_cache.get(agent_id)
                if entry is not None and entry.get("agent_status") != agent_status:
                    entry["rev"] += 1
                    entry["agent_status"] = agent_status
                rev = entry["rev"] if entry is not None else cached["rev"]
            if after is not None and after == rev:
                return {"unchanged": True, "revision": rev}
            return {
                "agent": summary,
                "messages": [dict(m) for m in cached["messages"]],
                "revision": rev,
                "cli": self.data.get("cli", ""),
                "receipts": dict(self.config.get("receipts", {})),
                "inputEvidenceProtocol": self.input_evidence_protocol,
            }

        raw_steps = None
        complete = False
        if self.gateway is not None and self.gateway.api is not None:
            try:
                loaded = []
                offset = 0
                pages = 0
                fetch_ok = False
                while pages < 64:
                    req_steps = {"cascadeId": agent_id}
                    if offset > 0:
                        req_steps["stepOffset"] = offset
                    steps_resp = self.gateway.api.unary("GetCascadeTrajectorySteps", req_steps, timeout=12)
                    if not isinstance(steps_resp, dict) or not isinstance(steps_resp.get("steps"), list):
                        break
                    fetch_ok = True
                    batch = steps_resp["steps"]
                    if not batch:
                        break
                    loaded.extend(batch)
                    offset = len(loaded)
                    pages += 1
                    if expected_steps > 0:
                        if offset >= expected_steps:
                            break
                    elif len(batch) < 200:
                        break
                if fetch_ok:
                    raw_steps = loaded
                    complete = expected_steps <= 0 or len(raw_steps) >= expected_steps
            except Exception:
                raw_steps = None

        if isinstance(raw_steps, list):
            sig = hashlib.sha256(
                json.dumps(raw_steps, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
            ).digest()
            if cached is not None and cached["sig"] == sig:
                with self.lock:
                    entry = self._subagent_cache.get(agent_id)
                    if entry is not None and entry["sig"] == sig:
                        entry["summary_sig"] = summary_sig
                        entry["complete"] = complete
                        if entry.get("agent_status") != agent_status:
                            entry["rev"] += 1
                            entry["agent_status"] = agent_status
                        rev = entry["rev"]
                    else:
                        rev = cached["rev"]
                if after is not None and after == rev:
                    return {"unchanged": True, "revision": rev}
                return {
                    "agent": summary,
                    "messages": [dict(m) for m in cached["messages"]],
                    "revision": rev,
                    "cli": self.data.get("cli", ""),
                    "receipts": dict(self.config.get("receipts", {})),
                    "inputEvidenceProtocol": self.input_evidence_protocol,
                }
            projected = {}
            with self.lock:
                for idx, step in enumerate(raw_steps):
                    if isinstance(step, dict):
                        try:
                            self._project_step_locked(idx, step, out_rows=projected, is_child=True)
                        except Exception as exc:
                            self.diagnostic(f"project-subagent-{agent_id}-{idx}", exc)
                msgs = list(projected.values())
                if agent_id in self.subagents and int(self.subagents[agent_id].get("messageCount") or 0) != len(msgs):
                    self.subagent(agent_id, messageCount=len(msgs))
                fresh = self.subagents.get(agent_id)
                if fresh is not None:
                    summary = {k: v for k, v in fresh.items() if k != "messages"}
                prev_cached = self._subagent_cache.get(agent_id)
                rev = (prev_cached["rev"] + 1) if prev_cached is not None else 1
                self._subagent_cache[agent_id] = {
                    "sig": sig,
                    "rev": rev,
                    "messages": msgs,
                    "summary_sig": summary_sig,
                    "complete": complete,
                    "agent_status": (summary.get("status"), summary.get("nativeStatus")),
                }
            return {
                "agent": summary,
                "messages": [dict(m) for m in msgs],
                "revision": rev,
                "cli": self.data.get("cli", ""),
                "receipts": dict(self.config.get("receipts", {})),
                "inputEvidenceProtocol": self.input_evidence_protocol,
            }
        if cached is not None and after is None:
            rev = cached["rev"]
            return {
                "agent": summary,
                "messages": [dict(m) for m in cached["messages"]],
                "revision": rev,
                "cli": self.data.get("cli", ""),
                "receipts": dict(self.config.get("receipts", {})),
                "inputEvidenceProtocol": self.input_evidence_protocol,
            }
        raise Rejected(tr("暂时无法读取子代理详情，请重试", "Temporarily unable to read subagent details; please retry"))

    def _action(self, name, data):
        if name == "turn-diff":
            return self._action_turn_diff(data)
        if name == "revert-preview":
            return self._action_revert_preview(data)
        if name == "revert":
            return self._action_revert(data)
        if name == "fork":
            return self._action_fork(data)
        return super()._action(name, data)

    def _action_turn_diff(self, data):
        cascade_id = self.config.get("nativeId")
        if not cascade_id:
            raise Rejected(tr("原生会话尚未建立", "Native session not established"))
        step_index = data.get("stepIndex")
        if not isinstance(step_index, int):
            with self.lock:
                step_index = max(self._steps.keys(), default=0)
        body = {
            "conversationId": cascade_id,
            "stepIndex": step_index,
            "statsOnly": bool(data.get("statsOnly", False)),
        }
        if isinstance(data.get("fileUris"), list):
            body["fileUris"] = [str(u) for u in data["fileUris"]]
        try:
            return {"turnDiff": self.gateway.api.unary("GetTurnDiff", body, timeout=20)}
        except AgyNativeError as exc:
            raise Rejected(str(exc)) from exc

    def _action_revert_preview(self, data):
        cascade_id = self.config.get("nativeId")
        step_index = data.get("stepIndex")
        if not cascade_id or not isinstance(step_index, int):
            raise Rejected(tr("无效回滚步骤", "Invalid revert step index"))
        try:
            return {"revertPreview": self.gateway.api.unary("GetRevertPreview", {"cascadeId": cascade_id, "stepIndex": step_index}, timeout=20)}
        except AgyNativeError as exc:
            raise Rejected(str(exc)) from exc

    def _action_revert(self, data):
        if self.data.get("running"):
            raise Rejected(tr("请等待回合结束后再回滚", "Wait for active turn to finish before reverting"))
        cascade_id = self.config.get("nativeId")
        step_index = data.get("stepIndex")
        if not cascade_id or not isinstance(step_index, int):
            raise Rejected(tr("无效回滚步骤", "Invalid revert step index"))
        try:
            self.gateway.api.unary(
                "RevertToCascadeStep",
                {
                    "cascadeId": cascade_id,
                    "stepIndex": step_index,
                    "conversationOnly": bool(data.get("conversationOnly", False)),
                },
                timeout=30,
            )
            return {"revertedToStep": step_index}
        except AgyNativeError as exc:
            raise Rejected(str(exc)) from exc

    def _action_fork(self, data):
        cascade_id = self.config.get("nativeId")
        step_index = data.get("stepIndex")
        if not cascade_id or not isinstance(step_index, int):
            raise Rejected(tr("无效分叉步骤", "Invalid fork step index"))
        cwd = _normalize_cwd(self.config.get("cwd"))
        try:
            resp = self.gateway.api.unary(
                "ForkConversation",
                {
                    "sourceCascadeId": cascade_id,
                    "forkAtStepIndex": step_index,
                    "sourceWorkspaceUris": [f"file://{cwd}"],
                },
                timeout=30,
            )
            return {"fork": resp}
        except AgyNativeError as exc:
            raise Rejected(str(exc)) from exc

    def _refresh_metrics(self):
        with self.lock:
            ctx = self._context_usage if isinstance(self._context_usage, dict) else {}
            usages = list(self._step_usages.values())
            model_id = self.data.get("model") or ""
            effort = self.data.get("effort") or ""
            ph_map = dict(self._placeholder_to_model_id)

        est_used = int(ctx.get("estimatedTokensUsed") or 0)
        max_ctx = int(ctx.get("maxContextTokens") or 0)
        tot_uncached = 0
        tot_read = 0
        tot_cost = 0.0
        has_cost = False
        seen_msg_ids = set()

        for u in usages:
            if not isinstance(u, dict):
                continue
            mid_key = u.get("messageId") or u.get("responseId")
            if mid_key:
                if mid_key in seen_msg_ids:
                    continue
                seen_msg_ids.add(mid_key)
            inp = int(u.get("inputTokens") or 0)
            c_read = int(u.get("cacheReadTokens") or 0)
            out = int(u.get("responseOutputTokens") or u.get("outputTokens") or 0)
            reason = int(u.get("thinkingOutputTokens") or 0)
            if inp + c_read + out + reason <= 0:
                continue
            tot_uncached += inp
            tot_read += c_read
            raw_m = str(u.get("model") or "")
            eff_model = ph_map.get(raw_m) or (f"{model_id}-{effort}" if effort else model_id)
            if eff_model:
                cache_key = (eff_model, inp, c_read, out, reason)
                if cache_key in self._usage_price_cache:
                    c_val = self._usage_price_cache[cache_key]
                else:
                    if _lookup_model_rate(eff_model) is not None:
                        priced = _price_record({
                            "model": eff_model,
                            "uncachedInputTokens": inp,
                            "cachedInputTokens": c_read,
                            "cacheCreationTokens": 0,
                            "outputTokens": out,
                            "reasoningTokens": reason,
                        })
                        c_val = number(priced.get("costUsd"))
                    else:
                        c_val = None
                    if len(self._usage_price_cache) >= 4096:
                        self._usage_price_cache.clear()
                    self._usage_price_cache[cache_key] = c_val
                if c_val is not None:
                    tot_cost += c_val
                    has_cost = True

        rows = []
        if est_used > 0:
            full_model = f"{model_id}-{effort}" if effort else model_id
            win = max_ctx if max_ctx > 0 else (agy_model_context_window(full_model) or 512_000)
            rows += context(est_used, win)
        if tot_uncached + tot_read > 0:
            rows += cache_ratio(tot_read, tot_uncached + tot_read, tr("累计 · 输入缓存命中", "Total · input cache hit"))
        if has_cost:
            rows += _estimated_cost_rows(tot_cost)
        self.update(metrics=rows)
