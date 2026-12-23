#!/usr/bin/env python3
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import Mock, patch

sys.dont_write_bytecode = True
ROOT = pathlib.Path(__file__).resolve().parents[3]
BRIDGE = ROOT / "apps/gui/app/src/main/assets/cli_bridge"
sys.path.insert(0, str(BRIDGE))

from luma_cli.acp import AcpSession
from luma_cli.base import Session
from luma_cli.claude import ClaudeSession, claude_help_output
from luma_cli.claude_pty import ClaudePtySession, probe_claude_pty
from luma_cli.dsh import DshSession
from luma_cli.native_owner import NativeOwner, stop_recorded_owner
from luma_cli.pi import PiSession
from luma_cli.pi_native import PiNativeSession, REQUIRED_SDK_EXPORTS, probe_pi_native
from luma_cli.transport import Peer

FULL_CLAUDE_HELP = """Options:
  --settings <file>
  --session-id <uuid>
  --resume [value]
  --allow-dangerously-skip-permissions
  --permission-mode <mode> (choices: "default", "acceptEdits", "auto", "plan", "dontAsk", "bypassPermissions")
"""

LEGACY_CLAUDE_HELP = """Options:
  --permission-mode <mode> (choices: "default", "acceptEdits", "plan")
"""


class CliBridgePerfTests(unittest.TestCase):
    def test_server_lazy_adapters_and_zero_adapter_import_on_health(self):
        script = (
            "import json, sys, tempfile\n"
            "from unittest.mock import patch\n"
            f"sys.path.insert(0, {str(BRIDGE)!r})\n"
            "import luma_cli.server as srv\n"
            "clis = list(srv.ADAPTERS)\n"
            "has_pi = 'pi' in srv.ADAPTERS\n"
            "protos = dict(srv.NATIVE_PROTOCOLS)\n"
            "with tempfile.TemporaryDirectory() as d, patch('os.geteuid', return_value=1000):\n"
            "    with srv.Manager(d) as m:\n"
            "        m.reap_detached_owners(300)\n"
            "        live = m.has_live_detached_owners()\n"
            "before_lookup = sorted(k for k in sys.modules if k.startswith('luma_cli'))\n"
            "pi_cls = srv.ADAPTERS['pi']\n"
            "dsh_cls = srv.ADAPTERS.get('DeepSeek Harness')\n"
            "miss = srv.ADAPTERS.get('unknown-cli', 'fallback')\n"
            "print(json.dumps({'clis': clis, 'has_pi': has_pi, 'protos': protos, 'live': live,\n"
            "                  'before': before_lookup, 'pi': pi_cls.__name__, 'dsh': dsh_cls.__name__, 'miss': miss}))\n"
        )
        out = subprocess.check_output([sys.executable, "-I", "-B", "-c", script], text=True)
        data = json.loads(out)
        self.assertTrue(data["has_pi"])
        self.assertFalse(data["live"])
        self.assertEqual(data["pi"], "PiSession")
        self.assertEqual(data["dsh"], "DshSession")
        self.assertEqual(data["miss"], "fallback")
        self.assertEqual(
            set(data["clis"]),
            {"pi", "DeepSeek Harness", "Kimi Code", "Claude Code", "Antigravity", "Qoder CLI", "Grok Build", "CodeBuddy Code"},
        )
        for forbidden in (
            "luma_cli.pi",
            "luma_cli.pi_native",
            "luma_cli.dsh",
            "luma_cli.kimi",
            "luma_cli.kimi_web",
            "luma_cli.kimi_web_transport",
            "luma_cli.claude",
            "luma_cli.claude_pty",
            "luma_cli.antigravity",
            "luma_cli.antigravity_native",
            "luma_cli.antigravity_native_transport",
            "luma_cli.antigravity_agy_acp",
            "luma_cli.antigravity_cli",
            "luma_cli.qoder",
            "luma_cli.codebuddy",
            "luma_cli.grok",
            "luma_cli.metrics",
            "luma_cli.global_usage",
            "luma_cli.usage",
            "luma_cli.usage.pricing",
            "luma_cli.usage.summary",
            "luma_cli.usage.limits",
            "luma_cli.native_owner",
            "luma_cli.base",
        ):
            self.assertNotIn(forbidden, data["before"])

    def test_claude_help_dedup_cache_and_mock_bypass(self):
        with tempfile.TemporaryDirectory(prefix="luma-claude-help-cache-") as tmp:
            base = pathlib.Path(tmp)
            counter = base / "count.log"
            good = base / "claude-good"
            good.write_text(
                "#!" + sys.executable + "\n"
                + f"open({str(counter)!r}, 'a').write('x\\n')\n"
                + f"print({FULL_CLAUDE_HELP!r})\n",
                encoding="utf-8",
            )
            good.chmod(0o700)
            bad = base / "claude-bad"
            bad.write_text(
                "#!" + sys.executable + "\n"
                + f"print({LEGACY_CLAUDE_HELP!r})\n",
                encoding="utf-8",
            )
            bad.chmod(0o700)

            self.assertEqual(probe_claude_pty(str(good))[:2], (True, True))
            s = ClaudePtySession({"id": "c1", "cli": "Claude Code", "cwd": tmp}, lambda: None)
            s._binary = str(good)
            with patch("luma_cli.claude.os.geteuid", return_value=1000):
                s.detect_permissions()
            self.assertIn("auto", [m["id"] for m in s.permission_modes])
            self.assertEqual(len(counter.read_text(encoding="utf-8").splitlines()), 1)

            self.assertIn("--settings", claude_help_output(str(good)))
            self.assertEqual(len(counter.read_text(encoding="utf-8").splitlines()), 1)

            self.assertEqual(probe_claude_pty(str(bad))[:2], (True, False))

            mocked = subprocess.CompletedProcess([str(good), "--help"], 0, LEGACY_CLAUDE_HELP, "")
            with patch("luma_cli.claude.subprocess.run", return_value=mocked) as mock_run:
                self.assertEqual(claude_help_output(str(good)), LEGACY_CLAUDE_HELP)
                mock_run.assert_called_once()
            self.assertIn("--settings", claude_help_output(str(good)))
            self.assertEqual(len(counter.read_text(encoding="utf-8").splitlines()), 1)

    def test_dsh_connect_refreshes_balances_async_and_skips_when_closed(self):
        gate = threading.Event()
        called = threading.Event()

        s = DshSession({"cli": "DeepSeek Harness", "cwd": "/tmp"}, lambda: None)
        s.permission_unavailable = "absent"

        def fake_acp_connect(sess):
            sess.initialize_info = {}
            sess.update(nativeId="dsh-async-1")

        def fake_call(method, params=None, **kwargs):
            if method == "luma/balance/read":
                called.set()
                gate.wait(3.0)
                return {"status": "ready", "wallets": [{"currency": "CNY", "total": "12.5"}]}
            return {}

        s.call = fake_call
        t0 = time.monotonic()
        with patch.object(AcpSession, "connect", fake_acp_connect):
            s.connect()
        elapsed = time.monotonic() - t0
        self.assertTrue(s.data["connected"])
        self.assertLess(elapsed, 0.5)
        self.assertTrue(called.wait(2.0))
        gate.set()
        deadline = time.monotonic() + 2.0
        while time.monotonic() < deadline and not s.balance_rows:
            time.sleep(0.01)
        self.assertTrue(any("12.50" in r["value"] for r in s.snapshot()["metrics"]))

        gate2 = threading.Event()
        called2 = threading.Event()
        s2 = DshSession({"cli": "DeepSeek Harness", "cwd": "/tmp"}, lambda: None)
        s2.permission_unavailable = "absent"

        def fake_call2(method, params=None, **kwargs):
            if method == "luma/balance/read":
                called2.set()
                gate2.wait(3.0)
                return {"status": "ready", "wallets": [{"currency": "CNY", "total": "99.0"}]}
            return {}

        s2.call = fake_call2
        with patch.object(AcpSession, "connect", fake_acp_connect):
            s2.connect()
        self.assertTrue(called2.wait(2.0))
        s2.close_pending = True
        gate2.set()
        time.sleep(0.08)
        self.assertEqual(list(s2.balance_rows), [])

    def test_pi_native_refresh_single_get_state_and_parallel_rpc_handshake(self):
        native_calls = []
        pn = PiNativeSession({"cli": "pi", "cwd": "/tmp", "nativeId": "pi-1", "receipts": {"r1": "unknown"}}, lambda: None)

        def stub_call(method, params=None, **kwargs):
            native_calls.append(method)
            if method == "get_state":
                return {
                    "sessionId": "pi-1",
                    "isSettled": True,
                    "model": {"provider": "p", "id": "m", "input": ["text"]},
                    "receipts": {"r1": {"sessionId": "pi-1", "state": "accepted", "consumed": True}},
                    "requests": [{"id": "req-1", "method": "confirm", "title": "Proceed", "message": "ok"}],
                }
            if method == "get_available_thinking_levels":
                return {"levels": ["low", "high"]}
            if method == "get_available_models":
                return {"models": [{"provider": "p", "id": "m", "name": "M", "input": ["text"]}]}
            if method == "get_messages":
                return {"messages": []}
            if method == "get_session_stats":
                return {}
            return {}

        pn.call = stub_call
        pn.refresh()
        self.assertEqual(native_calls.count("get_state"), 1)
        self.assertEqual(pn.config["receipts"]["r1"], "accepted")
        self.assertTrue(pn.config["consumedSubmissions"]["r1"])
        self.assertEqual(len(pn.data["requests"]), 1)

        barrier_script = """import json, sys
first = json.loads(sys.stdin.readline())
assert first["type"] == "get_state"
print(json.dumps({"id": first["id"], "type": "response", "success": True, "data": {
    "sessionId": "pi-par",
    "sessionName": "Parallel",
    "isSettled": True,
    "thinkingLevel": "high",
    "model": {"provider": "acme", "id": "fast", "input": ["text", "image"]},
    "queuedMessages": {"steering": [], "followUp": []},
}}), flush=True)
batch = [json.loads(sys.stdin.readline()) for _ in range(5)]
types = {f["type"] for f in batch}
assert types == {"get_available_thinking_levels", "get_available_models", "get_messages", "get_session_stats", "get_commands"}, types
replies = {
    "get_available_thinking_levels": {"levels": ["low", "high"]},
    "get_available_models": {"models": [{"provider": "acme", "id": "fast", "name": "Fast", "input": ["text", "image"]}]},
    "get_messages": {"messages": [{"id": "m1", "role": "user", "content": "hi"}]},
    "get_session_stats": {"tokens": {"input": 10, "cacheRead": 0, "cacheWrite": 0, "output": 5}, "contextUsage": {"tokens": 10, "contextWindow": 1000, "percent": 1}},
    "get_commands": {"commands": [{"name": "skill:demo", "source": "skill", "sourceInfo": {"path": "/tmp/demo"}}]},
}
for f in reversed(batch):
    print(json.dumps({"id": f["id"], "type": "response", "success": True, "data": replies[f["type"]]}), flush=True)
sys.stdin.readline()
"""
        sess = PiSession({"cli": "pi", "cwd": "/tmp", "nativeId": "pi-par"}, lambda: None)

        def start_peer(argv):
            sess.peer = Peer([sys.executable, "-c", barrier_script], "/tmp", sess.event, sess.exited)
            sess.peer.start_read()

        sess.start = start_peer
        try:
            sess.connect()
            self.assertTrue(sess.data["connected"])
            self.assertEqual(sess.data["model"], "acme/fast")
            self.assertEqual(sess.data["effort"], "high")
            self.assertEqual(sess.data["skills"][0]["id"], "skill:demo")
            self.assertIn("m1", sess.rows)
        finally:
            if sess.peer:
                sess.peer.close()

    def test_probe_pi_native_cache_hits_aged_files_and_invalidates_on_change(self):
        with tempfile.TemporaryDirectory(prefix="luma-pi-probe-cache-") as tmp:
            pkg = pathlib.Path(tmp) / "pi-pkg"
            dist = pkg / "dist"
            (dist / "core").mkdir(parents=True)
            (dist / "cli").mkdir(parents=True)
            (dist / "bundle").mkdir(parents=True)
            cli_bin = dist / "bundle/cli.js"
            cli_bin.write_text("#!/usr/bin/env node\n", encoding="utf-8")
            cli_bin.chmod(0o755)
            files = [
                (pkg / "package.json", json.dumps({"version": "1.6.1"})),
                (dist / "index.js", "\n".join(f"export function {s}(){{}}" for s in REQUIRED_SDK_EXPORTS)),
                (dist / "core/project-trust.js", "export function resolveProjectTrusted(){}"),
                (dist / "cli/project-trust.js", "export function createProjectTrustContext(){}"),
                (dist / "core/http-dispatcher.js", "export function applyHttpProxySettings(){}\nexport function configureHttpDispatcher(){}"),
                (dist / "core/agent-session.js", "const preflightResult = options?.preflightResult;"),
            ]
            old_ts = time.time() - 10
            for path, content in files:
                path.write_text(content, encoding="utf-8")
                os.utime(path, (old_ts, old_ts))

            first = probe_pi_native(str(cli_bin))
            self.assertEqual(first[:2], (True, True))
            with patch.object(pathlib.Path, "read_text", side_effect=AssertionError("expected cache hit")):
                second = probe_pi_native(str(cli_bin))
            self.assertEqual(second, first)

            (dist / "core/http-dispatcher.js").write_text("export function applyHttpProxySettings(){}", encoding="utf-8")
            os.utime(dist / "core/http-dispatcher.js", (old_ts + 1, old_ts + 1))
            third = probe_pi_native(str(cli_bin))
            self.assertEqual(third[:2], (True, False))

    def test_native_owner_single_tmux_launch_and_ramped_connect_backoff(self):
        with tempfile.TemporaryDirectory(prefix="luma-tmux-single-") as tmp:
            cfg = {"id": "t1", "cli": "Claude Code", "cwd": tmp, "ownerDirectory": tmp + "/owner"}
            s = Session(cfg, lambda: None)
            owner = NativeOwner(s)
            orig_tmux = owner.tmux
            tmux_calls = []

            def spy_tmux(*args, **kwargs):
                tmux_calls.append(args)
                return orig_tmux(*args, **kwargs)

            owner.tmux = spy_tmux
            try:
                with patch("luma_cli.native_owner._query_tmux_pane_pid", side_effect=AssertionError("must parse pane_pid from launch output")):
                    launched = owner.launch_tui(["/bin/sh", "-c", "sleep 15"], host_kind="pty-tui", binary_name="sh")
                self.assertTrue(launched)
                self.assertEqual(len(tmux_calls), 1)
                self.assertIn("display-message", tmux_calls[0])
                self.assertGreater(owner.handle.get("pid", 0), 0)
                self.assertTrue(owner.handle.get("processStart"))
                self.assertTrue(owner.alive())
            finally:
                stop_recorded_owner(cfg)

            cfg2 = {"id": "t2", "cli": "Claude Code", "cwd": tmp, "ownerDirectory": tmp + "/owner2"}
            s2 = Session(cfg2, lambda: None)
            owner2 = NativeOwner(s2)
            owner2.tmux = lambda *a, **kw: Mock(returncode=0, stdout=b"")
            owner2.tmux_command = lambda: ["/usr/bin/tmux"]
            with patch("luma_cli.native_owner._query_tmux_pane_pid", return_value=(4321, "st-4321")) as fb:
                owner2.launch_tui(["/bin/true"], host_kind="pty-tui", binary_name="true")
            fb.assert_called_once()
            self.assertEqual(owner2.handle["pid"], 4321)
            self.assertEqual(owner2.handle["processStart"], "st-4321")

            owner3 = NativeOwner(Session({"id": "t3", "cli": "pi", "cwd": tmp, "ownerDirectory": tmp + "/owner3"}, lambda: None))
            owner3.alive = lambda: True
            sleeps = []
            sentinel = object()
            attempts = {"n": 0}

            def fake_socket_peer(*args):
                attempts["n"] += 1
                if attempts["n"] <= 5:
                    raise FileNotFoundError("not ready")
                return sentinel

            with patch("luma_cli.native_owner.SocketPeer", side_effect=fake_socket_peer), \
                 patch("luma_cli.native_owner.time.sleep", side_effect=sleeps.append):
                peer = owner3.connect(lambda e: None, lambda e: None)
            self.assertIs(peer, sentinel)
            self.assertEqual(sleeps, [0.015, 0.03, 0.06, 0.1, 0.1])

    def test_agy_standby_prewarm_claim_refill_and_ttl_reap(self):
        from luma_cli.antigravity_agy_acp import close_agy_standby, has_live_agy_standby
        from luma_cli.server import Manager

        fixture_agy = """#!/usr/bin/env python3
import json, os, pathlib, subprocess, sys, time
args = sys.argv[1:]
if args == ["--version"]:
    print("1.5.20")
    sys.exit(0)
store = pathlib.Path(os.environ["LUMA_TEST_AGY_STORE"])
store.mkdir(parents=True, exist_ok=True)
pid_log = store / "spawns.jsonl"
with pid_log.open("a", encoding="utf-8") as f:
    f.write(json.dumps({
        "pid": os.getpid(),
        "args": args,
        "gogc": os.environ.get("GOGC"),
        "browser": os.environ.get("LUMA_BROWSER_CONFIG", ""),
    }) + "\\n")
opts = [
    {"id": "model", "name": "Model", "category": "model", "type": "select", "currentValue": "gemini-4-carbon",
     "options": [{"value": "gemini-4-carbon", "name": "Gemini 4 Carbon"}]},
    {"id": "thought_level", "name": "Effort", "category": "thought_level", "type": "select", "currentValue": "high",
     "options": [{"value": "low", "name": "Low"}, {"value": "high", "name": "High"}]},
    {"id": "mode", "name": "Mode", "category": "mode", "type": "select", "currentValue": "default",
     "options": [{"value": "default", "name": "Default"}, {"value": "plan", "name": "Plan"}]},
]
seq = 0
for raw in sys.stdin:
    frame = json.loads(raw)
    m = frame.get("method")
    ident = frame.get("id")
    params = frame.get("params", {})
    if m == "initialize":
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": ident, "result": {
            "protocolVersion": 1,
            "agentCapabilities": {"loadSession": True, "sessionCapabilities": {"resume": {}}, "promptCapabilities": {"image": True}},
            "authMethods": [{"id": "oauth-personal", "name": "Google"}],
        }}) + "\\n")
        sys.stdout.flush()
    elif m == "authenticate":
        if os.environ.get("LUMA_TEST_AGY_NEED_LOGIN") == "1":
            subprocess.run(["xdg-open", "https://accounts.google.com/o/oauth2/v2/auth?redirect_uri=http%3A%2F%2F127.0.0.1%3A45678%2F&state=t"], check=False)
            time.sleep(2.0)
            continue
        time.sleep(float(os.environ.get("LUMA_TEST_AGY_AUTH_DELAY", "0.28")))
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": ident, "result": {}}) + "\\n")
        sys.stdout.flush()
    elif m in ("session/new", "session/resume", "session/load"):
        seq += 1
        sid = params.get("sessionId") or f"agy-warm-{os.getpid()}-{seq}"
        bcfg = os.environ.get("LUMA_BROWSER_CONFIG", "")
        redirect_target = ""
        if bcfg and os.path.isfile(bcfg):
            redirect_target = json.loads(pathlib.Path(bcfg).read_text()).get("redirect", "")
        with (store / "sessions.jsonl").open("a", encoding="utf-8") as sf:
            sf.write(json.dumps({"pid": os.getpid(), "sid": sid, "cwd": params.get("cwd"), "redirect": redirect_target}) + "\\n")
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": ident, "result": {"sessionId": sid, "configOptions": opts}}) + "\\n")
        sys.stdout.flush()
    elif m == "session/set_config_option":
        cid = params.get("configId")
        val = params.get("value")
        for o in opts:
            if o["id"] == cid:
                o["currentValue"] = val
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": ident, "result": {"configOptions": opts}}) + "\\n")
        sys.stdout.flush()
"""
        def add_dir_of(spawn):
            args = spawn["args"]
            return args[args.index("--add-dir") + 1]

        with tempfile.TemporaryDirectory(prefix="luma-agy-standby-") as tmp:
            root = pathlib.Path(tmp)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            agy_bin = bin_dir / "agy"
            agy_bin.write_text(fixture_agy, encoding="utf-8")
            agy_bin.chmod(0o755)
            ws = root / "workspace"
            sub_ws = ws / "luma"
            sub_ws.mkdir(parents=True)
            ws_space = root / "workspace "
            ws_space.mkdir(parents=True)
            ws_link = root / "workspace-link"
            ws_link.symlink_to(ws)
            store = root / "store"
            records = root / "records"
            records2 = root / "records-unauth"
            records3 = root / "records-existing-no-standby"
            records4 = root / "records-child-boundary"
            records5 = root / "records-symlink-same-cwd"
            records6 = root / "records-trailing-space-boundary"
            records7 = root / "records-trailing-space-prewarm"
            records8 = root / "records-trailing-space-same-cwd"

            env_patch = {
                "PATH": f"{bin_dir}:{os.environ.get('PATH', '')}",
                "HOME": str(root),
                "GEMINI_HOME": str(root / ".gemini"),
                "LUMA_TEST_AGY_STORE": str(store),
                "LUMA_TEST_AGY_AUTH_DELAY": "0.50",
                "LUMA_AGY_STANDBY_TTL_SEC": "60",
            }
            try:
                with patch.dict(os.environ, env_patch, clear=False):
                    with Manager(records) as manager:
                        res = manager.prewarm({"cli": "Antigravity", "cwd": f"{ws}/", "skipPermissions": False, "replace": True})
                        self.assertTrue(res["prewarmed"])
                        self.assertTrue(manager.has_live_detached_owners())

                        deadline = time.monotonic() + 5.0
                        while time.monotonic() < deadline:
                            pool_ready = False
                            from luma_cli.antigravity_agy_acp import _standby_pool_for
                            p = _standby_pool_for(records, create=False)
                            if p and p.entry and p.entry.ready:
                                pool_ready = True
                                break
                            time.sleep(0.01)
                        self.assertTrue(pool_ready)

                        t0 = time.monotonic()
                        sess = manager.connect({
                            "id": "s-warm-1",
                            "cli": "Antigravity",
                            "nativeProtocol": "antigravity-agy-acp",
                            "cwd": str(ws),
                            "browserConfig": str(root / "real-browser.json"),
                            "standby": True,
                        }, background=False)
                        connect_ms = (time.monotonic() - t0) * 1000.0
                        self.assertTrue(sess.data["connected"])
                        self.assertLess(connect_ms, 400.0)
                        self.assertFalse(has_live_agy_standby(records))

                        spawns = [json.loads(l) for l in (store / "spawns.jsonl").read_text().splitlines()]
                        self.assertEqual(len(spawns), 1)
                        self.assertEqual(spawns[0]["gogc"], "40")
                        self.assertEqual(add_dir_of(spawns[0]), os.path.realpath(str(ws)))
                        sess_logs = [json.loads(l) for l in (store / "sessions.jsonl").read_text().splitlines()]
                        self.assertEqual(sess_logs[0]["pid"], spawns[0]["pid"])
                        self.assertEqual(sess_logs[0]["cwd"], str(ws))
                        self.assertEqual(sess_logs[0]["redirect"], str(root / "real-browser.json"))
                        redirect_path = pathlib.Path(spawns[0]["browser"])
                        self.assertTrue(redirect_path.is_file())

                        sess.config["skipPermissions"] = True
                        sess.save()
                        used_proc = sess.peer.proc
                        rel = manager.release("s-warm-1", {"nativeId": sess.data["nativeId"], "nativeProtocol": "antigravity-agy-acp"})
                        self.assertTrue(rel["released"])
                        self.assertIsNotNone(used_proc.poll())
                        self.assertFalse(redirect_path.exists())

                        deadline = time.monotonic() + 5.0
                        while time.monotonic() < deadline:
                            p = _standby_pool_for(records, create=False)
                            if p and p.entry and p.entry.ready:
                                break
                            time.sleep(0.01)
                        self.assertTrue(has_live_agy_standby(records))
                        spawns2 = [json.loads(l) for l in (store / "spawns.jsonl").read_text().splitlines()]
                        self.assertEqual(len(spawns2), 2)
                        self.assertIn("--dangerously-skip-permissions", spawns2[1]["args"])
                        self.assertEqual(add_dir_of(spawns2[1]), os.path.realpath(str(ws)))

                        with patch.dict(os.environ, {"LUMA_AGY_STANDBY_TTL_SEC": "1"}, clear=False):
                            manager._agy_standby_last_client_ts = time.monotonic() - 5.0
                            p = _standby_pool_for(records, create=False)
                            p.last_client_ts = time.monotonic() - 5.0
                            manager.reap_detached_owners(1)
                            self.assertFalse(manager.has_live_detached_owners())
                            self.assertFalse(has_live_agy_standby(records))

                    store5 = root / "store-symlink-same-cwd"
                    with patch.dict(os.environ, {"LUMA_TEST_AGY_STORE": str(store5)}, clear=False):
                        with Manager(records5) as m5:
                            res5 = m5.prewarm({"cli": "Antigravity", "cwd": str(ws_link), "skipPermissions": False, "replace": True})
                            self.assertTrue(res5["prewarmed"])
                            deadline = time.monotonic() + 5.0
                            while time.monotonic() < deadline:
                                p5 = _standby_pool_for(records5, create=False)
                                if p5 and p5.entry and p5.entry.ready:
                                    break
                                time.sleep(0.01)
                            self.assertTrue(has_live_agy_standby(records5))

                            t_same = time.monotonic()
                            sess5 = m5.connect({
                                "id": "s-warm-symlink",
                                "cli": "Antigravity",
                                "nativeProtocol": "antigravity-agy-acp",
                                "cwd": f"{ws}/.",
                                "standby": True,
                            }, background=False)
                            same_ms = (time.monotonic() - t_same) * 1000.0
                            self.assertTrue(sess5.data["connected"])
                            self.assertLess(same_ms, 400.0)
                            self.assertFalse(has_live_agy_standby(records5))
                            spawns5 = [json.loads(l) for l in (store5 / "spawns.jsonl").read_text().splitlines()]
                            self.assertEqual(len(spawns5), 1)
                            self.assertEqual(add_dir_of(spawns5[0]), os.path.realpath(str(ws)))
                            sess_logs5 = [json.loads(l) for l in (store5 / "sessions.jsonl").read_text().splitlines()]
                            self.assertEqual(sess_logs5[0]["pid"], spawns5[0]["pid"])
                            self.assertEqual(os.path.realpath(sess_logs5[0]["cwd"]), os.path.realpath(str(ws)))

                    store4 = root / "store-child-boundary"
                    with patch.dict(os.environ, {"LUMA_TEST_AGY_STORE": str(store4), "LUMA_TEST_AGY_AUTH_DELAY": "0.05"}, clear=False):
                        with Manager(records4) as m4:
                            res4 = m4.prewarm({"cli": "Antigravity", "cwd": str(ws), "skipPermissions": False, "replace": True})
                            self.assertTrue(res4["prewarmed"])
                            standby_proc = None
                            deadline = time.monotonic() + 5.0
                            while time.monotonic() < deadline:
                                p4 = _standby_pool_for(records4, create=False)
                                if p4 and p4.entry and p4.entry.ready and p4.entry.peer is not None:
                                    standby_proc = p4.entry.peer.proc
                                    break
                                time.sleep(0.01)
                            self.assertIsNotNone(standby_proc)

                            child_sess = m4.connect({
                                "id": "s-child-cold",
                                "cli": "Antigravity",
                                "nativeProtocol": "antigravity-agy-acp",
                                "cwd": str(sub_ws),
                                "browserConfig": str(root / "child-browser.json"),
                                "standby": True,
                            }, background=False)
                            self.assertTrue(child_sess.data["connected"])
                            self.assertFalse(has_live_agy_standby(records4))

                            deadline = time.monotonic() + 3.0
                            while time.monotonic() < deadline and standby_proc.poll() is None:
                                time.sleep(0.01)
                            self.assertIsNotNone(standby_proc.poll())

                            spawns4 = [json.loads(l) for l in (store4 / "spawns.jsonl").read_text().splitlines()]
                            self.assertEqual(len(spawns4), 2)
                            self.assertNotEqual(spawns4[1]["pid"], spawns4[0]["pid"])
                            self.assertEqual(add_dir_of(spawns4[0]), os.path.realpath(str(ws)))
                            self.assertEqual(add_dir_of(spawns4[1]), str(sub_ws))
                            self.assertEqual(os.path.realpath(add_dir_of(spawns4[1])), os.path.realpath(str(sub_ws)))
                            sess_logs4 = [json.loads(l) for l in (store4 / "sessions.jsonl").read_text().splitlines()]
                            self.assertEqual(len(sess_logs4), 1)
                            self.assertEqual(sess_logs4[0]["pid"], spawns4[1]["pid"])
                            self.assertEqual(sess_logs4[0]["cwd"], str(sub_ws))

                    store6 = root / "store-trailing-space-boundary"
                    with patch.dict(os.environ, {"LUMA_TEST_AGY_STORE": str(store6), "LUMA_TEST_AGY_AUTH_DELAY": "0.05"}, clear=False):
                        with Manager(records6) as m6:
                            res6 = m6.prewarm({"cli": "Antigravity", "cwd": str(ws), "skipPermissions": False, "replace": True})
                            self.assertTrue(res6["prewarmed"])
                            standby_proc6 = None
                            deadline = time.monotonic() + 5.0
                            while time.monotonic() < deadline:
                                p6 = _standby_pool_for(records6, create=False)
                                if p6 and p6.entry and p6.entry.ready and p6.entry.peer is not None:
                                    standby_proc6 = p6.entry.peer.proc
                                    break
                                time.sleep(0.01)
                            self.assertIsNotNone(standby_proc6)

                            space_sess = m6.connect({
                                "id": "s-space-cold",
                                "cli": "Antigravity",
                                "nativeProtocol": "antigravity-agy-acp",
                                "cwd": str(ws_space),
                                "browserConfig": str(root / "space-browser.json"),
                                "standby": True,
                            }, background=False)
                            self.assertTrue(space_sess.data["connected"])
                            self.assertFalse(has_live_agy_standby(records6))

                            deadline = time.monotonic() + 3.0
                            while time.monotonic() < deadline and standby_proc6.poll() is None:
                                time.sleep(0.01)
                            self.assertIsNotNone(standby_proc6.poll())

                            spawns6 = [json.loads(l) for l in (store6 / "spawns.jsonl").read_text().splitlines()]
                            self.assertEqual(len(spawns6), 2)
                            self.assertNotEqual(spawns6[1]["pid"], spawns6[0]["pid"])
                            self.assertEqual(add_dir_of(spawns6[0]), os.path.realpath(str(ws)))
                            self.assertEqual(add_dir_of(spawns6[1]), str(ws_space))
                            self.assertEqual(os.path.realpath(add_dir_of(spawns6[1])), os.path.realpath(str(ws_space)))
                            sess_logs6 = [json.loads(l) for l in (store6 / "sessions.jsonl").read_text().splitlines()]
                            self.assertEqual(len(sess_logs6), 1)
                            self.assertEqual(sess_logs6[0]["pid"], spawns6[1]["pid"])
                            self.assertEqual(sess_logs6[0]["cwd"], str(ws_space))

                    store7 = root / "store-trailing-space-prewarm"
                    with patch.dict(os.environ, {"LUMA_TEST_AGY_STORE": str(store7), "LUMA_TEST_AGY_AUTH_DELAY": "0.05"}, clear=False):
                        with Manager(records7) as m7:
                            res7 = m7.prewarm({"cli": "Antigravity", "cwd": str(ws_space), "skipPermissions": False, "replace": True})
                            self.assertTrue(res7["prewarmed"])
                            self.assertEqual(res7["cwd"], str(ws_space))
                            standby_proc7 = None
                            deadline = time.monotonic() + 5.0
                            while time.monotonic() < deadline:
                                p7 = _standby_pool_for(records7, create=False)
                                if p7 and p7.entry and p7.entry.ready and p7.entry.peer is not None:
                                    standby_proc7 = p7.entry.peer.proc
                                    break
                                time.sleep(0.01)
                            self.assertIsNotNone(standby_proc7)

                            plain_sess = m7.connect({
                                "id": "s-plain-cold",
                                "cli": "Antigravity",
                                "nativeProtocol": "antigravity-agy-acp",
                                "cwd": str(ws),
                                "standby": True,
                            }, background=False)
                            self.assertTrue(plain_sess.data["connected"])
                            self.assertFalse(has_live_agy_standby(records7))

                            deadline = time.monotonic() + 3.0
                            while time.monotonic() < deadline and standby_proc7.poll() is None:
                                time.sleep(0.01)
                            self.assertIsNotNone(standby_proc7.poll())

                            spawns7 = [json.loads(l) for l in (store7 / "spawns.jsonl").read_text().splitlines()]
                            self.assertEqual(len(spawns7), 2)
                            self.assertNotEqual(spawns7[1]["pid"], spawns7[0]["pid"])
                            self.assertEqual(add_dir_of(spawns7[0]), os.path.realpath(str(ws_space)))
                            self.assertEqual(add_dir_of(spawns7[1]), str(ws))
                            sess_logs7 = [json.loads(l) for l in (store7 / "sessions.jsonl").read_text().splitlines()]
                            self.assertEqual(len(sess_logs7), 1)
                            self.assertEqual(sess_logs7[0]["pid"], spawns7[1]["pid"])
                            self.assertEqual(sess_logs7[0]["cwd"], str(ws))

                    store8 = root / "store-trailing-space-same-cwd"
                    with patch.dict(os.environ, {"LUMA_TEST_AGY_STORE": str(store8), "LUMA_TEST_AGY_AUTH_DELAY": "0.50"}, clear=False):
                        with Manager(records8) as m8:
                            res8 = m8.prewarm({"cli": "Antigravity", "cwd": str(ws_space), "skipPermissions": False, "replace": True})
                            self.assertTrue(res8["prewarmed"])
                            deadline = time.monotonic() + 5.0
                            while time.monotonic() < deadline:
                                p8 = _standby_pool_for(records8, create=False)
                                if p8 and p8.entry and p8.entry.ready:
                                    break
                                time.sleep(0.01)
                            self.assertTrue(has_live_agy_standby(records8))

                            t_space = time.monotonic()
                            sess8 = m8.connect({
                                "id": "s-warm-space",
                                "cli": "Antigravity",
                                "nativeProtocol": "antigravity-agy-acp",
                                "cwd": str(ws_space),
                                "standby": True,
                            }, background=False)
                            space_ms = (time.monotonic() - t_space) * 1000.0
                            self.assertTrue(sess8.data["connected"])
                            self.assertLess(space_ms, 400.0)
                            self.assertFalse(has_live_agy_standby(records8))
                            spawns8 = [json.loads(l) for l in (store8 / "spawns.jsonl").read_text().splitlines()]
                            self.assertEqual(len(spawns8), 1)
                            self.assertEqual(add_dir_of(spawns8[0]), os.path.realpath(str(ws_space)))
                            sess_logs8 = [json.loads(l) for l in (store8 / "sessions.jsonl").read_text().splitlines()]
                            self.assertEqual(sess_logs8[0]["pid"], spawns8[0]["pid"])
                            self.assertEqual(sess_logs8[0]["cwd"], str(ws_space))

                    with patch.dict(os.environ, {"LUMA_TEST_AGY_NEED_LOGIN": "1"}, clear=False):
                        with Manager(records2) as m2:
                            t_unauth = time.monotonic()
                            m2.prewarm({"cli": "Antigravity", "cwd": str(ws), "skipPermissions": False, "replace": True})
                            deadline = time.monotonic() + 2.0
                            while time.monotonic() < deadline and has_live_agy_standby(records2):
                                time.sleep(0.01)
                            self.assertFalse(has_live_agy_standby(records2))
                            self.assertLess(time.monotonic() - t_unauth, 1.5)

                    store3 = root / "store-existing"
                    with patch.dict(os.environ, {"LUMA_TEST_AGY_STORE": str(store3), "LUMA_TEST_AGY_AUTH_DELAY": "0.02"}, clear=False):
                        with Manager(records3) as m3:
                            existing_sess = m3.connect({
                                "id": "s-existing-1",
                                "cli": "Antigravity",
                                "nativeProtocol": "antigravity-agy-acp",
                                "nativeId": "agy-existing-native-1",
                                "cwd": str(ws),
                            }, background=False)
                            self.assertTrue(existing_sess.data["connected"])
                            self.assertFalse(m3._agy_standby_enabled)
                            m3.release("s-existing-1", {"nativeId": "agy-existing-native-1", "nativeProtocol": "antigravity-agy-acp"})
                            time.sleep(0.05)
                            self.assertFalse(has_live_agy_standby(records3))
                            spawns3 = [json.loads(l) for l in (store3 / "spawns.jsonl").read_text().splitlines()]
                            self.assertEqual(len(spawns3), 1)
            finally:
                close_agy_standby(records)
                close_agy_standby(records2)
                close_agy_standby(records3)
                close_agy_standby(records4)
                close_agy_standby(records5)
                close_agy_standby(records6)
                close_agy_standby(records7)
                close_agy_standby(records8)

    def test_agy_standby_cancel_between_spawn_and_handoff_closes_peer(self):
        from luma_cli.antigravity_agy_acp import _AgyStandbyPool

        with tempfile.TemporaryDirectory(prefix="luma-agy-cancel-race-") as tmp:
            root = pathlib.Path(tmp)
            ws = root / "ws"
            ws.mkdir()
            pool = _AgyStandbyPool(root / "records")
            spawned = threading.Event()
            release = threading.Event()
            created = []

            def fake_peer_ctor(*_args, **_kwargs):
                fp = Mock()
                fp.closed = False
                fp.proc = Mock(poll=Mock(return_value=None))
                created.append(fp)
                spawned.set()
                release.wait(timeout=3.0)
                return fp

            with patch("luma_cli.antigravity_agy_acp._probe_agy_binary", return_value=None), \
                 patch("luma_cli.antigravity_agy_acp.Peer", side_effect=fake_peer_ctor), \
                 patch.dict(os.environ, {"LUMA_AGY_STANDBY_TTL_SEC": "60"}, clear=False):
                self.assertTrue(pool.prewarm(cwd=str(ws), skip_permissions=False, replace=True))
                entry = pool.entry
                self.assertTrue(spawned.wait(timeout=3.0))
                entry.close()
                release.set()
                entry.worker_thread.join(timeout=3.0)
                self.assertFalse(entry.worker_thread.is_alive())
                self.assertEqual(len(created), 1)
                self.assertEqual(created[0].close.call_count, 1)
                self.assertFalse(pathlib.Path(entry.browser_file).exists())
                self.assertIsNone(pool.entry)

                spawned.clear()
                release.clear()
                self.assertTrue(pool.prewarm(cwd=str(ws), skip_permissions=False, replace=True))
                entry2 = pool.entry
                self.assertTrue(spawned.wait(timeout=3.0))

                def release_soon():
                    time.sleep(0.05)
                    release.set()

                threading.Thread(target=release_soon, daemon=True).start()
                pool.close_all()
                self.assertEqual(len(created), 2)
                self.assertEqual(created[1].close.call_count, 1)
                self.assertFalse(pathlib.Path(entry2.browser_file).exists())
                self.assertIsNone(pool.entry)

    def test_receipt_idempotent_skips_fsync_and_seq_bump_while_durable_persists(self):
        saves = []
        cfg = {
            "id": "r1",
            "cli": "Kimi Code",
            "cwd": "/tmp",
            "receipts": {"m1": "unknown"},
            "settledUnknown": {"m1": True},
            "deliveries": {"m1": {"state": "unknown", "settled": True, "payload": {"submissionId": "m1", "text": "hi"}}},
        }
        s = Session(cfg, lambda: saves.append(1))
        seq0 = s.seq
        s.receipt("m1", "accepted")
        self.assertEqual(len(saves), 1)
        self.assertEqual(s.seq, seq0 + 1)
        self.assertNotIn("m1", cfg["settledUnknown"])
        self.assertEqual(cfg["deliveries"]["m1"]["state"], "accepted")
        self.assertNotIn("settled", cfg["deliveries"]["m1"])

        seq1 = s.seq
        for _ in range(50):
            s.receipt("m1", "accepted")
        self.assertEqual(len(saves), 1)
        self.assertEqual(s.seq, seq1)

        s.receipt("m1", "accepted", require_durable=True)
        self.assertEqual(len(saves), 2)
        self.assertEqual(s.seq, seq1 + 1)

    def test_update_native_id_noop_skips_redundant_save_and_rolls_back_on_error(self):
        saves = []
        cfg = {"id": "u1", "cli": "pi", "cwd": "/tmp", "nativeId": "nat-1"}
        s = Session(cfg, lambda: saves.append(cfg.get("nativeId")))
        seq0 = s.seq
        for _ in range(25):
            s.update(nativeId="nat-1")
        self.assertEqual(saves, [])
        self.assertEqual(s.seq, seq0)

        s.update(nativeId="nat-2")
        self.assertEqual(saves, ["nat-2"])
        self.assertEqual(cfg["nativeId"], "nat-2")
        self.assertEqual(s.seq, seq0 + 1)

        def fail_save():
            raise OSError("disk full")

        s2 = Session({"id": "u2", "cli": "pi", "cwd": "/tmp"}, fail_save)
        with self.assertRaises(OSError):
            s2.update(nativeId="nat-fail")
        self.assertNotIn("nativeId", s2.config)

    def test_pty_snapshot_caches_tmux_release_blocker_and_release_stays_sync(self):
        from luma_cli.pty_tui import PtyOwnerPeer, PtyTuiSession

        class CountingOwner:
            def __init__(self):
                self.attached = False
                self.attach_calls = 0
                self.pane_calls = 0

            def alive(self):
                return True

            def has_attached_client(self):
                self.attach_calls += 1
                return self.attached

            def pane_pid(self):
                self.pane_calls += 1
                return None

            def terminal(self):
                return {"argv": ["tmux"]}

            def write_runtime_state(self, **state):
                pass

        owner = CountingOwner()
        s = PtyTuiSession({"id": "p1", "cli": "Claude Code", "cwd": "/tmp", "nativeId": "n1"}, lambda: None)
        s.owner = owner
        s.peer = PtyOwnerPeer(owner, lambda: None)
        s.update(connected=True, historyReady=True)

        snap1 = s.snapshot()
        self.assertTrue(snap1["releasable"])
        self.assertEqual(owner.attach_calls, 1)
        for _ in range(10):
            snap_idle = s.snapshot(since=s.seq)
            self.assertTrue(snap_idle["unchanged"])
        self.assertEqual(owner.attach_calls, 1)

        owner.attached = True
        self.assertIsNotNone(s.release_blocker())
        self.assertEqual(owner.attach_calls, 2)

        s.terminal()
        snap2 = s.snapshot()
        self.assertFalse(snap2["releasable"])
        self.assertEqual(owner.attach_calls, 3)

    def test_claude_pty_unchanged_transcript_single_parse_and_zero_seq_bump(self):
        from luma_cli.pty_tui import PtyOwnerPeer

        with tempfile.TemporaryDirectory(prefix="luma-claude-sync-perf-") as tmp:
            transcript = pathlib.Path(tmp) / "t.jsonl"
            nid = "11111111-2222-4333-8444-555555555555"
            lines = []
            prev_u = None
            for i in range(40):
                uid = f"u-{i}"
                aid = f"a-{i}"
                lines.append(json.dumps({
                    "type": "user", "uuid": uid, "parentUuid": prev_u, "sessionId": nid,
                    "message": {"role": "user", "content": f"q {i}"},
                }))
                lines.append(json.dumps({
                    "type": "assistant", "uuid": aid, "parentUuid": uid, "sessionId": nid,
                    "message": {"role": "assistant", "id": f"m-{i}", "model": "claude-sonnet-4-6",
                                "content": [{"type": "text", "text": f"ans {i}"}]},
                }))
                prev_u = aid
            transcript.write_text("\n".join(lines) + "\n", encoding="utf-8")

            owner = Mock(alive=Mock(return_value=True), has_attached_client=Mock(return_value=False),
                         pane_pid=Mock(return_value=None), capture_pane=Mock(return_value=""))
            s = ClaudePtySession({"id": "cp1", "cli": "Claude Code", "cwd": tmp, "nativeId": nid}, lambda: None)
            s.owner = owner
            s.peer = PtyOwnerPeer(owner, lambda: None)
            s._transcript_path = str(transcript)
            s.update(connected=True, historyReady=True)

            orig_loads = json.loads
            calls = {"n": 0}
            def spy_loads(*a, **kw):
                calls["n"] += 1
                return orig_loads(*a, **kw)

            with patch("luma_cli.claude.json.loads", side_effect=spy_loads):
                s.sync_transcript()
                first_loads = calls["n"]
                seq_after_first = s.seq
                for _ in range(10):
                    s.sync_transcript()
                self.assertEqual(calls["n"], first_loads)
                self.assertEqual(first_loads, len(lines))
                self.assertEqual(s.seq, seq_after_first)

                with transcript.open("a", encoding="utf-8") as fh:
                    fh.write(json.dumps({
                        "type": "user", "uuid": "u-new", "parentUuid": prev_u, "sessionId": nid,
                        "message": {"role": "user", "content": "follow up"},
                    }) + "\n")
                s.sync_transcript()
                self.assertGreater(s.seq, seq_after_first)
                self.assertIn("u-new:0", s.rows)

    def test_claude_transcript_preserves_unicode_line_separators_in_main_pty_and_subagent(self):
        from luma_cli.claude import _parse_claude_transcript_once
        from luma_cli.claude_history import _build_conversation_chain, _parse_transcript_entries
        from luma_cli.pty_tui import PtyOwnerPeer

        nid = "11111111-2222-4333-8444-555555555556"
        for sep_name, sep in (("ls", "\u2028"), ("ps", "\u2029"), ("nel", "\u0085")):
            with tempfile.TemporaryDirectory(prefix=f"luma-claude-sep-{sep_name}-") as tmp:
                mid_text = f"alpha{sep}beta"
                raw_lines = [
                    json.dumps({
                        "type": "user", "uuid": "u1", "parentUuid": None, "sessionId": nid,
                        "message": {"role": "user", "content": "first"},
                    }, ensure_ascii=False),
                    json.dumps({
                        "type": "assistant", "uuid": "a1", "parentUuid": "u1", "sessionId": nid,
                        "message": {"role": "assistant", "id": "m1", "model": "claude-sonnet-4-6",
                                    "content": [{"type": "text", "text": mid_text}]},
                    }, ensure_ascii=False),
                    json.dumps({
                        "type": "user", "uuid": "v1", "parentUuid": "a1", "sessionId": nid,
                        "message": {"role": "user", "content": "second"},
                    }, ensure_ascii=False),
                    json.dumps({
                        "type": "system", "subtype": "turn_duration", "sessionId": nid, "durationMs": 50,
                    }, ensure_ascii=False),
                ]
                content = "\n".join(raw_lines) + "\n"
                ref_chain = _build_conversation_chain(_parse_transcript_entries(content))
                entries, _, turn_ends, _ = _parse_claude_transcript_once(content)
                new_chain = _build_conversation_chain(entries)
                self.assertEqual([e["uuid"] for e in new_chain], [e["uuid"] for e in ref_chain])
                self.assertEqual([e["uuid"] for e in new_chain], ["u1", "a1", "v1"])
                self.assertEqual(len(turn_ends), 1)
                self.assertEqual(turn_ends[0][0], 3)

                transcript = pathlib.Path(tmp) / f"{nid}.jsonl"
                transcript.write_text(content, encoding="utf-8")

                s_main = ClaudeSession({"id": f"cm-{sep_name}", "cli": "Claude Code", "cwd": tmp, "nativeId": nid}, lambda: None)
                s_main.history_path = lambda p=transcript: p
                s_main.load_history()
                main_rows = [(k, r["text"]) for k, r in s_main.rows.items()]
                self.assertEqual(main_rows, [("u1:0", "first"), ("a1:0", mid_text), ("v1:0", "second")])

                owner = Mock(alive=Mock(return_value=True), has_attached_client=Mock(return_value=False),
                             pane_pid=Mock(return_value=None), capture_pane=Mock(return_value=""))
                s_pty = ClaudePtySession({"id": f"cp-{sep_name}", "cli": "Claude Code", "cwd": tmp, "nativeId": nid}, lambda: None)
                s_pty.owner = owner
                s_pty.peer = PtyOwnerPeer(owner, lambda: None)
                s_pty._transcript_path = str(transcript)
                s_pty.update(connected=True, historyReady=True)
                s_pty.sync_transcript()
                pty_rows = [(k, r["text"]) for k, r in s_pty.rows.items()]
                self.assertEqual(pty_rows, [("u1:0", "first"), ("a1:0", mid_text), ("v1:0", "second")])

                sub_path = pathlib.Path(tmp) / nid / "subagents" / "agent-child.jsonl"
                sub_path.parent.mkdir(parents=True)
                sub_path.write_text(
                    json.dumps({
                        "type": "assistant", "uuid": "sa1",
                        "message": {"role": "assistant", "model": "claude-sonnet-4-6",
                                    "content": [{"type": "text", "text": mid_text}]},
                    }, ensure_ascii=False) + "\n",
                    encoding="utf-8",
                )
                sub_msgs, _ = s_pty._project_subagent_jsonl(sub_path, "child")
                self.assertEqual([(m["id"], m["text"]) for m in sub_msgs], [("sa1:0", mid_text)])

    def test_claude_history_read_error_preserves_rows_reports_error_and_recovers(self):
        nid = "11111111-2222-4333-8444-555555555557"
        with tempfile.TemporaryDirectory(prefix="luma-claude-err-") as tmp:
            missing = pathlib.Path(tmp) / f"{nid}-fresh.jsonl"
            s_fresh = ClaudePtySession({"id": "cf1", "cli": "Claude Code", "cwd": tmp, "nativeId": nid}, lambda: None)
            s_fresh._transcript_path = str(missing)
            s_fresh.load_history()
            self.assertIsNone(s_fresh.data.get("error"))
            self.assertEqual(s_fresh.rows, {})

            transcript = pathlib.Path(tmp) / f"{nid}.jsonl"
            line1 = json.dumps({
                "type": "user", "uuid": "u1", "parentUuid": None, "sessionId": nid,
                "message": {"role": "user", "content": "initial"},
            })
            line2 = json.dumps({
                "type": "assistant", "uuid": "a1", "parentUuid": "u1", "sessionId": nid,
                "message": {"role": "assistant", "id": "m1", "model": "claude-sonnet-4-6",
                            "content": [{"type": "text", "text": "replied"}]},
            })
            transcript.write_text(line1 + "\n", encoding="utf-8")

            s_cold = ClaudePtySession(
                {"id": "cc1", "cli": "Claude Code", "cwd": tmp, "nativeId": nid, "hasNativeHistory": True},
                lambda: None,
            )
            s_cold._transcript_path = str(transcript)
            with patch.object(pathlib.Path, "read_text", side_effect=PermissionError("denied")):
                self.assertIsNone(s_cold._scan_transcript_turn_end())
                self.assertIsNone(s_cold.data.get("error"))
                with self.assertRaises(PermissionError):
                    s_cold.load_history()
            self.assertFalse(s_cold.data.get("historyReady"))
            self.assertIsNotNone(s_cold.data.get("error"))
            self.assertTrue(s_cold.should_poll_sync())
            s_cold.load_history()
            self.assertTrue(s_cold.data.get("historyReady"))
            self.assertIsNone(s_cold.data.get("error"))
            self.assertFalse(s_cold.should_poll_sync())
            self.assertIn("u1:0", s_cold.rows)

            transcript.write_text(line1 + "\n" + line2 + "\n", encoding="utf-8")
            with patch.object(pathlib.Path, "read_text", side_effect=PermissionError("denied-hot")):
                with self.assertRaises(PermissionError):
                    s_cold.load_history()
            self.assertIn("u1:0", s_cold.rows)
            self.assertFalse(s_cold.data.get("historyReady"))
            self.assertIsNotNone(s_cold.data.get("error"))

            s_cold.load_history()
            self.assertTrue(s_cold.data.get("historyReady"))
            self.assertIsNone(s_cold.data.get("error"))
            self.assertEqual(list(s_cold.rows.keys()), ["u1:0", "a1:0"])

    def test_claude_delayed_subagent_discovered_without_reparsing_main_transcript(self):
        from luma_cli import claude as claude_mod

        nid = "11111111-2222-4333-8444-555555555558"
        with tempfile.TemporaryDirectory(prefix="luma-claude-sub-") as tmp:
            transcript = pathlib.Path(tmp) / f"{nid}.jsonl"
            transcript.write_text("\n".join([
                json.dumps({
                    "type": "user", "uuid": "u1", "parentUuid": None, "sessionId": nid,
                    "message": {"role": "user", "content": "delegate"},
                }),
                json.dumps({
                    "type": "assistant", "uuid": "a1", "parentUuid": "u1", "sessionId": nid,
                    "message": {"role": "assistant", "id": "m1", "model": "claude-sonnet-4-6",
                                "content": [{"type": "tool_use", "id": "tu-1", "name": "Agent",
                                             "input": {"name": "worker", "description": "check"}}]},
                }),
                json.dumps({
                    "type": "user", "uuid": "u2", "parentUuid": "a1", "sessionId": nid,
                    "message": {"role": "user",
                                "content": [{"type": "tool_result", "tool_use_id": "tu-1", "content": "agentId: child"}]},
                }),
            ]) + "\n", encoding="utf-8")

            s = ClaudePtySession({"id": "cs1", "cli": "Claude Code", "cwd": tmp, "nativeId": nid}, lambda: None)
            s._transcript_path = str(transcript)
            s.update(connected=True, historyReady=True)

            orig_parse = claude_mod._parse_claude_transcript_once
            parse_calls = {"n": 0}
            def spy_parse(content):
                parse_calls["n"] += 1
                return orig_parse(content)

            with patch.object(claude_mod, "_parse_claude_transcript_once", side_effect=spy_parse):
                s.load_history()
                self.assertEqual(parse_calls["n"], 1)
                self.assertEqual(list(s.subagents.keys()), [])
                sub_path = pathlib.Path(tmp) / nid / "subagents" / "agent-child.jsonl"
                self.assertIn(sub_path, s.watched_transcript_paths())

                sub_path.parent.mkdir(parents=True)
                sub_path.write_text(json.dumps({
                    "type": "assistant", "uuid": "sa1",
                    "message": {"role": "assistant", "model": "claude-sonnet-4-6",
                                "content": [{"type": "text", "text": "child done"}]},
                }) + "\n", encoding="utf-8")

                s.load_history()
                self.assertEqual(parse_calls["n"], 1)
                self.assertEqual(list(s.subagents.keys()), ["child"])
                self.assertEqual([m["text"] for m in s.subagents["child"].get("messages", [])], ["child done"])

                s.load_history()
                self.assertEqual(parse_calls["n"], 1)

    def test_same_json_type_strictness_and_fast_paths(self):
        from luma_cli.base import _same_json

        nan = float("nan")
        self.assertFalse(_same_json(nan, nan))
        self.assertFalse(_same_json(True, 1))
        self.assertFalse(_same_json(False, 0))
        self.assertFalse(_same_json(1, 1.0))
        self.assertFalse(_same_json({"a": True}, {"a": 1}))
        self.assertFalse(_same_json([1], [1.0]))
        self.assertFalse(_same_json({"x": nan}, {"x": nan}))
        shared = {"k": [1, "two", None, False]}
        self.assertTrue(_same_json(shared, shared))
        self.assertTrue(_same_json(shared, {"k": [1, "two", None, False]}))
        self.assertFalse(_same_json(shared, {"k": [1, "two", None, 0]}))

    def test_deepseek_scanner_single_pass_and_seeded_v3_equivalence(self):
        from luma_cli.usage.scanners import deepseek as dsh_scan

        with tempfile.TemporaryDirectory(prefix="luma-dsh-scan-") as tmp:
            home = pathlib.Path(tmp)
            sess_dir = home / ".dsh" / "sessions"
            now_ms = int(time.time() * 1000)

            s_plain = sess_dir / "plain" / "session.jsonl"
            s_plain.parent.mkdir(parents=True)
            s_plain.write_text("\n".join([
                json.dumps({"type": "session", "id": "plain"}),
                json.dumps({"type": "assistant/message", "seq": 1, "time": now_ms, "data": {
                    "turn": 1, "step": 1,
                    "usage": {"inputTokens": 100, "cacheReadTokens": 20, "cacheWriteTokens": 0, "outputTokens": 50, "reasoningTokens": 10},
                    "message": {"id": "m1", "source": {"provider": "deepseek", "model": "deepseek-chat"}},
                }}),
            ]) + "\n", encoding="utf-8")

            s_v3 = sess_dir / "seeded" / "session.jsonl"
            s_v3.parent.mkdir(parents=True)
            s_v3.write_text("\n".join([
                json.dumps({"type": "session", "id": "seeded", "isSeeded": True}),
                json.dumps({"type": "assistant/message", "seq": 1, "time": now_ms, "data": {
                    "turn": 1, "step": 1,
                    "usage": {"inputTokens": 999, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 99, "reasoningTokens": 0},
                    "message": {"id": "m-old", "source": {"provider": "deepseek", "model": "deepseek-chat"}},
                }}),
                json.dumps({"type": "session/end-seed", "seq": 5, "data": {"inherited": True}}),
                json.dumps({"type": "assistant/message", "seq": 6, "time": now_ms, "data": {
                    "turn": 2, "step": 1,
                    "usage": {"inputTokens": 200, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 40, "reasoningTokens": 0},
                    "message": {"id": "m-new", "source": {"provider": "deepseek", "model": "deepseek-chat"}},
                }}),
            ]) + "\n", encoding="utf-8")

            orig_iter = dsh_scan._iter_dsh_json_objects
            iter_calls = {"n": 0}
            def spy_iter(path, on_obj):
                iter_calls["n"] += 1
                return orig_iter(path, on_obj)

            with patch.object(dsh_scan, "_iter_dsh_json_objects", side_effect=spy_iter):
                recs = dsh_scan._scan_deepseek(home, {}, now_ms - 60_000)
            self.assertEqual(iter_calls["n"], 2)
            self.assertEqual(len(recs), 2)
            inputs = sorted(r["uncachedInputTokens"] for r in recs)
            self.assertEqual(inputs, [100, 200])

    def test_deepseek_scanner_bounds_memory_on_large_v3_and_headerless_and_handles_fork_boundaries(self):
        import tracemalloc
        from luma_cli.usage.scanners import deepseek as dsh_scan

        with tempfile.TemporaryDirectory(prefix="luma-dsh-mem-") as tmp:
            home = pathlib.Path(tmp)
            sess_dir = home / ".dsh" / "sessions"
            now_ms = int(time.time() * 1000)

            s_heavy = sess_dir / "heavy-v3" / "session.jsonl"
            s_heavy.parent.mkdir(parents=True)
            s_heavy.write_text("{}\n", encoding="utf-8")

            def stream_heavy(_path, on_obj):
                on_obj({"type": "session", "id": "heavy-v3", "isSeeded": True})
                on_obj({"type": "session/end-seed", "seq": 2, "data": {"inherited": True}})
                payload = "x" * 2048
                for i in range(4096):
                    on_obj({"type": "tool/result", "seq": 3 + i, "data": {"output": payload}})
                return True

            tracemalloc.start()
            try:
                with patch.object(dsh_scan, "_iter_dsh_json_objects", side_effect=stream_heavy):
                    recs = dsh_scan._scan_deepseek(home, {}, now_ms - 60_000)
                _, peak = tracemalloc.get_traced_memory()
            finally:
                tracemalloc.stop()
            self.assertEqual(recs, [])
            self.assertLess(peak, 256 * 1024)

            s_heavy.unlink()

            s_multi = sess_dir / "multi-seed" / "session.jsonl"
            s_multi.parent.mkdir(parents=True)
            s_multi.write_text("\n".join([
                json.dumps({"type": "session", "id": "multi-seed", "isSeeded": True}),
                json.dumps({"type": "request/header", "data": {"header": {"config": {"provider": "deepseek", "model": "deepseek-reasoner"}}}}),
                json.dumps({"type": "assistant/message", "seq": 1, "time": now_ms, "data": {
                    "turn": 1, "step": 1,
                    "usage": {"inputTokens": 111, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 10, "reasoningTokens": 0},
                    "message": {"id": "m-cut1"},
                }}),
                json.dumps({"type": "session/end-seed", "seq": 3, "data": {"inherited": True}}),
                json.dumps({"type": "assistant/message", "seq": 4, "time": now_ms, "data": {
                    "turn": 2, "step": 1,
                    "usage": {"inputTokens": 222, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 20, "reasoningTokens": 0},
                    "message": {"id": "m-cut2"},
                }}),
                json.dumps({"type": "session/end-seed", "seq": 6, "data": {"inherited": True}}),
                json.dumps({"type": "assistant/attempt", "seq": 7, "time": now_ms, "data": {
                    "turn": 3, "step": 1, "attemptId": "att-1",
                    "stream": [
                        {"type": "text-delta", "text": "y" * 4096},
                        {"type": "usage", "usage": {"inputTokens": 333, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 30, "reasoningTokens": 5}},
                    ],
                    "message": {"id": "m-live"},
                }}),
            ]) + "\n", encoding="utf-8")

            s_missing = sess_dir / "missing-seed" / "session.jsonl"
            s_missing.parent.mkdir(parents=True)
            s_missing.write_text("\n".join([
                json.dumps({"type": "session", "id": "missing-seed", "isSeeded": True}),
                json.dumps({"type": "assistant/message", "seq": 1, "time": now_ms, "data": {
                    "turn": 1, "step": 1,
                    "usage": {"inputTokens": 444, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 40, "reasoningTokens": 0},
                    "message": {"id": "m-skip"},
                }}),
            ]) + "\n", encoding="utf-8")

            s_headerless = sess_dir / "headerless" / "session.jsonl"
            s_headerless.parent.mkdir(parents=True)
            headerless_lines = [
                json.dumps({"type": "tool/result", "seq": i, "data": {"output": "z" * 256}})
                for i in range(80)
            ]
            headerless_lines.append(json.dumps({
                "type": "assistant/message", "seq": 90, "time": now_ms, "data": {
                    "turn": 1, "step": 1,
                    "usage": {"inputTokens": 555, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 50, "reasoningTokens": 0},
                    "message": {"id": "m-headless", "source": {"provider": "deepseek", "model": "deepseek-chat"}},
                },
            }))
            s_headerless.write_text("\n".join(headerless_lines) + "\n", encoding="utf-8")

            recs_all = dsh_scan._scan_deepseek(home, {}, now_ms - 60_000)
            self.assertEqual(sorted(r["uncachedInputTokens"] for r in recs_all), [333, 555])
            by_in = {r["uncachedInputTokens"]: r for r in recs_all}
            self.assertEqual(by_in[333]["model"], "deepseek-reasoner")
            self.assertEqual(by_in[333]["reasoningTokens"], 5)
            self.assertEqual(by_in[333]["outputTokens"], 25)

            s_overflow = sess_dir / "overflow-v3" / "session.jsonl"
            s_overflow.parent.mkdir(parents=True)
            overflow_lines = [json.dumps({"type": "session", "id": "overflow-v3", "isSeeded": True})]
            for i in range(6):
                overflow_lines.append(json.dumps({
                    "type": "assistant/message", "seq": i + 1, "time": now_ms, "data": {
                        "turn": i + 1, "step": 1,
                        "usage": {"inputTokens": 10 + i, "cacheReadTokens": 0, "cacheWriteTokens": 0, "outputTokens": 5, "reasoningTokens": 0},
                        "message": {"id": f"m-ov-{i}", "source": {"provider": "deepseek", "model": "deepseek-chat"}},
                    },
                }))
            overflow_lines.append(json.dumps({"type": "session/end-seed", "seq": 4, "data": {"inherited": True}}))
            s_overflow.write_text("\n".join(overflow_lines) + "\n", encoding="utf-8")
            with patch.object(dsh_scan, "MAX_V3_BUFFERED_EVENTS", 2):
                recs_ov = dsh_scan._scan_deepseek(home, {}, now_ms - 60_000)
            self.assertEqual(sorted(r["uncachedInputTokens"] for r in recs_ov), [13, 14, 15, 333, 555])

    def test_agy_session_metrics_caches_by_db_fingerprint_and_invalidates(self):
        from luma_cli import metrics

        with tempfile.TemporaryDirectory(prefix="luma-agy-metrics-cache-") as tmp:
            home = pathlib.Path(tmp)
            conv_dir = home / ".gemini" / "antigravity-cli" / "conversations"
            conv_dir.mkdir(parents=True)
            db_path = conv_dir / "conv123.db"
            db_path.write_bytes(b"v1")

            calls = {"n": 0}
            sample = ([{"model": "gemini-3.1-pro", "uncachedInputTokens": 1000, "cachedInputTokens": 500,
                        "cacheCreationTokens": 0, "outputTokens": 200, "reasoningTokens": 0}], 1500, 200000, "gemini-3.1-pro", True)

            def fake_checked(path):
                calls["n"] += 1
                return sample

            with patch.object(metrics, "_extract_agy_db_session_checked", side_effect=fake_checked):
                r1 = metrics.agy_session_metrics("conv123", home=home)
                r2 = metrics.agy_session_metrics("conv123", home=home)
                self.assertEqual(calls["n"], 1)
                self.assertEqual(r1, r2)
                db_path.write_bytes(b"v2-longer")
                r3 = metrics.agy_session_metrics("conv123", home=home)
                self.assertEqual(calls["n"], 2)
                self.assertEqual(r3, r1)

    def test_grok_and_dsh_persist_config_mutations_even_when_receipt_already_accepted(self):
        from luma_cli.grok import GrokSession

        grok_saves = {"n": 0}
        gs = GrokSession(
            {"id": "g1", "cli": "Grok Build", "cwd": "/tmp", "receipts": {"s1": "accepted", "s2": "accepted"}},
            lambda: grok_saves.__setitem__("n", grok_saves["n"] + 1),
        )
        gs.loading = False
        gs.processing_replay = False
        gs.background_tools = {}
        gs.current_submission = None
        gs.chunk_id = None
        gs.chunk_kind = None
        gs.data["running"] = True
        gs.event({"method": "x.ai/session/interjection", "params": {"interjectionId": "s1", "text": "steer 1"}})
        self.assertEqual(grok_saves["n"], 1)
        self.assertEqual([e["id"] for e in gs.config["pendingInterjections"]], ["s1"])
        gs.event({"method": "x.ai/session/interjection", "params": {"interjectionId": "s1", "text": "steer 1"}})
        self.assertEqual(grok_saves["n"], 1)

        gs.data["running"] = False
        gs.event({"method": "x.ai/session/interjection", "params": {"interjectionId": "s2", "text": "steer 2"}})
        self.assertEqual(grok_saves["n"], 2)
        self.assertTrue(gs.config["admittedDisplaySubmissions"]["s2"])
        gs.event({"method": "x.ai/session/interjection", "params": {"interjectionId": "s2", "text": "steer 2"}})
        self.assertEqual(grok_saves["n"], 2)

        dsh_saves = {"n": 0}
        ds = DshSession(
            {"id": "d1", "cli": "DeepSeek Harness", "cwd": "/tmp", "nativeId": "n1", "receipts": {"sub1": "accepted"}},
            lambda: dsh_saves.__setitem__("n", dsh_saves["n"] + 1),
        )
        ds.initialize_info = {"_meta": {"lumaSubmissions": {"protocol": 1}}}
        ds.current_submission = "sub1"
        frame = {
            "method": "luma/submissions/accepted",
            "params": {"sessionId": "n1", "submissionId": "sub1", "nativeMessageId": "nm-1"},
        }
        ds.event(frame)
        self.assertEqual(dsh_saves["n"], 1)
        self.assertEqual(ds.config["submissionNativeIds"]["sub1"], "nm-1")
        ds.event(frame)
        self.assertEqual(dsh_saves["n"], 1)
        ds.event({
            "method": "luma/submissions/accepted",
            "params": {"sessionId": "n1", "submissionId": "sub1", "nativeMessageId": "nm-2"},
        })
        self.assertEqual(dsh_saves["n"], 2)
        self.assertEqual(ds.config["submissionNativeIds"]["sub1"], "nm-2")

    def test_bind_native_id_persists_creation_unknown_clear_and_rolls_back_on_save_error(self):
        saves = {"n": 0}
        s = Session(
            {"id": "a1", "cli": "Antigravity", "cwd": "/tmp", "nativeId": "conv-1", "creationUnknown": True},
            lambda: saves.__setitem__("n", saves["n"] + 1),
        )
        s._bind_native_id("conv-1")
        self.assertEqual(saves["n"], 1)
        self.assertFalse(s.config["creationUnknown"])
        s._bind_native_id("conv-1")
        self.assertEqual(saves["n"], 1)

        s_fail = Session(
            {"id": "a2", "cli": "Antigravity", "cwd": "/tmp", "nativeId": "conv-2", "creationUnknown": True},
            Mock(side_effect=OSError("disk full")),
        )
        with self.assertRaises(OSError):
            s_fail._bind_native_id("conv-2")
        self.assertTrue(s_fail.config["creationUnknown"])

        s_new = Session(
            {"id": "a3", "cli": "Antigravity", "cwd": "/tmp", "creationUnknown": True},
            Mock(side_effect=OSError("disk full")),
        )
        with self.assertRaises(OSError):
            s_new._bind_native_id("conv-3")
        self.assertTrue(s_new.config["creationUnknown"])
        self.assertNotIn("nativeId", s_new.config)

        s_ok = Session(
            {"id": "a4", "cli": "Antigravity", "cwd": "/tmp", "creationUnknown": True},
            lambda: saves.__setitem__("n", saves["n"] + 1),
        )
        s_ok._bind_native_id("conv-4")
        self.assertEqual(saves["n"], 2)
        self.assertFalse(s_ok.config["creationUnknown"])
        self.assertEqual(s_ok.config["nativeId"], "conv-4")


if __name__ == "__main__":
    unittest.main(verbosity=2)
