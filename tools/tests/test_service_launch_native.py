#!/usr/bin/env python3
import contextlib
import json
import os
from pathlib import Path
import signal
import socket
import stat
import subprocess
import sys
import tempfile
import time
import unittest

REPO = Path(__file__).resolve().parents[2]
BINARY = REPO / 'runtime/root/src/main/jniLibs/arm64-v8a/libluma_service_launch.so'


def proc_stamp(pid):
    fields = Path('/proc', str(pid), 'stat').read_text().rsplit(') ', 1)[1].split()
    return fields[19]


def kill_pid(pid):
    if not pid or pid < 2:
        return
    with contextlib.suppress(ProcessLookupError, PermissionError):
        os.killpg(pid, signal.SIGKILL)
    with contextlib.suppress(ProcessLookupError, PermissionError):
        os.kill(pid, signal.SIGKILL)


class NativeServiceLaunchTest(unittest.TestCase):
    def setUp(self):
        self.assertTrue(BINARY.is_file(), f'Missing compiled binary: {BINARY}')
        self.temp = tempfile.TemporaryDirectory(prefix='luma-svc-native-')
        self.root = Path(self.temp.name)
        self.base = self.root / 'runtime/agent/root'
        self.base.mkdir(parents=True)
        self.spawned_pids = []

    def tearDown(self):
        for pid in self.spawned_pids:
            kill_pid(pid)
        self.temp.cleanup()

    def run_bin(self, name, probe, template, lang='zh', base=None, timeout=15):
        env = os.environ.copy()
        env['LUMA_LANG'] = lang
        cmd = [str(BINARY), str(base or self.base), name, probe, template if isinstance(template, str) else json.dumps(template)]
        return subprocess.run(cmd, env=env, text=True, capture_output=True, timeout=timeout)

    def write_server_script(self, filename, status_code=200, max_requests=0, dump_file=None):
        script = self.base / filename
        dump_stmt = (
            f"Path({str(dump_file)!r}).write_text(json.dumps({{'argv': sys.argv[1:], 'path': os.environ.get('PATH', ''), "
            f"'browser_root': os.environ.get('LUMA_BROWSER_ROOT', ''), 'browser_skill': os.environ.get('LUMA_BROWSER_SKILL', ''), "
            f"'sid': os.getsid(0), 'pid': os.getpid()}}, ensure_ascii=False))\n"
            if dump_file else ''
        )
        script.write_text(
            "import http.server, json, os, sys\n"
            "from pathlib import Path\n"
            "port = int(sys.argv[1])\n"
            + dump_stmt +
            "count = [0]\n"
            "class H(http.server.BaseHTTPRequestHandler):\n"
            "    def do_GET(self):\n"
            "        count[0] += 1\n"
            f"        self.send_response({status_code})\n"
            "        self.send_header('Content-Length', '2')\n"
            "        self.end_headers()\n"
            "        self.wfile.write(b'ok')\n"
            f"        if {max_requests} and count[0] >= {max_requests}:\n"
            "            os._exit(2)\n"
            "    def log_message(self, *a): pass\n"
            "http.server.HTTPServer(('127.0.0.1', port), H).serve_forever()\n"
        )
        return script

    def test_elf_properties(self):
        size = BINARY.stat().st_size
        self.assertGreater(size, 10_000)
        self.assertLess(size, 128_000)
        info = subprocess.check_output(['readelf', '-l', '-d', str(BINARY)], text=True)
        self.assertNotIn('INTERP', info)
        self.assertNotIn('(NEEDED)', info)
        self.assertIn('0x4000', info)
        stack_lines = [line for line in info.splitlines() if 'GNU_STACK' in line]
        self.assertTrue(stack_lines)
        idx = info.splitlines().index(stack_lines[0])
        flags_line = info.splitlines()[idx + 1]
        self.assertIn('RW', flags_line)
        self.assertNotIn('RWE', flags_line)

    def test_cold_launch_fast_probe_and_warm_reuse(self):
        state = self.base / 'bridge.json'
        state.write_text('{}')
        state.chmod(0o600)
        dump = self.base / 'env.json'
        script = self.write_server_script('srv.py', status_code=200, dump_file=dump)
        template = [sys.executable, str(script), '{port}', '{url}']

        t0 = time.monotonic()
        res1 = self.run_bin('bridge', '/health', template)
        cold_ms = (time.monotonic() - t0) * 1000.0
        self.assertEqual(res1.returncode, 0, res1.stderr)
        out1 = json.loads(res1.stdout)
        self.assertTrue(out1['url'].startswith('http://127.0.0.1:'))
        saved1 = json.loads(state.read_text())
        self.spawned_pids.append(saved1['pid'])
        self.assertEqual(saved1['url'], out1['url'])
        self.assertEqual(saved1['template'], template)
        self.assertEqual(saved1['stamp'], proc_stamp(saved1['pid']))
        self.assertEqual(stat.S_IMODE(state.stat().st_mode), 0o600)

        env_info = json.loads(dump.read_text())
        self.assertEqual(env_info['pid'], env_info['sid'])
        self.assertEqual(env_info['browser_root'], str(self.base / 'browser'))
        self.assertEqual(env_info['browser_skill'], str(self.base / 'skills/luma-browser/SKILL.md'))
        self.assertTrue(env_info['path'].startswith(str(self.root / 'runtime/bin') + ':'))
        self.assertEqual(env_info['argv'][1], out1['url'])

        t1 = time.monotonic()
        res2 = self.run_bin('bridge', '/health', template)
        warm_ms = (time.monotonic() - t1) * 1000.0
        self.assertEqual(res2.returncode, 0, res2.stderr)
        self.assertEqual(json.loads(res2.stdout), out1)
        self.assertEqual(json.loads(state.read_text()), saved1)
        self.assertLess(warm_ms, 250.0, f'warm reuse took {warm_ms:.1f}ms (cold {cold_ms:.1f}ms)')

        kill_pid(saved1['pid'])
        for _ in range(40):
            if not Path('/proc', str(saved1['pid'])).exists():
                break
            time.sleep(0.02)

        res3 = self.run_bin('bridge', '/health', template)
        self.assertEqual(res3.returncode, 0, res3.stderr)
        saved3 = json.loads(state.read_text())
        self.spawned_pids.append(saved3['pid'])
        self.assertNotEqual(saved3['pid'], saved1['pid'])

    def test_non_codex_accepts_401_and_codex_rejects_401(self):
        s_bridge = self.base / 'authsvc.json'
        s_bridge.write_text('')
        script_401 = self.write_server_script('srv401.py', status_code=401)
        res = self.run_bin('authsvc', '/api/info', [sys.executable, str(script_401), '{port}'])
        self.assertEqual(res.returncode, 0, res.stderr)
        saved = json.loads(s_bridge.read_text())
        self.spawned_pids.append(saved['pid'])
        self.assertTrue(json.loads(res.stdout)['url'].startswith('http://127.0.0.1:'))

        s_codex = self.base / 'codex.json'
        s_codex.write_text('')
        script_codex_401 = self.write_server_script('codex401.py', status_code=401, max_requests=2)
        res_bad = self.run_bin('codex', '/readyz', [sys.executable, str(script_codex_401), '{port}'], lang='en')
        self.assertNotEqual(res_bad.returncode, 0)
        self.assertIn('codex failed to start', res_bad.stderr)

        script_codex_200 = self.write_server_script('codex200.py', status_code=200)
        res_ok = self.run_bin('codex', '/readyz', [sys.executable, str(script_codex_200), '{port}', '{url}'])
        self.assertEqual(res_ok.returncode, 0, res_ok.stderr)
        saved_codex = json.loads(s_codex.read_text())
        self.spawned_pids.append(saved_codex['pid'])
        self.assertTrue(json.loads(res_ok.stdout)['url'].startswith('ws://127.0.0.1:'))

    def test_wedged_opencode_retired_and_replaced_while_healthy_reused(self):
        state = self.base / 'opencode.json'
        wedged_sock = socket.socket()
        wedged_sock.bind(('127.0.0.1', 0))
        wedged_sock.listen(1)
        wedged_port = wedged_sock.getsockname()[1]
        wedged_code = (
            'import signal, time\n'
            'signal.signal(signal.SIGTERM, signal.SIG_IGN)\n'
            'time.sleep(60)\n'
        )
        wedged = subprocess.Popen(
            [sys.executable, '-c', wedged_code, 'opencode', 'serve', '--hostname', '127.0.0.1', '--port', str(wedged_port)],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            pass_fds=(wedged_sock.fileno(),), start_new_session=True,
        )
        wedged_sock.close()
        self.spawned_pids.append(wedged.pid)
        try:
            state.write_text(json.dumps({
                'pid': wedged.pid,
                'stamp': proc_stamp(wedged.pid),
                'url': f'http://127.0.0.1:{wedged_port}',
                'template': [sys.executable, str(self.base / 'opencode-launch.py'), '{port}', str(self.base / 'opencode-password')],
            }))
            launcher = self.write_server_script('opencode-launch.py', status_code=401)
            template = [sys.executable, str(launcher), '{port}']
            res1 = self.run_bin('opencode', '/api/info', template)
            self.assertEqual(res1.returncode, 0, res1.stderr)
            wedged.wait(timeout=3)
            self.assertIsNotNone(wedged.returncode)
            replaced = json.loads(state.read_text())
            self.spawned_pids.append(replaced['pid'])
            self.assertNotEqual(replaced['pid'], wedged.pid)
            self.assertEqual(json.loads(res1.stdout)['url'], replaced['url'])

            res2 = self.run_bin('opencode', '/api/info', template)
            self.assertEqual(res2.returncode, 0, res2.stderr)
            self.assertEqual(json.loads(state.read_text())['pid'], replaced['pid'])
            self.assertEqual(json.loads(res2.stdout)['url'], replaced['url'])
        finally:
            if wedged.poll() is None:
                wedged.kill()
                wedged.wait()

    def test_wedged_opencode_with_foreign_cmdline_is_never_signalled(self):
        state = self.base / 'opencode.json'
        foreign = subprocess.Popen(
            [sys.executable, '-c', 'import time; time.sleep(30)'],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        self.spawned_pids.append(foreign.pid)
        try:
            with socket.socket() as sock:
                sock.bind(('127.0.0.1', 0))
                dead_port = sock.getsockname()[1]
            state.write_text(json.dumps({
                'pid': foreign.pid,
                'stamp': proc_stamp(foreign.pid),
                'url': f'http://127.0.0.1:{dead_port}',
                'template': ['dummy'],
            }))
            res_zh = self.run_bin('opencode', '/api/info', ['dummy'], lang='zh')
            self.assertNotEqual(res_zh.returncode, 0)
            self.assertIn('身份已变化', res_zh.stderr)
            self.assertIsNone(foreign.poll())

            res_en = self.run_bin('opencode', '/api/info', ['dummy'], lang='en')
            self.assertNotEqual(res_en.returncode, 0)
            self.assertIn('identity changed', res_en.stderr)
            self.assertIsNone(foreign.poll())
        finally:
            foreign.kill()
            foreign.wait()

    def test_symlinks_rejected_for_state_lock_and_log(self):
        victim = self.root / 'victim.txt'
        victim.write_text('untouched')

        (self.base / 'symstate.json').symlink_to(victim)
        res = self.run_bin('symstate', '/health', ['/bin/true'])
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(victim.read_text(), 'untouched')

        (self.base / 'symlock.json').write_text('{}')
        (self.base / 'symlock.lock').symlink_to(victim)
        res = self.run_bin('symlock', '/health', ['/bin/true'])
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(victim.read_text(), 'untouched')

        (self.base / 'symlog.json').write_text('{}')
        (self.base / 'symlog.log').symlink_to(victim)
        res = self.run_bin('symlog', '/health', ['/bin/true'])
        self.assertNotEqual(res.returncode, 0)
        self.assertEqual(victim.read_text(), 'untouched')

    def test_bad_arguments_and_invalid_json_rejected(self):
        res_few = subprocess.run([str(BINARY), str(self.base), 'a'], text=True, capture_output=True)
        self.assertNotEqual(res_few.returncode, 0)

        (self.base / 'bad.json').write_text('{}')
        for name, probe, tmpl in [
            ('', '/health', '["a"]'),
            ('../escape', '/health', '["a"]'),
            ('a/b', '/health', '["a"]'),
            ('bad', 'health', '["a"]'),
            ('bad', '/health\r\nX: 1', '["a"]'),
            ('bad', '/health bad', '["a"]'),
            ('bad', '/health', 'not-json'),
            ('bad', '/health', '{}'),
            ('bad', '/health', '[]'),
            ('bad', '/health', '[123]'),
            ('bad', '/health', '["ok\\u0000nul"]'),
            ('bad', '/health', '["ok"] trailing'),
        ]:
            with self.subTest(name=name, probe=probe, tmpl=tmpl):
                r = self.run_bin(name, probe, tmpl)
                self.assertNotEqual(r.returncode, 0)

    def test_json_escaping_unicode_and_shell_metacharacters(self):
        state = self.base / 'esc.json'
        state.write_text('{}')
        dump = self.base / 'esc-argv.json'
        script = self.write_server_script('esc_srv.py', status_code=200, dump_file=dump)
        tricky = "quote'double\"back\\slash $HOME `id` 中文 🚀\tline\nend"
        raw_template = json.dumps([sys.executable, str(script), '{port}', tricky], ensure_ascii=True)
        res = self.run_bin('esc', '/health', raw_template)
        self.assertEqual(res.returncode, 0, res.stderr)
        saved = json.loads(state.read_text())
        self.spawned_pids.append(saved['pid'])
        self.assertEqual(saved['template'][3], tricky)
        env_info = json.loads(dump.read_text())
        self.assertEqual(env_info['argv'][1], tricky)

    def test_child_early_exit_bilingual_error(self):
        (self.base / 'failer.json').write_text('{}')
        res_zh = self.run_bin('failer', '/health', ['/bin/false'], lang='zh')
        self.assertNotEqual(res_zh.returncode, 0)
        self.assertIn('failer 启动失败', res_zh.stderr)

        res_en = self.run_bin('failer', '/health', ['/bin/false'], lang='en')
        self.assertNotEqual(res_en.returncode, 0)
        self.assertIn('failer failed to start', res_en.stderr)


if __name__ == '__main__':
    unittest.main(verbosity=2)
