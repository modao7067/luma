import base64
import json
import mimetypes
import os
import threading
import time
from pathlib import Path
from urllib.parse import quote, urlencode
from .base import Session, item, parse_ts_ms, _same_json
from .i18n import tr
from .kimi import _parse_agent_output
from .kimi_web_transport import PROTOCOL, KimiWebPeer, KimiWebRejected, gateway_for
from .media import display_content
from .task_plan import build_task_plan, parse_kimi_todo
from .metrics import ensure_pricing_catalog_async, kimi_web_metrics
from .transport import Rejected

def encoded(value):
    return quote(str(value), safe="")

def frame_status(state):
    return {"done": "completed", "error": "failed", "completed": "completed",
        "failed": "failed", "cancelled": "cancelled", "interrupted": "cancelled"}.get(state, "running")

def _record_cwd(record):
    if not isinstance(record, dict):
        return ""
    return (
        record.get("environment_cwd")
        or record.get("cwd")
        or record.get("workspace_root")
        or (record.get("metadata") or {}).get("cwd")
        or ""
    )

def _profile_agent(payload):
    if not isinstance(payload, dict):
        return {}
    agent = payload.get("agent")
    if isinstance(agent, dict):
        return agent
    agent_config = payload.get("agent_config")
    if isinstance(agent_config, dict):
        return agent_config
    return {}

def _web_tool_kind(name, display):
    if isinstance(display, dict) and display.get("kind") == "command":
        return "execute"
    if name in ("Bash", "Shell"):
        return "execute"
    if name in ("Read", "ReadFile", "ReadMediaFile", "ListDir"):
        return "read"
    if name in ("Glob", "Grep", "SearchWeb", "WebSearch"):
        return "search"
    if name in ("Write", "WriteFile", "Edit", "StrReplaceFile", "MultiEdit", "NotebookEdit"):
        return "edit"
    if name in ("FetchURL", "WebFetch"):
        return "fetch"
    return ""

def _web_tool_label(name, args, display):
    disp = display if isinstance(display, dict) else {}
    inp = args if isinstance(args, dict) else {}
    if _web_tool_kind(name, disp) == "execute":
        skip = (name or "").lower()
        for key in ("displaySummary", "toolSummary", "description", "summary"):
            val = inp.get(key)
            if isinstance(val, str):
                cleaned = " ".join(val.split()).strip()
                if cleaned and cleaned.lower() != skip:
                    return cleaned
    label = (
        disp.get("command")
        or inp.get("command")
        or inp.get("path")
        or inp.get("file_path")
        or inp.get("pattern")
        or inp.get("url")
        or inp.get("query")
        or inp.get("description")
        or name
        or tr("工具", "Tool")
    )
    return str(label)

