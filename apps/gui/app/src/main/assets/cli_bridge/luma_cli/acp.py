import json
import re
import threading
import time
import uuid
from .base import Session, item, text, image_blocks, parse_ts_ms
from .i18n import tr
from .transport import Rejected
from .metrics import acp_usage
from .media import display_content, display_object, display_tool_output, format_diff_block, is_json_fallback_output
from .task_plan import build_task_plan, parse_acp_plan

def _now_ms():
    return int(time.time() * 1000)

def _single_line_json_dict(value):
    if isinstance(value, dict):
        return json.dumps(value, ensure_ascii=False), dict(value)
    if isinstance(value, str):
        s = value.strip()
        if s.startswith("{"):
            try:
                parsed = json.loads(s)
            except ValueError:
                parsed = None
            if isinstance(parsed, dict):
                return json.dumps(parsed, ensure_ascii=False), parsed
    return "", None

def _format_permission_diff(block):
    return format_diff_block(block)

class AcpSession(Session):
    input_evidence_protocol = 1
    argv = ["dsh", "--profile", "acp"]
    supports_forms = False
    permission_categories = ("mode",)
    desired_model_on_create = False
    prompt_wait_timeout = 86400
    replay_release = False
    release_empty = False

    def release_mode(self):
        caps = getattr(self, "native_caps", {})
        can_attach = caps.get("loadSession") or "resume" in caps.get("sessionCapabilities", {}) or "resume" in caps.get("session_capabilities", {})
        if not self.replay_release or not can_attach or not self.data.get("historyReady"):
            return None
        if not self.release_empty and not any(r.get("role") == "user" and r.get("origin") != "local" for r in self.rows.values()):
            return None
        return "process"

    def session_attach_method(self, native, caps):
        return "session/load" if caps.get("loadSession") else "session/resume"

    def _take_preauthenticated_acp(self):
        return None

    def connect(self):
        self.update(historyReady=False, taskPlan=None)
        self.options = []
        self.chunk_kind = None
        self.chunk_id = None
        self.current_submission = None
        self.echoed_user_submission = False
        self.pending_echo_submissions = []
        self.preexisting_tool_ids = set()
        preauth = self._take_preauthenticated_acp()
        if preauth is not None:
            info = preauth
            self.initialize_info = info
            if info.get("protocolVersion") != 1: raise Rejected(tr("不兼容的 ACP 版本", "Incompatible ACP version"))
            caps = info.get("agentCapabilities", {})
            meta = info.get("_meta", {})
            self.native_caps = caps
            self.commands = meta.get("availableCommands", [])
        else:
            self.start(self.argv)
            client_caps = {"fs": {"readTextFile": False, "writeTextFile": False}, "terminal": False}
            if self.supports_forms: client_caps["elicitation"] = {"form": {}}
            info = self.call("initialize", {"protocolVersion": 1, "clientInfo": {"name": "luma", "version": "1"},
                                            "clientCapabilities": client_caps})
            self.initialize_info = info
            if info.get("protocolVersion") != 1: raise Rejected(tr("不兼容的 ACP 版本", "Incompatible ACP version"))
            caps = info.get("agentCapabilities", {})
            meta = info.get("_meta", {})
            self.native_caps = caps
            self.commands = meta.get("availableCommands", [])
            self.authenticate(info)
        args = {"cwd": self.config["cwd"], "mcpServers": []}
        native = self.config.get("nativeId")
        if native:
            args["sessionId"] = native
            method = self.session_attach_method(native, caps)
            if method == "session/resume" and "resume" not in caps.get("sessionCapabilities", {}) and "resume" not in caps.get("session_capabilities", {}):
                raise Rejected(tr("此 CLI 未提供原生会话恢复", "This CLI does not support native session resume"))
        else:
            if self.config.get("creationUnknown"):
                raise Rejected(tr("上次原生创建结果未知；请从 CLI 会话列表取得原 ID 后接入，不能自动再建", "Previous native session creation result is unknown; attach using the original ID from CLI session list instead of recreating"))
            self.config["creationUnknown"] = True; self.save()
            method = "session/new"
        self._acp_restoring = bool(native)
        try:
            result = self.call(method, args)
            self.finish_chunk()
        except Rejected:
            if not native: self.config["creationUnknown"] = False; self.save()
            raise
        finally:
            self._acp_restoring = False
        self.chunk_id = self.chunk_kind = None
        ident = result.get("sessionId", native)
        if not ident or (native and ident != native): raise Rejected(tr("ACP 返回了不同会话身份", "ACP returned a mismatched session identity"))
        self.config["creationUnknown"] = False
        self.update(nativeId=ident)
        self.apply_options(result.get("configOptions", []))
        if self.desired_model_on_create and not native and self.config.get("model"):
            self.configure({"model": self.config["model"]})
        self.update(connected=not getattr(self, "defer_connected", False), capabilities={"queue": False, "steer": False, "stop": True,
                    "images": caps.get("promptCapabilities", {}).get("image", False), "skills": False,
                    "compact": any(c.get("name") == "compact" for c in self.commands)})
        self.apply_commands(self.commands)
        if not getattr(self, "defer_connected", False):
            self.update(historyReady=True)

    def authenticate(self, info):
        pass

    @staticmethod
    def flatten(options):
        result = []
        for o in options:
            if "options" in o: result += AcpSession.flatten(o["options"])
            elif "value" in o: result.append(o)
        return result

    def apply_options(self, options):
        previous_model = self.data["model"]
        self.options = options
        models = self.data["models"]
        efforts = []
        for o in options:
            if o.get("type") != "select": continue
            values = self.flatten(o.get("options", []))
            cat = o.get("category", o["id"])
            if cat == "model":
                models = [{"id": v["value"], "label": v.get("name", v["value"]), "supportsImages": self.native_caps.get("promptCapabilities", {}).get("image", False), "efforts": []} for v in values]
                self.update(model=o.get("currentValue", ""))
            elif cat in ("thought_level", "reasoning_effort"):
                efforts = [v["value"] for v in values]; self.update(effort=o.get("currentValue", ""))
        groups = self.permission_options()
        if groups:
            permissions = []
            for group in groups:
                for value in self.flatten(group.get("options", [])):
                    row = {"id": value["value"], "label": value.get("name", value["value"]), "description": value.get("description", "")}
                    if len(groups) > 1:
                        row.update(configId=group["id"], configName=group.get("name", group["id"]), selected=value["value"] == group.get("currentValue"))
                    permissions.append(row)
            self.update(permission=groups[0].get("currentValue", ""), permissions=permissions)
        if previous_model and self.data["model"] != previous_model: self.invalidate_context()
        for m in models: m["efforts"] = efforts if m["id"] == self.data["model"] else []
        self.update(models=models, **({"effort": ""} if not efforts else {}))

    def permission_options(self):
        return [o for o in getattr(self, "options", []) if o.get("type") == "select" and o.get("category", o.get("id")) in self.permission_categories]

    def permission_option(self, value, config_id=None):
        candidates = [o for o in self.permission_options()
                      if (config_id is None or o["id"] == config_id)
                      and value in {v["value"] for v in self.flatten(o.get("options", []))}]
        if not candidates:
            raise Rejected(tr("选项不在原生目录中", "Option is not in the native catalog"))
        if len(candidates) != 1:
            raise Rejected(tr("请选择具体模式组中的选项", "Select the option within its specific mode group"))
        return candidates[0]

    def apply_commands(self, commands):
        self.commands = commands
        self.update(capabilities={**self.data["capabilities"], "compact": any(c.get("name") == "compact" for c in commands)})

    @staticmethod
    def form_option_pairs(v):
        if v.get("type") == "boolean": return [("true", "true"), ("false", "false")]
        source = v.get("items", {}) if v.get("type") == "array" else v
        if "enum" in source:
            pairs = [(str(x), x) for x in source["enum"]]
        else:
            pairs = []
            for o in source.get("oneOf", source.get("anyOf", [])):
                if "const" not in o: continue
                raw = o["const"]
                title = o.get("title")
                label = title.strip() if isinstance(title, str) and title.strip() else str(raw)
                pairs.append((label, raw))
        if len({label for label, _ in pairs}) < len(pairs):
            pairs = [(f"{label} ({raw})" if str(raw) != label else label, raw) for label, raw in pairs]
        return pairs

    @classmethod
    def form_options(cls, v):
        return [label for label, _ in cls.form_option_pairs(v)]

    @classmethod
    def _has_companion_other(cls, props, key):
        other = props.get(key + "_other")
        return (isinstance(other, dict) and other.get("type") == "string"
                and other.get("title") == "Other" and not cls.form_option_pairs(other))

    def _acp_time(self, params=None):
        params = params or {}
        meta = params.get("_meta")
        if not isinstance(meta, dict): meta = {}
        update = params.get("update") or {}
        ts = parse_ts_ms(meta.get("agentTimestampMs") or update.get("timestampMs") or update.get("timestamp"))
        if ts or meta.get("isReplay") or getattr(self, "_acp_restoring", False) or getattr(self, "replaying_history", False):
            return ts
        return _now_ms()

    def event(self, e):
        method, p = e.get("method"), e.get("params", {})
        native = self.data["nativeId"] or self.config.get("nativeId", "")
        if native and p.get("sessionId") and p["sessionId"] != native: return
        if self.supports_forms and method == "elicitation/create" and "id" in e:
            schema = p.get("requestedSchema", {})
            props = schema.get("properties", {})
            if p.get("mode", "form") != "form" or schema.get("type") != "object" or any(
                    not isinstance(v, dict) or v.get("type") not in ("string", "array", "boolean", "integer", "number")
                    for v in props.values()):
                self.peer.send({"jsonrpc": "2.0", "id": e["id"], "error": {"code": -32602, "message": "Unsupported elicitation schema"}})
                return
            folded_others = {key + "_other" for key in props if self._has_companion_other(props, key)}
            required_list = schema.get("required")
            questions = []
            for key, v in props.items():
                if key in folded_others: continue
                options = self.form_options(v)
                has_other = (key + "_other") in folded_others
                required = (key in required_list) if isinstance(required_list, list) else True
                questions.append({
                    "id": key,
                    "header": v.get("title", key),
                    "prompt": v.get("description", v.get("title", key)),
                    "options": options,
                    "multiple": v.get("type") == "array",
                    "secret": v.get("format") == "password",
                    "allowOther": has_other or not options,
                    "required": required,
                })
            self.request(str(e["id"]), e, "Answer", p.get("message", ""),
                         [{"id": "accept", "label": tr("提交", "Submit")}, {"id": "decline", "label": tr("不回答", "Decline")}, {"id": "cancel", "label": tr("终止提问", "Cancel")}],
                         questions, submit_choice="accept", skip_choice="decline")
            return
        if method == "session/update":
            u = p["update"]; kind = u.get("sessionUpdate")
            ts = self._acp_time(p)
            if kind in ("agent_message_chunk", "agent_thought_chunk", "user_message_chunk"):
                role = {"agent_message_chunk": "assistant", "agent_thought_chunk": "reasoning", "user_message_chunk": "user"}[kind]
                if self.chunk_kind != kind:
                    self.finish_chunk(end_ms=ts)
                    bind_current = False
                    matched_echo = None
                    chunk_text = text(u.get("content")) if kind == "user_message_chunk" else ""
                    with self.lock:
                        if kind == "user_message_chunk" and self.current_submission and not getattr(self, "echoed_user_submission", False):
                            existing = self.rows.get(self.current_submission, {})
                            local_text = existing.get("text", "") if existing.get("role") == "user" else ""
                            if not local_text or not chunk_text or local_text.startswith(chunk_text) or chunk_text.startswith(local_text):
                                bind_current = True
                        if not bind_current and kind == "user_message_chunk":
                            pending_echoes = getattr(self, "pending_echo_submissions", None)
                            if pending_echoes:
                                for cand_id in list(pending_echoes):
                                    existing = self.rows.get(cand_id, {})
                                    local_text = existing.get("text", "") if existing.get("role") == "user" else ""
                                    if not local_text or not chunk_text or local_text.startswith(chunk_text) or chunk_text.startswith(local_text):
                                        matched_echo = cand_id
                                        pending_echoes.remove(cand_id)
                                        break
                        if bind_current:
                            self.chunk_id = self.current_submission
                        elif matched_echo:
                            self.chunk_id = matched_echo
                        else:
                            self.chunk_id = str(uuid.uuid4())
                        self.chunk_kind = kind
                        if bind_current:
                            self.echoed_user_submission = True
                            prev_ts = self.rows.get(self.chunk_id, {}).get("timestampMs") or ts
                            self.row(item(self.chunk_id, "user", "", origin="native", timestampMs=prev_ts))
                            self.consumed(self.current_submission)
                        elif matched_echo:
                            old_echo = self.rows.pop(self.chunk_id, None)
                            base_echo = old_echo if old_echo is not None else item(self.chunk_id, "user", "")
                            self.row({**base_echo, "text": "", "status": "running", "origin": "native"})
                            self.receipt(matched_echo, "accepted")
                            self.consumed(matched_echo)
                old = self.rows.get(self.chunk_id) or item(self.chunk_id, role, kind="reasoning" if role == "reasoning" else "")
                self.row({**old, "text": old["text"] + text(u.get("content")), "media": old.get("media", []) + self.media(u.get("content")), "status": "running", **({"timestampMs": ts} if ts and not old.get("timestampMs") else {})})
            elif kind in ("tool_call", "tool_call_update"):
                self.finish_chunk(end_ms=ts)
                self.chunk_kind = None
                if kind == "tool_call" and getattr(self, "preexisting_tool_ids", None) is not None:
                    self.preexisting_tool_ids.discard(u["toolCallId"])
                ident = "tool-" + u["toolCallId"]; old = self.rows.get(ident) or item(ident, "tool", tr("工具", "Tool"), kind="tool")
                changes = {}
                if ts and not old.get("timestampMs"): changes["timestampMs"] = ts
                if "title" in u: changes["text"] = u["title"]
                if isinstance(u.get("name"), str) and u["name"]:
                    changes["toolName"] = u["name"]
                elif not old.get("toolName") and kind == "tool_call" and isinstance(u.get("title"), str):
                    cand = u["title"].strip()
                    if cand not in ("Tool", "工具") and re.fullmatch(r"[A-Za-z_][A-Za-z0-9_.:-]{0,63}", cand):
                        changes["toolName"] = cand
                if u.get("kind") is not None: changes["toolKind"] = u["kind"]
                if "rawInput" in u: changes["input"] = json.dumps(u["rawInput"], ensure_ascii=False)
                if "status" in u:
                    changes["status"] = u["status"]
                    if ts and u["status"] in ("completed", "failed", "cancelled") and not old.get("completedAtMs"):
                        changes["completedAtMs"] = ts
                if "content" in u or "rawOutput" in u:
                    has_content = "content" in u
                    has_raw = "rawOutput" in u
                    media_items = []
                    if has_content:
                        media_items.extend(self.media(u["content"]))
                    if has_raw:
                        raw_out = u["rawOutput"]
                        raw_media = self.media(raw_out) if isinstance(raw_out, list) else (self.media(raw_out.get("content")) if isinstance(raw_out, dict) else [])
                        for res in raw_media:
                            if res not in media_items:
                                media_items.append(res)
                    if media_items or has_content:
                        changes["media"] = media_items
                    if has_content and has_raw:
                        changes["outcome"] = display_tool_output(u["content"], u["rawOutput"])
                    elif has_content:
                        changes["outcome"] = display_tool_output(u["content"], None)
                    else:
                        raw_text = display_tool_output(None, u["rawOutput"])
                        prev_out = old.get("outcome", "")
                        if raw_text and (not prev_out or not is_json_fallback_output(u["rawOutput"], raw_text)):
                            changes["outcome"] = raw_text
                self.row({**old, **changes})
            elif kind == "config_option_update": self.apply_options(u.get("configOptions", []))
            elif kind == "current_mode_update":
                if self.permission_options():
                    try:
                        option = self.permission_option(u["currentModeId"])
                    except Rejected:
                        return
                    option["currentValue"] = u["currentModeId"]
                    self.apply_options(self.options)
                else:
                    self.update(permission=u["currentModeId"])
            elif kind == "available_commands_update":
                self.apply_commands(u.get("availableCommands", []))
            elif kind == "session_info_update" and "title" in u: self.update(title=u["title"])
            elif kind == "plan":
                ok, entries, explanation = parse_acp_plan(u)
                if ok:
                    if not entries:
                        self.set_task_plan(None)
                    else:
                        self.set_task_plan(
                            build_task_plan(
                                "acp",
                                entries,
                                self.current_user_turn_ordinal(),
                                explanation=explanation,
                            )
                        )
            elif kind == "usage_update":
                self.apply_usage(u)
            if self.current_submission and kind in ("user_message_chunk", "agent_message_chunk", "agent_thought_chunk", "tool_call", "tool_call_update"):
                has_luma_submissions = getattr(self, "initialize_info", {}).get("_meta", {}).get("lumaSubmissions", {}).get("protocol") == 1
                can_accept = False
                if kind == "user_message_chunk":
                    can_accept = self.chunk_id == self.current_submission
                elif not has_luma_submissions:
                    if kind == "tool_call_update":
                        can_accept = u.get("toolCallId") not in getattr(self, "preexisting_tool_ids", set())
                    else:
                        can_accept = True
                if can_accept:
                    self.receipt(self.current_submission, "accepted")
                    self.consumed(self.current_submission)
        elif method == "session/request_permission" and "id" in e:
            tool = p.get("toolCall") if isinstance(p.get("toolCall"), dict) else {}
            call_id = tool.get("toolCallId")
            prior = self.rows.get("tool-" + call_id, {}) if isinstance(call_id, str) and call_id else {}
            used_prior_outcome = False
            body_dict = None
            body = ""
            raw_input = tool.get("rawInput") if "rawInput" in tool else None
            if raw_input is not None and raw_input != {}:
                body, body_dict = _single_line_json_dict(raw_input)
                if not body:
                    body = raw_input if isinstance(raw_input, str) else json.dumps(raw_input, ensure_ascii=False)
            elif isinstance(prior.get("input"), str) and prior["input"].strip() not in ("", "{}"):
                body, body_dict = _single_line_json_dict(prior["input"])
                if not body:
                    body = prior["input"]
            elif isinstance(prior.get("outcome"), str) and prior["outcome"].strip().startswith("{"):
                body, body_dict = _single_line_json_dict(prior["outcome"])
                if body:
                    used_prior_outcome = True
            if not body and (("rawInput" in tool and tool["rawInput"] == {}) or (isinstance(prior.get("input"), str) and prior["input"].strip() == "{}")):
                body = "{}"
                body_dict = {}
            if tool.get("content"):
                parts = []
                has_diff = False
                first_diff_path = ""
                for c in tool.get("content", []):
                    if isinstance(c, dict) and c.get("type") == "diff":
                        has_diff = True
                        if not first_diff_path and isinstance(c.get("path"), str):
                            first_diff_path = c["path"].strip()
                        formatted = _format_permission_diff(c)
                        if formatted:
                            parts.append(formatted)
                    elif isinstance(c, dict) and c.get("type") == "content":
                        piece = text(c.get("content"))
                        if body and piece.strip().startswith("Requesting approval to "):
                            continue
                        if piece:
                            parts.append(piece)
                    else:
                        parts.append(json.dumps(c, ensure_ascii=False))
                if has_diff:
                    if not body and first_diff_path:
                        body = json.dumps({"path": first_diff_path}, ensure_ascii=False)
                    elif body_dict is not None:
                        cleaned = {k: v for k, v in body_dict.items() if k not in {"oldText", "newText", "old_text", "new_text", "old_str", "new_str", "old_string", "new_string", "content"}}
                        if first_diff_path and not any(isinstance(cleaned.get(k), str) and cleaned.get(k, "").strip() for k in ("file_path", "fileName", "path", "target_file", "TargetFile", "AbsolutePath")):
                            cleaned["path"] = first_diff_path
                        body = json.dumps(cleaned, ensure_ascii=False)
                display = "\n".join(parts)
            elif not used_prior_outcome and isinstance(prior.get("outcome"), str):
                display = prior["outcome"]
            else:
                display = ""
            raw_title = tool.get("title") if isinstance(tool.get("title"), str) else ""
            prior_text = prior.get("text") if isinstance(prior.get("text"), str) else ""
            prior_name = prior.get("toolName") if isinstance(prior.get("toolName"), str) else ""
            resolved_title = (
                raw_title.strip()
                or (prior_text.strip() if prior_text.strip() not in ("", "工具", "Tool") else "")
                or prior_name.strip()
                or tr("工具授权", "Tool permission")
            )
            option_ids = {o["optionId"] for o in p.get("options", [])}
            cancel = "cancel"
            while cancel in option_ids: cancel = "luma:" + cancel
            self.request(str(e["id"]), {**e, "_cancelChoice": cancel}, resolved_title,
                         "\n".join(v for v in (body, display) if v),
                         [{"id": o["optionId"], "label": o["name"]} for o in p.get("options", [])] + [{"id": cancel, "label": tr("取消", "Cancel")}])
        elif "id" in e and method:
            self.peer.send({"jsonrpc": "2.0", "id": e["id"], "error": {"code": -32601, "message": "Client capability not advertised"}})

    def invalidate_context(self):
        self.acp_metrics = [r for r in getattr(self, "acp_metrics", [])
                            if r["label"] not in ("上下文", "Context") and "缓存命中" not in r["label"] and "cache hit" not in r["label"].lower()]
        self.update(metrics=self.acp_metrics + getattr(self, "request_metrics", []))

    def apply_usage(self, update):
        self.acp_metrics = acp_usage(update, model=self.data.get("model") or self.config.get("model"))
        self.update(metrics=self.acp_metrics + getattr(self, "request_metrics", []))

    def apply_prompt_result(self, result):
        pass

    def finish_chunk(self, status="completed", end_ms=None, chunk_id=None):
        if chunk_id is None: chunk_id = getattr(self, "chunk_id", None)
        if chunk_id and chunk_id in self.rows and self.rows[chunk_id].get("status") in ("running", "in_progress", "pending"):
            row = self.rows[chunk_id]
            extra = {}
            if status in ("completed", "failed", "cancelled") and (row.get("role") == "reasoning" or row.get("kind") == "reasoning") and not row.get("completedAtMs"):
                end = self._acp_time() if end_ms is None else end_ms
                if end and row.get("timestampMs"): extra["completedAtMs"] = end
            self.row({**row, "status": status, **extra})

    def prompt(self, p):
        command = p.get("text", "").strip().split(maxsplit=1)
        if command and command[0] in ("/compact", "/compress") and any(c.get("name") == command[0][1:] for c in self.commands):
            self.invalidate_context()
        blocks = ([{"type": "text", "text": p["text"]}] if p["text"] else []) + image_blocks(p.get("images", []))
        with self.lock:
            if self.current_submission is None and self.data.get("error") and getattr(self, "delivery_storage_error", None) is None:
                self.update(error=None)
            self.preexisting_tool_ids = {k[5:] for k in self.rows if k.startswith("tool-")}
            self.echoed_user_submission = False
            self.current_submission = p["submissionId"]
            self.prompt_wait_error = None
            self.chunk_kind = None
            self.update(running=True)
            self.row(item(p["submissionId"], "user", p["text"], origin="local", timestampMs=_now_ms()))
        def execute():
            try:
                params = {"sessionId": self.data["nativeId"], "prompt": blocks}
                if getattr(self, 'initialize_info', {}).get('_meta', {}).get('lumaSubmissions', {}).get('protocol') == 1:
                    params['_meta'] = {'lumaSubmissionId': p['submissionId']}
                result = self.call("session/prompt", params, timeout=self.prompt_wait_timeout,
                    on_uncertain=lambda error: self.prompt_uncertain(p["submissionId"], error))
                with self.lock:
                    if self.current_submission != p["submissionId"]: return
                    if not isinstance(result, dict) or not isinstance(result.get("stopReason"), str) or not result["stopReason"]:
                        raise ValueError("ACP prompt response has no stopReason")
                    self.apply_prompt_result(result)
                    self.receipt(p["submissionId"], "accepted")
                    self.consumed(p["submissionId"])
                    self.current_submission = None
                    cancelled = result["stopReason"] == "cancelled"
                    self.finish_chunk("cancelled" if cancelled else "completed")
                    if cancelled:
                        self.settle_incomplete_rows("cancelled")
                        self.pending_requests.clear()
                        self.update(requests=[])
                    error = self.data.get("error")
                    if error == self.prompt_wait_error: error = None
                    self.prompt_wait_error = None
                    self.update(running=False, error=error)
            except Rejected as exc:
                with self.lock:
                    if self.current_submission != p["submissionId"]: return
                    had_wait_error = self.prompt_wait_error is not None
                    self.current_submission = None
                    self.prompt_wait_error = None
                    if had_wait_error:
                        self.settle_uncertain(p["submissionId"])
                    else:
                        self.receipt(p["submissionId"], "rejected")
                    self.finish_chunk("failed")
                    self.settle_incomplete_rows("unknown")
                    self.pending_requests.clear()
                    self.update(running=False, requests=[], error=str(exc))
            except Exception as exc: self.prompt_uncertain(p["submissionId"], exc)

        threading.Thread(target=execute, daemon=True, name="LumaAcpPrompt").start()
        return False

    def prompt_uncertain(self, ident, error):
        with self.lock:
            if self.current_submission != ident: return
            self.prompt_wait_error = tr(f"ACP 回合结果待确认（{type(error).__name__}）", f"ACP turn result pending confirmation ({type(error).__name__})")
            self.diagnostic("acp-prompt-result-unknown", error)
            self.update(error=self.prompt_wait_error)

    def configure(self, p):
        if self.data["running"]: raise Rejected(tr("请等待回合结束再更改设置", "Wait for the current turn to finish before changing settings"))
        if p.get("speed"): return super().configure(p)
        for key, cats in (("model", ("model",)), ("effort", ("thought_level", "reasoning_effort")), ("permission", self.permission_categories)):
            value = p.get(key)
            if not value: continue
            option = self.permission_option(value, p.get("permissionConfigId")) if key == "permission" else next((o for o in self.options if o.get("category", o["id"]) in cats), None)
            if option:
                if value not in {v["value"] for v in self.flatten(option.get("options", []))}: raise Rejected(tr("选项不在原生目录中", "Option is not in the native catalog"))
                result = self.call("session/set_config_option", {"sessionId": self.data["nativeId"], "configId": option["id"], "value": value})
                self.apply_options(result["configOptions"])
                actual = next((o for o in self.options if o.get("id") == option["id"]), None)
                if not actual or actual.get("currentValue") != value:
                    raise Rejected(tr("CLI 尚未确认所选设置，请按原生实际状态核对", "CLI has not confirmed the selected setting; verify native state"))
            else: raise Rejected(tr("CLI 未提供此设置接口", "CLI does not support this setting"))
        return {}

    def stop(self):
        self.peer.send({"jsonrpc": "2.0", "method": "session/cancel", "params": {"sessionId": self.data["nativeId"]}})
        with self.answer_lock:
            with self.lock:
                pending = list(self.pending_requests.items())
            for key, raw in pending:
                with self.lock:
                    if key not in self.pending_requests:
                        continue
                try:
                    self.answer({"id": key, "choice": raw.get("_cancelChoice", "cancel"), "answers": {}})
                except Rejected:
                    with self.lock:
                        if key in self.pending_requests:
                            raise
        return {}

    def compact(self):
        if not any(c.get("name") == "compact" for c in self.commands): return super().compact()
        return self.submit({"submissionId": str(uuid.uuid4()), "text": "/compact"})

    def answer(self, p):
        raw = self.pending_requests.get(p["id"])
        if not raw: return super().answer(p)
        if raw.get("method") == "elicitation/create":
            choice = p["choice"]
            if choice not in ("accept", "decline", "cancel"): raise Rejected(tr("无效表单动作", "Invalid form action"))
            result = {"action": choice}
            if choice == "accept":
                schema = raw["params"]["requestedSchema"]
                props = schema.get("properties", {})
                folded_others = {key + "_other" for key in props if self._has_companion_other(props, key)}
                required_keys = set(schema.get("required", []))
                submitted = p.get("answers", {})
                values = {}
                for key, spec in props.items():
                    if key in folded_others: continue
                    other_key = key + "_other"
                    has_other = other_key in folded_others
                    entries = [e for e in submitted.get(key, []) if isinstance(e, str) and e != ""]
                    direct_other = [e for e in submitted.get(other_key, []) if isinstance(e, str) and e.strip()] if has_other else []
                    pairs = self.form_option_pairs(spec)
                    kind = spec.get("type")
                    if pairs:
                        by_label = dict(pairs)
                        raw_lookup = {}
                        for _, raw_val in pairs:
                            raw_str = str(raw_val)
                            raw_lookup[raw_str] = None if raw_str in raw_lookup else raw_val
                        matched = []
                        free_text = list(direct_other)
                        for entry in entries:
                            if entry in by_label:
                                matched.append(by_label[entry])
                            elif entry in raw_lookup and raw_lookup[entry] is not None:
                                matched.append(raw_lookup[entry])
                            elif has_other and entry.strip():
                                free_text.append(entry.strip())
                            else:
                                raise Rejected(tr("回答不在原生选项中", "Answer is not among native options"))
                        if not matched and not free_text:
                            if key in required_keys: raise Rejected(tr("请回答：", "Please answer: ") + spec.get("title", key))
                            continue
                        if matched:
                            try:
                                if kind == "array": values[key] = matched
                                elif kind == "boolean":
                                    if matched[0] not in ("true", "false", True, False): raise ValueError()
                                    values[key] = matched[0] in ("true", True)
                                elif kind == "integer": values[key] = int(matched[0])
                                elif kind == "number": value = float(matched[0]); values[key] = value
                                else: values[key] = matched[0]
                            except ValueError:
                                raise Rejected(tr("回答格式无效：", "Invalid answer format: ") + spec.get("title", key)) from None
                        if free_text:
                            values[other_key] = ", ".join(free_text)
                    else:
                        if not entries:
                            if key in required_keys: raise Rejected(tr("请回答：", "Please answer: ") + spec.get("title", key))
                            continue
                        try:
                            if kind == "array": value = entries
                            elif kind == "boolean":
                                if entries[0] not in ("true", "false"): raise ValueError()
                                value = entries[0] == "true"
                            elif kind == "integer": value = int(entries[0])
                            elif kind == "number": value = float(entries[0])
                            else: value = entries[0]
                        except ValueError:
                            raise Rejected(tr("回答格式无效：", "Invalid answer format: ") + spec.get("title", key)) from None
                        values[key] = value
                result["content"] = values
            self.peer.send({"jsonrpc": "2.0", "id": raw["id"], "result": result})
            self.answered(p["id"])
            return {}
        choice = p["choice"]
        if choice == raw.get("_cancelChoice", "cancel"): outcome = {"outcome": "cancelled"}
        elif choice in {o["optionId"] for o in raw["params"].get("options", [])}: outcome = {"outcome": "selected", "optionId": choice}
        else: raise Rejected(tr("无效审批选项", "Invalid approval choice"))
        self.peer.send({"jsonrpc": "2.0", "id": raw["id"], "result": {"outcome": outcome}})
        self.answered(p["id"]); return {}
