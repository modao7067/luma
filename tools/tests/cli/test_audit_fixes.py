#!/usr/bin/env python3
import io
import json
import os
import pathlib
import queue
import socket
import stat
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from unittest.mock import Mock, patch

sys.dont_write_bytecode = True
ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "apps/gui/app/src/main/assets/cli_bridge"))

from luma_cli.acp import AcpSession
from luma_cli.antigravity_agy_acp import AntigravityAgyAcpSession
from luma_cli.antigravity_cli import AntigravityCliSession, extract_agy_bg_log_path, read_agy_bg_log_tail
from luma_cli import balances, global_usage, kimi
from luma_cli.base import Session
from luma_cli.claude_pty import ClaudePtySession, _HOOK_RELAY_SCRIPT
from luma_cli.codebuddy import CodeBuddyProjection, CodeBuddySession
from luma_cli.codebuddy_http import CodeBuddyHttpPeer
from luma_cli.codebuddy_owner import CodeBuddyOwner
from luma_cli.dsh import DshSession
from luma_cli.external_browser import BrowserRelay, valid_google_auth_url
from luma_cli.grok import GrokSession
from luma_cli.kimi_web import KimiWebSession
from luma_cli.metrics import _kimi_wire_cost, claude_result, cost, estimate_cost, grok_usage
from luma_cli.native_owner import NativeOwner
from luma_cli.pi_native import PiNativeSession
from luma_cli.pty_tui import PtyTuiSession
from luma_cli.server import Manager, _write_json_atomic
from luma_cli.transport import Conflict, Peer, Rejected


def wait_for(predicate, timeout=3.0):
    end = time.monotonic() + timeout
    while not predicate():
        if time.monotonic() >= end:
            raise AssertionError("fixture timed out")
        time.sleep(0.005)


