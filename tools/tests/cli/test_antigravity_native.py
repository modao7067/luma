#!/usr/bin/env python3
import sys
sys.dont_write_bytecode = True
import base64
import gzip
import http.server
import json
import os
import pathlib
import socket
import struct
import subprocess
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[3]
BRIDGE = ROOT / "apps/gui/app/src/main/assets/cli_bridge"
sys.path.insert(0, str(BRIDGE))

from luma_cli.antigravity_agy_acp import AGY_ACP_PROTOCOL, AntigravityAgyAcpSession
from luma_cli.antigravity_native import AntigravityNativeSession
from luma_cli.antigravity_native_transport import (
    AGY_NATIVE_PROTOCOL,
    AgyNativeGateway,
    ConnectRpcClient,
    _GATEWAYS,
    _GATEWAYS_LOCK,
    close_agy_native_gateway,
    has_live_agy_native_gateway,
    prewarm_agy_native_gateway,
    reap_idle_agy_native_gateway,
)
from luma_cli.base import Session, item
from luma_cli.server import Manager, NATIVE_PROTOCOLS, serve
from luma_cli.transport import Rejected


def _frame(obj, flags=0, compress=False):
    raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    if compress:
        raw = gzip.compress(raw)
        flags |= 1
    return struct.pack(">BI", flags, len(raw)) + raw


def _chunk(data):
    return f"{len(data):x}\r\n".encode("ascii") + data + b"\r\n"


class _MockAgyServer:
    def __init__(self, csrf="test-csrf-token"):
        self.csrf = csrf
        self.auth_ok = True
        self.calls = []
        self.sent_messages = []
        self.deleted_agent_messages = []
        self.fail_delete_agent_message = None
        self.fail_send_message = None
        self.interactions = []
        self.cancelled = []
        self.renamed = []
        self.reverted = []
        self.forked = []
        self.cascades = {}
        self.subagent_steps = {}
        self.trajectory_summaries = {}
        self.stream_queues = {}
        self.stream_lock = threading.Lock()
        self.active_summary_status = "CASCADE_RUN_STATUS_IDLE"
        self.use_gzip_stream = False
        self.fail_stream = False
        self.fail_catalog_count = 0
        self.empty_catalog = False
        self.on_send_message = None
        self.fail_interaction_status = None
        self.fail_subagent_read = False
        self.trajectories_override = None
        self.trajectories_fail = False
        self.paginated_steps = {}
        self.metadata_num_steps = {}
        self._next_id = 1
        outer = self

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def log_message(self, fmt, *args):
                return

            def _send_json(self, code, obj):
                raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
                self.send_response(code)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Connection", "close")
                self.end_headers()
                self.wfile.write(raw)

            def do_POST(self):
                if self.headers.get("x-codeium-csrf-token") != outer.csrf:
                    self._send_json(403, {"code": "permission_denied", "message": "bad csrf"})
                    return
                length = int(self.headers.get("Content-Length", "0"))
                raw = self.rfile.read(length) if length > 0 else b""
                ctype = self.headers.get("Content-Type", "")
                if "application/connect+json" in ctype and len(raw) >= 5:
                    fl = struct.unpack(">I", raw[1:5])[0]
                    body = json.loads(raw[5 : 5 + fl].decode("utf-8")) if fl > 0 else {}
                else:
                    body = json.loads(raw.decode("utf-8")) if raw else {}
                method = self.path.rsplit("/", 1)[-1]
                outer.calls.append((self.path, method, body))

                if method == "Heartbeat":
                    self._send_json(200, {})
                    return
                if method == "HasAuthToken":
                    self._send_json(200, {"hasToken": outer.auth_ok})
                    return
                if method == "GetAuthStatus":
                    self._send_json(200, {"authResult": {"hasValidAuth": outer.auth_ok}})
                    return
                if method == "GetCascadeModelConfigData":
                    if outer.fail_catalog_count > 0:
                        outer.fail_catalog_count -= 1
                        self._send_json(504, {"code": "deadline_exceeded", "message": "catalog timeout"})
                        return
                    if outer.empty_catalog:
                        self._send_json(200, {"clientModelConfigs": [], "groupedModels": {}})
                        return
                    self._send_json(200, {
                        "clientModelConfigs": [
                            {
                                "label": "Gemini Neon (Low)",
                                "modelId": "gemini-neon-low",
                                "modelOrAlias": {"model": "MODEL_PLACEHOLDER_NEON_LOW"},
                                "supportsImages": True,
                            },
                            {
                                "label": "Gemini Neon (High)",
                                "modelId": "gemini-neon-high",
                                "modelOrAlias": {"model": "MODEL_PLACEHOLDER_NEON_HIGH"},
                                "supportsImages": True,
                            },
                            {
                                "label": "Solo Fast",
                                "modelId": "solo-fast",
                                "modelOrAlias": {"model": "MODEL_PLACEHOLDER_SOLO"},
                                "supportsImages": False,
                            },
                        ],
                        "groupedModels": {
                            "gemini-neon": {
                                "displayName": "Gemini Neon",
                                "supportedThinkingLevels": [
                                    {"thinkingSuffix": "low"},
                                    {"thinkingSuffix": "high"},
                                ],
                            }
                        },
                        "defaultOverrideModelConfig": {
                            "modelOrAlias": {"model": "MODEL_PLACEHOLDER_NEON_HIGH"}
                        },
                    })
                    return
                if method == "GetAllSkills":
                    self._send_json(200, {"skills": [{"name": "demo-skill", "path": "/tmp/demo-skill"}]})
                    return
                if method == "StartCascade":
                    cid = f"cas-native-{outer._next_id}"
                    outer._next_id += 1
                    outer.cascades[cid] = {
                        "trajectoryId": f"traj-{cid}",
                        "workspaces": [{"workspaceFolderAbsoluteUri": u} for u in body.get("workspaceUris") or ()],
                        "title": "",
                        "steps": [],
                    }
                    self._send_json(200, {"cascadeId": cid})
                    return
                if method == "GetConversationMetadata":
                    cid = body.get("conversationId")
                    info = outer.cascades.get(cid)
                    if not info:
                        self._send_json(404, {"code": "not_found", "message": "unknown cascade"})
                        return
                    resp_meta = {
                        "trajectoryId": info["trajectoryId"],
                        "metadata": {"workspaces": info["workspaces"]},
                    }
                    if cid in outer.metadata_num_steps:
                        resp_meta["numSteps"] = outer.metadata_num_steps[cid]
                    self._send_json(200, resp_meta)
                    return
                if method == "GetConversation":
                    cid = body.get("conversationId")
                    info = outer.cascades.get(cid) or {}
                    self._send_json(200, {"annotations": {"title": info.get("title", "")}})
                    return
                if method == "GetCascadeTrajectorySteps":
                    cid = body.get("cascadeId")
                    if cid in outer.subagent_steps:
                        if outer.fail_subagent_read:
                            self._send_json(504, {"code": "deadline_exceeded", "message": "subagent timeout"})
                            return
                        offset = int(body.get("stepOffset") or 0)
                        src = outer.subagent_steps[cid]
                        if isinstance(src, tuple):
                            page_size, all_steps = src
                            self._send_json(200, {"steps": list(all_steps[offset : offset + page_size])})
                        else:
                            self._send_json(200, {"steps": list(src[offset:])})
                        return
                    if cid in outer.paginated_steps:
                        offset = int(body.get("stepOffset") or 0)
                        page_size, all_steps = outer.paginated_steps[cid]
                        if page_size < 0:
                            self._send_json(504, {"code": "deadline_exceeded", "message": "steps timeout"})
                            return
                        self._send_json(200, {"steps": list(all_steps[offset : offset + page_size])})
                        return
                    info = outer.cascades.get(cid) or {}
                    self._send_json(200, {"steps": list(info.get("steps") or [])})
                    return
                if method == "GetAllCascadeTrajectories":
                    if outer.trajectories_fail:
                        self._send_json(504, {"code": "deadline_exceeded", "message": "trajectories timeout"})
                        return
                    if outer.trajectories_override is not None:
                        self._send_json(200, outer.trajectories_override)
                        return
                    summaries = {
                        cid: {"status": outer.active_summary_status}
                        for cid in outer.cascades
                    }
                    for sid, sdata in outer.trajectory_summaries.items():
                        summaries[sid] = dict(sdata)
                    self._send_json(200, {"trajectorySummaries": summaries})
                    return
                if method == "SendUserCascadeMessage":
                    outer.sent_messages.append(body)
                    if outer.fail_send_message is not None:
                        code_num, code_str, msg = outer.fail_send_message
                        self._send_json(code_num, {"code": code_str, "message": msg})
                        return
                    if outer.on_send_message is not None:
                        outer.on_send_message(body)
                    self._send_json(200, {})
                    return
                if method == "HandleCascadeUserInteraction":
                    outer.interactions.append(body)
                    if outer.fail_interaction_status is not None:
                        code_num, code_str = outer.fail_interaction_status
                        self._send_json(code_num, {"code": code_str, "message": f"interaction error {code_str}"})
                        return
                    self._send_json(200, {})
                    return
                if method == "RequestAgentStatePageUpdate":
                    self._send_json(200, {})
                    return
                if method == "CancelCascadeInvocation":
                    outer.cancelled.append(body)
                    self._send_json(200, {})
                    return
                if method == "DeleteAgentMessage":
                    outer.deleted_agent_messages.append(body)
                    if outer.fail_delete_agent_message is not None:
                        code_num, code_str, msg = outer.fail_delete_agent_message
                        self._send_json(code_num, {"code": code_str, "message": msg})
                        return
                    self._send_json(200, {})
                    return
                if method == "UpdateConversationAnnotations":
                    outer.renamed.append(body)
                    cid = body.get("cascadeId")
                    if cid in outer.cascades:
                        outer.cascades[cid]["title"] = (body.get("annotations") or {}).get("title", "")
                    self._send_json(200, {})
                    return
                if method == "GetTurnDiff":
                    self._send_json(200, {"files": [{"path": "a.txt", "additions": 1, "deletions": 1}]})
                    return
                if method == "GetRevertPreview":
                    self._send_json(200, {"files": [{"path": "a.txt", "diff": "-old\n+new"}]})
                    return
                if method == "RevertToCascadeStep":
                    outer.reverted.append(body)
                    self._send_json(200, {})
                    return
                if method == "ForkConversation":
                    outer.forked.append(body)
                    self._send_json(200, {"cascadeId": "cas-forked-1"})
                    return
                if method == "StreamAgentStateUpdates":
                    if outer.fail_stream:
                        self._send_json(503, {"code": "unavailable", "message": "stream down"})
                        return
                    cid = body.get("conversationId")
                    q = []
                    cond = threading.Condition()
                    with outer.stream_lock:
                        outer.stream_queues[cid] = (q, cond)
                    self.send_response(200)
                    self.send_header("Content-Type", "application/connect+json")
                    self.send_header("Transfer-Encoding", "chunked")
                    self.end_headers()
                    info = outer.cascades.get(cid) or {"trajectoryId": f"traj-{cid}", "steps": []}
                    init_frame = _frame(
                        {
                            "update": {
                                "trajectoryId": info["trajectoryId"],
                                "status": "CASCADE_RUN_STATUS_IDLE",
                                "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                                "fullyIdle": True,
                                "mainTrajectoryUpdate": {
                                    "stepsUpdate": {
                                        "indices": list(range(len(info["steps"]))),
                                        "steps": list(info["steps"]),
                                        "totalLength": len(info["steps"]),
                                    }
                                },
                            }
                        },
                        compress=outer.use_gzip_stream,
                    )
                    try:
                        self.wfile.write(_chunk(init_frame))
                        self.wfile.flush()
                        while True:
                            with cond:
                                while not q:
                                    cond.wait(timeout=0.5)
                                item_ev = q.pop(0)
                            if item_ev is None:
                                self.wfile.write(_chunk(_frame({}, flags=2)))
                                self.wfile.write(b"0\r\n\r\n")
                                self.wfile.flush()
                                return
                            self.wfile.write(_chunk(_frame({"update": item_ev}, compress=outer.use_gzip_stream)))
                            self.wfile.flush()
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        return
                self._send_json(404, {"code": "unimplemented", "message": method})

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()

    def push_update(self, cascade_id, update):
        deadline = time.monotonic() + 3.0
        while time.monotonic() < deadline:
            with self.stream_lock:
                pair = self.stream_queues.get(cascade_id)
            if pair is not None:
                q, cond = pair
                with cond:
                    q.append(update)
                    cond.notify_all()
                return
            time.sleep(0.01)
        raise AssertionError(f"stream not connected for {cascade_id}")

    def close(self):
        with self.stream_lock:
            for q, cond in self.stream_queues.values():
                with cond:
                    q.append(None)
                    cond.notify_all()
        self.server.shutdown()
        self.server.server_close()


class _FakeSession(Session):
    def connect(self):
        self.update(connected=True, nativeId="fake-1")


def _apply_delta(rows, snap):
    if snap.get("deltaMode") != "delta":
        return [dict(m) for m in snap["messages"]]
    remove_ids = set(snap.get("removeRowIds") or ())
    upserts = {r["id"]: dict(r) for r in snap.get("upsertRows") or ()}
    out = []
    for cur in rows:
        if cur["id"] in remove_ids:
            continue
        rep = upserts.pop(cur["id"], None)
        out.append(rep if rep is not None else cur)
    out.extend(upserts.values())
    return out


