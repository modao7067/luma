#!/usr/bin/env python3
import sys
sys.dont_write_bytecode = True
import importlib.util
import os
import pathlib
import subprocess
import tempfile
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[3]
MAIN_PY = ROOT / "apps/gui/app/src/main/assets/cli_bridge/main.py"


def load_main_module():
    spec = importlib.util.spec_from_file_location("_luma_cli_main_under_test", str(MAIN_PY))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class BridgeHookTests(unittest.TestCase):
    def test_missing_hook_is_silent_noop(self):
        main_mod = load_main_module()
        with tempfile.TemporaryDirectory() as tmp:
            missing = str(pathlib.Path(tmp) / "does-not-exist.py")
            with patch.dict(os.environ, {"LUMA_BRIDGE_HOOK": missing}):
                self.assertFalse(main_mod._load_user_bridge_hook(tmp))

    def test_valid_hook_invokes_register(self):
        main_mod = load_main_module()
        with tempfile.TemporaryDirectory() as tmp:
            marker = pathlib.Path(tmp) / "called.txt"
            hook = pathlib.Path(tmp) / "bridge_hook.py"
            hook.write_text(
                f"import pathlib\n"
                f"def register(base=None, server=None, session_dir=''):\n"
                f"    assert hasattr(base, 'Session')\n"
                f"    assert hasattr(server, 'serve')\n"
                f"    pathlib.Path({str(marker)!r}).write_text(session_dir)\n",
                encoding="utf-8",
            )
            os.chmod(hook, 0o600)
            with patch.dict(os.environ, {"LUMA_BRIDGE_HOOK": str(hook)}):
                self.assertTrue(main_mod._load_user_bridge_hook("/tmp/fake-sessions"))
            self.assertEqual(marker.read_text(), "/tmp/fake-sessions")

    def test_world_writable_hook_is_rejected(self):
        main_mod = load_main_module()
        with tempfile.TemporaryDirectory() as tmp:
            marker = pathlib.Path(tmp) / "called.txt"
            hook = pathlib.Path(tmp) / "bridge_hook.py"
            hook.write_text(
                f"def register(**kw): open({str(marker)!r}, 'w').write('bad')\n",
                encoding="utf-8",
            )
            os.chmod(hook, 0o666)
            with patch.dict(os.environ, {"LUMA_BRIDGE_HOOK": str(hook)}):
                self.assertFalse(main_mod._load_user_bridge_hook(tmp))
            self.assertFalse(marker.exists())

    def test_crashing_hook_fails_open(self):
        main_mod = load_main_module()
        with tempfile.TemporaryDirectory() as tmp:
            hook = pathlib.Path(tmp) / "bridge_hook.py"
            hook.write_text("def register(**kw): raise RuntimeError('boom')\n", encoding="utf-8")
            os.chmod(hook, 0o600)
            with patch.dict(os.environ, {"LUMA_BRIDGE_HOOK": str(hook)}):
                self.assertFalse(main_mod._load_user_bridge_hook(tmp))

    def test_isolated_python_home_and_runtime_parent_discovery(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            fake_home = root / "debian-root"
            luma_home = fake_home / ".luma"
            luma_home.mkdir(parents=True)
            agent_dir = root / "opt" / "luma" / "agent"
            sessions_dir = agent_dir / "cli-sessions"
            sessions_dir.mkdir(parents=True)
            marker = root / "hit.txt"

            home_hook = luma_home / "bridge_hook.py"
            home_hook.write_text(
                f"import pathlib\n"
                f"def register(**kw): pathlib.Path({str(marker)!r}).write_text('home')\n",
                encoding="utf-8",
            )
            os.chmod(home_hook, 0o644)

            probe = (
                f"import importlib.util\n"
                f"spec = importlib.util.spec_from_file_location('m', {str(MAIN_PY)!r})\n"
                f"mod = importlib.util.module_from_spec(spec)\n"
                f"spec.loader.exec_module(mod)\n"
                f"assert mod._load_user_bridge_hook({str(sessions_dir)!r}) is True\n"
            )
            env = {k: v for k, v in os.environ.items() if k != "LUMA_BRIDGE_HOOK"}
            env["HOME"] = str(fake_home)
            subprocess.run([sys.executable, "-I", "-B", "-c", probe], env=env, check=True)
            self.assertEqual(marker.read_text(), "home")

            agent_hook = agent_dir / "bridge_hook.py"
            agent_hook.write_text(
                f"import pathlib\n"
                f"def register(**kw): pathlib.Path({str(marker)!r}).write_text('agent')\n",
                encoding="utf-8",
            )
            os.chmod(agent_hook, 0o600)
            subprocess.run([sys.executable, "-I", "-B", "-c", probe], env=env, check=True)
            self.assertEqual(marker.read_text(), "agent")

    def test_example_reasoning_hook_loads_cleanly_via_main_hook(self):
        example_hook = ROOT / "tools/examples/bridge-hook/bridge_hook.py"
        probe = (
            f"import importlib.util, os, sys\n"
            f"sys.path.insert(0, {str(MAIN_PY.parent)!r})\n"
            f"spec = importlib.util.spec_from_file_location('m', {str(MAIN_PY)!r})\n"
            f"mod = importlib.util.module_from_spec(spec)\n"
            f"spec.loader.exec_module(mod)\n"
            f"assert mod._load_user_bridge_hook('/tmp') is True\n"
            f"from luma_cli.base import Session, item\n"
            f"assert getattr(Session, '_rt_reasoning_hooked', False) is True\n"
            f"s = Session({{'cli': 'Antigravity', 'cwd': '/tmp', 'receipts': {{}}}}, lambda: None)\n"
            f"s.row(item('r1', 'reasoning', 'Checking status.', kind='reasoning', status='completed'))\n"
            f"assert s.snapshot()['messages'][0]['text'] == 'Checking status.'\n"
        )
        env = {
            **os.environ,
            "LUMA_BRIDGE_HOOK": str(example_hook),
            "LUMA_REASONING_TRANSLATE_CONFIG": "off",
        }
        subprocess.run([sys.executable, "-I", "-B", "-c", probe], env=env, check=True)


if __name__ == "__main__":
    unittest.main()