class AuditFixesTest(unittest.TestCase):
    def test_acp_direct_and_late_rejected_settlement_unblocks_queue_configure_and_release(self):
        cfg = {"cli": "Kimi Code", "cwd": "/tmp", "nativeId": "n1", "receipts": {}, "deliveries": {}}
        s = AcpSession(cfg, lambda: None)
        s.chunk_kind = s.chunk_id = s.current_submission = None
        s.native_caps = {"loadSession": True}
        s.replay_release = True
        s.release_empty = True
        s.peer = Mock(closed=False, pending={})
        s.update(connected=True, historyReady=True, capabilities={})

        s.call = Mock(side_effect=Rejected("direct refuse"))
        s.admit({"submissionId": "sub-direct", "text": "hello"})
        wait_for(lambda: cfg["receipts"].get("sub-direct") == "rejected")
        self.assertEqual(cfg["deliveries"]["sub-direct"]["state"], "rejected")
        self.assertIsNone(s.fast_release_blocker())

        def slow_then_reject(method, params, timeout=45, on_uncertain=None):
            if on_uncertain:
                on_uncertain(TimeoutError("soft"))
            raise Rejected("late refuse")

        s.call = slow_then_reject
        s.admit({"submissionId": "sub-late", "text": "late"})
        wait_for(lambda: not s.data["running"] and s.current_submission is None and cfg.get("settledUnknown", {}).get("sub-late") is True)
        self.assertEqual(cfg["receipts"]["sub-late"], "unknown")
        self.assertTrue(cfg["deliveries"]["sub-late"].get("settled"))
        self.assertIsNone(s.fast_release_blocker())
        s.configure = Mock(return_value={"ok": True})
        self.assertEqual(s.action("configure", {"model": "x"}), {"ok": True})

        s.call = Mock(return_value={"stopReason": "end_turn"})
        s.admit({"submissionId": "sub-after", "text": "next"})
        wait_for(lambda: cfg["receipts"].get("sub-after") == "accepted")

    def test_grok_codebuddy_and_agy_rejected_or_terminal_error_settlement(self):
        g_cfg = {"cli": "Grok Build", "cwd": "/tmp", "nativeId": "g1", "receipts": {}}
        g = GrokSession(g_cfg, lambda: None)
        g.turns = {}
        g.current_submission = None
        g.chunk_kind = g.chunk_id = None
        g.update(connected=True, capabilities={})

        class FakePeer:
            def __init__(self):
                self.lock = threading.RLock()
                self.pending = {}
                self.closed = False

            def send(self, frame):
                with self.lock:
                    waiter = self.pending.get(frame["id"])
                if waiter is not None:
                    waiter.put_nowait({"jsonrpc": "2.0", "id": frame["id"], "error": {"code": -32000, "message": "denied"}})

        g.peer = FakePeer()
        g.submit({"submissionId": "g-sub", "text": "hi"})
        wait_for(lambda: g_cfg["receipts"].get("g-sub") == "rejected")
        self.assertFalse(g.data["running"])

        cb_cfg = {"cli": "CodeBuddy Code", "cwd": "/tmp", "nativeId": "cb1", "receipts": {}}
        cb = CodeBuddyProjection(cb_cfg, lambda: None)
        cb.current_submission = "main"
        cb.update(connected=True, running=True, capabilities={"steer": True})
        cb.call = Mock(side_effect=Rejected("steer denied"))
        cb.submit({"submissionId": "cb-steer", "text": "nudge", "steer": True})
        wait_for(lambda: cb_cfg["receipts"].get("cb-steer") == "rejected")
        self.assertEqual(cb.data["error"], "steer denied")

        agy_cfg = {"cli": "Antigravity", "cwd": "/tmp", "nativeId": "a1", "receipts": {"t1": "unknown"}, "deliveries": {"t1": {"state": "unknown", "payload": {"submissionId": "t1", "text": "x"}, "settings": {}}}}
        agy = AntigravityCliSession(agy_cfg, lambda: None)
        agy.current_submission = "t1"
        agy.turn_has_output = False
        agy.turn_steps = {}
        agy.checkpoint = Mock()
        agy.peer = Mock(closed=False, pending={})
        agy.release_mode = lambda: "process"
        agy.update(connected=True, running=True)
        agy.result({"status": "ERROR", "error": "boom"})
        self.assertEqual(agy_cfg["receipts"]["t1"], "unknown")
        self.assertTrue(agy_cfg["settledUnknown"]["t1"])
        self.assertIsNone(agy.fast_release_blocker())

    def test_orphan_owner_cleanup_only_for_freshly_launched_owners(self):
        with tempfile.TemporaryDirectory() as tmp:
            g_cfg = {"cli": "Grok Build", "cwd": tmp, "ownerDirectory": tmp + "/g", "nativeProtocol": "grok-private-leader-v1"}
            g = GrokSession(g_cfg, lambda: None)
            g.owner = Mock(handle={"kind": "grok-leader"})
            g._connect = Mock(side_effect=Rejected("init fail"))
            with self.assertRaises(Rejected):
                g.connect()
            g.owner.stop.assert_not_called()

            def launch_then_fail():
                g._launched_owner = True
                raise Rejected("init fail")

            g._connect = launch_then_fail
            with self.assertRaises(Rejected):
                g.connect()
            g.owner.stop.assert_called_once_with(force=True)

            g.owner.stop.reset_mock()
            g_cfg["creationUnknown"] = True
            with self.assertRaises(Rejected):
                g.connect()
            g.owner.stop.assert_not_called()

            c_cfg = {"cli": "Claude Code", "cwd": tmp, "ownerDirectory": tmp + "/c", "nativeId": "11111111-2222-4333-8444-555555555555"}
            c = ClaudePtySession(c_cfg, lambda: None)
            c.startup_wait_sec = 0.05
            fake_owner = Mock()
            fake_owner.directory = pathlib.Path(tmp) / "c"
            fake_owner.directory.mkdir(parents=True, exist_ok=True)
            fake_owner.handle = {"instanceId": "inst-1"}
            fake_owner.write_private_file = Mock(side_effect=lambda name, content, mode=0o600: fake_owner.directory / name)
            fake_owner.launch_tui = Mock(return_value=True)
            fake_owner.alive = Mock(return_value=False)
            c.ensure_owner = Mock(return_value=fake_owner)
            c.setup_hook_endpoint = Mock(return_value=("http://127.0.0.1:9/h", "tok"))
            c.detect_permissions = Mock()
            c.load_history = Mock()
            c.start_tailer = Mock()
            with patch("luma_cli.claude_pty.probe_claude_pty", return_value=(True, True, "", "/bin/claude")):
                with self.assertRaises(Rejected):
                    c.connect()
            fake_owner.stop.assert_called_once_with(force=True)

            fake_owner.stop.reset_mock()
            fake_owner.handle = {"kind": "tmux", "instanceId": "inst-1"}
            with patch("luma_cli.claude_pty.probe_claude_pty", return_value=(True, True, "", "/bin/claude")):
                with self.assertRaises(Rejected):
                    c.connect()
            fake_owner.stop.assert_not_called()

            p_cfg = {"cli": "pi", "cwd": tmp, "ownerDirectory": tmp + "/p"}
            p = PiNativeSession(p_cfg, lambda: None)
            p_owner = Mock()
            p_owner.socket = tmp + "/p/s.sock"
            p_owner.handle = {"instanceId": "pi-1"}
            p_owner.write_private_file = Mock(return_value=pathlib.Path(tmp) / "p/host.json")
            p_owner.stage_native = Mock(return_value=pathlib.Path(tmp) / "p/pi-host.mjs")
            p_owner.launch_tui = Mock(return_value=True)
            p_owner.connect = Mock(side_effect=Rejected("connect fail"))
            with patch("luma_cli.pi_native.probe_pi_native", return_value=(True, True, "", pathlib.Path(tmp))), \
                 patch("luma_cli.pi_native.NativeOwner", return_value=p_owner):
                with self.assertRaises(Rejected):
                    p.start(["pi"])
            p_owner.stop.assert_called_once_with(force=True)

            cb_cfg = {"cli": "CodeBuddy Code", "cwd": tmp, "ownerDirectory": tmp + "/cb"}
            cb = CodeBuddySession(cb_cfg, lambda: None)
            cb_owner = Mock()
            cb_owner.launch = Mock(return_value=True)
            cb_owner.connect_http = Mock(side_effect=Rejected("http fail"))
            with patch("luma_cli.codebuddy_owner.CodeBuddyOwner", return_value=cb_owner):
                with self.assertRaises(Rejected):
                    cb.start(["codebuddy"])
            cb_owner.stop.assert_called_once_with(force=True)

    def test_peer_close_closes_remaining_streams_and_call_breaks_on_dead_child(self):
        peer = Peer.__new__(Peer)
        peer.lock = threading.RLock()
        peer.write_lock = threading.Lock()
        peer.pending = {}
        peer.closed = True
        peer.proc = Mock(poll=Mock(return_value=None))
        with self.assertRaises(ConnectionError):
            peer.call("ping")

        peer.closed = False
        peer.waiting_for_user = lambda: False
        exit_flag = {"code": None}
        peer.proc = Mock()
        peer.proc.poll = lambda: exit_flag["code"]
        peer.send = Mock()
        uncertain = []

        def mark_dead():
            time.sleep(0.08)
            exit_flag["code"] = 1

        t = threading.Thread(target=mark_dead, daemon=True)
        t.start()
        with self.assertRaises(ConnectionError):
            peer.call("slow", timeout=0.02, on_uncertain=uncertain.append)
        t.join(timeout=2)
        self.assertEqual(len(uncertain), 1)
        self.assertFalse(peer.pending)

        close_peer = Peer.__new__(Peer)
        stdin_stream = io.BytesIO()
        stdout_stream = io.BytesIO()
        stderr_stream = io.BytesIO()
        close_peer.proc = Mock(poll=Mock(return_value=0), stdin=stdin_stream, stdout=stdout_stream, stderr=stderr_stream)
        alive_reader = Mock(is_alive=Mock(return_value=True))
        dead_stderr = Mock(is_alive=Mock(return_value=False))
        close_peer.reader_thread = alive_reader
        close_peer.stderr_thread = dead_stderr
        with self.assertRaises(OSError):
            close_peer.close()
        self.assertTrue(stdin_stream.closed)
        self.assertFalse(stdout_stream.closed)
        self.assertTrue(stderr_stream.closed)

    def test_host_server_byte_chunk_framing_utf8_split_and_32mib_limit(self):
        module = (ROOT / "apps/gui/app/src/main/assets/cli_bridge/native/host-server.mjs").as_uri()
        with tempfile.TemporaryDirectory(prefix="luma-host-framing-") as tmp:
            sock_path = os.path.join(tmp, "h.sock")
            script = (
                "import net from 'node:net';"
                f"import {{hostServer}} from {json.dumps(module)};"
                f"const sock={json.dumps(sock_path)};"
                "const srv=hostServer({socket:sock},()=>'nid',async p=>({echo:p.text}));"
                "await new Promise(r=>srv.server.once('listening',r));"
                "const c1=net.createConnection(sock);"
                "await new Promise(r=>c1.once('connect',r));"
                "const msg=Buffer.from(JSON.stringify({id:'1',text:'你好🚀世界'})+'\\n'+JSON.stringify({id:'2',text:'second'})+'\\n','utf8');"
                "c1.write(msg.subarray(0,23));"
                "await new Promise(r=>setTimeout(r,20));"
                "c1.write(msg.subarray(23));"
                "let out='';"
                "await new Promise((resolve,reject)=>{"
                " c1.on('data',d=>{out+=d.toString('utf8');const ls=out.trim().split('\\n').filter(Boolean);if(ls.length>=2){"
                "  const p1=JSON.parse(ls[0]),p2=JSON.parse(ls[1]);"
                "  if(p1.data?.echo!=='你好🚀世界'||p2.data?.echo!=='second')reject(Error('bad:'+out));else resolve();"
                " }});"
                "});"
                "c1.destroy();"
                "const c2=net.createConnection(sock);"
                "await new Promise(r=>c2.once('connect',r));"
                "let closed=false;c2.on('close',()=>{closed=true;});c2.on('error',()=>{});"
                "const chunk=Buffer.alloc(1024*1024,0x61);"
                "for(let i=0;i<34;i++){if(c2.destroyed)break;c2.write(chunk);}"
                "await new Promise(r=>setTimeout(r,150));"
                "if(!closed)throw Error('oversized line not destroyed');"
                "srv.detach();"
            )
            subprocess.run(["node", "--input-type=module", "-e", script], check=True, timeout=15)

    def test_codebuddy_owner_stop_cleans_dead_owner_and_http_post_failure_keeps_reader(self):
        with tempfile.TemporaryDirectory() as tmp:
            saves = []
            cfg = {"cli": "CodeBuddy Code", "cwd": tmp, "ownerDirectory": tmp + "/owner"}
            s = CodeBuddySession(cfg, lambda: saves.append(dict(cfg)))
            owner = CodeBuddyOwner(s)
            owner.write_private_file("codebuddy-gateway-password", "secret", mode=0o600)
            self.assertEqual(stat.S_IMODE((owner.directory / "codebuddy-gateway-password").stat().st_mode), 0o600)
            owner.handle.update(kind="codebuddy-server", pid=999999, processStart="dead-stamp")
            saves.clear()
            self.assertTrue(owner.stop(force=False))
            self.assertFalse(owner.directory.exists())
            self.assertNotIn("nativeOwner", cfg)
            self.assertEqual(len(saves), 1)

        peer = CodeBuddyHttpPeer.__new__(CodeBuddyHttpPeer)
        peer.lock = threading.RLock()
        peer.pending = {}
        peer.closed = False
        peer.reader = Mock()
        peer.finish = Mock()
        done = threading.Event()

        def failing_req(*a, **kw):
            done.set()
            raise ConnectionError("post failed")

        peer.request = failing_req
        peer.send({"jsonrpc": "2.0", "method": "session/cancel"})
        self.assertTrue(done.wait(2))
        time.sleep(0.05)
        peer.reader.close.assert_not_called()

    def test_codebuddy_malformed_question_and_tool_frames_do_not_raise(self):
        s = CodeBuddyProjection({"cli": "CodeBuddy Code", "cwd": "/tmp", "nativeId": "n1"}, lambda: None)
        s.current_submission = None
        s.chunk_kind = s.chunk_id = None
        s.replaying_history = False
        s.history_seen = set()
        s.external_request = None
        s.peer = Mock()
        s.event({"jsonrpc": "2.0", "id": 99, "method": "_codebuddy.ai/question", "params": {"sessionId": "n1", "inputType": "invalid"}})
        s.peer.send.assert_called_once()
        sent = s.peer.send.call_args.args[0]
        self.assertEqual(sent["id"], 99)
        self.assertEqual(sent["error"]["code"], -32602)

        s.event({
            "method": "session/update",
            "params": {
                "sessionId": "n1",
                "update": {
                    "sessionUpdate": "tool_call",
                    "toolCallId": "tc1",
                    "rawInput": "not-a-dict",
                    "_meta": {"codebuddy.ai/isSubagent": True, "codebuddy.ai/toolName": "Agent"},
                },
            },
        })
        self.assertIn("codebuddy-task:tc1", s.subagents)
        self.assertEqual(s.subagents["codebuddy-task:tc1"]["task"], "")

    def test_native_owner_inject_sanitization_launcher_script_and_claude_configure_guards(self):
        with tempfile.TemporaryDirectory() as tmp:
            cfg = {"cli": "Claude Code", "cwd": tmp, "ownerDirectory": tmp + "/owner", "nativeId": "11111111-2222-4333-8444-555555555555"}
            s = Session(cfg, lambda: None)
            owner = NativeOwner(s)
            tmux_calls = []

            def fake_tmux(*args, check=True, input_bytes=None):
                tmux_calls.append((args, input_bytes))
                return Mock(returncode=0, stdout=b"0")

            owner.tmux = fake_tmux
            owner.tmux_command = lambda: ["/usr/bin/tmux"]
            owner.alive = lambda: True
            with patch("luma_cli.native_owner._query_tmux_pane_pid", return_value=(1234, "start1")):
                owner.launch_tui(["/bin/true"], env={"LUMA_HOOK_TOKEN": "SUPER_SECRET_TOKEN"}, host_kind="pty-tui", binary_name="true")
            new_sess_args = tmux_calls[0][0]
            self.assertNotIn("SUPER_SECRET_TOKEN", " ".join(new_sess_args))
            launcher = owner.directory / "launch-tui.sh"
            self.assertTrue(launcher.is_file())
            self.assertEqual(stat.S_IMODE(launcher.stat().st_mode), 0o700)
            self.assertIn("SUPER_SECRET_TOKEN", launcher.read_text("utf-8"))

            tmux_calls.clear()
            owner.inject_text("hi\x00\x1b[201~evil\x1b[20\x001~\x1b[20\x1b[200~0~done", submit=False)
            self.assertEqual(tmux_calls[0][1], b"hievildone")

            c = ClaudePtySession(cfg, lambda: None)
            c.owner = Mock()
            c.update(model="sonnet", effort="low", models=[{"id": "sonnet", "efforts": ["low", "high"]}, {"id": "opus", "efforts": ["low", "high"]}])
            with self.assertRaises(Rejected):
                c.configure({"model": "opus\n/clear"})
            with self.assertRaises(Rejected):
                c.configure({"effort": "high --bad"})
            c.owner.inject_text.assert_not_called()

            panes = iter(["ready\n", "ready\n/model opus\nError: model not found\n"])
            c.owner.capture_pane = Mock(side_effect=lambda lines=20: next(panes, "ready\n/model opus\nError: model not found\n"))
            with self.assertRaises(Rejected):
                c.configure({"model": "opus"})
            self.assertEqual(c.data["model"], "sonnet")
            self.assertNotIn("selectedModel", cfg)

    def test_kimi_web_missing_attachments_and_wire_cost_cache_and_zero_cost_guards(self):
        k = KimiWebSession({"cli": "Kimi Code", "cwd": "/tmp", "nativeId": "k1"}, lambda: None)
        rows = k.project({
            "attachments": [{"attachmentId": "bad"}, "not-a-dict"],
            "prompts": [{"promptId": "p1", "content": []}],
            "items": [{
                "kind": "turn",
                "turnId": "t1",
                "origin": {"kind": "user"},
                "triggerPromptId": "p1",
                "input": "hello",
                "attachmentIds": ["missing-id"],
                "steps": [],
            }],
        })
        self.assertIn("p1", rows)

        self.assertEqual(cost(0, "USD"), [])
        self.assertEqual(cost(0.0, "USD", estimated=True), [])
        g_rows = grok_usage({"inputTokens": 1000, "outputTokens": 500, "modelCalls": 1, "costUsdTicks": 0}, model="grok-4")
        self.assertTrue(any("USD" in r["label"] and float(r["value"]) > 0 for r in g_rows))

        with tempfile.TemporaryDirectory() as tmp:
            home = pathlib.Path(tmp)
            wire = home / ".kimi-code" / "sessions" / "ws" / "session_kcache" / "agents" / "main" / "wire.jsonl"
            wire.parent.mkdir(parents=True)
            line1 = json.dumps({"type": "usage.record", "usageScope": "turn", "model": "kimi-k2.5", "usage": {"inputOther": 1000, "output": 500}}) + "\n"
            wire.write_text(line1, encoding="utf-8")
            first = _kimi_wire_cost("kcache", home=home)
            self.assertIsNotNone(first)
            with patch("pathlib.Path.open", side_effect=AssertionError("should use cache")):
                second = _kimi_wire_cost("kcache", home=home)
            self.assertEqual(first, second)
            wire.write_text(line1 + line1, encoding="utf-8")
            third = _kimi_wire_cost("kcache", home=home)
            self.assertGreater(float(third[0]["value"]), float(first[0]["value"]))

    def test_external_browser_hardening_and_server_atomic_write(self):
        base = "https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A45678%2F"
        self.assertTrue(valid_google_auth_url(base))
        for bad in (
            base + "\r\nX-Test: 1",
            "https://accounts.google.com/o/oauth2/v2/auth\t?redirect_uri=http%3A%2F%2F127.0.0.1%3A45678%2F",
            base + " extra",
            base + "\x00",
            base + "\x7f",
        ):
            self.assertFalse(valid_google_auth_url(bad), repr(bad))

        relay = BrowserRelay(lambda u: None)
        try:
            env = relay.environment()
            self.assertNotIn("%s", env["BROWSER"])
            opener = pathlib.Path(env["BROWSER"])
            self.assertTrue(opener.is_file())
            self.assertEqual(stat.S_IMODE(opener.stat().st_mode), 0o700)
        finally:
            relay.close()

        with tempfile.TemporaryDirectory() as tmp:
            target = pathlib.Path(tmp) / "state.json"
            _write_json_atomic(target, {"ok": True})
            self.assertEqual(stat.S_IMODE(target.stat().st_mode), 0o600)
            self.assertEqual(json.loads(target.read_text("utf-8")), {"ok": True})

    def test_phase2_core_bridge_and_hook_hardening(self):
        with tempfile.TemporaryDirectory() as tmp:
            records = pathlib.Path(tmp) / "records"
            with Manager(records) as m1, Manager(records) as m2:
                m1._acquire_observer_lock("lock-1")
                with self.assertRaises(Conflict):
                    m2._acquire_observer_lock("lock-1")
                m1._release_observer_lock("lock-1")
                m2._acquire_observer_lock("lock-1")
                m2._release_observer_lock("lock-1")

                class BrokenConnectSession(Session):
                    def connect(self):
                        self.peer = Mock(closed=False, proc=Mock(poll=Mock(return_value=None)), close=Mock(side_effect=OSError("stuck close")))
                        raise RuntimeError("connect boom")

                with patch("luma_cli.server.ADAPTERS", {"broken": BrokenConnectSession}):
                    sess = m1.connect({"id": "broken-1", "cli": "broken", "cwd": tmp}, background=True)
                    wait_for(lambda: not sess.data["connecting"])
                    self.assertFalse(sess.data["connected"])
                    self.assertIn("connect boom", sess.data["error"])

                received = []
                tok = "tok-" + ("a" * 28)
                m1.register_hook("h1", tok, lambda body: (received.append(body), {"ok": True})[1])
                probe_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                probe_sock.bind(("127.0.0.1", 0))
                compat_port = probe_sock.getsockname()[1]
                probe_sock.close()
                self.assertTrue(m1.ensure_compat_hook_port("h1", compat_port))
                compat_url = f"http://127.0.0.1:{compat_port}/hooks/h1"
                endpoint_file = pathlib.Path(tmp) / "hook-endpoint.json"
                endpoint_file.write_text(json.dumps({"url": compat_url}), encoding="utf-8")
                relay_file = pathlib.Path(tmp) / "hook-relay.py"
                relay_file.write_text(_HOOK_RELAY_SCRIPT, encoding="utf-8")
                env = {
                    **os.environ,
                    "HTTP_PROXY": "http://127.0.0.1:1",
                    "http_proxy": "http://127.0.0.1:1",
                    "ALL_PROXY": "http://127.0.0.1:1",
                    "LUMA_HOOK_URL": "http://127.0.0.1:1/stale",
                    "LUMA_HOOK_ENDPOINT_FILE": str(endpoint_file),
                    "LUMA_HOOK_TOKEN": tok,
                }
                subprocess.run([sys.executable, "-I", str(relay_file)], input=b'{"hook_event_name":"SessionStart"}', env=env, check=True, timeout=5)
                self.assertEqual(received, [{"hook_event_name": "SessionStart"}])

                opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
                for bad_url, headers, expected in (
                    (f"http://127.0.0.1:{compat_port}/hooks/a/b", {"Authorization": "Bearer " + tok}, 404),
                    (compat_url, {"Authorization": "Bearer " + tok, "Content-Length": "99999999"}, 413),
                ):
                    req = urllib.request.Request(bad_url, data=b"{}", headers=headers, method="POST")
                    with self.assertRaises(urllib.error.HTTPError) as ctx:
                        opener.open(req, timeout=5)
                    self.assertEqual(ctx.exception.code, expected)
                    ctx.exception.close()

                m1.unregister_hook("h1", tok)
                self.assertEqual(m1._compat_hook_servers, {})

            cfg = {"id": "pty-res", "cli": "Claude Code", "cwd": tmp, "ownerDirectory": str(pathlib.Path(tmp) / "own")}
            s = Session(cfg, lambda: None)
            owner = NativeOwner(s)
            owner.handle.update(kind="tmux", tmuxCommand=["/usr/bin/tmux"], terminalSocket=owner.tmux_socket)
            pathlib.Path(owner.tmux_socket).write_text("", encoding="utf-8")
            owner.tmux = Mock(side_effect=subprocess.TimeoutExpired("tmux", 10))
            self.assertTrue(owner.alive())
            self.assertTrue(owner.has_attached_client())
            owner.tmux = Mock(side_effect=OSError("gone"))
            self.assertFalse(owner.alive())
            self.assertFalse(owner.has_attached_client())

            pty = PtyTuiSession(cfg, lambda: None)
            calls = []
            def flaky_paths():
                calls.append(1)
                if len(calls) == 1:
                    raise RuntimeError("transient tail error")
                pty.tail_stop.set()
                return []
            pty.watched_transcript_paths = flaky_paths
            pty._tail_loop()
            self.assertEqual(len(calls), 2)

    def test_phase2_adapters_and_pricing_hardening(self):
        cfg = {"cli": "Kimi Code", "cwd": "/tmp", "nativeId": "n-stop", "receipts": {}, "deliveries": {}}
        s = AcpSession(cfg, lambda: None)
        s.peer = Mock(closed=False, pending={}, send=Mock())
        s.update(connected=True, nativeId="n-stop")
        s.request("req-1", {"kind": "perm"}, "Approve", "body", choices=[{"id": "allow", "label": "Allow"}])
        lock_free_in_answer = []

        def check_unlocked_answer(payload):
            result = []
            def probe():
                got = s.lock.acquire(blocking=False)
                if got:
                    s.lock.release()
                result.append(got)
            t = threading.Thread(target=probe)
            t.start()
            t.join(2)
            lock_free_in_answer.append(bool(result and result[0]))
            s.answered(payload["id"])
            return {}

        s.answer = check_unlocked_answer
        s.stop()
        self.assertEqual(lock_free_in_answer, [True])

        self.assertEqual(
            global_usage._total_tokens({
                "uncachedInputTokens": 10,
                "outputTokens": 20,
                "cachedInputTokens": 5,
                "cacheCreationTokens": 3,
                "reasoningTokens": 2,
            }),
            40,
        )

        self.assertTrue(balances._is_trusted_deepseek_origin("https://platform.deepseek.com"))
        self.assertFalse(balances._is_trusted_deepseek_origin("https://evil.example"))
        self.assertEqual(balances._validate_url("http://127.0.0.1:8080/a"), "http://127.0.0.1:8080/a")
        for bad_url in (
            "http://evil.example/api",
            "https://user:pass@platform.deepseek.com/api",
            "https://platform.deepseek.com/api?x=1",
        ):
            with self.assertRaises(ValueError):
                balances._validate_url(bad_url)
        self.assertEqual(global_usage._validate_http_url("http://127.0.0.1:8080"), "http://127.0.0.1:8080")
        self.assertIsNone(global_usage._validate_http_url("http://evil.example"))

        self.assertEqual(extract_agy_bg_log_path("Task logs are available at: file:///etc/passwd"), "")
        with tempfile.TemporaryDirectory() as tmp:
            txt_file = pathlib.Path(tmp) / "note.txt"
            txt_file.write_text("hi", encoding="utf-8")
            self.assertEqual(extract_agy_bg_log_path(f"Task logs are available at: file://{txt_file}"), "")
            log_file = pathlib.Path(tmp) / "task.log"
            log_file.write_text("line-1\n", encoding="utf-8")
            self.assertEqual(extract_agy_bg_log_path(f"Task logs are available at: file://{log_file}"), str(log_file.resolve()))
            sym_log = pathlib.Path(tmp) / "sym.log"
            sym_log.symlink_to(log_file)
            self.assertEqual(extract_agy_bg_log_path(f"Task logs are available at: file://{sym_log}"), "")
            self.assertEqual(read_agy_bg_log_tail(str(sym_log)), (None, None))
        self.assertFalse(kimi._valid_subagent_id("../etc"))
        self.assertFalse(kimi._valid_subagent_id("main"))
        self.assertTrue(kimi._valid_subagent_id("agent_1"))

        self.assertEqual(estimate_cost("openrouter/qwen/qwen3-coder:free", uncached_input=100000, output=50000), [])
        self.assertTrue(estimate_cost("claude-3.5-sonnet", uncached_input=1_000_000))
        single = float(estimate_cost("gpt-6.2-sol", uncached_input=300_000, event_count=1)[0]["value"])
        multi = float(estimate_cost("gpt-6.2-sol", uncached_input=300_000, event_count=5)[0]["value"])
        unknown = float(estimate_cost("gpt-6.2-sol", uncached_input=300_000, event_count=None)[0]["value"])
        self.assertGreater(single, multi)
        self.assertEqual(multi, unknown)
        res_metrics = claude_result({"total_cost_usd": 0, "modelUsage": {"claude-opus-4-6": {"inputTokens": 1000, "outputTokens": 500, "costUSD": 0.12}}})
        self.assertTrue(any("USD" in m["label"] and abs(float(m["value"]) - 0.12) < 1e-6 for m in res_metrics))

        agy = AntigravityAgyAcpSession({"cli": "Antigravity", "cwd": "/tmp", "nativeId": "ag-1", "receipts": {}, "deliveries": {}}, lambda: None)
        agy.update(connected=True, nativeId="ag-1")
        agy.call = Mock(side_effect=ConnectionError("transport broken"))
        agy.prompt({"submissionId": "sub-err", "text": "hello"})
        wait_for(lambda: not agy.data["running"])
        self.assertEqual(agy.active_prompts, [])
        self.assertIsNone(agy.current_submission)

        self.assertTrue(DshSession.defer_connected)
        dsh = DshSession({"cli": "DeepSeek Harness", "cwd": "/tmp", "nativeId": "d1"}, lambda: None)
        dsh._handle_question_request({"requestId": "q1", "questions": [{"question": "Continue?", "options": [{"label": "Yes"}]}]})
        self.assertEqual(dsh.data["requests"][0]["title"], "Answer")
        self.assertEqual(dsh.pending_requests["q1"]["_cancelChoice"], "deny")

    def test_peer_and_agy_close_never_block_on_stalled_writer_or_dead_standby(self):
        from luma_cli.agy_stream import AgyPeer

        writing = threading.Event()
        unblock = threading.Event()
        terminated = []

        class BlockingStdin:
            def __init__(self, release_on_terminate=True):
                self.closed = False
                self.release_on_terminate = release_on_terminate

            def write(self, _data):
                writing.set()
                unblock.wait(5.0)
                raise BrokenPipeError("broken pipe")

            def flush(self):
                pass

            def close(self):
                self.closed = True

        peer = Peer.__new__(Peer)
        peer.lock = threading.RLock()
        peer.write_lock = threading.Lock()
        peer.closed = False
        peer.reader_thread = None
        peer.stderr_thread = None
        state = {"rc": None}
        stdin = BlockingStdin()

        def fake_terminate():
            terminated.append(1)
            state["rc"] = -15
            unblock.set()

        peer.proc = Mock(
            poll=lambda: state["rc"],
            terminate=fake_terminate,
            kill=Mock(),
            wait=Mock(return_value=-15),
            stdin=stdin,
            stdout=None,
            stderr=None,
        )
        writer = threading.Thread(target=lambda: self.assertRaises(BrokenPipeError, peer.send, {"x": 1}), daemon=True)
        writer.start()
        self.assertTrue(writing.wait(2.0))
        t0 = time.monotonic()
        peer.close()
        elapsed = time.monotonic() - t0
        writer.join(timeout=2.0)
        self.assertEqual(len(terminated), 1)
        self.assertLess(elapsed, 1.5)
        self.assertTrue(stdin.closed)

        stuck_writing = threading.Event()
        stuck_release = threading.Event()
        stuck_stdin = Mock(closed=False)
        stuck_stdin.write = lambda _d: (stuck_writing.set(), stuck_release.wait(5.0))
        stuck_stdin.flush = lambda: None
        stuck_peer = Peer.__new__(Peer)
        stuck_peer.lock = threading.RLock()
        stuck_peer.write_lock = threading.Lock()
        stuck_peer.closed = False
        stuck_peer.reader_thread = None
        stuck_peer.stderr_thread = None
        stuck_term = []
        stuck_peer.proc = Mock(
            poll=lambda: None if not stuck_term else -15,
            terminate=lambda: stuck_term.append(1),
            kill=Mock(),
            wait=Mock(return_value=-15),
            stdin=stuck_stdin,
            stdout=None,
            stderr=None,
        )
        stuck_writer = threading.Thread(target=lambda: stuck_peer.send({"x": 2}), daemon=True)
        stuck_writer.start()
        self.assertTrue(stuck_writing.wait(2.0))
        try:
            t1 = time.monotonic()
            with self.assertRaises(OSError):
                stuck_peer.close()
            self.assertEqual(len(stuck_term), 1)
            self.assertLess(time.monotonic() - t1, 3.5)
            stuck_stdin.close.assert_not_called()
        finally:
            stuck_release.set()
            stuck_writer.join(timeout=2.0)

        agy_writing = threading.Event()
        agy_unblock = threading.Event()
        agy_signals = []
        agy_state = {"rc": None}

        class AgyBlockingStdin:
            def __init__(self):
                self.closed = False

            def write(self, _data):
                agy_writing.set()
                agy_unblock.wait(5.0)
                raise BrokenPipeError("broken pipe")

            def flush(self):
                pass

            def close(self):
                self.closed = True

        agy_stdin = AgyBlockingStdin()
        agy_peer = AgyPeer.__new__(AgyPeer)
        agy_peer.closed = False
        agy_peer.expected_close = False
        agy_peer.write_lock = threading.Lock()
        agy_peer.close_lock = threading.Lock()
        agy_peer.reader_thread = None
        agy_peer.stderr_thread = None

        def fake_agy_signal(sig):
            agy_signals.append(sig)
            agy_state["rc"] = -15
            agy_unblock.set()

        agy_peer._signal = fake_agy_signal
        agy_peer.proc = Mock(
            pid=99999,
            poll=lambda: agy_state["rc"],
            wait=Mock(return_value=-15),
            stdin=agy_stdin,
            stdout=None,
            stderr=None,
        )
        agy_writer = threading.Thread(target=lambda: self.assertRaises(BrokenPipeError, agy_peer.send, {"m": 1}), daemon=True)
        agy_writer.start()
        self.assertTrue(agy_writing.wait(2.0))
        t2 = time.monotonic()
        agy_peer.close(interrupt=False)
        agy_writer.join(timeout=2.0)
        self.assertTrue(agy_signals)
        self.assertLess(time.monotonic() - t2, 1.5)
        self.assertTrue(agy_stdin.closed)

        with tempfile.TemporaryDirectory() as tmp:
            sess = AntigravityAgyAcpSession(
                {"cli": "Antigravity", "cwd": tmp, "ownerDirectory": tmp + "/own"},
                lambda: None,
            )
            dead_peer = Peer.__new__(Peer)
            dead_peer.lock = threading.RLock()
            dead_peer.write_lock = threading.Lock()
            dead_peer.closed = True
            dead_peer.reader_thread = None
            dead_peer.stderr_thread = None
            dead_peer.proc = Mock(poll=Mock(return_value=1), stdin=io.BytesIO(), stdout=None, stderr=None)
            bf = str(pathlib.Path(tmp) / "b.json")
            pathlib.Path(bf).write_text("{}", encoding="utf-8")
            with patch("luma_cli.antigravity_agy_acp.claim_agy_standby", return_value=(dead_peer, {"protocolVersion": 1}, bf, [])):
                result = []
                th = threading.Thread(target=lambda: result.append(sess._take_preauthenticated_acp()), daemon=True)
                th.start()
                th.join(timeout=2.0)
                self.assertFalse(th.is_alive())
                self.assertEqual(result, [None])
                self.assertTrue(dead_peer.proc.stdin.closed)

            held_peer = Peer.__new__(Peer)
            held_peer.lock = threading.RLock()
            held_peer.write_lock = threading.Lock()
            held_peer.closed = False
            held_peer.reader_thread = None
            held_peer.stderr_thread = None
            held_stdin = io.BytesIO()
            close_called = []

            def fake_close():
                close_called.append(1)

            held_peer.close = fake_close
            held_peer.proc = Mock(poll=Mock(return_value=None), stdin=held_stdin, stdout=None, stderr=None)
            sess.peer = held_peer
            with held_peer.write_lock:
                th2 = threading.Thread(target=sess._close_current_peer, daemon=True)
                th2.start()
                th2.join(timeout=2.0)
                self.assertFalse(th2.is_alive())
            self.assertEqual(len(close_called), 1)
            self.assertFalse(held_stdin.closed)


if __name__ == "__main__":
    unittest.main(verbosity=2)