class KimiWebSession(Session):
    input_evidence_protocol = 1
    check_peer_background_children = False

    def __init__(self, config, save):
        super().__init__(config, save)
        self.refresh_lock = threading.RLock()
        self.refresh_wake = threading.Event()
        self.attachment_cache = {}
        self.subagent_cache = {}
        self._last_tool_frames = {}
        self._last_agent_anchors = {}
        self.agent_state = {}
        self.usage_state = {}
        self.ws_interactions = {}
        self.ws_notices = []
        self.ws_notice_seq = 0

    def connect(self):
        self.update(historyReady=False, **({"nativeProtocol": PROTOCOL} if self.config.get("nativeProtocol") == PROTOCOL else {}))
        self.gateway = gateway_for(self)
        self.api = self.gateway.api
        try:
            native = self.config.get("nativeId")
            creating = not native
            if native:
                record = self.api.request("GET", "/sessions/" + encoded(native))
                if record.get("id") != native:
                    raise Rejected(tr("Kimi Web 返回了不同会话身份", "Kimi Web returned a different session identity"))
                cwd = _record_cwd(record)
                if not cwd or os.path.realpath(cwd) != os.path.realpath(self.config["cwd"]):
                    raise Rejected(tr("Kimi 会话工作目录与原记录不符", "Kimi session working directory does not match the original record"))
            else:
                if self.config.get("creationUnknown"):
                    raise Rejected(tr("上次 Kimi 会话创建结果未知，请使用原生 ID 接入；不会再次创建", "Previous Kimi session creation is unconfirmed; attach using its native ID instead of creating again"))
                self.config["creationUnknown"] = True
                self.save()
                payload = {"metadata": {"cwd": self.config["cwd"]}}
                if self.config.get("model"):
                    payload["agent_config"] = {"model": self.config["model"]}
                if self.config.get("initialTitle"):
                    payload["title"] = self.config["initialTitle"]
                try:
                    record = self.api.request("POST", "/sessions", payload)
                except Rejected:
                    self.config["creationUnknown"] = False
                    self.save()
                    raise
                self.config["nativeId"] = record["id"]
                self.config["creationUnknown"] = False
                self.save()
            self.update(nativeId=self.config["nativeId"])
            self.path = "/sessions/" + encoded(self.config["nativeId"])
            self.models = self.api.request("GET", "/models")["items"]
            agent_cfg = record.get("agent_config") if isinstance(record.get("agent_config"), dict) else None
            if agent_cfg is None and getattr(self.gateway, "is_kap", False) is True:
                profile = self.api.request("POST", self.path + "/profile", {})
                agent_cfg = _profile_agent(profile)
                if agent_cfg:
                    with self.lock:
                        self.agent_state = dict(agent_cfg)
            native_model = (agent_cfg or {}).get("model")
            model = self.config.get("model") if creating else native_model
            if not native_model:
                model = self.config.get("model") or self.api.request("GET", "/config").get("default_model")
            if model and model != native_model:
                configured = self.api.request("POST", self.path + "/profile", {"agent_config": {"model": model}})
                configured_agent = _profile_agent(configured)
                if isinstance(configured, dict) and isinstance(configured.get("agent"), dict):
                    with self.lock:
                        self.agent_state = dict(configured["agent"])
                configured_model = configured_agent.get("model")
                equiv = {model}
                for m in self.models:
                    names = {m.get("alias"), m.get("id"), m.get("model")} - {None, ""}
                    if model in names:
                        equiv |= names
                if configured_model not in equiv:
                    raise Rejected(tr("Kimi Web 未确认请求的模型", "Kimi Web did not confirm the requested model"))
            self.peer = KimiWebPeer(self.gateway, self, self.event, self.exited)
            if type(self.peer) is KimiWebPeer and "cli-sessions" in self.config.get("ownerDirectory", ""):
                ensure_pricing_catalog_async()
            self.peer.start_read()
            if not self.peer.ready.wait(30) or self.peer.closed:
                raise ConnectionError(tr("Kimi Web 会话订阅未确认", "Kimi Web session subscription was not confirmed"))
            self.refresh()
            if self.peer.closed:
                raise ConnectionError(tr("Kimi Web 事件连接已断开", "Kimi Web event connection disconnected"))
            if self.config.get("nativeProtocol") != PROTOCOL:
                self.config["nativeProtocol"] = PROTOCOL
                self.save()
            self.update(connected=True, historyReady=True, nativeProtocol=PROTOCOL, canOpenTui=False, error=None,
                capabilities={"queue": True, "steer": True, "stop": True, "images": True,
                    "skills": False, "compact": True, "rename": True})
            self.refresh_thread = threading.Thread(target=self.observe, daemon=True, name="LumaKimiWebSync")
            self.refresh_thread.start()
        except BaseException:
            if self.peer:
                self.peer.close()
            else:
                self.gateway.detach(self.config["id"])
            raise

    def observe(self):
        consecutive_timeouts = 0
        try:
            while self.peer and not self.peer.closed:
                if not self.refresh_wake.wait(30):
                    continue
                self.refresh_wake.clear()
                if self.peer.closed:
                    break
                time.sleep(.2)
                try:
                    self.refresh()
                    consecutive_timeouts = 0
                except TimeoutError as error:
                    consecutive_timeouts += 1
                    self.diagnostic("kimi-web-refresh-timeout", error)
                    if consecutive_timeouts >= 3:
                        raise
                    time.sleep(1.0)
                    self.refresh_wake.set()
        except Exception as error:
            if self.peer and not self.peer.closed:
                self.peer.close()
                self.exited(error)

    def event(self, frame):
        if frame.get("session_id") != self.config.get("nativeId"):
            return
        ftype = frame.get("type")
        if ftype == "interaction":
            iid = frame.get("interaction_id")
            if iid:
                with self.lock:
                    if frame.get("status") == "pending":
                        self.ws_interactions[iid] = {
                            "interactionId": iid,
                            "interactionKind": frame.get("kind", ""),
                            "agentId": frame.get("agent_id", "main"),
                            "state": "pending",
                            "toolCallId": frame.get("tool_call_id", ""),
                            "request": frame.get("request") or {},
                        }
                    else:
                        self.ws_interactions.pop(iid, None)
            self.refresh_wake.set()
            return
        if frame.get("agent_id") == "main":
            if ftype == "agent":
                with self.lock:
                    self.agent_state = dict(frame)
            elif ftype in ("usage", "context"):
                with self.lock:
                    self.usage_state = dict(frame)
            elif ftype == "notice":
                notice_obj = frame.get("notice") if isinstance(frame.get("notice"), dict) else frame
                title = notice_obj.get("title") or notice_obj.get("message") or ""
                detail = notice_obj.get("detail") or ""
                msg = (title + ("\n" + detail if detail else "")).strip()
                lvl = notice_obj.get("level", "info")
                if msg:
                    with self.lock:
                        if not self.ws_notices or self.ws_notices[-1][1] != msg:
                            nid = "ws-notice:" + str(self.ws_notice_seq)
                            self.ws_notice_seq += 1
                            self.ws_notices.append((nid, msg, lvl))
                            del self.ws_notices[:-32]
        self.refresh_wake.set()

    def turns_transcript(self, agent="main"):
        query = {"page_size": 200}
        turns = []
        while True:
            page = self.api.request("GET", self.path + "/agents/" + encoded(agent) + "/turns?" + urlencode(query))
            page_turns = page.get("turns", [])
            turns = page_turns + turns
            if not page.get("has_more"):
                break
            first_ord = page_turns[0].get("ordinal") if page_turns else None
            if first_ord is None or query.get("before_ordinal") == first_ord:
                raise ValueError(tr("Kimi 历史分页未前进", "Kimi history pagination did not advance"))
            query["before_ordinal"] = first_ord
        return {"turns": turns}

    def fetch_snapshot(self, agent="main"):
        gateway = getattr(self, "gateway", None)
        peer = getattr(self, "peer", None)
        if getattr(gateway, "uses_turns_api", False) is True:
            if peer is not None and getattr(peer, "uses_turns_api", None) is False:
                enable = getattr(peer, "enable_turns_api", None)
                if callable(enable):
                    enable()
                elif hasattr(peer, "uses_turns_api"):
                    peer.uses_turns_api = True
            return self.turns_transcript(agent)
        try:
            return self.transcript(agent)
        except KimiWebRejected as error:
            if error.code != 404:
                raise
            if gateway is not None:
                gateway.uses_turns_api = True
            if peer is not None:
                enable = getattr(peer, "enable_turns_api", None)
                if callable(enable):
                    enable()
                elif hasattr(peer, "uses_turns_api"):
                    peer.uses_turns_api = True
            return self.turns_transcript(agent)

    def _resolve_turn_attachment(self, att):
        fid = att.get("file_id") or att.get("attachment_id")
        if fid:
            key = ("turn_file", fid)
            if key in self.attachment_cache:
                return self.attachment_cache[key]
            try:
                content, mime = self.api.request("GET", "/files/" + encoded(fid), binary=True)
            except KimiWebRejected:
                content, mime = self.api.request("GET", self.path + "/media/" + encoded(fid), binary=True)
            fallback_mime = att.get("media_type", "")
            resolved_mime = fallback_mime if (not mime or mime == "application/octet-stream") and fallback_mime else (mime or fallback_mime)
            result = self.media({"type": "resource", "resource": {"uri": att.get("name", ""),
                "mimeType": resolved_mime, "blob": base64.b64encode(content).decode()}})
            self.attachment_cache[key] = result
            return result
        url = att.get("url")
        if isinstance(url, str) and url:
            if url.startswith("data:"):
                kind = att.get("kind") if att.get("kind") in ("image", "audio") else "document"
                return self.media({"type": kind, "data": url, "name": att.get("name", ""), "mimeType": att.get("media_type", "")})
            return self.attachment({"source": {"kind": "url", "url": url},
                "name": att.get("name", ""), "mediaType": att.get("media_type", "")})
        return []

    def _resolve_tool_media(self, raw_media):
        if not isinstance(raw_media, list) or not raw_media:
            return []
        resources = []
        for entry in raw_media:
            if not isinstance(entry, dict):
                continue
            default_mime = {"image": "image/*", "video": "video/*", "audio": "audio/*"}.get(entry.get("kind", ""), "")
            normalized = {**entry, "media_type": entry.get("media_type") or default_mime}
            for resource in self._resolve_turn_attachment(normalized):
                if resource not in resources:
                    resources.append(resource)
        return resources

    def transcript(self, agent="main"):
        query = {"agent_id": agent, "page_size": 100}
        result = None
        items = []
        while True:
            page = self.api.request("GET", self.path + "/transcript?" + urlencode(query))
            if result is None:
                result = dict(page)
            items = page["items"] + items
            if not page["has_more"]:
                break
            turns = [v for v in page["items"] if v.get("kind") == "turn"]
            if not turns or query.get("before_turn") == turns[0]["turnId"]:
                raise ValueError(tr("Kimi 历史分页未前进", "Kimi history pagination did not advance"))
            query["before_turn"] = turns[0]["turnId"]
        result["items"] = items
        return result

    def attachment(self, raw):
        source = raw.get("source") or {}
        key = (source.get("kind"), source.get("fileId"), source.get("url"))
        if key in self.attachment_cache:
            return self.attachment_cache[key]
        kind = source.get("kind")
        if kind == "session_media":
            content, mime = self.api.request("GET", self.path + "/media/" + encoded(source["fileId"]), binary=True)
            result = self.media({"type": "resource", "resource": {"uri": raw.get("name", ""),
                "mimeType": mime, "blob": base64.b64encode(content).decode()}})
        elif kind == "file":
            content, mime = self.api.request("GET", "/files/" + encoded(source["fileId"]), binary=True)
            result = self.media({"type": "resource", "resource": {"uri": raw.get("name", ""),
                "mimeType": mime, "blob": base64.b64encode(content).decode()}})
        elif kind == "url":
            result = self.media({"type": "resource_link", "uri": source["url"],
                "mimeType": raw.get("mediaType", ""), "name": raw.get("name", "")})
        else:
            result = [{"source": "luma-error:" + tr("Kimi 附件来源不可用", "Kimi attachment source unavailable"),
                "name": raw.get("name", ""), "mimeType": raw.get("mediaType", "")}]
        self.attachment_cache[key] = result
        return result

    def project(self, snapshot, prefix=""):
        if "turns" in snapshot and "items" not in snapshot:
            return self.project_turns(snapshot, prefix)
        rows = {}
        tool_frames = {}
        agent_anchors = {}
        user_ordinal = 0
        latest_plan = None
        turn_errors = {t["error"] for t in snapshot["items"] if t.get("kind") == "turn" and t.get("error")}
        attachments = {
            a["attachmentId"]: a
            for a in snapshot.get("attachments", []) or []
            if isinstance(a, dict) and isinstance(a.get("attachmentId"), str) and a.get("attachmentId")
        }
        prompts = {
            p["promptId"]: p.get("content") or []
            for p in snapshot.get("prompts", []) or []
            if isinstance(p, dict) and p.get("promptId")
        }
        def media(ids):
            out = []
            for ident in ids or []:
                raw = attachments.get(ident)
                if raw is not None:
                    out.extend(self.attachment(raw))
            return out
        def user(ident, body, ids, turn_id, ts=0):
            resources = media(ids)
            for part in prompts.get(ident.removeprefix(prefix) if prefix else ident, []):
                if part.get("type") != "image":
                    continue
                source = part.get("source") or {}
                if source.get("kind") == "base64":
                    extra = self.media({"type": "image", "data": source["data"], "mimeType": source["media_type"]})
                elif source.get("kind") == "url":
                    extra = self.media({"type": "image", "url": source["url"]})
                elif source.get("kind") == "session_media":
                    extra = self.attachment({"source": {"kind": "session_media", "fileId": source["file_id"]}, "name": part.get("name", "")})
                elif source.get("kind") == "file":
                    extra = self.attachment({"source": {"kind": "file", "fileId": source["file_id"]}, "name": part.get("name", "")})
                else:
                    extra = []
                resources.extend(r for r in extra if not any(old["source"] == r["source"] for old in resources))
            rows[ident] = item(ident, "user", body, origin="native", media=resources, status="completed", turnId=turn_id, timestampMs=ts)
            nonlocal user_ordinal
            if not prefix:
                user_ordinal += 1
        for turn in snapshot["items"]:
            if turn.get("kind") == "marker" and turn.get("marker") == "notice":
                notice = turn.get("payload") or {}
                message = notice.get("message")
                if message and not (notice.get("level") == "error" and message in turn_errors):
                    ident = prefix + turn["markerId"]
                    rows[ident] = item(ident, "tool", message, kind="notice",
                        status="failed" if notice.get("level") == "error" else "completed")
                continue
            if turn.get("kind") != "turn":
                continue
            turn_id = prefix + turn["turnId"]
            turn_ts = parse_ts_ms(turn.get("startedAt") or turn.get("createdAt") or turn.get("timestamp"))
            origin = turn.get("origin") or {}
            if origin.get("kind") == "user":
                ident = prefix + (turn.get("triggerPromptId") or turn["turnId"] + ":input")
                if turn.get("prompt") or turn.get("attachmentIds") or any(p.get("type") == "image" for p in prompts.get(ident.removeprefix(prefix) if prefix else ident, [])):
                    user(ident, turn.get("prompt", ""), turn.get("attachmentIds"), turn_id, turn_ts)
            for step in turn.get("steps", []):
                step_ts = parse_ts_ms(step.get("startedAt") or step.get("createdAt") or step.get("timestamp")) or turn_ts
                for frame in step["frames"]:
                    ident = prefix + frame["frameId"]
                    kind = frame["kind"]
                    state = frame_status(frame.get("state") if kind == "tool" else step.get("state", turn["state"]))
                    f_start = parse_ts_ms(frame.get("startedAt") or frame.get("createdAt") or frame.get("timestamp")) or step_ts
                    f_end = parse_ts_ms(frame.get("endedAt") or frame.get("completedAt"))
                    if not f_end and f_start:
                        dur = frame.get("durationMs")
                        if isinstance(dur, (int, float)) and not isinstance(dur, bool) and dur >= 0:
                            f_end = f_start + int(dur)
                    done_ms = f_end if state != "running" else 0
                    if kind == "text":
                        if frame["role"] == "user":
                            if (frame.get("origin") or {}).get("kind", "user") in ("user", "skill_activation"):
                                ids = frame.get("promptIds") or []
                                user(prefix + (ids[0] if ids else frame["frameId"]), frame["text"], frame.get("attachmentIds"), turn_id, f_start)
                        else:
                            rows[ident] = item(ident, "assistant", frame["text"], status=state, turnId=turn_id, timestampMs=f_start or f_end)
                    elif kind == "thinking":
                        rows[ident] = item(ident, "tool", frame["text"], kind="reasoning",
                            status=state, turnId=turn_id, timestampMs=f_start, completedAtMs=done_ms)
                    elif kind == "tool":
                        tname = frame.get("name", "")
                        raw_input = frame.get("input")
                        inp = raw_input if isinstance(raw_input, dict) else {}
                        disp = frame.get("display")
                        out_text = display_content(frame.get("output"))
                        row_kind = "tool"
                        if not prefix and tname == "TodoList" and state == "completed":
                            ok_todo, todo_entries, is_read = parse_kimi_todo(disp, raw_input if raw_input is not None else frame.get("inputText"))
                            if ok_todo:
                                row_kind = "task_plan"
                                if not is_read:
                                    latest_plan = build_task_plan(
                                        "kimiTodo",
                                        todo_entries,
                                        user_ordinal,
                                        turn_id=turn_id,
                                        source_item_id=ident,
                                    )
                                elif todo_entries and latest_plan is None:
                                    latest_plan = build_task_plan(
                                        "kimiTodo",
                                        todo_entries,
                                        user_ordinal,
                                        turn_id=turn_id,
                                        source_item_id=ident,
                                    )
                        rows[ident] = item(ident, "tool", _web_tool_label(tname, inp, disp), kind=row_kind,
                            toolName=tname, toolKind=_web_tool_kind(tname, disp),
                            input=json.dumps(raw_input, ensure_ascii=False) if raw_input is not None else frame.get("inputText", ""),
                            detail=frame.get("error") or out_text,
                            status=state, turnId=turn_id, timestampMs=f_start, completedAtMs=done_ms)
                        if not prefix:
                            tc_id = frame.get("toolCallId") or ""
                            if tc_id:
                                tool_frames[tc_id] = {"itemId": ident, "turnId": turn_id, "input": inp}
                            out_meta = _parse_agent_output(out_text) if tname in ("Agent", "Task", "AgentSwarm") and out_text else {}
                            ref_ids = [r["agentId"] for r in (frame.get("agentRefs") or []) if isinstance(r, dict) and r.get("agentId")]
                            if out_meta.get("agent_id") and out_meta["agent_id"] not in ref_ids:
                                ref_ids.append(out_meta["agent_id"])
                            for aid in ref_ids:
                                agent_anchors[aid] = {
                                    "itemId": ident,
                                    "turnId": turn_id,
                                    "role": out_meta.get("actual_subagent_type") or inp.get("subagent_type", ""),
                                    "task": inp.get("description") or inp.get("prompt", ""),
                                    "detail": out_meta.get("summary", ""),
                                }
                    elif kind == "notice":
                        rows[ident] = item(ident, "tool", frame["message"], kind="notice", status="completed", turnId=turn_id)
            if turn.get("error"):
                ident = turn_id + ":error"
                rows[ident] = item(ident, "tool", turn["error"], kind="notice", status="failed", turnId=turn_id)
        if not prefix:
            self._last_tool_frames = tool_frames
            self._last_agent_anchors = agent_anchors
            self._last_task_plan = latest_plan
        return rows

    @staticmethod
    def _turn_state(turn):
        if turn.get("status") == "running":
            return "running"
        if turn.get("end_reason") in ("user_cancelled", "aborted"):
            return "cancelled"
        outcome = turn.get("outcome")
        if outcome == "failed":
            return "failed"
        if outcome == "interrupted":
            return "cancelled"
        return "completed"

    @staticmethod
    def _item_state(it, turn_state):
        if it.get("status") in ("running", "pending", "in_progress"):
            return "running"
        outcome = it.get("outcome") or it.get("status")
        if outcome in ("completed", "done", "succeeded"):
            return "completed"
        if outcome == "failed":
            return "failed"
        if outcome in ("interrupted", "cancelled", "canceled", "aborted"):
            return "cancelled"
        if it.get("type") == "tool_call":
            return turn_state if turn_state in ("cancelled", "failed") else "unknown"
        return turn_state if turn_state != "running" else "completed"

    def project_turns(self, snapshot, prefix=""):
        rows = {}
        tool_frames = {}
        agent_anchors = {}
        user_ordinal = 0
        latest_plan = None
        for turn in snapshot.get("turns", []):
            turn_id = prefix + turn["turn_id"]
            turn_state = self._turn_state(turn)
            turn_start = parse_ts_ms(turn.get("started_at") or turn.get("created_at"))
            for it in turn.get("items", []):
                itype = it.get("type")
                state = self._item_state(it, turn_state)
                it_start = parse_ts_ms(it.get("started_at") or it.get("created_at")) or turn_start
                it_end = parse_ts_ms(it.get("ended_at"))
                if not it_end and it_start:
                    dur = it.get("duration_ms")
                    if isinstance(dur, (int, float)) and not isinstance(dur, bool) and dur >= 0:
                        it_end = it_start + int(dur)
                done_ms = it_end if state != "running" else 0
                if itype == "user_message":
                    origin_kind = (it.get("origin") or {}).get("kind", "user")
                    if origin_kind not in ("user", "skill", "plugin_command", "skill_activation"):
                        continue
                    pids = it.get("prompt_ids") or []
                    ident = prefix + (pids[0] if pids else it["item_id"])
                    resources = []
                    for att in it.get("attachments") or []:
                        resources.extend(self._resolve_turn_attachment(att))
                    rows[ident] = item(ident, "user", it.get("text", ""), origin="native",
                        media=resources, status="completed", turnId=turn_id, timestampMs=it_start)
                    if not prefix:
                        user_ordinal += 1
                elif itype == "assistant_message":
                    ident = prefix + it["item_id"]
                    rows[ident] = item(ident, "assistant", it.get("text", ""), status=state, turnId=turn_id, timestampMs=it_start or it_end)
                elif itype == "reasoning":
                    ident = prefix + it["item_id"]
                    rows[ident] = item(ident, "tool", it.get("text", ""), kind="reasoning",
                        status=state, turnId=turn_id, timestampMs=it_start, completedAtMs=done_ms)
                elif itype == "tool_call":
                    ident = prefix + it["item_id"]
                    tname = it.get("name", "")
                    raw_input = it.get("input")
                    inp = raw_input if isinstance(raw_input, dict) else {}
                    disp = it.get("display")
                    out_text = display_content(it.get("output"))
                    row_kind = "tool"
                    if not prefix and tname == "TodoList" and state == "completed":
                        ok_todo, todo_entries, is_read = parse_kimi_todo(disp, raw_input if raw_input is not None else it.get("input_text"))
                        if ok_todo:
                            row_kind = "task_plan"
                            if not is_read:
                                latest_plan = build_task_plan(
                                    "kimiTodo",
                                    todo_entries,
                                    user_ordinal,
                                    turn_id=turn_id,
                                    source_item_id=ident,
                                )
                            elif todo_entries and latest_plan is None:
                                latest_plan = build_task_plan(
                                    "kimiTodo",
                                    todo_entries,
                                    user_ordinal,
                                    turn_id=turn_id,
                                    source_item_id=ident,
                                )
                    tool_media = self._resolve_tool_media(it.get("media"))
                    rows[ident] = item(ident, "tool", _web_tool_label(tname, inp, disp), kind=row_kind,
                        toolName=tname, toolKind=_web_tool_kind(tname, disp),
                        input=json.dumps(raw_input, ensure_ascii=False) if raw_input is not None else it.get("input_text", ""),
                        detail=it.get("error") or out_text,
                        media=tool_media,
                        status=state, turnId=turn_id, timestampMs=it_start, completedAtMs=done_ms)
                    if not prefix:
                        tool_frames[it["item_id"]] = {"itemId": ident, "turnId": turn_id, "input": inp, "display": disp}
                        out_meta = _parse_agent_output(out_text) if tname in ("Agent", "Task", "AgentSwarm") and out_text else {}
                        ref_ids = [
                            r.get("agent_id") or r.get("agentId")
                            for r in (it.get("agent_refs") or [])
                            if isinstance(r, dict) and (r.get("agent_id") or r.get("agentId"))
                        ]
                        if out_meta.get("agent_id") and out_meta["agent_id"] not in ref_ids:
                            ref_ids.append(out_meta["agent_id"])
                        for aid in ref_ids:
                            agent_anchors[aid] = {
                                "itemId": ident,
                                "turnId": turn_id,
                                "role": out_meta.get("actual_subagent_type") or inp.get("subagent_type", ""),
                                "task": inp.get("description") or inp.get("prompt", ""),
                                "detail": out_meta.get("summary", ""),
                            }
                elif itype == "notification":
                    msg = "\n".join(p for p in (it.get("title", ""), it.get("body", "")) if p).strip()
                    if msg:
                        ident = prefix + it["item_id"]
                        rows[ident] = item(ident, "tool", msg, kind="notice",
                            status="failed" if it.get("severity") == "error" else "completed", turnId=turn_id)
                elif itype == "system" and it.get("kind") == "compaction" and it.get("summary"):
                    ident = prefix + it["item_id"]
                    rows[ident] = item(ident, "tool", it["summary"], kind="notice",
                        status="completed", turnId=turn_id)
            err = turn.get("error")
            err_msg = err.get("message", "") if isinstance(err, dict) else (err if isinstance(err, str) else "")
            if err_msg:
                ident = turn_id + ":error"
                rows[ident] = item(ident, "tool", err_msg, kind="notice", status="failed", turnId=turn_id)
        if not prefix:
            with self.lock:
                ws_notices = list(self.ws_notices)
            for nid, msg, lvl in ws_notices:
                rows[nid] = item(nid, "tool", msg, kind="notice",
                    status="failed" if lvl == "error" else "completed")
            self._last_tool_frames = tool_frames
            self._last_agent_anchors = agent_anchors
            self._last_task_plan = latest_plan
        return rows

    def refresh(self):
        with self.refresh_lock:
            record = self.api.request("GET", self.path)
            if record["id"] != self.config["nativeId"]:
                raise Rejected(tr("Kimi Web 会话身份改变", "Kimi Web session identity changed"))
            native_queue = self.api.request("GET", self.path + "/prompts")
            snapshot = self.fetch_snapshot()
            self._last_task_plan = None
            rows = self.project(snapshot)
            self.set_task_plan(self._last_task_plan)
            known = self.config.get("deliveries", {}).keys() | self.config.get("receipts", {}).keys()
            for prompt in ([native_queue["active"]] if native_queue.get("active") else []) + native_queue.get("queued", []):
                if prompt["prompt_id"] in known:
                    self.receipt(prompt["prompt_id"], "accepted")
            for prompt in snapshot.get("prompts", []):
                if prompt["promptId"] in known and prompt.get("status") != "aborted":
                    self.receipt(prompt["promptId"], "accepted")
            for ident, row in rows.items():
                if ident in known and row["role"] == "user":
                    self.receipt(ident, "accepted")
                    self.consumed(ident)
            for turn in snapshot.get("items", []):
                for step in turn.get("steps", []):
                    for frame in step["frames"]:
                        if frame.get("kind") == "text" and frame.get("role") == "user":
                            for ident in frame.get("promptIds", []):
                                if ident in known:
                                    self.receipt(ident, "accepted")
                                    self.consumed(ident)
            for turn in snapshot.get("turns", []):
                for it in turn.get("items", []):
                    if it.get("type") == "user_message":
                        for ident in it.get("prompt_ids", []):
                            if ident in known:
                                self.receipt(ident, "accepted")
                                self.consumed(ident)
            with self.lock:
                if not _same_json(list(self.rows.values()), list(rows.values())):
                    self.rows = rows
                    self.seq += 1
                ws_ints = list(self.ws_interactions.values())
            gateway_caps = getattr(getattr(self, "gateway", None), "capabilities", None) or {}
            if gateway_caps.get("interactions_list") and (record.get("pending_interaction") not in (None, "", "none") or ws_ints):
                listed = self.api.request("GET", self.path + "/interactions")
                live_ints = [
                    {
                        "interactionId": item_obj["interaction_id"],
                        "interactionKind": item_obj.get("kind", ""),
                        "agentId": item_obj.get("agent_id", "main"),
                        "state": "pending",
                        "toolCallId": item_obj.get("tool_call_id", ""),
                        "request": item_obj.get("request") or {},
                    }
                    for item_obj in (listed.get("items") or [])
                    if isinstance(item_obj, dict) and item_obj.get("interaction_id")
                ]
                with self.lock:
                    self.ws_interactions = {i["interactionId"]: i for i in live_ints}
                ws_ints = live_ints
            interactions = list(snapshot.get("interactions", []))
            children = {}
            child_snapshots = []
            if "agents" in snapshot:
                agent_entries = [
                    (a["agentId"], a.get("label"), a.get("profile"), bool(a.get("busy")))
                    for a in snapshot["agents"]
                    if a.get("agentId") not in (None, "main") and a.get("type") != "independent"
                ]
            else:
                agent_entries = [
                    (aid, None, None, None)
                    for aid in self._last_agent_anchors
                    if aid != "main"
                ]
                ensure_sub = getattr(getattr(self, "peer", None), "ensure_agent_subscriptions", None)
                if ensure_sub and agent_entries:
                    ensure_sub([aid for aid, _, _, _ in agent_entries])
            for aid, agent_label, agent_profile, agent_busy in agent_entries:
                cached = self.subagent_cache.get(aid)
                if cached is not None and agent_busy is False:
                    child = cached
                elif cached is not None and agent_busy is None:
                    c_turns = cached.get("turns", [])
                    has_pending = any(i.get("agentId") == aid and i.get("state") == "pending" for i in ws_ints)
                    if c_turns and all(t.get("status") == "ended" for t in c_turns) and not has_pending:
                        child = cached
                    else:
                        child = self.fetch_snapshot(aid)
                else:
                    child = self.fetch_snapshot(aid)
                if "turns" in child and "items" not in child:
                    c_turns = child.get("turns", [])
                    child_state = self._turn_state(c_turns[-1]) if c_turns else "unknown"
                    has_pending = any(i.get("agentId") == aid and i.get("state") == "pending" for i in ws_ints)
                    if c_turns and all(t.get("status") == "ended" for t in c_turns) and not has_pending:
                        self.subagent_cache[aid] = child
                    else:
                        self.subagent_cache.pop(aid, None)
                else:
                    c_items_turns = [t for t in child.get("items", []) if t.get("kind") == "turn"]
                    child_state = c_items_turns[-1]["state"] if c_items_turns else "unknown"
                    if child_state in ("completed", "failed", "cancelled") and not any(i.get("state") == "pending" for i in child.get("interactions", [])):
                        self.subagent_cache[aid] = child
                    else:
                        self.subagent_cache.pop(aid, None)
                    c_turns = c_items_turns
                child_snapshots.append(child)
                state = child_state
                child_messages = list(self.project(child, aid + ":").values())
                anchor = self._last_agent_anchors.get(aid, {})
                if "turns" in child and "items" not in child:
                    child_task = next(
                        (it.get("text", "") for t in c_turns for it in t.get("items", []) if it.get("type") == "user_message" and it.get("text")),
                        "",
                    ) or anchor.get("task", "")
                else:
                    child_task = next((t.get("prompt", "") for t in c_turns if t.get("prompt")), "") or anchor.get("task", "")
                children[aid] = {"id": aid, "name": agent_label or anchor.get("role") or aid,
                    "role": anchor.get("role") or agent_profile or "",
                    "itemId": anchor.get("itemId", ""), "turnId": anchor.get("turnId", ""),
                    "task": child_task,
                    "detail": anchor.get("detail") or next((m["text"] for m in reversed(child_messages) if m.get("role") == "assistant" and m.get("text")), ""),
                    "status": {"completed": "succeeded", "running": "running", "failed": "failed", "cancelled": "cancelled"}.get(state, "unknown"),
                    "nativeStatus": state, "messages": child_messages}
                interactions.extend(child.get("interactions", []))
            if ws_ints:
                by_id = {i["interactionId"]: i for i in interactions if i.get("interactionId")}
                for i in ws_ints:
                    by_id[i["interactionId"]] = i
                interactions = list(by_id.values())
            self.project_requests({"interactions": interactions})
            with self.lock:
                if not _same_json(self.subagents, children):
                    self.subagents = children
                    self.seq += 1
                ws_usage = dict(self.usage_state)
                ws_agent = dict(self.agent_state)
            settings = {**record.get("agent_config", {}), **ws_agent}
            active_model = settings.get("model") or ""
            metrics = kimi_web_metrics(record, snapshot, child_snapshots, self.models, ws_usage, active_model)
            if "activity" in record:
                running = bool(record.get("activity") == "turn" or ws_agent.get("compacting"))
            else:
                running = bool(record.get("main_turn_active", record.get("busy")) or ws_agent.get("status") == "running" or ws_agent.get("compacting"))
            clear_transient_error = (
                self.delivery_storage_error is None
                and self.close_error is None
                and str(self.data.get("error") or "").strip().lower() in ("timed out", "timeout", "read timed out")
            )
            self.update(title=record.get("title", ""), model=active_model,
                effort=settings.get("thinking") or "", permission=settings.get("permission_mode", "manual"),
                planModeSupported=True, planMode=bool(settings.get("plan_mode", False)),
                permissions=[{"id": ident, "label": label, "approval": approval}
                    for ident, label, approval in (
                        ("manual", "Always Ask", "always"),
                        ("yolo", "Ask When Needed", "when_needed"),
                        ("auto", "Never Ask", "never"))],
                models=[{"id": m.get("alias", m.get("id", m.get("model", ""))),
                    "label": m.get("display_name") or m.get("alias") or m.get("model", ""),
                    "efforts": m.get("support_efforts", []), "supportsImages": "image_in" in m.get("capabilities", [])}
                    for m in self.models],
                running=running,
                nativeQueuePending=bool(native_queue.get("queued")),
                queue=[{"id": p["prompt_id"], "text": display_content(p["content"]),
                    "clientUserMessageId": p["prompt_id"], "status": tr("待发", "Queued"),
                    "canRemove": True, "canSteer": True, "canEdit": False} for p in native_queue.get("queued", [])],
                metrics=metrics,
                **({"error": None} if clear_transient_error else {}))
            return {}

    def project_requests(self, snapshot):
        pending = {}
        for interaction in snapshot.get("interactions", []):
            if interaction["state"] != "pending":
                continue
            ident = interaction["interactionId"]
            request = interaction.get("request") or {}
            kind = interaction["interactionKind"]
            pending[ident] = interaction
            if kind == "approval":
                tc_id = interaction.get("toolCallId") or request.get("tool_call_id") or request.get("toolCallId") or ""
                frame_meta = self._last_tool_frames.get(tc_id, {})
                inp = frame_meta.get("input") if isinstance(frame_meta.get("input"), dict) and frame_meta.get("input") else None
                disp = request.get("tool_input_display") or request.get("toolInputDisplay") or frame_meta.get("display")
                if isinstance(disp, dict) and disp.get("kind") == "plan_review":
                    plan_text = disp.get("plan") if isinstance(disp.get("plan"), str) else ""
                    plan_path = disp.get("path") if isinstance(disp.get("path"), str) else ""
                    body_parts = []
                    if plan_path:
                        body_parts.append(f"`{plan_path}`")
                    if plan_text:
                        body_parts.append(plan_text)
                    body = "\n\n".join(body_parts) or tr("请审阅当前计划", "Please review the current plan")
                    raw_opts = disp.get("options") if isinstance(disp.get("options"), list) else []
                    labels = []
                    for opt in raw_opts:
                        if isinstance(opt, str) and opt.strip():
                            labels.append(opt.strip())
                        elif isinstance(opt, dict) and isinstance(opt.get("label"), str) and opt["label"].strip():
                            labels.append(opt["label"].strip())
                    if labels:
                        opt_labels = [*labels, tr("拒绝计划", "Reject plan")]
                        opt_values = [*("opt:" + lbl for lbl in labels), "rejected"]
                    else:
                        opt_labels = [tr("批准计划", "Approve plan"), tr("拒绝计划", "Reject plan")]
                        opt_values = ["approved", "rejected"]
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
                    self.request(
                        ident,
                        {**interaction, "_planReview": True, "_cancelChoice": "rejected"},
                        tr("计划审阅 (Plan Review)", "Plan Review"),
                        body,
                        [{"id": "submit", "label": tr("提交", "Submit")}, {"id": "rejected", "label": tr("拒绝", "Reject")}],
                        questions,
                        submit_choice="submit",
                        skip_choice="rejected",
                    )
                    continue
                if inp:
                    body = json.dumps(inp, ensure_ascii=False)
                elif isinstance(disp, dict) and disp:
                    body = json.dumps(disp, ensure_ascii=False)
                else:
                    body = request.get("action", "")
                self.request(ident, interaction, request.get("toolName") or request.get("tool_name") or tr("审批", "Approval"),
                    body, [{"id": "approved", "label": tr("允许", "Allow")},
                    {"id": "session", "label": tr("本会话允许", "Allow for session")},
                    {"id": "rejected", "label": tr("拒绝", "Reject")}])
            else:
                questions = []
                for q in request.get("questions", []):
                    opts = q.get("options", [])
                    questions.append({"id": q["id"], "header": q.get("header", ""), "prompt": q.get("question", ""),
                        "options": [o["label"] for o in opts],
                        "optionValues": [o["id"] for o in opts],
                        "multiple": q.get("multi_select", q.get("multiSelect", False)),
                        "allowOther": q.get("allow_other", q.get("allowOther", False)), "required": True})
                self.request(ident, interaction, "Answer", "",
                    [{"id": "submit", "label": tr("提交", "Submit")}, {"id": "cancel", "label": tr("终止提问", "Cancel prompt")}],
                    questions, submit_choice="submit", skip_choice="cancel")
        for ident in list(self.pending_requests):
            if ident not in pending:
                self.answered(ident)

    def prompt(self, payload):
        ident = payload["submissionId"]
        content = [{"type": "text", "text": payload["text"]}] if payload.get("text") else []
        uploaded_ids = []
        try:
            for raw_path in payload.get("images", []):
                p = Path(raw_path)
                mime = mimetypes.guess_type(raw_path)[0]
                if mime not in ("image/png", "image/jpeg", "image/webp", "image/gif"):
                    raise Rejected(tr("不支持的图片类型", "Unsupported image type"))
                if not p.is_file() or p.stat().st_size > 20 * 1024 * 1024:
                    raise Rejected(tr("图片不可读或超过 20 MiB", "Image is unreadable or exceeds 20 MiB"))
                uploaded = self.api.upload_file(p.name or "image", mime, p.read_bytes())
                file_id = uploaded.get("id") or ""
                if not file_id:
                    raise KimiWebRejected(422, tr("Kimi Web 未返回上传文件 ID", "Kimi Web did not return uploaded file ID"))
                uploaded_ids.append(file_id)
                block = {"type": "image", "source": {"kind": "file", "file_id": file_id}}
                if p.name:
                    block["name"] = p.name
                content.append(block)
            result = self.api.request("POST", self.path + ("/steer" if payload.get("steer") else "/prompts"),
                {"prompt_id": ident, "content": content})
        except Rejected:
            for fid in uploaded_ids:
                try:
                    self.api.request("DELETE", "/files/" + encoded(fid))
                except Exception:
                    pass
            raise
        if result.get("prompt_id") != ident or result.get("user_message_id") != ident:
            raise ConnectionError(tr("Kimi Web 返回的提交身份不一致，结果待确认", "Kimi Web returned a different submission identity; result unconfirmed"))
        if self.delivery_storage_error is None and self.close_error is None and self.data.get("error"):
            self.update(error=None)
        self.refresh_wake.set()
        return True

    def answer(self, payload):
        raw = self.pending_requests.get(payload["id"])
        if not raw:
            raise Rejected(tr("Kimi 请求已结束", "Kimi request has ended"))
        kind = raw["interactionKind"]
        choice = payload["choice"]
        if kind == "approval":
            if raw.get("_planReview"):
                if choice == "rejected":
                    body = {"kind": "approval", "decision": "rejected"}
                elif choice == "submit":
                    vals = payload.get("answers", {}).get("decision", [])
                    if not isinstance(vals, list) or len(vals) != 1 or not isinstance(vals[0], str) or not vals[0].removeprefix("\u0000raw:").strip():
                        raise Rejected(tr("请选择计划审阅结果或输入意见", "Choose a plan review action or enter feedback"))
                    val = vals[0]
                    if val == "approved":
                        body = {"kind": "approval", "decision": "approved"}
                    elif val == "rejected":
                        body = {"kind": "approval", "decision": "rejected"}
                    elif val.startswith("opt:"):
                        body = {"kind": "approval", "decision": "approved", "selected_label": val[4:]}
                    else:
                        body = {"kind": "approval", "decision": "rejected", "feedback": val.removeprefix("\u0000raw:").strip()}
                else:
                    raise Rejected(tr("无效审批选项", "Invalid approval choice"))
            else:
                if choice not in ("approved", "rejected", "session"):
                    raise Rejected(tr("无效审批选项", "Invalid approval choice"))
                body = {"kind": "approval", "decision": "approved" if choice == "session" else choice}
                if choice == "session":
                    body["scope"] = "session"
        elif choice == "cancel":
            body = {"kind": "question", "dismissed": True}
        elif choice == "submit":
            answers = {}
            for question in raw["request"]["questions"]:
                values = payload.get("answers", {}).get(question["id"], [])
                opts = question.get("options", [])
                by_id = {o["id"]: o["id"] for o in opts}
                by_label = {o["label"]: o["id"] for o in opts}
                selected = []
                other = []
                valid = bool(values)
                for v in values:
                    if not isinstance(v, str):
                        valid = False
                        break
                    if v.startswith("\u0000raw:"):
                        raw_text = v[5:].strip()
                        if not raw_text:
                            valid = False
                            break
                        other.append(raw_text)
                    elif not v.strip():
                        valid = False
                        break
                    elif v in by_id:
                        if by_id[v] not in selected:
                            selected.append(by_id[v])
                    elif v in by_label:
                        if by_label[v] not in selected:
                            selected.append(by_label[v])
                    else:
                        other.append(v)
                multiple = question.get("multi_select", question.get("multiSelect", False))
                allow_other = question.get("allow_other", question.get("allowOther", False))
                if not valid or (not multiple and len(values) != 1) or (other and not allow_other):
                    raise Rejected(tr("Kimi 答案无效或不完整", "Invalid or incomplete Kimi answer"))
                if other:
                    answer = {"kind": "multi_with_other", "option_ids": selected, "other_text": "\n".join(other)} if selected else {"kind": "other", "text": "\n".join(other)}
                else:
                    answer = {"kind": "multi", "option_ids": selected} if multiple else {"kind": "single", "option_id": selected[0]}
                answers[question["id"]] = answer
            body = {"kind": "question", "answers": answers}
        else:
            raise Rejected(tr("无效提问选项", "Invalid question choice"))
        self.api.request("POST", self.path + "/interactions/" + encoded(payload["id"]), body)
        with self.lock:
            self.ws_interactions.pop(payload["id"], None)
        self.answered(payload["id"])
        self.refresh_wake.set()
        return {}

    def configure(self, payload):
        settings = {}
        for key, target in (("model", "model"), ("effort", "thinking"), ("permission", "permission_mode"), ("planMode", "plan_mode")):
            if key in payload and (key != "effort" or payload[key]):
                settings[target] = payload[key]
        configured = self.api.request("POST", self.path + "/profile", {"agent_config": settings})
        if isinstance(configured, dict) and isinstance(configured.get("agent"), dict):
            with self.lock:
                self.agent_state = dict(configured["agent"])
        return self.refresh()

    def rename(self, title):
        self.api.request("POST", self.path + "/profile", {"title": title})
        return self.refresh()

    def compact(self):
        self.api.request("POST", self.path + ":compact", {})
        self.refresh_wake.set()
        return {}

    def stop(self):
        if getattr(getattr(self, "gateway", None), "is_kap", False) is True:
            self.api.request("POST", self.path + ":cancel", {})
        else:
            try:
                self.api.request("POST", self.path + ":abort", {})
            except KimiWebRejected as error:
                if error.code not in (404, 40001):
                    raise
                self.api.request("POST", self.path + ":cancel", {})
        self.refresh_wake.set()
        return {}

    def queue_change(self, payload):
        if payload.get("steer"):
            if getattr(getattr(self, "gateway", None), "is_kap", False) is True:
                self.api.request("POST", self.path + "/prompts:steer", {"prompt_ids": [payload["id"]]})
            else:
                try:
                    self.api.request("POST", self.path + "/prompts/" + encoded(payload["id"]) + ":steer", {})
                except KimiWebRejected as error:
                    if error.code not in (404, 40001):
                        raise
                    self.api.request("POST", self.path + "/prompts:steer", {"prompt_ids": [payload["id"]]})
        else:
            self.api.request("POST", self.path + "/prompts/" + encoded(payload["id"]) + ":abort", {})
        return self.refresh()

    def release_mode(self):
        return "observer" if self.data.get("historyReady") else None

    def stop_observation(self):
        close_error = None
        if self.peer:
            try:
                self.peer.close()
            except Exception as error:
                close_error = error
        self.refresh_wake.set()
        worker = getattr(self, "refresh_thread", None)
        if worker and worker is not threading.current_thread():
            worker.join(timeout=35)
            if worker.is_alive():
                raise OSError(tr("Kimi Web 历史同步尚未停止", "Kimi Web history sync has not stopped"))
        if close_error is not None:
            raise close_error

    def finish_observer_close(self):
        self.stop_observation()
        super().finish_observer_close()

    def destroy_resources(self):
        try:
            self.stop_observation()
        except Exception as error:
            self.diagnostic("kimi-web-destroy-stop-observation", error)
        super().destroy_resources()
