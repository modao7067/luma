#!/usr/bin/env python3
import json
import os
import pathlib
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.dont_write_bytecode = True
ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "apps/gui/app/src/main/assets/cli_bridge"))

from luma_cli.claude import ClaudeSession
from luma_cli.claude_pty import ClaudePtySession

NATIVE_ID = "11111111-2222-3333-4444-555555555555"

CATALOG = [
    {"value": "default", "resolvedModel": "claude-opus-4-6", "displayName": "Default"},
    {"value": "opus", "resolvedModel": "claude-opus-4-6", "displayName": "Opus"},
    {"value": "sonnet", "resolvedModel": "claude-sonnet-4-6", "displayName": "Sonnet"},
    {"value": "haiku", "resolvedModel": "claude-haiku-4-5-20251001", "displayName": "Haiku"},
]


def make_claude(cwd="/tmp", native_id=NATIVE_ID):
    s = ClaudeSession({"cli": "Claude Code", "cwd": cwd, "nativeId": native_id, "receipts": {}}, lambda: None)
    s.current_submission = None
    s.stream_id = None
    s.stream_blocks = {}
    s.finalized_blocks = set()
    s.native_models = [dict(m) for m in CATALOG]
    return s


class ClaudeBridgeFixesTest(unittest.TestCase):
    def test_manual_stop_human_turn_suppresses_ede_diagnostic_and_cancels_incomplete_rows(self):
        s = make_claude()
        s.load_history = lambda: None
        calls = []
        s.call = lambda method, params=None: calls.append((method, params)) or {}
        s.current_submission = "sub-1"
        s.config["receipts"]["sub-1"] = "unknown"
        s.row({"id": "tool-run", "role": "tool", "kind": "tool", "status": "running", "text": "Bash"})
        s.row({"id": "tool-done", "role": "tool", "kind": "tool", "status": "completed", "text": "Read"})
        s.row({"id": "tool-fail", "role": "tool", "kind": "tool", "status": "failed", "text": "Edit"})
        s.update(running=True)

        s.stop()
        self.assertEqual(calls, [("interrupt", None)])
        self.assertTrue(s._user_interrupt_pending)

        s.event({
            "type": "result",
            "subtype": "error_during_execution",
            "session_id": NATIVE_ID,
            "is_error": True,
            "errors": ["[ede_diagnostic] result_type=user last_content_type=tool_result"],
        })
        self.assertFalse(s.data["running"])
        self.assertIsNone(s.data["error"])
        self.assertFalse(s._user_interrupt_pending)
        self.assertEqual(s.rows["tool-run"]["status"], "cancelled")
        self.assertEqual(s.rows["tool-done"]["status"], "completed")
        self.assertEqual(s.rows["tool-fail"]["status"], "failed")

    def test_manual_stop_with_real_transcript_reload_cancels_unfinished_tool(self):
        with tempfile.TemporaryDirectory(prefix="luma-claude-stop-hist-") as tmp:
            hp = pathlib.Path(tmp) / f"{NATIVE_ID}.jsonl"
            entries = [
                {"uuid": "u1", "type": "user", "parentUuid": None, "sessionId": NATIVE_ID,
                 "message": {"role": "user", "content": "run command"}},
                {"uuid": "a1", "type": "assistant", "parentUuid": "u1", "sessionId": NATIVE_ID,
                 "message": {"id": "m1", "role": "assistant", "content": [
                     {"type": "tool_use", "id": "tu-1", "name": "Bash", "input": {"command": "sleep 30"}}
                 ]}},
            ]
            hp.write_text("\n".join(json.dumps(e) for e in entries) + "\n", encoding="utf-8")
            s = make_claude(cwd=tmp)
            s.history_path = lambda: hp
            s.call = lambda method, params=None: {}
            s.update(running=True)
            s.stop()
            s.event({
                "type": "result",
                "subtype": "error_during_execution",
                "session_id": NATIVE_ID,
                "is_error": True,
                "errors": ["[ede_diagnostic] interrupted"],
            })
            self.assertFalse(s.data["running"])
            self.assertIsNone(s.data["error"])
            self.assertEqual(s.rows["tool-tu-1"]["status"], "cancelled")

    def test_manual_stop_autonomous_turn_suppresses_ede_diagnostic_and_cancels_incomplete_rows(self):
        s = make_claude()
        s.load_history = lambda: None
        s.call = lambda method, params=None: {}
        s.autonomous_running = True
        s.current_submission = None
        s.row({"id": "tool-auto", "role": "tool", "kind": "tool", "status": "running", "text": "Bash"})
        s.update(running=True)

        s.stop()
        s.event({
            "type": "result",
            "subtype": "error_during_execution",
            "origin": {"kind": "task-notification"},
            "session_id": NATIVE_ID,
            "is_error": True,
            "errors": ["[ede_diagnostic] autonomous stop"],
        })
        self.assertFalse(s.data["running"])
        self.assertFalse(s.autonomous_running)
        self.assertIsNone(s.data["error"])
        self.assertEqual(s.rows["tool-auto"]["status"], "cancelled")

    def test_non_manual_is_error_still_sets_error_and_settles_to_unknown(self):
        s = make_claude()
        s.load_history = lambda: None
        s.row({"id": "tool-1", "role": "tool", "kind": "tool", "status": "running", "text": "Bash"})
        s.update(running=True)
        s.event({
            "type": "result",
            "subtype": "error_during_execution",
            "session_id": NATIVE_ID,
            "is_error": True,
            "errors": ["Real execution error"],
        })
        self.assertFalse(s.data["running"])
        self.assertEqual(s.data["error"], "Real execution error")
        self.assertEqual(s.rows["tool-1"]["status"], "unknown")

        s2 = make_claude()
        s2.load_history = lambda: None
        s2.autonomous_running = True
        s2.row({"id": "tool-auto", "role": "tool", "kind": "tool", "status": "running", "text": "Bash"})
        s2.update(running=True)
        s2.event({
            "type": "result",
            "origin": {"kind": "task-notification"},
            "session_id": NATIVE_ID,
            "is_error": True,
            "errors": ["Autonomous failure"],
        })
        self.assertFalse(s2.data["running"])
        self.assertEqual(s2.data["error"], "Autonomous failure")
        self.assertEqual(s2.rows["tool-auto"]["status"], "unknown")

    def test_stop_flag_resets_on_exception_idle_prompt_lifecycle_and_ignores_non_settling_bg_result(self):
        s = make_claude()
        s.load_history = lambda: None
        s.call = lambda method, params=None: {}
        s.update(running=False)
        s.stop()
        self.assertFalse(s._user_interrupt_pending)

        def fail_interrupt(method, params=None):
            raise RuntimeError("interrupt failed")

        s.update(running=True)
        s.call = fail_interrupt
        with self.assertRaises(RuntimeError):
            s.stop()
        self.assertFalse(s._user_interrupt_pending)

        s.call = lambda method, params=None: {}
        s.peer = type("P", (), {"send": lambda *a: None, "close": lambda *a: None})()
        s.current_submission = "fg-1"
        s.config["receipts"]["fg-1"] = "unknown"
        s.stop()
        self.assertTrue(s._user_interrupt_pending)
        s.event({
            "type": "result",
            "origin": {"kind": "task-notification"},
            "session_id": NATIVE_ID,
            "is_error": False,
        })
        self.assertTrue(s._user_interrupt_pending)
        self.assertTrue(s.data["running"])
        s.event({
            "type": "result",
            "subtype": "error_during_execution",
            "session_id": NATIVE_ID,
            "is_error": True,
            "errors": ["[ede_diagnostic] stopped"],
        })
        self.assertFalse(s._user_interrupt_pending)
        self.assertIsNone(s.data["error"])

        s._user_interrupt_pending = True
        s.prompt({"submissionId": "sub-2", "text": "next turn"})
        self.assertFalse(s._user_interrupt_pending)
        s.row({"id": "tool-next", "role": "tool", "kind": "tool", "status": "running", "text": "Bash"})
        s.event({
            "type": "result",
            "session_id": NATIVE_ID,
            "is_error": True,
            "errors": ["Next turn real failure"],
        })
        self.assertEqual(s.data["error"], "Next turn real failure")
        self.assertEqual(s.rows["tool-next"]["status"], "unknown")

        s._user_interrupt_pending = True
        s.finish_observer_close()
        self.assertFalse(s._user_interrupt_pending)

        s2 = make_claude()
        s2._user_interrupt_pending = True
        s2.destroy_resources()
        self.assertFalse(s2._user_interrupt_pending)

    def test_agent_tool_metadata_mapping_stream_history_and_pty(self):
        s = make_claude()
        s.config["selectedModel"] = "default"
        s.update(model="default")
        s.event({
            "type": "assistant",
            "uuid": "a-agent",
            "session_id": NATIVE_ID,
            "message": {
                "id": "m-agent",
                "role": "assistant",
                "content": [{
                    "type": "tool_use",
                    "id": "tu-ag1",
                    "name": "Agent",
                    "input": {
                        "description": "Inspect auth middleware",
                        "prompt": "Read auth.py and list every endpoint guard",
                        "subagent_type": "Explore",
                    },
                }, {
                    "type": "tool_use",
                    "id": "tu-ag2",
                    "name": "Agent",
                    "input": {
                        "name": "fast-scout",
                        "description": "Quick check",
                        "prompt": "Check version file",
                        "subagent_type": "Explore",
                        "model": "claude-haiku-4-5-20251001",
                    },
                }],
            },
        })
        s.event({
            "type": "system",
            "subtype": "task_started",
            "session_id": NATIVE_ID,
            "task_id": "sub-1",
            "task_type": "local_agent",
            "tool_use_id": "tu-ag1",
            "description": "Inspect auth middleware",
        })
        s.event({
            "type": "system",
            "subtype": "task_started",
            "session_id": NATIVE_ID,
            "task_id": "sub-2",
            "task_type": "local_agent",
            "tool_use_id": "tu-ag2",
            "description": "Quick check",
        })
        self.assertEqual(s.subagents["sub-1"]["name"], "Inspect auth middleware")
        self.assertEqual(s.subagents["sub-1"]["task"], "Read auth.py and list every endpoint guard")
        self.assertEqual(s.subagents["sub-1"]["role"], "Explore")
        self.assertEqual(s.subagents["sub-1"].get("model", ""), "")
        self.assertEqual(s.subagents["sub-2"]["name"], "fast-scout")
        self.assertEqual(s.subagents["sub-2"]["task"], "Check version file")
        self.assertEqual(s.subagents["sub-2"]["model"], "haiku")

        with tempfile.TemporaryDirectory(prefix="luma-claude-hist-sub-") as tmp:
            base = pathlib.Path(tmp)
            transcript = base / f"{NATIVE_ID}.jsonl"
            sub_dir = base / NATIVE_ID / "subagents"
            sub_dir.mkdir(parents=True)
            (sub_dir / "agent-hsub1.jsonl").write_text("", encoding="utf-8")
            (sub_dir / "agent-hsub2.jsonl").write_text("", encoding="utf-8")
            entries = [
                {"type": "user", "uuid": "u1", "parentUuid": None, "sessionId": NATIVE_ID,
                 "message": {"role": "user", "content": "audit"}},
                {"type": "assistant", "uuid": "a1", "parentUuid": "u1", "sessionId": NATIVE_ID,
                 "message": {"role": "assistant", "id": "m1", "content": [
                     {"type": "tool_use", "id": "tu-h1", "name": "Agent",
                      "input": {"description": "Audit routes", "prompt": "List all routes", "subagent_type": "Explore"}},
                     {"type": "tool_use", "id": "tu-h2", "name": "Agent",
                      "input": {"description": "Run check", "prompt": "Verify tests", "model": "claude-sonnet-4-6"}},
                 ]}},
                {"type": "user", "uuid": "r1", "parentUuid": "a1", "sessionId": NATIVE_ID,
                 "message": {"role": "user", "content": [
                     {"type": "tool_result", "tool_use_id": "tu-h1", "content": "done agentId: hsub1"},
                     {"type": "tool_result", "tool_use_id": "tu-h2", "content": "done agentId: hsub2"},
                 ]}},
            ]
            transcript.write_text("\n".join(json.dumps(e) for e in entries) + "\n", encoding="utf-8")
            sh = make_claude(cwd=tmp)
            sh.history_path = lambda: transcript
            sh.load_history()
            self.assertEqual(sh.subagents["hsub1"]["name"], "Audit routes")
            self.assertEqual(sh.subagents["hsub1"]["task"], "List all routes")
            self.assertEqual(sh.subagents["hsub1"].get("model", ""), "")
            self.assertEqual(sh.subagents["hsub2"]["name"], "Run check")
            self.assertEqual(sh.subagents["hsub2"]["task"], "Verify tests")
            self.assertEqual(sh.subagents["hsub2"]["model"], "sonnet")

        pty = ClaudePtySession({"id": "s-pty", "cli": "Claude Code", "cwd": "/tmp", "nativeId": NATIVE_ID}, lambda: None)
        pty.native_models = [dict(m) for m in CATALOG]
        pty.config["selectedModel"] = "default"
        pty.update(model="default")
        pty.on_hook({
            "session_id": NATIVE_ID,
            "prompt_id": "p1",
            "hook_event_name": "PreToolUse",
            "tool_name": "Agent",
            "tool_use_id": "tu-p1",
            "tool_input": {"description": "Scan configs", "prompt": "Find all yaml files", "subagent_type": "Explore"},
        })
        pty.on_hook({
            "session_id": NATIVE_ID,
            "prompt_id": "p1",
            "hook_event_name": "SubagentStart",
            "agent_id": "pty-sub-1",
            "agent_type": "Explore",
        })
        pty.on_hook({
            "session_id": NATIVE_ID,
            "prompt_id": "p2",
            "hook_event_name": "PreToolUse",
            "tool_name": "Agent",
            "tool_use_id": "tu-p2",
            "tool_input": {"description": "Only desc", "model": "claude-haiku-4-5-20251001"},
        })
        pty.on_hook({
            "session_id": NATIVE_ID,
            "prompt_id": "p2",
            "hook_event_name": "SubagentStart",
            "agent_id": "pty-sub-2",
            "agent_type": "general-purpose",
        })
        self.assertEqual(pty.subagents["pty-sub-1"]["name"], "Scan configs")
        self.assertEqual(pty.subagents["pty-sub-1"]["task"], "Find all yaml files")
        self.assertEqual(pty.subagents["pty-sub-1"].get("model", ""), "")
        self.assertEqual(pty.subagents["pty-sub-2"]["name"], "Only desc")
        self.assertEqual(pty.subagents["pty-sub-2"]["task"], "Only desc")
        self.assertEqual(pty.subagents["pty-sub-2"]["model"], "haiku")

    def test_task_progress_preserves_task_and_leaves_detail_empty(self):
        s = make_claude()
        s.event({
            "type": "assistant",
            "uuid": "a1",
            "session_id": NATIVE_ID,
            "message": {
                "id": "m1",
                "role": "assistant",
                "content": [{
                    "type": "tool_use",
                    "id": "tu-1",
                    "name": "Agent",
                    "input": {
                        "description": "Inspect parser",
                        "prompt": "Read parser.py and trace error paths",
                        "subagent_type": "Explore",
                    },
                }],
            },
        })
        s.event({
            "type": "system",
            "subtype": "task_started",
            "session_id": NATIVE_ID,
            "task_id": "ag-1",
            "task_type": "local_agent",
            "tool_use_id": "tu-1",
            "description": "Inspect parser",
        })
        s.event({
            "type": "system",
            "subtype": "task_progress",
            "session_id": NATIVE_ID,
            "task_id": "ag-1",
            "description": "Running Read parser.py",
            "summary": "Should not become Result",
        })
        self.assertEqual(s.subagents["ag-1"]["task"], "Read parser.py and trace error paths")
        self.assertEqual(s.subagents["ag-1"].get("detail", ""), "")

        s.event({
            "type": "system",
            "subtype": "task_progress",
            "session_id": NATIVE_ID,
            "task_id": "ag-1",
            "description": "Running Grep ...",
            "patch": {"status": "running"},
        })
        self.assertEqual(s.subagents["ag-1"]["task"], "Read parser.py and trace error paths")
        self.assertEqual(s.subagents["ag-1"].get("detail", ""), "")
        self.assertEqual(s.subagents["ag-1"]["nativeStatus"], "running")

        s.event({
            "type": "system",
            "subtype": "task_notification",
            "session_id": NATIVE_ID,
            "task_id": "ag-1",
            "status": "completed",
            "description": "Different notification description",
            "summary": "Found 2 error paths",
        })
        self.assertEqual(s.subagents["ag-1"]["task"], "Read parser.py and trace error paths")
        self.assertEqual(s.subagents["ag-1"]["detail"], "Found 2 error paths")
        self.assertEqual(s.subagents["ag-1"]["status"], "succeeded")

        s.event({
            "type": "system",
            "subtype": "task_started",
            "session_id": NATIVE_ID,
            "task_id": "ag-empty",
            "task_type": "local_agent",
        })
        self.assertEqual(s.subagents["ag-empty"]["task"], "")
        s.event({
            "type": "system",
            "subtype": "task_updated",
            "session_id": NATIVE_ID,
            "task_id": "ag-empty",
            "description": "Backfilled task",
            "patch": {"status": "failed", "error": "boom"},
        })
        self.assertEqual(s.subagents["ag-empty"]["task"], "Backfilled task")
        self.assertEqual(s.subagents["ag-empty"]["detail"], "boom")
        self.assertEqual(s.subagents["ag-empty"]["status"], "failed")

    def test_read_subagent_live_sync_model_normalization_and_progress_throttle(self):
        with tempfile.TemporaryDirectory(prefix="luma-claude-live-sub-") as tmp:
            base = pathlib.Path(tmp)
            transcript = base / f"{NATIVE_ID}.jsonl"
            sub_dir = base / NATIVE_ID / "subagents"
            sub_dir.mkdir(parents=True)
            sub1_file = sub_dir / "agent-sub1.jsonl"
            sub2_file = sub_dir / "agent-sub2.jsonl"

            s = make_claude(cwd=tmp)
            s.history_path = lambda: transcript
            s.config["selectedModel"] = "default"
            s.update(model="default")

            self.assertEqual(s._normalize_subagent_model("claude-opus-4-6"), "opus")
            self.assertEqual(s._normalize_subagent_model("CLAUDE-HAIKU-4-5-20251001"), "haiku")
            self.assertEqual(s._normalize_subagent_model("deepseek-flash"), "deepseek-flash")
            self.assertEqual(s._normalize_subagent_model("   "), "")

            s_only_default = make_claude(cwd=tmp)
            s_only_default.native_models = [{"value": "default", "resolvedModel": "claude-opus-4-6"}]
            self.assertEqual(s_only_default._normalize_subagent_model("claude-opus-4-6"), "claude-opus-4-6")

            s.event({
                "type": "system",
                "subtype": "task_started",
                "session_id": NATIVE_ID,
                "task_id": "sub1",
                "task_type": "local_agent",
                "description": "Live child 1",
                "prompt": "Inspect module 1",
            })
            s.event({
                "type": "system",
                "subtype": "task_started",
                "session_id": NATIVE_ID,
                "task_id": "sub2",
                "task_type": "local_agent",
                "description": "Live child 2",
                "prompt": "Inspect module 2",
            })
            self.assertEqual(s.subagents["sub1"].get("model", ""), "")

            d0 = s.read_subagent("sub1")
            self.assertEqual(d0["messages"], [])
            self.assertEqual(d0["agent"].get("model", ""), "")
            rev0 = d0["revision"]

            sub1_entries = [
                {"type": "user", "uuid": "u1", "isSidechain": True, "agentId": "sub1",
                 "message": {"role": "user", "content": "Inspect module 1"}},
                {"type": "assistant", "uuid": "a1", "isSidechain": True, "agentId": "sub1",
                 "message": {"role": "assistant", "id": "m1", "model": "claude-opus-4-6",
                             "content": [{"type": "text", "text": "Reading module 1"}]}},
            ]
            sub1_file.write_text("\n".join(json.dumps(e) for e in sub1_entries) + "\n", encoding="utf-8")
            sub2_entries = [
                {"type": "user", "uuid": "u2", "isSidechain": True, "agentId": "sub2",
                 "message": {"role": "user", "content": "Inspect module 2"}},
                {"type": "assistant", "uuid": "a2", "isSidechain": True, "agentId": "sub2",
                 "message": {"role": "assistant", "id": "m2", "model": "deepseek-flash",
                             "content": [{"type": "text", "text": "Step 1"}]}},
            ]
            sub2_file.write_text("\n".join(json.dumps(e) for e in sub2_entries) + "\n", encoding="utf-8")

            orig_project = s._project_subagent_jsonl
            projected_ids = []

            def track_project(path, aid):
                projected_ids.append(aid)
                return orig_project(path, aid)

            s._project_subagent_jsonl = track_project

            d1 = s.read_subagent("sub1", after=rev0)
            self.assertEqual(projected_ids, ["sub1"])
            self.assertEqual(d1["agent"]["model"], "opus")
            self.assertEqual(len(d1["messages"]), 2)
            self.assertEqual(d1["messages"][1]["text"], "Reading module 1")
            rev1 = d1["revision"]

            self.assertEqual(s.subagents["sub2"].get("model", ""), "")
            self.assertEqual(s.subagents["sub2"].get("messages"), None)

            d1_again = s.read_subagent("sub1", after=rev1)
            self.assertTrue(d1_again["unchanged"])
            self.assertEqual(d1_again["revision"], rev1)

            projected_ids.clear()
            now_val = [10.0]
            with patch("luma_cli.claude.time.monotonic", side_effect=lambda: now_val[0]):
                s.event({
                    "type": "system",
                    "subtype": "task_progress",
                    "session_id": NATIVE_ID,
                    "task_id": "sub2",
                    "description": "Running Read ...",
                })
                self.assertEqual(projected_ids, ["sub2"])
                self.assertEqual(s.subagents["sub2"]["model"], "deepseek-flash")
                snap = s.snapshot(subagent_summaries=True)
                sub2_snap = next(a for a in snap["subAgents"] if a["id"] == "sub2")
                self.assertEqual(sub2_snap["model"], "deepseek-flash")
                self.assertEqual(sub2_snap["messageCount"], 2)

                sub2_entries.append({
                    "type": "assistant", "uuid": "a3", "isSidechain": True, "agentId": "sub2",
                    "message": {"role": "assistant", "id": "m3", "model": "deepseek-flash",
                                "content": [{"type": "text", "text": "Step 2 with extra bytes"}]},
                })
                sub2_file.write_text("\n".join(json.dumps(e) for e in sub2_entries) + "\n", encoding="utf-8")

                now_val[0] = 10.2
                s.event({
                    "type": "system",
                    "subtype": "task_progress",
                    "session_id": NATIVE_ID,
                    "task_id": "sub2",
                    "description": "Running Grep ...",
                })
                self.assertEqual(projected_ids, ["sub2"])
                self.assertEqual(len(s.subagents["sub2"]["messages"]), 2)

                now_val[0] = 10.6
                s.event({
                    "type": "system",
                    "subtype": "task_progress",
                    "session_id": NATIVE_ID,
                    "task_id": "sub2",
                    "description": "Running Glob ...",
                })
                self.assertEqual(projected_ids, ["sub2", "sub2"])
                self.assertEqual(len(s.subagents["sub2"]["messages"]), 3)

                sub2_entries.append({
                    "type": "assistant", "uuid": "a4", "isSidechain": True, "agentId": "sub2",
                    "message": {"role": "assistant", "id": "m4", "model": "deepseek-flash",
                                "content": [{"type": "text", "text": "Final answer line"}]},
                })
                sub2_file.write_text("\n".join(json.dumps(e) for e in sub2_entries) + "\n", encoding="utf-8")

                now_val[0] = 10.7
                s.event({
                    "type": "system",
                    "subtype": "task_notification",
                    "session_id": NATIVE_ID,
                    "task_id": "sub2",
                    "status": "completed",
                    "summary": "All done",
                })
                self.assertEqual(projected_ids, ["sub2", "sub2", "sub2"])
                self.assertEqual(len(s.subagents["sub2"]["messages"]), 4)
                self.assertEqual(s.subagents["sub2"]["detail"], "All done")
                self.assertEqual(s.subagents["sub2"]["status"], "succeeded")


if __name__ == "__main__":
    unittest.main(verbosity=2)