class DeltaSyncAndSubagentDetailTests(unittest.TestCase):
    def test_delta_snapshot_equivalence_across_mutations_overflow_and_receipts(self):
        s = _FakeSession({"id": "delta-1", "cli": "Antigravity", "cwd": "/tmp"}, lambda: None)
        s.update(connected=True, nativeId="n1")
        s.row(item("u1", "user", "hello", status="completed"))
        s.row(item("a1", "assistant", "first", status="running"))

        full0 = s.snapshot(delta=True, rows_after=None, base_instance=None)
        self.assertEqual(full0["deltaMode"], "full")
        self.assertIn("rowsRevision", full0)
        self.assertIn("snapshotInstanceId", full0)
        client_rows = list(full0["messages"])
        rows_rev = full0["rowsRevision"]
        inst = full0["snapshotInstanceId"]

        s.row(item("a1", "assistant", "first streaming...", status="running"))
        d1 = s.snapshot(delta=True, rows_after=rows_rev, base_instance=inst)
        self.assertEqual(d1["deltaMode"], "delta")
        self.assertNotIn("messages", d1)
        self.assertEqual([r["id"] for r in d1["upsertRows"]], ["a1"])
        self.assertEqual(d1["removeRowIds"], [])
        client_rows = _apply_delta(client_rows, d1)
        self.assertEqual(client_rows, s.snapshot()["messages"])
        rows_rev = d1["rowsRevision"]

        s.row(item("t1", "tool", "ls", status="completed"))
        s.row(item("a2", "assistant", "done", status="completed"))
        s.rows.pop("t1")
        d2 = s.snapshot(delta=True, rows_after=rows_rev, base_instance=inst)
        self.assertEqual(d2["deltaMode"], "delta")
        self.assertIn("t1", d2["removeRowIds"])
        self.assertEqual([r["id"] for r in d2["upsertRows"]], ["a2"])
        client_rows = _apply_delta(client_rows, d2)
        self.assertEqual(client_rows, s.snapshot()["messages"])
        rows_rev = d2["rowsRevision"]

        s.receipt("u1", "unknown")
        d3 = s.snapshot(delta=True, rows_after=rows_rev, base_instance=inst)
        self.assertEqual(d3["deltaMode"], "delta")
        self.assertIn("u1", [r["id"] for r in d3["upsertRows"]])
        client_rows = _apply_delta(client_rows, d3)
        self.assertEqual(client_rows, s.snapshot()["messages"])
        rows_rev = d3["rowsRevision"]

        mismatch = s.snapshot(delta=True, rows_after=rows_rev, base_instance="wrong-instance")
        self.assertEqual(mismatch["deltaMode"], "full")
        self.assertIn("messages", mismatch)

        s.rows.clear()
        s.row(item("after-clear", "assistant", "fresh", status="completed"))
        after_clear = s.snapshot(delta=True, rows_after=rows_rev, base_instance=inst)
        self.assertEqual(after_clear["deltaMode"], "full")
        self.assertEqual([m["id"] for m in after_clear["messages"]], ["after-clear"])
        rows_rev = after_clear["rowsRevision"]
        client_rows = list(after_clear["messages"])

        for i in range(600):
            s.row(item(f"burst-{i}", "assistant", f"m{i}", status="completed"))
        overflow = s.snapshot(delta=True, rows_after=rows_rev, base_instance=inst)
        self.assertEqual(overflow["deltaMode"], "full")
        self.assertEqual(len(overflow["messages"]), 601)

    def test_subagent_summaries_and_on_demand_read_and_watch_coalescing(self):
        s = _FakeSession({"id": "sub-1", "cli": "Antigravity", "cwd": "/tmp"}, lambda: None)
        s.update(connected=True, nativeId="n-sub")
        s.subagent(
            "child-1",
            name="Researcher",
            role="research",
            status="running",
            messages=[item("c1", "assistant", "working", status="running")],
        )
        summary_snap = s.snapshot(subagent_summaries=True)
        self.assertEqual(len(summary_snap["subAgents"]), 1)
        sa = summary_snap["subAgents"][0]
        self.assertNotIn("messages", sa)
        self.assertEqual(sa["messageCount"], 1)

        detail1 = s.read_subagent("child-1")
        self.assertEqual(len(detail1["messages"]), 1)
        rev1 = detail1["revision"]
        self.assertTrue(s.read_subagent("child-1", after=rev1)["unchanged"])

        s.subagent(
            "child-1",
            status="succeeded",
            messages=[
                item("c1", "assistant", "working", status="completed"),
                item("c2", "assistant", "finished", status="completed"),
            ],
        )
        detail2 = s.read_subagent("child-1", after=rev1)
        self.assertFalse(detail2.get("unchanged"))
        self.assertEqual(len(detail2["messages"]), 2)
        self.assertGreater(detail2["revision"], rev1)

        emits = []
        s._watch_notify = lambda: emits.append(time.monotonic())
        s.update(running=True)
        emits.clear()
        for i in range(10):
            s.row(item("stream-tail", "assistant", f"tok-{i}", status="running"))
        time.sleep(0.06)
        self.assertGreaterEqual(len(emits), 1)
        self.assertLess(len(emits), 10)
        before_stop = len(emits)
        s.update(running=False)
        self.assertGreater(len(emits), before_stop)


class AntigravityNativeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="luma-agy-native-")
        self.root = pathlib.Path(self.tmp.name)
        self.ws = self.root / "work"
        self.ws.mkdir()
        self.gemini = self.root / ".gemini"
        self.daemon_dir = self.gemini / "antigravity-cli" / "daemon"
        self.daemon_dir.mkdir(parents=True)
        self.mock = _MockAgyServer()
        self.sessions = []
        with _GATEWAYS_LOCK:
            _GATEWAYS.clear()

    def tearDown(self):
        for s in self.sessions:
            if getattr(s, "peer", None):
                s.peer.close()
        self.mock.close()
        with _GATEWAYS_LOCK:
            _GATEWAYS.clear()
        self.tmp.cleanup()

    def _write_cli_server_json(self, pid=None):
        (self.daemon_dir / "cli-server.json").write_text(
            json.dumps({
                "pid": pid or os.getpid(),
                "port": self.mock.port,
                "csrfToken": self.mock.csrf,
                "version": "1.6.2",
                "mode": "server",
            }),
            encoding="utf-8",
        )

    def _env(self, path_prefix=None, **extra):
        p = os.environ.get("PATH", "/usr/bin:/bin")
        if path_prefix:
            p = f"{path_prefix}:{p}"
        return {
            "HOME": str(self.root),
            "GEMINI_HOME": str(self.gemini),
            "PATH": p,
            **extra,
        }

    def _wait(self, pred, timeout=3.0):
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if pred():
                return
            time.sleep(0.01)
        self.fail("Condition did not settle in time")

    def test_native_lifecycle_permissions_ask_question_subagent_and_actions(self):
        self._write_cli_server_json()
        self.mock.use_gzip_stream = True
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state"
            with Manager(state_dir) as manager:
                s = manager.connect({
                    "id": "nat-1",
                    "cli": "Antigravity",
                    "cwd": str(self.ws),
                    "permission": "accept-edits",
                })
                self.sessions.append(s)
                self.assertIs(type(s), AntigravityNativeSession)
                self.assertEqual(s.config["nativeProtocol"], AGY_NATIVE_PROTOCOL)
                self.assertEqual(s.data["model"], "gemini-neon")
                self.assertEqual(s.data["effort"], "high")
                self.assertEqual(s.data["permission"], "accept-edits")
                self.assertTrue(s.data["planModeSupported"])
                self.assertFalse(s.data["planMode"])
                self.assertEqual([sk["name"] for sk in s.data["skills"]], ["demo-skill"])
                self.assertFalse(s.gateway.owned)

                cid = s.data["nativeId"]
                s.configure({"effort": "low", "permission": "always-proceed", "planMode": True})
                self.assertEqual(s.data["effort"], "low")
                self.assertEqual(s.data["permission"], "always-proceed")
                self.assertTrue(s.data["planMode"])
                self.assertTrue(s.data["skipPermissionsActive"])

                s.submit({"submissionId": "sub-1", "text": "hello native", "skills": ["demo-skill"]})
                self._wait(lambda: len(self.mock.sent_messages) == 1)
                sent = self.mock.sent_messages[0]
                self.assertEqual(sent["cascadeId"], cid)
                self.assertEqual(sent["clientMessageId"], "sub-1")
                self.assertEqual(sent["items"][0]["text"], "/demo-skill\nhello native")
                planner = sent["cascadeConfig"]["plannerConfig"]
                self.assertEqual(planner["requestedModel"]["model"], "MODEL_PLACEHOLDER_NEON_LOW")
                self.assertFalse(planner["toolConfig"]["autoAllowAllInteractions"])
                self.assertEqual(planner["toolConfig"]["permissionConfig"]["effectivePermissionPreset"], "AGENT_PERMISSION_PRESET_TURBO")
                self.assertIn("command(*)", planner["toolConfig"]["permissionConfig"]["effectiveGrants"]["allow"])
                self.assertEqual(planner["toolConfig"]["runCommand"]["autoCommandConfig"]["autoExecutionPolicy"], "CASCADE_COMMANDS_AUTO_EXECUTION_EAGER")
                self.assertTrue(planner["agenticModeConfig"]["useSlashPlan"])
                self.assertTrue(sent["customAgentSpec"]["builtinAgent"]["defaultAgent"]["planExecute"])

                s.prompt({"submissionId": "sub-steer", "text": "steer me", "steer": True})
                self.assertEqual(self.mock.sent_messages[-1]["deliveryStrategy"], "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION")
                s.prompt({"submissionId": "sub-queue", "text": "queue me", "steer": False})
                self.assertEqual(self.mock.sent_messages[-1]["deliveryStrategy"], "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE")

                bg_log = self.root / "bg.log"
                bg_log.write_text("compiling...\n42 passed\n", encoding="utf-8")
                self.mock.subagent_steps["child-cas-1"] = [
                    {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "audit module"}},
                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"thinking": "checking", "response": "all clean"}},
                ]

                self.mock.push_update(cid, {
                    "trajectoryId": f"traj-{cid}",
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "openElsewhere": True,
                    "contextWindowUsage": {"estimatedTokensUsed": 12000, "maxContextTokens": 200000},
                    "backgroundTasksUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "backgroundTasks": [{"taskSnapshot": {"taskId": "bg-1", "stepIndex": 2, "logUri": f"file://{bg_log}", "isDaemon": False}}],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2, 3, 4],
                            "totalLength": 5,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "hello native", "clientMessageId": "sub-1"}},
                                {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"thinking": "plan carefully", "response": "working on it"}},
                                {
                                    "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                    "status": "CORTEX_STEP_STATUS_WAITING",
                                    "metadata": {"toolCall": {"name": "run_command", "argumentsJson": json.dumps({"CommandLine": "echo hi"})}},
                                    "runCommand": {"commandLine": "echo hi"},
                                    "requestedInteraction": {"permission": {}},
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_ASK_QUESTION",
                                    "status": "CORTEX_STEP_STATUS_WAITING",
                                    "requestedInteraction": {
                                        "askQuestion": {
                                            "questions": [{
                                                "question": "Pick target?",
                                                "isMultiSelect": True,
                                                "options": [
                                                    {"id": "opt_a", "text": "Option A"},
                                                    {"id": "opt_b", "text": "Option B"},
                                                ],
                                            }]
                                        }
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                    "status": "CORTEX_STEP_STATUS_RUNNING",
                                    "invokeSubagent": {
                                        "subagents": [{"typeName": "research", "role": "Auditor", "initialPrompt": "audit module", "modelOption": "flash"}],
                                        "results": [{"conversationId": "child-cas-1"}],
                                    },
                                },
                            ],
                        },
                        "generatorMetadatasUpdate": {
                            "indices": [0],
                            "generatorMetadatas": [{"chatModel": {"usage": {"inputTokens": 2000, "cacheReadTokens": 8000, "responseOutputTokens": 500, "model": "MODEL_PLACEHOLDER_NEON_LOW"}}}],
                        },
                    },
                })

                self._wait(lambda: len(s.data["requests"]) == 2 and "child-cas-1" in s.subagents and bool(s.data["metrics"]))
                self.assertEqual(s.config["receipts"]["sub-1"], "accepted")
                self.assertTrue(s.config["consumedSubmissions"]["sub-1"])
                self.assertEqual(s.rows["step-1-thought"]["role"], "reasoning")
                self.assertEqual(s.rows["step-1-thought"]["kind"], "reasoning")
                self.assertEqual(s.rows["step-1-reply"]["role"], "assistant")
                self.assertIsNotNone(s.data["permissionNotice"])
                self.assertIsNotNone(s.fast_release_blocker())
                self.assertTrue(any("12000" in m["value"] and "200000" in m["value"] and "6.0%" in m["value"] for m in s.data["metrics"]), s.data["metrics"])
                self.assertTrue(any("80.0%" in m["value"] for m in s.data["metrics"]), s.data["metrics"])

                perm_req = next(r for r in s.data["requests"] if r["id"].startswith("step-2-"))
                ask_req = next(r for r in s.data["requests"] if r["id"].startswith("step-3-"))
                self.assertEqual(ask_req["questions"][0]["options"], ["Option A", "Option B"])
                self.assertEqual(ask_req["questions"][0]["optionValues"], ["opt_a", "opt_b"])

                s.answer({"id": perm_req["id"], "choice": "allow_conversation"})
                s.answer({"id": ask_req["id"], "choice": "submit", "answers": {"q-0": ["opt_a", "\u0000raw:custom note"]}})
                self.assertEqual(len(self.mock.interactions), 2)
                self.assertEqual(
                    self.mock.interactions[0]["interaction"]["permission"],
                    {"allow": True, "scope": "PERMISSION_SCOPE_CONVERSATION"},
                )
                aq_resp = self.mock.interactions[1]["interaction"]["askQuestion"]["responses"][0]
                self.assertEqual(aq_resp["question"], "Pick target?")
                self.assertEqual(aq_resp["selectedOptionIds"], ["opt_a"])
                self.assertEqual(aq_resp["writeInResponse"], "custom note")
                self.assertFalse(aq_resp["skipped"])

                sub_detail = s.read_subagent("child-cas-1")
                self.assertEqual(len(sub_detail["messages"]), 3)
                self.assertTrue(s.read_subagent("child-cas-1", after=sub_detail["revision"])["unchanged"])

                self.mock.trajectory_summaries["child-cas-1"] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 2,
                    "latestExecutorTerminationReason": "EXECUTOR_TERMINATION_REASON_NO_TOOL_CALL",
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "openElsewhere": False,
                    "backgroundTasksUpdate": {"indices": [], "totalLength": 0, "backgroundTasks": []},
                })
                self._wait(lambda: not s.data["running"] and s.subagents["child-cas-1"]["status"] == "succeeded")
                self.assertIsNone(s.fast_release_blocker())
                self.assertIsNone(s.data["permissionNotice"])

                s.rename("Native Renamed")
                self.assertEqual(s.data["title"], "Native Renamed")
                self.assertEqual(self.mock.renamed[-1]["annotations"]["title"], "Native Renamed")

                term = s.action("terminal", {})
                self.assertEqual(
                    term["terminal"]["argv"],
                    ["agy", "--server", "-r", cid, "--model", "gemini-neon-low", "--effort", "low", "--mode", "plan", "--dangerously-skip-permissions"],
                )
                self.assertEqual(term["terminal"]["nativeId"], cid)
                self.assertRegex(term["terminal"]["instanceId"], r"^[a-f0-9]{32}$")

                s.configure({"model": "solo-fast", "permission": "accept-edits", "planMode": False})
                term_edit = s.action("terminal", {})
                self.assertEqual(
                    term_edit["terminal"]["argv"],
                    ["agy", "--server", "-r", cid, "--model", "solo-fast", "--mode", "accept-edits"],
                )

                s.configure({"permission": "default"})
                term_default = s.action("terminal", {})
                self.assertEqual(
                    term_default["terminal"]["argv"],
                    ["agy", "--server", "-r", cid, "--model", "solo-fast"],
                )

                diff_res = s.action("turn-diff", {"stepIndex": 2, "statsOnly": True})
                self.assertEqual(diff_res["turnDiff"]["files"][0]["path"], "a.txt")
                prev_res = s.action("revert-preview", {"stepIndex": 1})
                self.assertEqual(prev_res["revertPreview"]["files"][0]["path"], "a.txt")
                rev_res = s.action("revert", {"stepIndex": 1})
                self.assertEqual(rev_res["revertedToStep"], 1)
                fork_res = s.action("fork", {"stepIndex": 1})
                self.assertEqual(fork_res["fork"]["cascadeId"], "cas-forked-1")

                s.stop()
                self.assertEqual(self.mock.cancelled[-1]["cascadeId"], cid)

                rel = manager.release("nat-1", {"nativeId": cid, "nativeProtocol": AGY_NATIVE_PROTOCOL})
                self.assertTrue(rel["released"])
                close_agy_native_gateway(state_dir)
                self.assertFalse(has_live_agy_native_gateway(state_dir))

    def test_unpinned_fallback_to_acp_when_native_unauthenticated_and_explicit_acp_preserved(self):
        self._write_cli_server_json()
        self.mock.auth_ok = False
        with patch.dict(os.environ, self._env(), clear=False), \
             patch.object(AntigravityAgyAcpSession, "connect", lambda sess: sess.update(connected=True, nativeId="acp-fb-1")):
            state_dir = self.root / "state-fb"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "fb-1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.assertIs(type(s), AntigravityAgyAcpSession)
                self.assertEqual(s.config["nativeProtocol"], AGY_ACP_PROTOCOL)
                self.assertTrue(s.data["connected"])
                self.assertTrue(s.data["permissionNotice"])

        self.mock.auth_ok = True
        with patch.dict(os.environ, self._env(), clear=False), \
             patch.object(AntigravityAgyAcpSession, "connect", lambda sess: sess.update(connected=True, nativeId="acp-pin-1")):
            state_dir2 = self.root / "state-pin"
            with Manager(state_dir2) as manager:
                calls_before = len(self.mock.calls)
                s2 = manager.connect({
                    "id": "pin-1",
                    "cli": "Antigravity",
                    "cwd": str(self.ws),
                    "nativeProtocol": AGY_ACP_PROTOCOL,
                })
                self.assertIs(type(s2), AntigravityAgyAcpSession)
                self.assertEqual(s2.config["nativeProtocol"], AGY_ACP_PROTOCOL)
                self.assertEqual(len(self.mock.calls), calls_before)

    def test_owned_gateway_launch_active_work_guard_and_idle_reap(self):
        bin_dir = self.root / "bin"
        bin_dir.mkdir()
        fake_agy = bin_dir / "agy"
        fake_agy.write_text(
            "#!/usr/bin/python3\n"
            "import json, os, pathlib, signal, sys, time\n"
            "if sys.argv[1:] == ['--version']:\n"
            "    print('1.6.2')\n"
            "    sys.exit(0)\n"
            "assert sys.argv[1:3] == ['server', 'run'], sys.argv\n"
            "daemon = pathlib.Path(os.environ['GEMINI_HOME']) / 'antigravity-cli' / 'daemon'\n"
            "daemon.mkdir(parents=True, exist_ok=True)\n"
            "(daemon / 'cli-server.json').write_text(json.dumps({\n"
            "    'pid': os.getpid(),\n"
            "    'port': int(os.environ['LUMA_MOCK_PORT']),\n"
            "    'csrfToken': os.environ['LUMA_MOCK_CSRF'],\n"
            "    'version': '1.6.2',\n"
            "    'mode': 'server',\n"
            "}))\n"
            "stop = False\n"
            "def on_term(*_):\n"
            "    global stop\n"
            "    stop = True\n"
            "signal.signal(signal.SIGTERM, on_term)\n"
            "while not stop:\n"
            "    time.sleep(0.05)\n",
            encoding="utf-8",
        )
        fake_agy.chmod(0o700)
        state_dir = self.root / "state-owned"
        with patch.dict(
            os.environ,
            self._env(path_prefix=str(bin_dir), LUMA_MOCK_PORT=str(self.mock.port), LUMA_MOCK_CSRF=self.mock.csrf),
            clear=False,
        ):
            self.assertTrue(prewarm_agy_native_gateway(state_dir))
            self.assertTrue(has_live_agy_native_gateway(state_dir))

            self.mock.cascades["busy-1"] = {"trajectoryId": "t-busy", "workspaces": [], "steps": []}
            self.mock.active_summary_status = "CASCADE_RUN_STATUS_RUNNING"
            reap_idle_agy_native_gateway(state_dir, max_idle_sec=0)
            self.assertTrue(has_live_agy_native_gateway(state_dir))

            self.mock.active_summary_status = "CASCADE_RUN_STATUS_IDLE"
            reap_idle_agy_native_gateway(state_dir, max_idle_sec=0)
            self.assertFalse(has_live_agy_native_gateway(state_dir))

            with Manager(state_dir) as manager:
                with patch("luma_cli.antigravity_native_transport.prewarm_agy_native_gateway", return_value=False), \
                     patch("luma_cli.antigravity_native_transport.probe_agy_native", return_value=True):
                    pw = manager.prewarm({"cli": "Antigravity", "cwd": str(self.ws)})
                self.assertFalse(pw["prewarmed"])
                self.assertFalse(manager._agy_standby_enabled)

    def test_http_endpoint_delta_sync_and_subagent_detail(self):
        self._write_cli_server_json()
        token = "native-http-token-" + "a" * 32
        token_file = self.root / "token"
        token_file.write_text(token, encoding="utf-8")
        state_dir = self.root / "state-http"
        with socket.socket() as sock:
            sock.bind(("127.0.0.1", 0))
            port = sock.getsockname()[1]
        proc = subprocess.Popen(
            [sys.executable, "-I", "-B", str(BRIDGE / "main.py"), str(port), str(token_file), str(state_dir)],
            env=self._env(),
            cwd=str(self.root),
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
        )

        def call(path, body=None):
            headers = {"Content-Type": "application/json", "Authorization": f"Bearer {token}", "Connection": "close"}
            req = urllib.request.Request(
                f"http://127.0.0.1:{port}{path}",
                data=json.dumps(body).encode("utf-8") if body is not None else None,
                headers=headers,
            )
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, json.load(resp)

        try:
            health = None
            for _ in range(80):
                try:
                    st, health = call("/health")
                    if st == 200:
                        break
                except OSError:
                    time.sleep(0.05)
            self.assertIsNotNone(health)
            self.assertEqual(health["deltaSyncProtocol"], 1)
            self.assertEqual(health["subagentDetailProtocol"], 1)
            self.assertEqual(health["nativeProtocols"]["Antigravity"][0], AGY_NATIVE_PROTOCOL)

            st, snap = call("/sessions/connect?subagentSummaries=1", {"id": "h1", "cli": "Antigravity", "cwd": str(self.ws)})
            self.assertEqual(st, 200)
            self._wait(lambda: call("/sessions/h1?subagentSummaries=1")[1].get("connected"))
            _, full_snap = call("/sessions/h1?delta=1&subagentSummaries=1")
            self.assertEqual(full_snap["deltaMode"], "full")
            cid = full_snap["nativeId"]
            inst = full_snap["snapshotInstanceId"]
            rrev = full_snap["rowsRevision"]

            self.mock.subagent_steps["child-http-1"] = [
                {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "child reply"}}
            ]
            self.mock.push_update(cid, {
                "status": "CASCADE_RUN_STATUS_IDLE",
                "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                "fullyIdle": True,
                "mainTrajectoryUpdate": {
                    "stepsUpdate": {
                        "indices": [0, 1],
                        "totalLength": 2,
                        "steps": [
                            {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "delta body"}},
                            {
                                "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "invokeSubagent": {"results": [{"conversationId": "child-http-1"}]},
                            },
                        ],
                    }
                },
            })
            self._wait(lambda: call(f"/sessions/h1?delta=1&rowsAfter={rrev}&baseInstance={inst}&subagentSummaries=1")[1].get("upsertRows"))
            _, delta_snap = call(f"/sessions/h1?delta=1&rowsAfter={rrev}&baseInstance={inst}&subagentSummaries=1")
            self.assertEqual(delta_snap["deltaMode"], "delta")
            self.assertNotIn("messages", delta_snap)
            self.assertEqual(len(delta_snap["subAgents"]), 1)
            self.assertNotIn("messages", delta_snap["subAgents"][0])

            st_sub, sub_body = call("/sessions/h1/subagents/child-http-1")
            self.assertEqual(st_sub, 200)
            self.assertEqual(sub_body["messages"][0]["text"], "child reply")
            st_sub2, sub_body2 = call(f"/sessions/h1/subagents/child-http-1?after={sub_body['revision']}")
            self.assertEqual(st_sub2, 200)
            self.assertTrue(sub_body2["unchanged"])
        finally:
            proc.terminate()
            try:
                proc.communicate(timeout=8)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.communicate(timeout=5)

    def test_view_file_content_user_media_cache_and_permission_scopes(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-media"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "m1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                sample_img = self.root / "uploaded.png"
                png_bytes = (
                    b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01"
                    b"\x08\x02\x00\x00\x00\x90wS\xde\x00\x00\x00\x0cIDATx\x9cc```\x00\x00"
                    b"\x00\x04\x00\x01\xf6\x178U\x00\x00\x00\x00IEND\xaeB`\x82"
                )
                sample_img.write_bytes(png_bytes)
                read_content = "Showing lines 1-3 of 3\nalpha\nbeta\ngamma"

                self.mock.push_update(cid, {
                    "trajectoryId": f"traj-{cid}",
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2, 3, 4],
                            "totalLength": 5,
                            "steps": [
                                {
                                    "type": "CORTEX_STEP_TYPE_USER_INPUT",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "userInput": {
                                        "userResponse": "inspect image",
                                        "clientMessageId": "img-sub-1",
                                        "media": [{"mimeType": "image/png", "inlineData": "", "uri": str(sample_img)}],
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_VIEW_FILE",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {"toolCall": {"name": "read_file", "argumentsJson": json.dumps({"Path": str(self.ws / "sample.txt")})}},
                                    "viewFile": {
                                        "absolutePathUri": f"file://{self.ws / 'sample.txt'}",
                                        "numLines": 3,
                                        "content": read_content,
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                    "status": "CORTEX_STEP_STATUS_WAITING",
                                    "metadata": {"toolCall": {"name": "run_command", "argumentsJson": json.dumps({"CommandLine": "echo ok"})}},
                                    "requestedInteraction": {
                                        "permission": {
                                            "persistSuggestionType": "PERSIST_SUGGESTION_TYPE_SUGGESTED",
                                            "suggestedPersistPattern": "echo",
                                        }
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                    "status": "CORTEX_STEP_STATUS_WAITING",
                                    "metadata": {"toolCall": {"name": "run_command", "argumentsJson": json.dumps({"CommandLine": "rm -rf /tmp/x"})}},
                                    "requestedInteraction": {
                                        "permission": {
                                            "persistSuggestionType": "PERSIST_SUGGESTION_TYPE_BLOCKED",
                                        }
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_WRITE_TO_FILE",
                                    "status": "CORTEX_STEP_STATUS_WAITING",
                                    "metadata": {"toolCall": {"name": "write_file", "argumentsJson": json.dumps({"Path": str(self.ws / "out.txt")})}},
                                    "requestedInteraction": {
                                        "filePermission": {
                                            "absolutePathUri": f"file://{self.ws / 'out.txt'}",
                                        }
                                    },
                                },
                            ],
                        }
                    },
                })

                self._wait(lambda: "img-sub-1" in s.rows and "step-1" in s.rows and len(s.data["requests"]) == 3)
                user_row = s.rows["img-sub-1"]
                self.assertEqual(len(user_row["media"]), 1)
                cached_src = user_row["media"][0]["source"]
                self.assertIn("media-cache", cached_src)
                self.assertTrue(pathlib.Path(cached_src).is_file())
                self.assertEqual(pathlib.Path(cached_src).read_bytes(), png_bytes)

                self.assertEqual(s.rows["step-1"]["outcome"], read_content)
                self.assertEqual(s.rows["step-1"]["detail"], read_content)

                req_suggested = next(r for r in s.data["requests"] if r["id"].startswith("step-2-"))
                req_blocked = next(r for r in s.data["requests"] if r["id"].startswith("step-3-"))
                req_file = next(r for r in s.data["requests"] if r["id"].startswith("step-4-"))
                self.assertEqual([c["id"] for c in req_suggested["choices"]], ["allow_once", "allow_conversation", "allow_always", "deny"])
                self.assertEqual([c["id"] for c in req_blocked["choices"]], ["allow_once", "allow_conversation", "deny"])
                self.assertIn("allow_always", [c["id"] for c in req_file["choices"]])

                s.answer({"id": req_suggested["id"], "choice": "allow_always"})
                s.answer({"id": req_file["id"], "choice": "allow_always"})
                self.assertEqual(
                    self.mock.interactions[-2]["interaction"]["permission"],
                    {"allow": True, "scope": "PERMISSION_SCOPE_GLOBAL"},
                )
                self.assertEqual(
                    self.mock.interactions[-1]["interaction"]["filePermission"],
                    {"allow": True, "scope": "PERMISSION_SCOPE_GLOBAL", "absolutePathUri": f"file://{self.ws / 'out.txt'}"},
                )

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [5, 6],
                            "totalLength": 7,
                            "steps": [
                                {
                                    "type": "CORTEX_STEP_TYPE_CODE_ACTION",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {"toolCall": {"name": "edit_file", "argumentsJson": json.dumps({"Path": str(self.ws / "mod.py"), "Edits": [{"Target": "a", "Replacement": "b"}]})}},
                                    "codeAction": {
                                        "actionSpec": {"command": {"isEdit": True, "file": {"absoluteUri": f"file://{self.ws / 'mod.py'}"}}},
                                        "diffStats": {"additions": 2, "deletions": 1},
                                        "actionResult": {
                                            "edit": {
                                                "diff": {
                                                    "endLine": 5,
                                                    "unifiedDiff": {
                                                        "lines": [
                                                            {"text": "line1", "type": "UNIFIED_DIFF_LINE_TYPE_UNCHANGED"},
                                                            {"text": "old_line", "type": "UNIFIED_DIFF_LINE_TYPE_DELETE"},
                                                            {"text": "new_line_1", "type": "UNIFIED_DIFF_LINE_TYPE_INSERT"},
                                                            {"text": "new_line_2", "type": "UNIFIED_DIFF_LINE_TYPE_INSERT"},
                                                            {"text": "line5", "type": "UNIFIED_DIFF_LINE_TYPE_UNCHANGED"},
                                                        ]
                                                    },
                                                }
                                            }
                                        },
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_WRITE_TO_FILE",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {"toolCall": {"name": "write_file", "argumentsJson": json.dumps({"Path": str(self.ws / "new.py")})}},
                                    "writeToFile": {
                                        "targetFileUri": f"file://{self.ws / 'new.py'}",
                                        "fileCreated": True,
                                        "codeContent": "x = 1\ny = 2\n",
                                    },
                                },
                            ],
                        }
                    },
                })
                self._wait(lambda: "step-5" in s.rows and "step-6" in s.rows)
                edit_out = s.rows["step-5"]["outcome"]
                self.assertIn("@@ -1,3 +1,4 @@", edit_out)
                self.assertIn("-old_line", edit_out)
                self.assertIn("+new_line_1", edit_out)
                self.assertIn("+new_line_2", edit_out)
                self.assertNotIn("+2 -1", edit_out)
                write_out = s.rows["step-6"]["outcome"]
                self.assertIn("--- /dev/null", write_out)
                self.assertIn("@@ -0,0 +1,2 @@", write_out)
                self.assertIn("+x = 1", write_out)

    def test_subagent_runtime_lifecycle_and_pending_queue_isolation(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-sub-queue"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "sq1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.assertFalse(s.data["capabilities"]["queue"])
                self.assertTrue(s.data["capabilities"]["steer"])
                self.assertTrue(s.busy_default_steer)

                self.mock.trajectory_summaries["child-live-1"] = {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "stepCount": 4,
                    "killed": False,
                }
                self.mock.trajectory_summaries["child-live-2"] = {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "stepCount": 2,
                    "killed": False,
                }

                self.mock.push_update(cid, {
                    "trajectoryId": f"traj-{cid}",
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "pendingAgentMessagesUpdate": {
                        "indices": [0, 1, 2, 3, 4],
                        "totalLength": 5,
                        "pendingAgentMessages": [
                            {"id": "sys-1", "sender": "child-live-1", "content": "subagent reply body"},
                            {"id": "sys-2", "hideFromUser": True, "content": "hidden internal note"},
                            {"id": "sys-3", "content": "[Message] sender=child-live-2 content=done"},
                            {"id": "sys-4", "sender": f"{cid}/task-9", "content": f'Task id "{cid}/task-9" finished with result: ok'},
                            {"id": "usr-ext-1", "content": "external queued prompt", "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE"},
                        ],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1],
                            "totalLength": 2,
                            "steps": [
                                {
                                    "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "invokeSubagent": {
                                        "subagents": [{"typeName": "research", "role": "Worker A", "initialPrompt": "task a"}],
                                        "results": [{"conversationId": "child-live-1"}],
                                    },
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "invokeSubagent": {
                                        "subagents": [{"typeName": "research", "role": "Worker B", "initialPrompt": "task b"}],
                                        "results": [{"conversationId": "child-live-2"}],
                                    },
                                },
                            ],
                        }
                    },
                })

                self._wait(lambda: "child-live-1" in s.subagents and "child-live-2" in s.subagents and len(s.data["queue"]) == 1)
                self.assertEqual([q["id"] for q in s.data["queue"]], ["usr-ext-1"])
                self.assertEqual(s.subagents["child-live-1"]["status"], "running")
                self.assertEqual(s.subagents["child-live-2"]["status"], "running")
                self._wait(lambda: s.snapshot(subagent_summaries=True)["subAgents"][0]["messageCount"] == 4)
                self.assertIsNotNone(s.fast_release_blocker())

                s.prompt({"submissionId": "steer-live-1", "text": "check status now", "steer": True})
                self.assertTrue(any(q["id"] == "steer-live-1" and q["clientUserMessageId"] == "steer-live-1" for q in s.data["queue"]))

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": False,
                    "pendingAgentMessagesUpdate": {"indices": [], "totalLength": 0, "pendingAgentMessages": []},
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [2],
                            "totalLength": 3,
                            "steps": [
                                {
                                    "type": "CORTEX_STEP_TYPE_USER_INPUT",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "userInput": {"userResponse": "check status now", "clientMessageId": "steer-live-1"},
                                }
                            ],
                        }
                    },
                })
                self._wait(lambda: "steer-live-1" in s.rows and not s.data["queue"])
                self.assertEqual(s.subagents["child-live-1"]["status"], "running")
                self.assertEqual(s.subagents["child-live-2"]["status"], "running")

                self.mock.trajectory_summaries["child-live-1"] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 9,
                    "killed": False,
                }
                self.mock.trajectory_summaries["child-live-2"] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 3,
                    "killed": True,
                }
                self._wait(lambda: s.subagents["child-live-1"]["status"] == "succeeded" and s.subagents["child-live-2"]["status"] == "cancelled")
                snap_subs = {a["id"]: a for a in s.snapshot(subagent_summaries=True)["subAgents"]}
                self.assertEqual(snap_subs["child-live-1"]["messageCount"], 9)
                self.assertEqual(snap_subs["child-live-2"]["status"], "cancelled")

    def test_replace_rows_and_raw_dict_replacement_invalidate_delta_baseline(self):
        s = _FakeSession({"id": "rep-1", "cli": "Kimi Code", "cwd": "/tmp"}, lambda: None)
        s.update(connected=True, nativeId="k1")
        s.replace_rows({"r1": item("r1", "user", "turn 1", status="completed"), "r2": item("r2", "assistant", "ans 1", status="completed")})
        full0 = s.snapshot(delta=True)
        self.assertEqual(full0["deltaMode"], "full")
        rev0 = full0["rowsRevision"]
        inst0 = full0["snapshotInstanceId"]

        s.replace_rows({
            "r1": item("r1", "user", "turn 1", status="completed"),
            "r2": item("r2", "assistant", "ans 1", status="completed"),
            "r3": item("r3", "user", "turn 2", status="completed"),
            "r4": item("r4", "assistant", "ans 2", status="completed"),
        })
        s.seq += 1
        snap1 = s.snapshot(delta=True, rows_after=rev0, base_instance=inst0)
        self.assertEqual(snap1["deltaMode"], "full")
        self.assertEqual([m["id"] for m in snap1["messages"]], ["r1", "r2", "r3", "r4"])
        self.assertGreater(snap1["rowsRevision"], rev0)

        rev1 = snap1["rowsRevision"]
        inst1 = snap1["snapshotInstanceId"]
        s.rows = {"r5": item("r5", "assistant", "raw dict", status="completed")}
        snap2 = s.snapshot(since=s.seq, delta=True, rows_after=rev1, base_instance=inst1)
        self.assertFalse(snap2.get("unchanged"))
        self.assertEqual(snap2["deltaMode"], "full")
        self.assertNotEqual(snap2["snapshotInstanceId"], inst1)
        self.assertEqual([m["id"] for m in snap2["messages"]], ["r5"])

    def test_approval_full_command_invalidation_and_no_retry_on_500(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-appr"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "ap1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]
                two_line_cmd = "echo first_line\necho second_line"
                self.mock.push_update(cid, {
                    "trajectoryId": f"traj-{cid}",
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_WAITING",
                                "runCommand": {"proposedCommandLine": two_line_cmd, "cwd": str(self.ws)},
                                "requestedInteraction": {"runCommand": {}},
                            }],
                        }
                    },
                })
                self._wait(lambda: len(s.data["requests"]) == 1)
                req = s.data["requests"][0]
                self.assertIn("echo first_line", req["body"])
                self.assertIn("echo second_line", req["body"])

                with s.lock:
                    s._steps[0]["runCommand"]["proposedCommandLine"] = "echo mutated_cmd"
                with self.assertRaises(Rejected):
                    s.answer({"id": req["id"], "choice": "allow_once"})
                self.assertEqual(len(self.mock.interactions), 0)
                self.assertIn("echo mutated_cmd", s.data["requests"][0]["body"])

                self.mock.push_update(cid, {
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 2,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_WAITING",
                                "runCommand": {"proposedCommandLine": "echo perm_check"},
                                "requestedInteraction": {"permission": {"resource": {"action": "command", "target": "echo perm_check"}}},
                            }],
                        }
                    },
                })
                self._wait(lambda: any(r["id"].startswith("step-1-") for r in s.data["requests"]))
                req1 = next(r for r in s.data["requests"] if r["id"].startswith("step-1-"))
                self.mock.fail_interaction_status = (500, "internal")
                with self.assertRaises(Rejected):
                    s.answer({"id": req1["id"], "choice": "allow_once"})
                self.assertEqual(len(self.mock.interactions), 1)
                self.assertIn("permission", self.mock.interactions[0]["interaction"])

    def test_owned_gateway_unknown_probe_never_terminates_server(self):
        state_dir = self.root / "state-gw-probe"
        gw = AgyNativeGateway(state_dir / ".agy-native")
        gw.owned = True
        gw.handle = {"pid": os.getpid(), "port": self.mock.port, "csrfToken": self.mock.csrf, "owned": True, "start": None}
        gw.api = ConnectRpcClient(self.mock.port, self.mock.csrf)
        killed = []
        with patch("luma_cli.antigravity_native_transport._pid_alive", return_value=True), \
             patch("luma_cli.antigravity_native_transport._kill_process_group", side_effect=lambda p, sig: killed.append((p, sig))):
            self.mock.trajectories_fail = True
            self.assertEqual(gw._probe_active_work_locked(), "unknown")
            self.assertFalse(gw._try_shutdown_locked(force=False))
            self.assertEqual(killed, [])

            self.mock.trajectories_fail = False
            self.mock.trajectories_override = {"trajectorySummaries": ["not-a-dict"]}
            self.assertEqual(gw._probe_active_work_locked(), "unknown")
            self.assertFalse(gw._try_shutdown_locked(force=False))
            self.assertEqual(killed, [])

            self.mock.trajectories_override = {"trajectorySummaries": {"cas-empty": {}}}
            self.assertEqual(gw._probe_active_work_locked(), "unknown")
            self.mock.trajectories_override = {"trajectorySummaries": {"cas-unspec": {"status": "CASCADE_RUN_STATUS_UNSPECIFIED"}}}
            self.assertEqual(gw._probe_active_work_locked(), "unknown")

            self.mock.trajectories_override = {}
            self.assertEqual(gw._probe_active_work_locked(), "idle")

    def test_stream_failure_empty_catalog_and_catalog_timeout_retry_protocol(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-hs"
            with Manager(state_dir) as manager:
                self.mock.fail_stream = True
                with self.assertRaises(Exception):
                    manager.connect({"id": "hs-stream", "cli": "Antigravity", "cwd": str(self.ws), "nativeProtocol": AGY_NATIVE_PROTOCOL})
                self.assertNotIn("hs-stream", manager.sessions)
                self.mock.fail_stream = False

                self.mock.empty_catalog = True
                with patch.object(AntigravityAgyAcpSession, "connect", lambda sess: sess.update(connected=True, nativeId="acp-empty-cat")):
                    fb = manager.connect({"id": "hs-empty", "cli": "Antigravity", "cwd": str(self.ws)})
                    self.assertIs(type(fb), AntigravityAgyAcpSession)
                    self.assertEqual(fb.config["nativeProtocol"], AGY_ACP_PROTOCOL)
                self.mock.empty_catalog = False

                self.mock.fail_catalog_count = 1
                with self.assertRaises(Exception):
                    manager.connect({"id": "hs-retry", "cli": "Antigravity", "cwd": str(self.ws)})
                saved = json.loads((state_dir / "hs-retry.json").read_text(encoding="utf-8"))
                self.assertTrue(saved.get("protocolNegotiating"))
                self.assertNotIn("nativeProtocol", saved)

                recovered = manager.connect({"id": "hs-retry", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(recovered)
                self.assertIs(type(recovered), AntigravityNativeSession)
                self.assertEqual(recovered.config["nativeProtocol"], AGY_NATIVE_PROTOCOL)
                self.assertNotIn("protocolNegotiating", recovered.config)

                self.mock.auth_ok = False
                def fail_acp_connect(_sess):
                    raise Rejected("acp login required")
                with patch.object(AntigravityAgyAcpSession, "connect", fail_acp_connect):
                    with self.assertRaises(Exception):
                        manager.connect({"id": "hs-unauth-both", "cli": "Antigravity", "cwd": str(self.ws)})
                saved_unauth = json.loads((state_dir / "hs-unauth-both.json").read_text(encoding="utf-8"))
                self.assertTrue(saved_unauth.get("protocolNegotiating"))
                self.assertNotIn("nativeProtocol", saved_unauth)

                self.mock.auth_ok = True
                upgraded = manager.connect({"id": "hs-unauth-both", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(upgraded)
                self.assertIs(type(upgraded), AntigravityNativeSession)
                self.assertEqual(upgraded.config["nativeProtocol"], AGY_NATIVE_PROTOCOL)

    def test_fast_turn_completing_before_send_rpc_returns_does_not_stick_running(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-fast"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "fast-1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                def finish_before_reply(body):
                    self.mock.push_update(cid, {
                        "status": "CASCADE_RUN_STATUS_IDLE",
                        "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                        "fullyIdle": True,
                        "mainTrajectoryUpdate": {
                            "stepsUpdate": {
                                "indices": [0, 1],
                                "totalLength": 2,
                                "steps": [
                                    {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "quick", "clientMessageId": body["clientMessageId"]}},
                                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "instant"}},
                                ],
                            }
                        },
                    })
                    self._wait(lambda: body["clientMessageId"] in s.rows and s._last_stream_running is False)

                self.mock.on_send_message = finish_before_reply
                s.prompt({"submissionId": "fast-sub-1", "text": "quick", "steer": False})
                self.assertFalse(s.data["running"])
                self.assertEqual(s.rows["step-1-reply"]["text"], "instant")

    def test_subagent_termination_reasons_generic_swarm_truncation_and_cache(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-consist"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "cs1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.trajectory_summaries["child-err"] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 3,
                    "latestExecutorTerminationReason": "EXECUTOR_TERMINATION_REASON_ERROR",
                }
                self.mock.trajectory_summaries["child-cancel"] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 2,
                    "latestExecutorTerminationReason": "EXECUTOR_TERMINATION_REASON_USER_CANCELED",
                }
                self.mock.subagent_steps["child-err"] = [
                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "abc"}}
                ]
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "backgroundTasksUpdate": {
                        "indices": [0, 1],
                        "totalLength": 2,
                        "backgroundTasks": [
                            {"taskSnapshot": {"taskId": "bg-a", "stepIndex": 0, "isDaemon": False}},
                            {"taskSnapshot": {"taskId": "bg-b", "stepIndex": 1, "isDaemon": False}},
                        ],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2, 3, 4],
                            "totalLength": 5,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "u1", "clientMessageId": "cid-u1"}},
                                {
                                    "type": "CORTEX_STEP_TYPE_GENERIC",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {"toolCall": {"name": "swarm", "argumentsJson": json.dumps({"action": "add", "name": "helper", "brief": "help"})}},
                                    "generic": {"result": {"result": json.dumps({"conversation_ids": ["11111111-2222-3333-4444-555555555555"], "names": ["helper"]})}},
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "invokeSubagent": {"results": [{"conversationId": "child-err"}, {"conversationId": "child-cancel"}]},
                                },
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "u2", "clientMessageId": "cid-u2"}},
                                {
                                    "type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {"modelUsage": {"inputTokens": 1000, "cacheReadTokens": 4000, "responseOutputTokens": 200, "model": "MODEL_PLACEHOLDER_NEON_LOW"}},
                                    "plannerResponse": {"response": "r2"},
                                },
                            ],
                        }
                    },
                })
                self._wait(lambda: s.subagents.get("child-err", {}).get("status") == "failed" and s.subagents.get("child-cancel", {}).get("status") == "cancelled")
                self.assertIn("11111111-2222-3333-4444-555555555555", s.rows["step-1"]["outcome"])
                self.assertIn("11111111-2222-3333-4444-555555555555", s.subagents)
                self.assertEqual(s._current_turn_id, "cid-u2")
                self.assertEqual(set(s._background_tasks.keys()), {"bg-a", "bg-b"})

                d1 = s.read_subagent("child-err")
                self.assertEqual(d1["messages"][0]["text"], "abc")
                self.mock.subagent_steps["child-err"] = [
                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "xyz"}}
                ]
                d2 = s.read_subagent("child-err", after=d1["revision"])
                self.assertFalse(d2.get("unchanged"))
                self.assertEqual(d2["messages"][0]["text"], "xyz")

                self.mock.fail_subagent_read = True
                d3 = s.read_subagent("child-err")
                self.assertEqual(d3["messages"][0]["text"], "xyz")
                self.assertEqual(d3["revision"], d2["revision"])
                with self.assertRaises(Rejected):
                    s.read_subagent("child-err", after=d2["revision"])
                self.mock.fail_subagent_read = False

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "backgroundTasksUpdate": {
                        "indices": [],
                        "totalLength": 1,
                        "backgroundTasks": [],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [],
                            "totalLength": 1,
                            "steps": [],
                        }
                    },
                })
                self._wait(lambda: "cid-u2" not in s.rows and "step-4-reply" not in s.rows)
                self.assertIn("cid-u1", s.rows)
                self.assertEqual(s._current_turn_id, "cid-u1")
                self.assertNotIn("step-4", s._step_usages)
                self.assertEqual(set(s._background_tasks.keys()), {"bg-a"})

    def test_perf_subagent_poll_throttle_metrics_incremental_and_pagination_field(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-perf"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "pf1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                s.peer.request_page_update(0, 50)
                page_call = next(b for _, m, b in reversed(self.mock.calls) if m == "RequestAgentStatePageUpdate")
                self.assertIn("stepPageBounds", page_call)
                self.assertNotIn("stepsPageBounds", page_call)

                self.mock.trajectory_summaries["child-p1"] = {"status": "CASCADE_RUN_STATUS_RUNNING", "stepCount": 1}
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "invokeSubagent": {"results": [{"conversationId": "child-p1"}]},
                            }],
                        }
                    },
                })
                self._wait(lambda: "child-p1" in s.subagents)
                time.sleep(0.08)

                before_traj_calls = sum(1 for _, m, _ in self.mock.calls if m == "GetAllCascadeTrajectories")
                with patch.object(s, "_refresh_metrics", wraps=s._refresh_metrics) as spy_metrics:
                    for i in range(15):
                        s._on_state_update({
                            "status": "CASCADE_RUN_STATUS_RUNNING",
                            "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                            "fullyIdle": False,
                            "mainTrajectoryUpdate": {
                                "stepsUpdate": {
                                    "indices": [1],
                                    "totalLength": 2,
                                    "steps": [{"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_GENERATING", "plannerResponse": {"response": f"chunk-{i}"}}],
                                }
                            },
                        })
                    self.assertEqual(spy_metrics.call_count, 0)
                after_traj_calls = sum(1 for _, m, _ in self.mock.calls if m == "GetAllCascadeTrajectories")
                self.assertLessEqual(after_traj_calls - before_traj_calls, 2)

                paged_all = [
                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": f"p-{i}"}}
                    for i in range(6)
                ]
                self.mock.cascades["cas-paged"] = {
                    "trajectoryId": "traj-paged",
                    "workspaces": [{"workspaceFolderAbsoluteUri": f"file://{self.ws}"}],
                    "steps": paged_all,
                }
                self.mock.metadata_num_steps["cas-paged"] = 6
                self.mock.paginated_steps["cas-paged"] = (2, paged_all)
                s2 = manager.connect({"id": "pf-paged", "cli": "Antigravity", "cwd": str(self.ws), "nativeId": "cas-paged", "nativeProtocol": AGY_NATIVE_PROTOCOL})
                self.sessions.append(s2)
                self.assertEqual(len(s2._steps), 6)
                self.assertEqual(s2.rows["step-5-reply"]["text"], "p-5")
                step_offsets = [b.get("stepOffset", 0) for _, m, b in self.mock.calls if m == "GetCascadeTrajectorySteps" and b.get("cascadeId") == "cas-paged"]
                self.assertEqual(step_offsets, [0, 2, 4])

    def test_pure_truncation_deletion_orphan_row_and_step_turn_id(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-trunc-delta"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "td1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2, 3],
                            "totalLength": 4,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "first", "clientMessageId": "u1"}},
                                {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"thinking": "t1", "response": "r1"}},
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "second", "clientMessageId": "u2"}},
                                {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "r2"}},
                            ],
                        }
                    },
                })
                self._wait(lambda: "step-3-reply" in s.rows)
                full0 = s.snapshot(delta=True)
                seq0 = full0["revision"]
                rev0 = full0["rowsRevision"]
                inst0 = full0["snapshotInstanceId"]
                self.assertTrue(s.snapshot(since=seq0, delta=True, rows_after=rev0, base_instance=inst0)["unchanged"])

                watched = []
                s._watch_notify = lambda: watched.append(time.monotonic())
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [],
                            "totalLength": 2,
                            "steps": [],
                        }
                    },
                })
                self._wait(lambda: "u2" not in s.rows and "step-3-reply" not in s.rows)
                self.assertGreaterEqual(len(watched), 1)
                delta1 = s.snapshot(since=seq0, delta=True, rows_after=rev0, base_instance=inst0)
                self.assertFalse(delta1.get("unchanged"))
                self.assertEqual(delta1["deltaMode"], "delta")
                self.assertEqual(set(delta1["removeRowIds"]), {"u2", "step-3-reply"})

                rev1 = delta1["rowsRevision"]
                seq1 = delta1["revision"]
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [2],
                            "totalLength": 3,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "third", "clientMessageId": "u3"}},
                            ],
                        }
                    },
                })
                self._wait(lambda: "u3" in s.rows)
                snap_u3 = s.snapshot(delta=True)
                rev_u3 = snap_u3["rowsRevision"]
                seq_u3 = snap_u3["revision"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 3,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "r1-updated"}},
                            ],
                        }
                    },
                })
                self._wait(lambda: "step-1-thought" not in s.rows and s.rows["step-1-reply"]["text"] == "r1-updated")
                self.assertEqual(s.rows["step-1-reply"]["turnId"], "u1")
                delta2 = s.snapshot(since=seq_u3, delta=True, rows_after=rev_u3, base_instance=inst0)
                self.assertEqual(delta2["deltaMode"], "delta")
                self.assertIn("step-1-thought", delta2["removeRowIds"])

    def test_opaque_approval_id_scope_filter_and_inflight_isolation(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-scope-appr"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "sa1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_WAITING",
                                "runCommand": {"proposedCommandLine": "echo A"},
                                "requestedInteraction": {
                                    "permission": {
                                        "approvalScopeFilter": ["PERMISSION_SCOPE_ONCE", "PERMISSION_SCOPE_WORKSPACE"],
                                        "resource": {"action": "command", "target": "echo A"},
                                    }
                                },
                            }],
                        }
                    },
                })
                self._wait(lambda: len(s.data["requests"]) == 1)
                req_a = s.data["requests"][0]
                self.assertTrue(req_a["id"].startswith("step-0-"))
                self.assertEqual([c["id"] for c in req_a["choices"]], ["allow_once", "allow_workspace", "deny"])
                with self.assertRaises(Rejected):
                    s.answer({"id": req_a["id"], "choice": "allow_always"})
                self.assertEqual(len(self.mock.interactions), 0)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_WAITING",
                                "runCommand": {"proposedCommandLine": "echo B"},
                                "requestedInteraction": {
                                    "permission": {
                                        "approvalScopeFilter": ["PERMISSION_SCOPE_ONCE"],
                                        "resource": {"action": "command", "target": "echo B"},
                                    }
                                },
                            }],
                        }
                    },
                })
                self._wait(lambda: len(s.data["requests"]) == 1 and s.data["requests"][0]["id"] != req_a["id"])
                req_b = s.data["requests"][0]
                self.assertEqual([c["id"] for c in req_b["choices"]], ["allow_once", "deny"])
                with self.assertRaises(Rejected):
                    s.answer({"id": req_a["id"], "choice": "allow_once"})

                with s.lock:
                    s._answered_waiting_ids.add(req_a["id"])
                s.answered(req_a["id"])
                self.assertEqual([r["id"] for r in s.data["requests"]], [req_b["id"]])

                s.answer({"id": req_b["id"], "choice": "allow_once"})
                self.assertEqual(len(self.mock.interactions), 1)
                self.assertEqual(self.mock.interactions[0]["interaction"]["permission"], {"allow": True, "scope": "PERMISSION_SCOPE_ONCE"})
                self.assertEqual(s.data["requests"], [])

    def test_history_hydration_batches_saves_and_reconciles_local_delivery(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            hist_steps = [
                {
                    "type": "CORTEX_STEP_TYPE_USER_INPUT",
                    "status": "CORTEX_STEP_STATUS_DONE",
                    "userInput": {"userResponse": f"ext msg {i}", "clientMessageId": f"ext-id-{i}"},
                }
                for i in range(40)
            ]
            hist_steps.append({
                "type": "CORTEX_STEP_TYPE_USER_INPUT",
                "status": "CORTEX_STEP_STATUS_DONE",
                "userInput": {"userResponse": "local msg", "clientMessageId": "local-sub-1"},
            })
            hist_steps.append({
                "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                "status": "CORTEX_STEP_STATUS_DONE",
                "invokeSubagent": {
                    "subagents": [{"typeName": "research", "role": "Unloaded Hist Worker", "initialPrompt": "past work"}],
                    "results": [{"conversationId": "hist-unloaded-child"}],
                },
            })
            self.mock.cascades["cas-hydrate"] = {
                "trajectoryId": "traj-hydrate",
                "workspaces": [{"workspaceFolderAbsoluteUri": f"file://{self.ws}"}],
                "steps": hist_steps,
            }
            self.mock.metadata_num_steps["cas-hydrate"] = len(hist_steps)
            save_calls = []
            cfg = {
                "id": "hyd-1",
                "cli": "Antigravity",
                "cwd": str(self.ws),
                "nativeId": "cas-hydrate",
                "nativeProtocol": AGY_NATIVE_PROTOCOL,
                "ownerDirectory": str(self.root / "state-hyd"),
                "deliveries": {
                    "local-sub-1": {"state": "unknown", "payload": {"text": "local msg"}},
                },
                "receipts": {"local-sub-1": "unknown"},
            }
            s = AntigravityNativeSession(cfg, lambda: save_calls.append(1))
            self.sessions.append(s)
            s.connect()
            self.assertLessEqual(len(save_calls), 2)
            self.assertEqual(len(s._steps), 42)
            self.assertEqual(s.config["receipts"]["local-sub-1"], "accepted")
            self.assertTrue(s.config["consumedSubmissions"]["local-sub-1"])
            self.assertNotIn("ext-id-0", s.config.get("receipts", {}))
            self.assertNotIn("ext-id-39", s.config.get("consumedSubmissions", {}))
            self.assertEqual(s.subagents["hist-unloaded-child"]["status"], "succeeded")
            self.assertIsNone(s.fast_release_blocker())

    def test_swarm_worker_polling_settles_unblocks_release_and_truncates(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-swarm-poll"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "sw1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]
                wid = "22222222-3333-4444-5555-666666666666"
                self.mock.trajectory_summaries[wid] = {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "stepCount": 1,
                    "killed": False,
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_GENERIC",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "metadata": {"toolCall": {"name": "swarm", "argumentsJson": json.dumps({"action": "add", "name": "worker", "brief": "do task"})}},
                                "generic": {"result": {"result": json.dumps({"conversation_ids": [wid], "names": ["worker"]})}},
                            }],
                        }
                    },
                })
                self._wait(lambda: wid in s.subagents and s.subagents[wid]["status"] == "running")
                self.assertEqual(s.subagents[wid]["nativeStatus"], "swarm:working")
                self.assertIsNotNone(s.fast_release_blocker())

                self.mock.trajectory_summaries[wid] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 4,
                    "killed": False,
                }
                self._wait(lambda: s.subagents[wid]["status"] == "succeeded" and s.subagents[wid]["nativeStatus"] == "swarm:waiting")
                self.assertEqual(s.subagents[wid]["messageCount"], 4)
                self.assertIsNone(s.fast_release_blocker())

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [],
                            "totalLength": 0,
                            "steps": [],
                        }
                    },
                })
                self._wait(lambda: wid not in s.subagents)

    def test_read_subagent_pagination_and_summary_short_circuit(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-sub-paged"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "sp1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]
                child_id = "child-paged-1"
                five_steps = [
                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": f"m-{i}"}}
                    for i in range(5)
                ]
                self.mock.subagent_steps[child_id] = (2, five_steps)
                self.mock.trajectory_summaries[child_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 5,
                    "lastModifiedTime": "2026-12-23T08:00:00.111000000Z",
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_INVOKE_SUBAGENT",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "invokeSubagent": {"results": [{"conversationId": child_id}]},
                            }],
                        }
                    },
                })
                self._wait(lambda: child_id in s.subagents)

                d1 = s.read_subagent(child_id)
                self.assertEqual([m["text"] for m in d1["messages"]], ["m-0", "m-1", "m-2", "m-3", "m-4"])
                offsets = [b.get("stepOffset", 0) for _, m, b in self.mock.calls if m == "GetCascadeTrajectorySteps" and b.get("cascadeId") == child_id]
                self.assertEqual(offsets, [0, 2, 4])

                calls_before = sum(1 for _, m, b in self.mock.calls if m == "GetCascadeTrajectorySteps" and b.get("cascadeId") == child_id)
                self.assertTrue(s.read_subagent(child_id, after=d1["revision"])["unchanged"])
                d1_cached = s.read_subagent(child_id)
                self.assertEqual(len(d1_cached["messages"]), 5)
                calls_after = sum(1 for _, m, b in self.mock.calls if m == "GetCascadeTrajectorySteps" and b.get("cascadeId") == child_id)
                self.assertEqual(calls_after, calls_before)

                six_steps = five_steps + [
                    {"type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE", "status": "CORTEX_STEP_STATUS_DONE", "plannerResponse": {"response": "m-5"}}
                ]
                self.mock.subagent_steps[child_id] = (2, six_steps)
                self.mock.trajectory_summaries[child_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 6,
                    "lastModifiedTime": "2026-12-23T08:00:02.222000000Z",
                }
                s.gateway._summaries_ts = 0.0
                d2 = s.read_subagent(child_id, after=d1["revision"])
                self.assertFalse(d2.get("unchanged"))
                self.assertEqual(len(d2["messages"]), 6)
                self.assertEqual(d2["messages"][-1]["text"], "m-5")

    def test_proto3_omitted_booleans_preserve_background_tasks_tail_logs_and_clear_open_elsewhere(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-bg-proto3"
            log_file = self.root / "bg-build.log"
            log_file.write_text("line 1: compiling\n", encoding="utf-8")
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "bg1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "openElsewhere": True,
                    "backgroundTasksUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "backgroundTasks": [{
                            "taskSnapshot": {
                                "taskId": f"{cid}/task-2",
                                "stepIndex": 2,
                                "isDaemon": False,
                                "logUri": f"file://{log_file}",
                            }
                        }],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2],
                            "totalLength": 3,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "ship release"}},
                                {
                                    "type": "CORTEX_STEP_TYPE_GENERIC",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {
                                        "toolCall": {
                                            "name": "update_steps",
                                            "argumentsJson": json.dumps({"steps": [{"title": "Build", "status": "in_progress"}, {"title": "Publish", "status": "pending"}]}),
                                        }
                                    },
                                    "generic": {"result": {"result": "OK"}},
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                    "status": "CORTEX_STEP_STATUS_RUNNING",
                                    "runCommand": {"commandLine": "build.sh"},
                                },
                            ],
                        }
                    },
                })
                self._wait(lambda: s.data["running"] and s.rows.get("step-2", {}).get("status") == "running")
                self.assertIsNotNone(s.data.get("permissionNotice"))
                self.assertFalse(s._fully_idle)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [3],
                            "totalLength": 4,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_PLANNER_RESPONSE",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "plannerResponse": {"response": "Running build in background, waiting..."},
                            }],
                        }
                    },
                })
                self._wait(lambda: not s.data["running"] and "step-3-reply" in s.rows)
                self.assertIsNone(s.data.get("permissionNotice"))
                self.assertFalse(s._fully_idle)
                self.assertEqual(s.rows["step-2"]["status"], "running")
                self.assertIsNotNone(s.fast_release_blocker())

                log_file.write_text("line 1: compiling\nline 2: packaging apk\n", encoding="utf-8")
                self._wait(lambda: "line 2: packaging apk" in (s.rows.get("step-2", {}).get("outcome") or ""), timeout=4.0)
                self.assertEqual(s.rows["step-2"]["detail"], s.rows["step-2"]["outcome"])

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [2],
                            "totalLength": 4,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_RUNNING",
                                "runCommand": {
                                    "commandLine": "build.sh",
                                    "combinedOutput": {"full": "Tool is running as a background task with task id: t\n"},
                                },
                            }],
                        }
                    },
                })
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [2],
                            "totalLength": 4,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_RUNNING",
                                "runCommand": {"commandLine": "build.sh"},
                            }],
                        }
                    },
                })
                time.sleep(0.15)
                self.assertIn("line 2: packaging apk", s.rows["step-2"]["outcome"])
                self.assertEqual(s.rows["step-2"]["detail"], s.rows["step-2"]["outcome"])

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "backgroundTasksUpdate": {},
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [2],
                            "totalLength": 4,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "runCommand": {"commandLine": "build.sh", "combinedOutput": {"full": "BUILD SUCCESSFUL"}},
                            }],
                        }
                    },
                })
                self._wait(lambda: s.rows["step-2"]["status"] == "completed" and s._fully_idle)
                self.assertIsNone(s.fast_release_blocker())

    def test_stranded_pending_message_drains_after_stop_preserves_fifo_and_handles_delivered_race(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-stop-drain"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "sd1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_RUNNING",
                })
                self._wait(lambda: s.data["running"])

                self.assertTrue(s.can_steer({"text": "stop release now"}))
                self.assertFalse(s.can_steer({"text": "/compact"}))
                with self.assertRaises(Rejected):
                    s.validate_prompt({"submissionId": "bad-cmd", "text": "/clear"})

                s.admit({"submissionId": "sub-steer-1", "text": "stop release now", "steer": True})
                self._wait(lambda: len(self.mock.sent_messages) == 1)
                self.assertEqual(self.mock.sent_messages[0].get("deliveryStrategy"), "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION")
                self.assertTrue(s.can_steer({"text": "second steer"}))

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-stranded-1",
                            "sender": "user",
                            "content": "stop release now",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": {"userInput": {"clientMessageId": "sub-steer-1"}},
                        }],
                    },
                })
                self._wait(lambda: "pm-stranded-1" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                self.assertEqual(len(s.data["queue"]), 1)

                s.admit({"submissionId": "sub-queued-2", "text": "/status"})
                self.assertFalse(s.can_dispatch_queued())

                s.stop()
                self.assertEqual(len(self.mock.cancelled), 1)
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })

                self._wait(lambda: len(self.mock.deleted_agent_messages) == 1 and len(self.mock.sent_messages) == 2 and s.data["running"], timeout=4.0)
                self.assertEqual(self.mock.deleted_agent_messages[0], {"recipient": cid, "messageId": "pm-stranded-1"})
                resent = self.mock.sent_messages[1]
                self.assertEqual(resent.get("clientMessageId"), "sub-steer-1")
                self.assertNotIn("deliveryStrategy", resent)
                self.assertEqual(resent.get("items"), [{"text": "stop release now"}])
                self.assertTrue(s.data["running"])

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_USER_INPUT",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "userInput": {"userResponse": "stop release now", "clientMessageId": "sub-steer-1"},
                            }],
                        }
                    },
                })
                self._wait(lambda: "sub-steer-1" in s.rows and s.config["receipts"].get("sub-steer-1") == "accepted")

                s.admit({"submissionId": "sub-steer-race", "text": "already delivered", "steer": True})
                self._wait(lambda: len(self.mock.sent_messages) == 3)
                self.mock.fail_delete_agent_message = (
                    500,
                    "internal",
                    "internal: failed to delete agent message: message has already been delivered and cannot be deleted",
                )
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-raced-2",
                            "sender": "user",
                            "content": "already delivered",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": {"userInput": {"clientMessageId": "sub-steer-race"}},
                        }],
                    },
                })
                self._wait(lambda: "pm-raced-2" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                s.stop()
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: len(self.mock.deleted_agent_messages) == 2, timeout=4.0)
                time.sleep(0.15)
                self.assertEqual(len(self.mock.sent_messages), 3)

    def test_no_stop_external_pending_untouched_and_proto_bytes_skill_image_lossless_resend(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-strict-drain"
            img_path = self.root / "sample.png"
            img_path.write_bytes(b"\x89PNG\r\n\x1a\n" + b"\x00" * 32)
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "st1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "openElsewhere": True,
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-ext-1",
                            "sender": "user",
                            "content": "from another client",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_WHEN_IDLE",
                        }],
                    },
                })
                self._wait(lambda: len(s.data["queue"]) == 1)
                time.sleep(0.75)
                self.assertEqual(len(self.mock.cancelled), 0)
                self.assertEqual(len(self.mock.deleted_agent_messages), 0)
                self.assertEqual(len(self.mock.sent_messages), 0)

                def _pb_varint(n):
                    out = bytearray()
                    while True:
                        b = n & 0x7F
                        n >>= 7
                        if n:
                            out.append(b | 0x80)
                        else:
                            out.append(b)
                            return bytes(out)

                def _pb_len(field_num, data):
                    return _pb_varint((field_num << 3) | 2) + _pb_varint(len(data)) + data

                sub_id = "sub-skill-img-1"
                step_bytes = _pb_len(1, _pb_len(13, sub_id.encode("utf-8")) + _pb_len(2, b"/sample\nhi"))
                step_b64 = base64.b64encode(step_bytes).decode("ascii")

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {},
                })
                self._wait(lambda: s.data["running"])

                s.admit({
                    "submissionId": sub_id,
                    "text": "hi",
                    "skills": ["sample"],
                    "images": [str(img_path)],
                    "steer": True,
                })
                self._wait(lambda: len(self.mock.sent_messages) == 1)
                self.assertEqual(s.config["receipts"].get(sub_id), "unknown")

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-skill-img-1",
                            "sender": "user",
                            "content": "/sample\nhi",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": step_b64,
                        }],
                    },
                })
                self._wait(lambda: "pm-skill-img-1" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                self.assertEqual(len(s.data["queue"]), 1)

                self.mock.push_update(cid, {"status": "CASCADE_RUN_STATUS_IDLE", "executableStatus": "CASCADE_RUN_STATUS_IDLE"})
                self._wait(lambda: not s.data["running"])
                s.action("refresh", {})
                self.assertIsNone(s._pending_drain_timer)
                self.assertEqual(self.mock.deleted_agent_messages, [])
                self.assertEqual(len(self.mock.sent_messages), 1)
                self.mock.push_update(cid, {"status": "CASCADE_RUN_STATUS_RUNNING"})
                self._wait(lambda: s.data["running"])

                s.stop()
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: len(self.mock.deleted_agent_messages) == 1 and len(self.mock.sent_messages) == 2, timeout=4.0)
                resent = self.mock.sent_messages[1]
                self.assertEqual(resent.get("clientMessageId"), sub_id)
                self.assertNotIn("deliveryStrategy", resent)
                self.assertEqual(resent.get("items"), [{"text": "/sample\nhi"}])
                self.assertEqual(len(resent.get("media") or []), 1)

                opaque_b64 = base64.b64encode(b"\x08\x01\x12\x05hello").decode("ascii")
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-opaque-1",
                            "sender": "user",
                            "content": "unverified message",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": opaque_b64,
                        }],
                    },
                })
                self._wait(lambda: "pm-opaque-1" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                s.stop()
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                time.sleep(0.45)
                self.assertEqual(len(self.mock.deleted_agent_messages), 1)
                self.assertEqual(len(self.mock.sent_messages), 2)

    def test_stop_drain_observed_before_timeout_unblocks_next_submission(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False), Manager(self.root / "state-late-timeout") as manager:
            s = manager.connect({"id": "late", "cli": "Antigravity", "cwd": str(self.ws)})
            self.sessions.append(s)
            cid = s.data["nativeId"]
            s._on_state_update({"status": "CASCADE_RUN_STATUS_RUNNING"})
            s.admit({"submissionId": "first", "text": "one", "steer": True})
            self._wait(lambda: "first" in s._in_flight_user_messages)
            s._on_state_update({"pendingAgentMessagesUpdate": {
                "indices": [0], "totalLength": 1,
                "pendingAgentMessages": [{
                    "id": "pm-first", "sender": "user", "content": "one",
                    "stepPayload": base64.b64encode(b"\x9a\x01\x05first").decode("ascii"),
                }],
            }})
            step = {
                "type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE",
                "userInput": {"userResponse": "one", "clientMessageId": "first"},
            }
            self.mock.paginated_steps[cid] = (20, [step])
            unary = s.gateway.api.unary

            def reply_after_stream(method, body, **kwargs):
                result = unary(method, body, **kwargs)
                if method == "SendUserCascadeMessage" and body.get("clientMessageId") == "first":
                    s._on_state_update({
                        "status": "CASCADE_RUN_STATUS_RUNNING", "pendingAgentMessagesUpdate": {},
                        "mainTrajectoryUpdate": {"stepsUpdate": {"indices": [0], "totalLength": 1, "steps": [step]}},
                    })
                    raise TimeoutError("late reply")
                return result

            with patch.object(s.gateway.api, "unary", side_effect=reply_after_stream):
                s.stop()
                s._on_state_update({"status": "CASCADE_RUN_STATUS_IDLE", "fullyIdle": True})
                self._wait(lambda: "first" in s.rows and not s._pending_drain_active)
            self.assertEqual(s.config["receipts"]["first"], "accepted")
            self.assertTrue(s.config["consumedSubmissions"]["first"])
            self.assertIsNone(s.data.get("error"))
            s._on_state_update({"status": "CASCADE_RUN_STATUS_IDLE", "fullyIdle": True})
            s.action("refresh", {})
            self.assertTrue(s.can_dispatch_queued())
            s.admit({"submissionId": "second", "text": "two"})
            self._wait(lambda: len(self.mock.sent_messages) >= 3)
            self.assertEqual([msg["clientMessageId"] for msg in self.mock.sent_messages], ["first", "first", "second"])

    def test_drain_failure_422_rejects_500_surfaces_and_recovers_on_refresh_and_second_bg_tails(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-drain-failures"
            log1 = self.root / "bg-seq-1.log"
            log2 = self.root / "bg-seq-2.log"
            log1.write_text("job1-line1\n", encoding="utf-8")
            log2.write_text("job2-line1\n", encoding="utf-8")
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "df1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                })
                self._wait(lambda: s.data["running"])

                s.admit({"submissionId": "sub-rej-422", "text": "will fail 422", "steer": True})
                self._wait(lambda: len(self.mock.sent_messages) == 1)
                self.assertEqual(s.config["receipts"].get("sub-rej-422"), "unknown")
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-rej-422",
                            "sender": "user",
                            "content": "will fail 422",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": {"userInput": {"clientMessageId": "sub-rej-422"}},
                        }],
                    },
                })
                self._wait(lambda: "pm-rej-422" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                self.mock.fail_send_message = (422, "invalid_argument", "rejected payload")
                s.stop()
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: s.config["receipts"].get("sub-rej-422") == "rejected", timeout=4.0)
                self.assertEqual(s.config["deliveries"]["sub-rej-422"]["state"], "rejected")
                self.assertIn("rejected payload", s.data.get("error") or "")
                self.assertEqual(s.submit({"submissionId": "sub-rej-422", "text": "will fail 422"})["receipt"], "rejected")

                self.mock.fail_send_message = None
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                })
                self._wait(lambda: s.data["running"])
                s.admit({"submissionId": "sub-del-500", "text": "delete fails twice", "steer": True})
                self._wait(lambda: len(self.mock.sent_messages) == 3)
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-del-500",
                            "sender": "user",
                            "content": "delete fails twice",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": {"userInput": {"clientMessageId": "sub-del-500"}},
                        }],
                    },
                })
                self._wait(lambda: "pm-del-500" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                s.admit({"submissionId": "sub-behind-500", "text": "/status"})
                self.mock.fail_delete_agent_message = (500, "internal", "temporary backend error")
                s.stop()
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: len(self.mock.deleted_agent_messages) == 3 and "temporary backend error" in (s.data.get("error") or ""), timeout=4.0)
                self.assertFalse(s.can_dispatch_queued())
                self.assertEqual(len(self.mock.sent_messages), 3)

                self.mock.fail_delete_agent_message = None
                s.refresh()
                self._wait(lambda: len(self.mock.deleted_agent_messages) == 4 and len(self.mock.sent_messages) == 4 and s.data["running"], timeout=4.0)
                self.assertEqual(self.mock.sent_messages[3].get("clientMessageId"), "sub-del-500")
                self.assertIsNone(s.data.get("error"))

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_USER_INPUT",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "userInput": {"userResponse": "delete fails twice", "clientMessageId": "sub-del-500"},
                            }],
                        }
                    },
                })
                self._wait(lambda: "sub-del-500" in s.rows)

                s.admit({"submissionId": "sub-uncertain-500", "text": "resend 500 timeout", "steer": True})
                self._wait(lambda: len(self.mock.sent_messages) == 5)
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-uncertain-500",
                            "sender": "user",
                            "content": "resend 500 timeout",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": {"userInput": {"clientMessageId": "sub-uncertain-500"}},
                        }],
                    },
                })
                self._wait(lambda: "pm-uncertain-500" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                self.mock.fail_send_message = (504, "deadline_exceeded", "resend timeout")
                s.stop()
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: "sub-uncertain-500" in s._uncertain_redelivery_ids and "resend timeout" in (s.data.get("error") or ""), timeout=4.0)
                self.assertEqual(s.config["receipts"].get("sub-uncertain-500"), "unknown")
                self.assertFalse(s.can_dispatch_queued())

                self.mock.fail_send_message = None
                self.mock.cascades[cid]["steps"] = [
                    {
                        "type": "CORTEX_STEP_TYPE_USER_INPUT",
                        "status": "CORTEX_STEP_STATUS_DONE",
                        "userInput": {"userResponse": "resend 500 timeout", "clientMessageId": "sub-uncertain-500"},
                    }
                ]
                s.refresh()
                self.assertEqual(s.config["receipts"].get("sub-uncertain-500"), "accepted")
                self.assertTrue(s.config["consumedSubmissions"].get("sub-uncertain-500"))
                self.assertNotIn("sub-uncertain-500", s._uncertain_redelivery_ids)
                self.assertIsNone(s.data.get("error"))

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "backgroundTasksUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "backgroundTasks": [{"taskSnapshot": {"taskId": f"{cid}/bg-seq-1", "stepIndex": 1, "isDaemon": False, "logUri": f"file://{log1}"}}],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 2,
                            "steps": [{"type": "CORTEX_STEP_TYPE_RUN_COMMAND", "status": "CORTEX_STEP_STATUS_RUNNING", "runCommand": {"commandLine": "job1"}}],
                        }
                    },
                })
                self._wait(lambda: "job1-line1" in (s.rows.get("step-1", {}).get("outcome") or ""), timeout=4.0)
                log1.write_text("job1-line1\njob1-line2\n", encoding="utf-8")
                self._wait(lambda: "job1-line2" in (s.rows.get("step-1", {}).get("outcome") or ""), timeout=4.0)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "backgroundTasksUpdate": {},
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 2,
                            "steps": [{"type": "CORTEX_STEP_TYPE_RUN_COMMAND", "status": "CORTEX_STEP_STATUS_DONE", "runCommand": {"commandLine": "job1"}}],
                        }
                    },
                })
                self._wait(lambda: s.rows.get("step-1", {}).get("status") == "completed")
                time.sleep(0.5)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "backgroundTasksUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "backgroundTasks": [{"taskSnapshot": {"taskId": f"{cid}/bg-seq-2", "stepIndex": 2, "isDaemon": False, "logUri": f"file://{log2}"}}],
                    },
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [2],
                            "totalLength": 3,
                            "steps": [{"type": "CORTEX_STEP_TYPE_RUN_COMMAND", "status": "CORTEX_STEP_STATUS_RUNNING", "runCommand": {"commandLine": "job2"}}],
                        }
                    },
                })
                self._wait(lambda: "job2-line1" in (s.rows.get("step-2", {}).get("outcome") or ""), timeout=4.0)
                log2.write_text("job2-line1\njob2-line2\n", encoding="utf-8")
                self._wait(lambda: "job2-line2" in (s.rows.get("step-2", {}).get("outcome") or ""), timeout=4.0)

    def test_plan_mode_tools_and_revert_recomputes_task_plan(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-plan-revert"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "pr1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2],
                            "totalLength": 3,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "plan work"}},
                                {
                                    "type": "CORTEX_STEP_TYPE_GENERIC",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {
                                        "toolCall": {
                                            "name": "exit_plan_mode",
                                            "argumentsJson": json.dumps({"plan": "1. Fix bug\n2. Ship"}),
                                        }
                                    },
                                    "generic": {"result": {"result": "Plan mode is off."}},
                                },
                                {
                                    "type": "CORTEX_STEP_TYPE_GENERIC",
                                    "status": "CORTEX_STEP_STATUS_DONE",
                                    "metadata": {
                                        "toolCall": {
                                            "name": "update_steps",
                                            "argumentsJson": json.dumps({"steps": [{"title": "Fix bug", "status": "done"}]}),
                                        }
                                    },
                                    "generic": {"result": {"result": "OK"}},
                                },
                            ],
                        }
                    },
                })
                self._wait(lambda: s.data.get("taskPlan") is not None)
                self.assertIn("Fix bug", s.rows["step-1"]["outcome"])
                self.assertIn(s.rows["step-1"]["text"], ("退出规划 · 交由执行模型", "Exit plan · Hand off to executor"))

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [],
                            "totalLength": 1,
                            "steps": [],
                        }
                    },
                })
                self._wait(lambda: s.data.get("taskPlan") is None)

    def test_historical_update_steps_replay_preserves_original_turn_ordinal_and_monotonic_order(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-plan-replay"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "pr-replay", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                old_plan_step = {
                    "type": "CORTEX_STEP_TYPE_GENERIC",
                    "status": "CORTEX_STEP_STATUS_DONE",
                    "metadata": {
                        "toolCall": {
                            "name": "update_steps",
                            "argumentsJson": json.dumps({
                                "steps": [
                                    {"title": "Old step 1", "status": "done"},
                                    {"title": "Old step 2", "status": "done"},
                                ]
                            }),
                        }
                    },
                    "generic": {"result": {"result": "OK"}},
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0, 1, 2, 3],
                            "totalLength": 4,
                            "steps": [
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "turn 1"}},
                                old_plan_step,
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "turn 2"}},
                                {"type": "CORTEX_STEP_TYPE_USER_INPUT", "status": "CORTEX_STEP_STATUS_DONE", "userInput": {"userResponse": "turn 3"}},
                            ],
                        }
                    },
                })
                self._wait(lambda: (s.data.get("taskPlan") or {}).get("sourceItemId") == "step-1")
                self.assertEqual(s.data["taskPlan"]["turnOrdinal"], 1)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 4,
                            "steps": [old_plan_step],
                        }
                    },
                })
                time.sleep(0.15)
                self.assertEqual(s.data["taskPlan"]["sourceItemId"], "step-1")
                self.assertEqual(s.data["taskPlan"]["turnOrdinal"], 1)

                new_plan_step = {
                    "type": "CORTEX_STEP_TYPE_GENERIC",
                    "status": "CORTEX_STEP_STATUS_DONE",
                    "metadata": {
                        "toolCall": {
                            "name": "update_steps",
                            "argumentsJson": json.dumps({"steps": [{"title": "New step", "status": "in_progress"}]}),
                        }
                    },
                    "generic": {"result": {"result": "OK"}},
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [4],
                            "totalLength": 5,
                            "steps": [new_plan_step],
                        }
                    },
                })
                self._wait(lambda: (s.data.get("taskPlan") or {}).get("sourceItemId") == "step-4")
                self.assertEqual(s.data["taskPlan"]["turnOrdinal"], 3)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 5,
                            "steps": [old_plan_step],
                        }
                    },
                })
                time.sleep(0.15)
                self.assertEqual(s.data["taskPlan"]["sourceItemId"], "step-4")
                self.assertEqual(s.data["taskPlan"]["turnOrdinal"], 3)

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [4],
                            "totalLength": 5,
                            "steps": [{**new_plan_step, "status": "CORTEX_STEP_STATUS_ERROR"}],
                        }
                    },
                })
                self._wait(lambda: (s.data.get("taskPlan") or {}).get("sourceItemId") == "step-1")
                self.assertEqual(s.data["taskPlan"]["turnOrdinal"], 1)

    def test_cross_bridge_reaper_isolation_and_warm_gateway_ttl(self):
        import fcntl
        from luma_cli.antigravity_native_transport import agy_native_gateway_ttl_sec
        from luma_cli.native_owner import process_start

        clean_env = {k: v for k, v in os.environ.items() if k not in ("LUMA_AGY_NATIVE_TTL_SEC", "LUMA_AGY_STANDBY_TTL_SEC", "LUMA_BRIDGE_IDLE_EXIT_SEC")}
        with patch.dict(os.environ, clean_env, clear=True):
            self.assertEqual(agy_native_gateway_ttl_sec(), 1800)
        with patch.dict(os.environ, {**clean_env, "LUMA_BRIDGE_IDLE_EXIT_SEC": "5"}, clear=True):
            self.assertEqual(agy_native_gateway_ttl_sec(), 5)
        with patch.dict(os.environ, {**clean_env, "LUMA_AGY_NATIVE_TTL_SEC": "900"}, clear=True):
            self.assertEqual(agy_native_gateway_ttl_sec(), 900)

        bin_dir = self.root / "bin-xbridge"
        bin_dir.mkdir()
        fake_agy = bin_dir / "agy"
        fake_agy.write_text(
            "#!/usr/bin/python3\n"
            "import json, os, pathlib, signal, sys, time\n"
            "if sys.argv[1:] == ['--version']:\n"
            "    print('1.6.3')\n"
            "    sys.exit(0)\n"
            "assert sys.argv[1:3] == ['server', 'run'], sys.argv\n"
            "daemon = pathlib.Path(os.environ['GEMINI_HOME']) / 'antigravity-cli' / 'daemon'\n"
            "daemon.mkdir(parents=True, exist_ok=True)\n"
            "(daemon / 'cli-server.json').write_text(json.dumps({\n"
            "    'pid': os.getpid(),\n"
            "    'port': int(os.environ['LUMA_MOCK_PORT']),\n"
            "    'csrfToken': os.environ['LUMA_MOCK_CSRF'],\n"
            "    'version': '1.6.3',\n"
            "    'mode': 'server',\n"
            "}))\n"
            "stop = False\n"
            "def on_term(*_):\n"
            "    global stop\n"
            "    stop = True\n"
            "signal.signal(signal.SIGTERM, on_term)\n"
            "while not stop:\n"
            "    time.sleep(0.05)\n",
            encoding="utf-8",
        )
        fake_agy.chmod(0o700)
        state_dir = self.root / "state-xbridge"
        sibling = subprocess.Popen([sys.executable, "-c", "import time; time.sleep(30)"])
        try:
            with patch.dict(
                os.environ,
                self._env(path_prefix=str(bin_dir), LUMA_MOCK_PORT=str(self.mock.port), LUMA_MOCK_CSRF=self.mock.csrf),
                clear=False,
            ):
                self.assertTrue(prewarm_agy_native_gateway(state_dir))
                gw_file = state_dir / ".agy-native" / "gateway.json"
                saved = json.loads(gw_file.read_text(encoding="utf-8"))
                self.assertEqual(saved.get("ownerPid"), os.getpid())
                agy_pid = saved["pid"]

                foreign = {**saved, "ownerPid": sibling.pid, "ownerStart": process_start(sibling.pid)}
                foreign.pop("detachedAt", None)
                gw_file.write_text(json.dumps(foreign), encoding="utf-8")
                os.utime(gw_file, (0, 0))
                self.assertFalse(has_live_agy_native_gateway(state_dir))
                reap_idle_agy_native_gateway(state_dir, max_idle_sec=0)
                os.kill(agy_pid, 0)

                legacy = {k: v for k, v in saved.items() if k not in ("ownerPid", "ownerStart", "detachedAt")}
                gw_file.write_text(json.dumps(legacy), encoding="utf-8")
                os.utime(gw_file, (0, 0))
                (state_dir / "s-agy.json").write_text(
                    json.dumps({"id": "s-agy", "cli": "Antigravity", "nativeProtocol": AGY_NATIVE_PROTOCOL}),
                    encoding="utf-8",
                )
                obs_lock = (state_dir / ".s-agy.observer").open("a+b")
                try:
                    fcntl.flock(obs_lock.fileno(), fcntl.LOCK_EX)
                    self.assertFalse(has_live_agy_native_gateway(state_dir))
                    reap_idle_agy_native_gateway(state_dir, max_idle_sec=0)
                    os.kill(agy_pid, 0)
                finally:
                    fcntl.flock(obs_lock.fileno(), fcntl.LOCK_UN)
                    obs_lock.close()

                reap_idle_agy_native_gateway(state_dir, max_idle_sec=300)
                os.kill(agy_pid, 0)
                stamped = json.loads(gw_file.read_text(encoding="utf-8"))
                self.assertIsInstance(stamped.get("detachedAt"), (int, float))
                self.assertEqual(stamped.get("ownerPid"), os.getpid())

                reap_idle_agy_native_gateway(state_dir, max_idle_sec=0)
                self.assertFalse(has_live_agy_native_gateway(state_dir))
        finally:
            sibling.terminate()
            sibling.wait(timeout=5)

    def test_swarm_worker_active_signals_slow_poll_revive_and_read_subagent_sync(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-swarm-live"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "sw1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]
                worker_id = "swarm-worker-1"
                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 4,
                    "killed": False,
                    "backgroundTaskCount": 1,
                    "notFullyIdle": True,
                    "lastModifiedTime": "2026-12-24T10:00:00Z",
                }
                self.mock.paginated_steps[worker_id] = (20, [
                    {
                        "type": "CORTEX_STEP_TYPE_RUN_COMMAND",
                        "status": "CORTEX_STEP_STATUS_RUNNING",
                        "runCommand": {"commandLine": "echo test"},
                    }
                ])
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": False,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [0],
                            "totalLength": 1,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_GENERIC",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "metadata": {"toolCall": {"name": "swarm", "argumentsJson": json.dumps({"action": "add", "name": "verifier", "brief": "verify build"})}},
                                "generic": {"result": {"result": json.dumps({"conversation_ids": [worker_id], "names": ["verifier"]})}},
                            }],
                        }
                    },
                })
                self._wait(lambda: worker_id in s.subagents and s.subagents[worker_id].get("status") == "running", timeout=4.0)
                self.assertEqual(s.subagents[worker_id].get("nativeStatus"), "swarm:working")

                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 4,
                    "killed": False,
                    "hasRunningSubagents": True,
                    "lastModifiedTime": "2026-12-24T10:00:01Z",
                }
                s._poll_subagents_once(force=True)
                self.assertEqual(s.subagents[worker_id].get("status"), "running")

                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 5,
                    "killed": False,
                    "lastModifiedTime": "2026-12-24T10:00:02Z",
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: s.subagents[worker_id].get("status") == "succeeded", timeout=4.0)
                self.assertEqual(s.subagents[worker_id].get("nativeStatus"), "swarm:waiting")
                self.assertTrue(s._needs_subagent_slow_poll_locked())

                detail1 = s.read_subagent(worker_id)
                self.assertEqual(detail1["agent"]["status"], "succeeded")
                rev1 = detail1["revision"]

                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 5,
                    "killed": False,
                    "backgroundTaskCount": 1,
                    "notFullyIdle": True,
                    "lastModifiedTime": "2026-12-24T10:00:02Z",
                }
                s.gateway._summaries_ts = 0.0
                detail2 = s.read_subagent(worker_id, after=rev1)
                self.assertFalse(detail2.get("unchanged"))
                self.assertEqual(detail2["agent"]["status"], "running")
                self.assertEqual(detail2["agent"]["nativeStatus"], "swarm:working")
                self.assertEqual(s.subagents[worker_id].get("status"), "running")

                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 6,
                    "killed": False,
                    "lastModifiedTime": "2026-12-24T10:00:03Z",
                }
                s._poll_subagents_once(force=True)
                self.assertEqual(s.subagents[worker_id].get("status"), "succeeded")

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                    "mainTrajectoryUpdate": {
                        "stepsUpdate": {
                            "indices": [1],
                            "totalLength": 2,
                            "steps": [{
                                "type": "CORTEX_STEP_TYPE_GENERIC",
                                "status": "CORTEX_STEP_STATUS_DONE",
                                "metadata": {"toolCall": {"name": "post_message", "argumentsJson": json.dumps({"text": "@verifier check again"})}},
                                "generic": {"result": {"result": json.dumps({"ok": True})}},
                            }],
                        }
                    },
                })
                self._wait(lambda: worker_id in s._subagent_revived_at, timeout=4.0)
                s._poll_subagents_once(force=True)
                self.assertEqual(s.subagents[worker_id].get("status"), "running")

                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "stepCount": 7,
                    "killed": False,
                    "lastModifiedTime": "2026-12-24T10:00:04Z",
                }
                s._poll_subagents_once(force=True)
                self.assertEqual(s.subagents[worker_id].get("status"), "succeeded")

                self.mock.trajectory_summaries[worker_id] = {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "stepCount": 8,
                    "killed": False,
                    "lastModifiedTime": "2026-12-24T10:00:05Z",
                }
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": False,
                })
                self._wait(lambda: s.subagents[worker_id].get("status") == "running", timeout=4.0)

    def test_busy_default_steer_multi_steer_and_natural_idle_drain(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-multi-steer"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "ms1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_RUNNING",
                })
                self._wait(lambda: s.data["running"])

                s.admit({"submissionId": "sub-auto-1", "text": "first busy prompt"})
                self._wait(lambda: len(self.mock.sent_messages) == 1)
                self.assertEqual(self.mock.sent_messages[0].get("deliveryStrategy"), "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION")

                s.admit({"submissionId": "sub-auto-2", "text": "second busy prompt"})
                self._wait(lambda: len(self.mock.sent_messages) == 2)
                self.assertEqual(self.mock.sent_messages[1].get("deliveryStrategy"), "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION")

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0, 1, 2],
                        "totalLength": 3,
                        "pendingAgentMessages": [
                            {"id": "pm-swarm", "content": "[swarm] new board message #1"},
                            {"id": "pm-cron", "content": 'Cron schedule "poll" triggered'},
                            {"id": "pm-meta", "content": "internal notice", "sourceMetadata": {"swarm": True}},
                        ],
                    },
                })
                self._wait(lambda: "pm-swarm" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                self.assertTrue(s.can_dispatch_queued())

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "pendingAgentMessagesUpdate": {
                        "indices": [0],
                        "totalLength": 1,
                        "pendingAgentMessages": [{
                            "id": "pm-natural-1",
                            "sender": "user",
                            "content": "first busy prompt",
                            "deliveryStrategy": "MESSAGE_DELIVERY_STRATEGY_NEXT_INVOCATION",
                            "stepPayload": {"userInput": {"clientMessageId": "sub-auto-1"}},
                        }],
                    },
                })
                self._wait(lambda: "pm-natural-1" in [pm.get("id") for pm in s._pending_agent_messages.values()])
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: len(self.mock.deleted_agent_messages) == 1 and len(self.mock.sent_messages) == 3, timeout=4.0)
                self.assertEqual(self.mock.deleted_agent_messages[0], {"recipient": cid, "messageId": "pm-natural-1"})
                self.assertEqual(self.mock.sent_messages[2].get("clientMessageId"), "sub-auto-1")
                self.assertNotIn("deliveryStrategy", self.mock.sent_messages[2])

    def test_background_busy_suppresses_idle_until_fully_idle_and_subagents_settle(self):
        self._write_cli_server_json()
        with patch.dict(os.environ, self._env(), clear=False):
            state_dir = self.root / "state-bg-busy"
            with Manager(state_dir) as manager:
                s = manager.connect({"id": "bg-busy-1", "cli": "Antigravity", "cwd": str(self.ws)})
                self.sessions.append(s)
                cid = s.data["nativeId"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                })
                self._wait(lambda: s.data["running"])
                self.assertTrue(s.snapshot()["backgroundBusy"])

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": False,
                })
                self._wait(lambda: not s.data["running"])
                snap_parked = s.snapshot()
                self.assertFalse(snap_parked["running"])
                self.assertTrue(snap_parked["backgroundBusy"])
                rev_parked = snap_parked["revision"]

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_RUNNING",
                    "executableStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_RUNNING",
                    "fullyIdle": False,
                })
                self._wait(lambda: s.data["running"])
                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": False,
                })
                self._wait(lambda: not s.data["running"])
                self.assertTrue(s.snapshot()["backgroundBusy"])

                self.mock.push_update(cid, {
                    "status": "CASCADE_RUN_STATUS_IDLE",
                    "executableStatus": "CASCADE_RUN_STATUS_IDLE",
                    "executorLoopStatus": "CASCADE_RUN_STATUS_IDLE",
                    "fullyIdle": True,
                })
                self._wait(lambda: not s.snapshot()["backgroundBusy"])
                snap_done = s.snapshot()
                self.assertFalse(snap_done["running"])
                self.assertFalse(snap_done["backgroundBusy"])
                self.assertGreater(snap_done["revision"], rev_parked)


if __name__ == "__main__":
    unittest.main()
