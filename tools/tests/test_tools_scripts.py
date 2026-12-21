#!/usr/bin/env python3
import argparse
import contextlib
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch
import zipfile

REPO = Path(__file__).resolve().parents[2]


def load_module(name, directory=REPO / 'tools'):
    spec = importlib.util.spec_from_file_location(name.replace('-', '_'), directory / (name + '.py'))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


bootstrap = load_module('bootstrap')
verify = load_module('verify')
fetch_fonts = load_module('fetch-fonts')
build_tmux = load_module('build-native-tmux')
no_host_paths = load_module('verify-no-host-paths', REPO / 'tools/tests')


class BootstrapTest(unittest.TestCase):
    def test_cmd_fetch_propagates_failure_and_blocks_dependent_proot_build(self):
        calls = []

        def fake_run(command, env=None, check=False):
            calls.append(command)
            if command[1].endswith('fetch-native-sources.py'):
                return subprocess.CompletedProcess(command, 2)
            return subprocess.CompletedProcess(command, 0)

        def fake_missing(prefix):
            return ['item'] if prefix in ('fetch:native-src', 'build:native-src', 'build:proot') else []

        args = argparse.Namespace(no_native=False)
        with (
            patch.object(bootstrap, 'missing', side_effect=fake_missing),
            patch.object(bootstrap.subprocess, 'run', side_effect=fake_run),
            contextlib.redirect_stderr(io.StringIO()),
        ):
            rc = bootstrap.cmd_fetch(args)
        self.assertEqual(rc, 2)
        self.assertEqual(len(calls), 1)
        self.assertTrue(calls[0][1].endswith('fetch-native-sources.py'))

    def test_cmd_fetch_ghostty_honors_ndk_and_zig_env_vars(self):
        calls = []
        ensured = []

        def fake_run(command, env=None, check=False):
            calls.append(command)
            return subprocess.CompletedProcess(command, 0)

        def fake_ensure(name):
            ensured.append(name)
            return Path('/tmp/toolchain/' + name)

        args = argparse.Namespace(no_native=False)
        with tempfile.TemporaryDirectory() as tmp:
            ndk_dir = Path(tmp) / 'ndk'
            zig_bin = Path(tmp) / 'zig-bin'
            ndk_dir.mkdir()
            zig_bin.write_text('')
            with (
                patch.object(bootstrap, 'missing', side_effect=lambda p: ['so'] if p == 'build:ghostty' else []),
                patch.object(bootstrap, 'ensure_toolchain', side_effect=fake_ensure),
                patch.object(bootstrap.subprocess, 'run', side_effect=fake_run),
                patch.dict(os.environ, {'ANDROID_NDK_HOME': str(ndk_dir), 'LUMA_ZIG': str(zig_bin)}, clear=False),
            ):
                rc = bootstrap.cmd_fetch(args)
        self.assertEqual(rc, 0)
        self.assertEqual(ensured, ['ghostty-58deb5fb9250'])
        self.assertEqual(len(calls), 1)
        self.assertIn(str(ndk_dir), calls[0])
        self.assertIn(str(zig_bin), calls[0])
        self.assertTrue(any(arg.endswith('artifacts/native-build/ghostty-58deb5fb9250') for arg in calls[0]))

    def test_cmd_fetch_builds_service_launch_with_zig_fallback_on_non_aarch64(self):
        calls = []

        def fake_run(command, env=None, check=False):
            calls.append((command, env))
            return subprocess.CompletedProcess(command, 0)

        fake_uname = type('U', (), {'machine': 'x86_64'})()
        args = argparse.Namespace(no_native=False)
        env_clean = {k: v for k, v in os.environ.items() if k not in ('LUMA_MUSL_GCC', 'LUMA_ZIG', 'ZIG')}
        with (
            patch.object(bootstrap, 'missing', side_effect=lambda p: ['so'] if p == 'build:service-launch' else []),
            patch.object(bootstrap.shutil, 'which', return_value=None),
            patch.object(bootstrap.os, 'uname', return_value=fake_uname),
            patch.object(bootstrap, 'resolve_zig', return_value=Path('/tmp/zig-0.17.0/zig')),
            patch.object(bootstrap.subprocess, 'run', side_effect=fake_run),
            patch.dict(os.environ, env_clean, clear=True),
        ):
            rc = bootstrap.cmd_fetch(args)
        self.assertEqual(rc, 0)
        self.assertEqual(len(calls), 1)
        self.assertTrue(calls[0][0][1].endswith('runtime/root/scripts/build-service-launch.sh'))
        self.assertEqual(calls[0][1].get('LUMA_ZIG'), '/tmp/zig-0.17.0/zig')

        calls.clear()
        with (
            patch.object(bootstrap, 'missing', side_effect=lambda p: ['so'] if p == 'build:service-launch' else []),
            patch.object(bootstrap.subprocess, 'run', side_effect=fake_run),
        ):
            rc2 = bootstrap.cmd_fetch(argparse.Namespace(no_native=True))
        self.assertEqual(rc2, 0)
        self.assertEqual(calls, [])

    def test_cmd_import_validates_elf_sections_and_rejects_copy_or_digest_errors(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            repo = root / 'repo'
            old = root / 'old'
            rel = 'shared/terminal-ghostty/jniLibs/arm64-v8a/libluma_vt_jni.so'
            (repo / 'tools').mkdir(parents=True)
            (old / rel).parent.mkdir(parents=True)
            (old / rel).write_bytes(b'\x7fELF' + b'\x00' * 64)
            lock = {
                'schema': 1,
                'toolchains': {},
                'artifacts': {
                    rel: {
                        'bytes': 999,
                        'hash': 'elf-sections',
                        'origin': 'build:ghostty',
                        'sha256': 'expected-elf-digest',
                    },
                },
            }
            (repo / 'tools/artifacts.lock.json').write_text(json.dumps(lock))
            args = argparse.Namespace(source=str(old))
            with (
                patch.object(bootstrap, 'REPO', repo),
                patch.object(bootstrap, 'LOCK', repo / 'tools/artifacts.lock.json'),
                patch.object(bootstrap, 'elf_digest', return_value='expected-elf-digest'),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                rc = bootstrap.cmd_import(args)
            self.assertEqual(rc, 0)
            self.assertTrue((repo / rel).is_file())

            (old / 'build-tools/maven').mkdir(parents=True)
            (old / 'build-tools/maven/sample.jar').write_bytes(b'bad')
            (repo / 'tools/toolchain.json').write_text(json.dumps({
                'artifactSha256': {'$LUMA_ROOT/artifacts/maven/sample.jar': '0' * 64},
            }))
            with (
                patch.object(bootstrap, 'REPO', repo),
                patch.object(bootstrap, 'LOCK', repo / 'tools/artifacts.lock.json'),
                patch.object(bootstrap, 'elf_digest', return_value='expected-elf-digest'),
                contextlib.redirect_stdout(io.StringIO()),
                contextlib.redirect_stderr(io.StringIO()),
            ):
                rc = bootstrap.cmd_import(args)
            self.assertEqual(rc, 1)

            shutil.rmtree(repo / 'artifacts/maven')
            with (
                patch.object(bootstrap, 'REPO', repo),
                patch.object(bootstrap, 'LOCK', repo / 'tools/artifacts.lock.json'),
                patch.object(bootstrap, 'elf_digest', return_value='expected-elf-digest'),
                patch.object(bootstrap.shutil, 'copytree', side_effect=shutil.Error([('a', 'b', 'perm')])),
                contextlib.redirect_stdout(io.StringIO()),
                contextlib.redirect_stderr(io.StringIO()),
            ):
                rc = bootstrap.cmd_import(args)
            self.assertEqual(rc, 1)

    def test_download_verifies_temp_file_before_replacing_target(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'artifact.bin'
            target.write_bytes(b'good-old')
            with (
                patch.object(bootstrap.urllib.request, 'urlopen', return_value=io.BytesIO(b'corrupted')),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                with self.assertRaises(SystemExit):
                    bootstrap.download('https://example.test/artifact.bin', target, hashlib.sha256(b'expected').hexdigest())
            self.assertEqual(target.read_bytes(), b'good-old')
            self.assertEqual(list(Path(tmp).glob('*.tmp')), [])

    def test_elf_digest_rejects_corrupt_bounds_and_matches_real_so(self):
        with tempfile.TemporaryDirectory() as tmp:
            bad = Path(tmp) / 'bad.so'
            bad.write_bytes(b'\x7fELF\x02\x01' + b'\x00' * 58)
            with self.assertRaises(ValueError):
                bootstrap.elf_digest(bad)
        real_so = REPO / 'shared/terminal-ghostty/jniLibs/arm64-v8a/libluma_vt_jni.so'
        if real_so.is_file():
            lock = json.loads((REPO / 'tools/artifacts.lock.json').read_text())
            expected = lock['artifacts']['shared/terminal-ghostty/jniLibs/arm64-v8a/libluma_vt_jni.so']['sha256']
            self.assertEqual(bootstrap.elf_digest(real_so), expected)

    def test_proot_wrapper_quotes_paths_with_shell_metacharacters(self):
        builder = load_module('build-native-proot')
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "dir with 'quote' $(id)"
            prebuilt = root / 'ndk/toolchains/llvm/prebuilt/linux-x86_64'
            (prebuilt / 'sysroot').mkdir(parents=True)
            (prebuilt / 'lib/clang/18/lib').mkdir(parents=True)
            host_res = root / 'host-res'
            (host_res / 'include').mkdir(parents=True)
            build_dir = root / 'build'
            with (
                patch.object(builder.platform, 'machine', return_value='aarch64'),
                patch.object(builder.shutil, 'which', side_effect=lambda name: f'/usr/bin/{name}'),
                patch.object(builder.subprocess, 'check_output', return_value=str(host_res) + '\n'),
                patch.dict(os.environ, {'HOST_CLANG': '/usr/bin/clang'}, clear=False),
            ):
                _, tools = builder.prepare_toolchain(root / 'ndk', build_dir)
            text = Path(tools['CC']).read_text()
            self.assertNotIn('"$(id)"', text)
            self.assertIn("'\"'\"'", text)


class VerifyScopeTest(unittest.TestCase):
    def test_verify_git_scope_rejects_private_and_cache_files(self):
        forbidden = [
            'apps/gui/luma-release.properties',
            'tools/data.db',
            'backend/.env',
            'tools/.bash_history',
            'backend/root/root-backend.token',
            'tools/__pycache__/verify.cpython-312.pyc',
            'tools/verify.pyc',
            'tools/verify.pyo',
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for rel in forbidden:
                target = root / rel
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_text('fixture')
                with (
                    self.subTest(path=rel),
                    patch.object(verify, 'REPO', root),
                    patch.object(verify.subprocess, 'check_output', return_value=rel + '\n'),
                ):
                    with self.assertRaises(ValueError):
                        verify.verify_git_scope()

    def test_verify_strict_toolchain_cli_flag_rejects_missing_tool(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            tools = root / 'tools'
            tools.mkdir()
            shutil.copy2(REPO / 'tools/toolenv.py', tools / 'toolenv.py')
            (tools / 'toolchain.json').write_text(json.dumps({
                'artifactSha256': {str(root / 'missing-tool'): '0' * 64},
            }))
            with (
                patch.object(verify, 'REPO', root),
                patch.object(verify, 'BASE', tools),
                patch.object(verify, 'static_checks'),
                patch.object(sys, 'argv', ['verify.py', '--strict-toolchain']),
                patch.object(sys, 'path', list(sys.path)),
                patch.dict(os.environ, {}, clear=False),
            ):
                os.environ.pop('LUMA_STRICT_TOOLCHAIN', None)
                with self.assertRaises(SystemExit) as raised:
                    verify.main()
            self.assertIn('Pinned tool missing', str(raised.exception))


class NoHostPathsEncodingTest(unittest.TestCase):
    def test_decodes_utf16_le_and_be_bom_and_skips_binary_nul(self):
        sample = 'path=/workspace/' + 'luma/Main.kt'
        le_bytes = sample.encode('utf-16')
        be_bytes = b'\xfe\xff' + sample.encode('utf-16-be')
        for label, raw in (('utf16le.txt', le_bytes), ('utf16be.txt', be_bytes)):
            with self.subTest(label=label):
                decoded = no_host_paths.decode_scannable_text(raw)
                self.assertIsNotNone(decoded)
                findings = no_host_paths.scan_text(label, decoded)
                self.assertEqual(len(findings), 1)
        self.assertIsNone(no_host_paths.decode_scannable_text(b'\x7fELF\x00\x01\x02\x03'))

    def test_scans_text_metadata_members_inside_tmux_zip(self):
        with tempfile.TemporaryDirectory() as tmp:
            bundle = Path(tmp) / 'tmux-debian-arm64.zip'
            with zipfile.ZipFile(bundle, 'w') as archive:
                archive.writestr('tmux', b'\x7fELF\x00\x00')
                archive.writestr('packages.json', json.dumps({'src': '/workspace/' + 'PRoot-R5/work'}))
                archive.writestr('LICENSES.txt', 'MIT')
            scanned, findings = no_host_paths.scan_tmux_bundle(bundle)
            self.assertEqual(scanned, 2)
            self.assertEqual(len(findings), 1)
            self.assertIn('tmux-debian-arm64.zip!packages.json', findings[0])


class AtomicDownloadRetryTest(unittest.TestCase):
    def test_fetch_fonts_unlinks_corrupt_cache_and_retries_once(self):
        good = b'valid-font-payload'
        expected = hashlib.sha256(good).hexdigest()
        downloads = []

        class FakeResponse(io.BytesIO):
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        def fake_urlopen(url, timeout=120):
            downloads.append(url)
            return FakeResponse(good)

        with tempfile.TemporaryDirectory() as tmp:
            cache = Path(tmp)
            cached = cache / 'Sample.ttf'
            cached.write_bytes(b'corrupted-cache')
            with (
                patch.object(fetch_fonts.urllib.request, 'urlopen', side_effect=fake_urlopen),
                contextlib.redirect_stdout(io.StringIO()),
            ):
                blob = fetch_fonts.load_verified_font(
                    'Sample.ttf', 'https://example.test/Sample.ttf', None, None, expected, cache,
                )
            self.assertEqual(blob, good)
            self.assertEqual(len(downloads), 1)
            self.assertEqual(cached.read_bytes(), good)

    def test_build_tmux_ensure_deb_unlinks_corrupt_cache_and_retries_once(self):
        good = b'valid-deb-bytes'
        expected = hashlib.sha256(good).hexdigest()
        downloads = []

        class FakeResponse(io.BytesIO):
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        def fake_urlopen(url, timeout=120):
            downloads.append(url)
            return FakeResponse(good)

        with tempfile.TemporaryDirectory() as tmp:
            work = Path(tmp)
            deb = work / 'tmux.deb'
            deb.write_bytes(b'corrupted-deb')
            package = {'name': 'tmux', 'url': 'https://example.test/tmux.deb', 'sha256': expected}
            with patch.object(build_tmux.urllib.request, 'urlopen', side_effect=fake_urlopen):
                result = build_tmux.ensure_deb(package, work)
            self.assertEqual(result, deb)
            self.assertEqual(len(downloads), 1)
            self.assertEqual(deb.read_bytes(), good)

    def test_mimo_live_check_and_jvm_test_align_custom_model_and_provider(self):
        mimo = load_module('mimo-live-check', REPO / 'tools/tests/ui')
        custom_model = 'custom-model-z'
        cfg = mimo.opencode_config('https://api.example.invalid/', custom_model)
        self.assertEqual(cfg['model'], f'luma-live/{custom_model}')
        self.assertIn(custom_model, cfg['providers']['luma-live']['models'])
        env = mimo.build_test_env('/tmp/evidence', custom_model, java_home='/usr/lib/jvm/java-21')
        self.assertEqual(env['LUMA_LIVE_MODEL'], custom_model)
        self.assertEqual(env['LUMA_LIVE_OPENCODE_MODEL'], f'luma-live/{custom_model}')
        jvm_test = (REPO / 'apps/gui/app/src/test/java/io/github/modao7067/luma/gui/agent/MiMoLiveIntegrationTest.kt').read_text(encoding='utf-8')
        self.assertNotIn('luma-mimo/', jvm_test)
        self.assertIn('LUMA_LIVE_MODEL', jvm_test)
        self.assertIn('LUMA_LIVE_OPENCODE_MODEL', jvm_test)
        self.assertIn('luma-live/$model', jvm_test)


if __name__ == '__main__':
    unittest.main()
