#!/usr/bin/env python3
import contextlib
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
from unittest import mock

REPO = Path(__file__).resolve().parents[2]


def executable(path, source):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(source)
    path.chmod(0o755)


class NativeBuildTest(unittest.TestCase):
    def test_compute_chooses_compiler_by_runnability_not_executable_bit(self):
        for runnable in (False, True):
            with self.subTest(ndk_runnable=runnable), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                script = root / 'runtime/noroot/scripts/build-compute-check.sh'
                script.parent.mkdir(parents=True)
                shutil.copy2(REPO / script.relative_to(root), script)
                prebuilt = root / 'ndk/toolchains/llvm/prebuilt/linux-x86_64'
                (prebuilt / 'sysroot').mkdir(parents=True)
                builtins = prebuilt / 'lib/clang/18/lib/linux/libclang_rt.builtins-aarch64-android.a'
                builtins.parent.mkdir(parents=True)
                builtins.write_bytes(b'fixture')
                bin_dir = root / 'bin'
                executable(bin_dir / 'uname', '#!/bin/sh\necho aarch64\n')
                executable(bin_dir / 'glslc', f'#!{sys.executable}\nimport pathlib,sys\npathlib.Path(sys.argv[sys.argv.index("-o")+1]).write_bytes(bytes(4))\n')
                compiler = (
                    f'#!{sys.executable}\n'
                    'import json,os,pathlib,sys\n'
                    'if "--version" in sys.argv:\n'
                    '    sys.exit(0 if LABEL == "host" or os.environ["NDK_RUNNABLE"] == "1" else 126)\n'
                    'if LABEL == "ndk" and os.environ["NDK_RUNNABLE"] != "1": sys.exit(126)\n'
                    'with open(os.environ["COMPILER_LOG"], "a") as log: log.write(json.dumps([LABEL,sys.argv[1:]])+"\\n")\n'
                    'pathlib.Path(sys.argv[sys.argv.index("-o")+1]).write_bytes(b"fixture")\n'
                )
                for path, label in ((bin_dir / 'clang', 'host'), (prebuilt / 'bin/aarch64-linux-android31-clang', 'ndk')):
                    executable(path, compiler.replace('import json,os,pathlib,sys\n', f'import json,os,pathlib,sys\nLABEL={label!r}\n'))
                log = root / 'compiler.jsonl'
                env = dict(os.environ, ANDROID_NDK_HOME=str(root / 'ndk'), PATH=str(bin_dir) + os.pathsep + os.environ['PATH'],
                    NDK_RUNNABLE='1' if runnable else '0', COMPILER_LOG=str(log))
                result = subprocess.run(['bash', str(script)], env=env, text=True, capture_output=True, timeout=15)
                self.assertEqual(0, result.returncode, result.stderr)
                calls = [json.loads(line) for line in log.read_text().splitlines()]
                self.assertEqual(['ndk' if runnable else 'host'] * 2, [call[0] for call in calls])
                for _, args in calls:
                    self.assertIn('-Wl,-z,max-page-size=16384,-z,noexecstack,-z,relro,-z,now', args)
                    if not runnable:
                        self.assertIn(str(builtins), args)
                        self.assertIn('-nodefaultlibs', args)
                        self.assertIn('-lc', args)

    def test_persistent_proot_build_recompiles_shmem_and_refreshes_header(self):
        spec = importlib.util.spec_from_file_location('native_proot_build', REPO / 'tools/build-native-proot.py')
        builder = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(builder)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            proot = root / 'source/proot'
            (proot / 'src').mkdir(parents=True)
            (proot / 'src/GNUmakefile').write_text('fixture')
            shmem = root / 'source/shmem'
            shmem.mkdir(parents=True)
            prefix = root / 'prefix'
            (prefix / 'lib').mkdir(parents=True)
            (prefix / 'lib/libtalloc.a').write_bytes(b'fixture')
            tools = {key: key.lower() for key in ('CC', 'AR', 'STRIP', 'OBJCOPY', 'OBJDUMP')}
            compiled = []
            def run(command, **kwargs):
                if command[0] == 'cc':
                    source = Path(command[command.index('-c') + 1])
                    compiled.append(source.read_bytes())
                    Path(command[command.index('-o') + 1]).write_bytes(source.read_bytes())
                elif command[0] == 'ar':
                    Path(command[2]).write_bytes(Path(command[3]).read_bytes())
                elif command[0] == 'make':
                    cwd = Path(kwargs['cwd'])
                    (cwd / 'loader').mkdir()
                    (cwd / 'proot').write_bytes((prefix / 'lib/libandroid-shmem.a').read_bytes())
                    (cwd / 'loader/loader').write_bytes(b'loader')
            with mock.patch.object(builder, 'PROOT_SRC', proot), mock.patch.object(builder, 'SHMEM_SRC', shmem), \
                    mock.patch.object(builder, 'prepare_toolchain', return_value=(root, tools)), \
                    mock.patch.object(builder.subprocess, 'check_output', return_value='#define LOADER_ADDRESS 0x10000\n'), \
                    mock.patch.object(builder.subprocess, 'run', side_effect=run), \
                    mock.patch.dict(os.environ, LP_PREFIX=str(prefix), LP_NOSTRIP='1'), contextlib.redirect_stdout(io.StringIO()):
                for version in ('first', 'second'):
                    (shmem / 'shmem.c').write_text(version)
                    (shmem / 'shm.h').write_text(version + ' header')
                    builder.build_proot(root, root / 'unused.tgz', root / 'build', root / 'out')
                    self.assertEqual(version.encode(), (root / 'out/libproot_exec.so').read_bytes())
                    self.assertEqual(version + ' header', (prefix / 'include/sys/shm.h').read_text())
            self.assertEqual([b'first', b'second'], compiled)

    def test_service_launch_script_enforces_aarch64_and_rejects_wrong_arch(self):
        import struct

        def make_elf(machine, align=0x4000, interp=False):
            phnum = 2 if not interp else 3
            ehdr = bytearray(64)
            ehdr[0:4] = b'\x7fELF'
            ehdr[4] = 2
            ehdr[5] = 1
            ehdr[6] = 1
            struct.pack_into('<HHIQQQIHHHHHH', ehdr, 16, 3, machine, 1, 0, 64, 0, 0, 64, 56, phnum, 0, 0, 0)
            phdrs = bytearray()
            phdrs += struct.pack('<IIQQQQQQ', 1, 5, 0, 0, 0, 0x100, 0x100, align)
            phdrs += struct.pack('<IIQQQQQQ', 0x6474E551, 6, 0, 0, 0, 0, 0, 16)
            if interp:
                phdrs += struct.pack('<IIQQQQQQ', 3, 4, 0, 0, 0, 16, 16, 1)
            return bytes(ehdr + phdrs)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            script = root / 'runtime/root/scripts/build-service-launch.sh'
            script.parent.mkdir(parents=True)
            shutil.copy2(REPO / 'runtime/root/scripts/build-service-launch.sh', script)
            src = root / 'runtime/root/src/main/cpp/service-launch.c'
            src.parent.mkdir(parents=True)
            src.write_text('int main(void){return 0;}\n')
            bin_dir = root / 'bin'
            executable(bin_dir / 'uname', '#!/bin/sh\necho x86_64\n')
            executable(bin_dir / 'musl-gcc', '#!/bin/sh\necho should-not-run >&2; exit 99\n')
            for tool in ('bash', 'sh', 'python3', 'mkdir', 'chmod', 'mv', 'rm', 'dirname'):
                found = shutil.which(tool)
                if found:
                    link = bin_dir / tool
                    if not link.exists():
                        link.symlink_to(found)
            clean_env = {'PATH': str(bin_dir), 'HOME': tmp}
            res_missing = subprocess.run(['bash', str(script)], env=clean_env, text=True, capture_output=True, timeout=15)
            self.assertNotEqual(res_missing.returncode, 0)
            self.assertIn('AArch64 musl compiler not found', res_missing.stderr)

            wrong_elf_hex = make_elf(62).hex()
            good_elf_hex = make_elf(183).hex()
            log_file = root / 'zig.log'
            fake_zig = bin_dir / 'fake-zig'
            executable(
                fake_zig,
                f'#!{sys.executable}\n'
                'import json, os, pathlib, sys\n'
                'with open(os.environ["ZIG_LOG"], "a") as fh: fh.write(json.dumps(sys.argv[1:]) + "\\n")\n'
                'out = pathlib.Path(sys.argv[sys.argv.index("-o") + 1])\n'
                'out.write_bytes(bytes.fromhex(os.environ["ELF_HEX"]))\n',
            )
            env_bad = dict(clean_env, LUMA_ZIG=str(fake_zig), ZIG_LOG=str(log_file), ELF_HEX=wrong_elf_hex)
            res_bad = subprocess.run(['bash', str(script)], env=env_bad, text=True, capture_output=True, timeout=15)
            self.assertNotEqual(res_bad.returncode, 0)
            self.assertIn('wrong ELF machine 62', res_bad.stderr)
            out_so = root / 'runtime/root/src/main/jniLibs/arm64-v8a/libluma_service_launch.so'
            self.assertFalse(out_so.exists())

            log_file.unlink(missing_ok=True)
            env_good = dict(clean_env, LUMA_ZIG=str(fake_zig), ZIG_LOG=str(log_file), ELF_HEX=good_elf_hex)
            res_good = subprocess.run(['bash', str(script)], env=env_good, text=True, capture_output=True, timeout=15)
            self.assertEqual(res_good.returncode, 0, res_good.stderr)
            self.assertTrue(out_so.is_file())
            calls = [json.loads(line) for line in log_file.read_text().splitlines()]
            self.assertEqual(calls[0][:3], ['cc', '-target', 'aarch64-linux-musl'])

    def test_ghostty_build_isolates_source_copy_by_commit_and_fingerprint(self):
        import struct

        def make_aarch64_static_pie():
            ehdr = bytearray(64)
            ehdr[0:4] = b'\x7fELF'
            ehdr[4] = 2
            ehdr[5] = 1
            ehdr[6] = 1
            struct.pack_into('<HHIQQQIHHHHHH', ehdr, 16, 3, 183, 1, 0, 64, 0, 0, 64, 56, 2, 0, 0, 0)
            phdrs = bytearray()
            phdrs += struct.pack('<IIQQQQQQ', 1, 5, 0, 0, 0, 0x100, 0x100, 0x4000)
            phdrs += struct.pack('<IIQQQQQQ', 0x6474E551, 6, 0, 0, 0, 0, 0, 16)
            return bytes(ehdr + phdrs)

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            fake_repo = root / 'repo'
            ghostty_dir = fake_repo / 'shared/terminal-ghostty'
            (ghostty_dir / 'zig').mkdir(parents=True)
            (ghostty_dir / 'jni').mkdir(parents=True)
            (fake_repo / 'backend/root').mkdir(parents=True)
            script = ghostty_dir / 'build-native.py'
            shutil.copy2(REPO / 'shared/terminal-ghostty/build-native.py', script)
            (ghostty_dir / 'zig/luma.zig').write_text('pub fn stub() void {}\n')
            (ghostty_dir / 'jni/luma_vt_jni.c').write_text('int jni(void){return 0;}\n')
            (fake_repo / 'backend/root/luma_vtd.c').write_text('int main(void){return 0;}\n')

            src = root / 'upstream-58deb5fb9250'
            (src / 'src/terminal/c').mkdir(parents=True)
            (src / 'src/terminal/osc/parsers').mkdir(parents=True)
            (src / 'src/terminal/kitty').mkdir(parents=True)
            (src / 'build.zig').write_text('// v1\n')
            (src / 'src/lib_vt.zig').write_text('        const c = terminal.c_api;\n')
            (src / 'src/terminal/c/main.zig').write_text('pub const x = 1;\n')
            (src / 'src/terminal/osc.zig').write_text("            .@\"1337\",\n            => switch (c) {\n                ';' => self.captureTrailing(.fixed),\n")
            (src / 'src/terminal/osc/parsers/iterm2.zig').write_text('pub fn parse(parser: *Parser, _: ?u8) void {\n    cap.writer.writeByte(0) catch {\n}\n')
            (src / 'src/terminal/kitty/graphics_image.zig').write_text('    fn readFile() void {\n        var file = std.Io.Dir.cwd().openFile();\n        // We\'ll populate a delete path\n    }\n')
            (src / 'src/terminal/new_only.zig').write_text('pub const marker = 2;\n')

            build_dir = root / 'build'
            legacy_src = build_dir / 'ghostty-source'
            legacy_src.mkdir(parents=True)
            (legacy_src / 'stale_old_commit.zig').write_text('stale')

            ndk = root / 'ndk'
            (ndk / 'toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include/aarch64-linux-android').mkdir(parents=True)
            (ndk / 'toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/29').mkdir(parents=True)

            log_file = root / 'zig-calls.jsonl'
            fake_zig = root / 'zig-0.17.0/zig'
            (fake_zig.parent / 'lib/std/zig/system').mkdir(parents=True)
            (fake_zig.parent / 'lib/compiler/Maker/Step').mkdir(parents=True)
            (fake_zig.parent / 'lib/std/zig/system/arm.zig').write_text('        cpu.features.populateDependencies(cpu.arch.allFeaturesList());\n')
            (fake_zig.parent / 'lib/compiler/Maker.zig').write_text('        "-fsingle-threaded", //\n')
            (fake_zig.parent / 'lib/compiler/Maker/Step/Compile.zig').write_text('                    zig_args.appendAssumeCapacity("--no-dynamic-linker");\n                }\n            }\n        }\n')
            elf_hex = make_aarch64_static_pie().hex()
            executable(
                fake_zig,
                f'#!{sys.executable}\n'
                'import json, os, pathlib, sys\n'
                'args = sys.argv[1:]\n'
                'if args == ["version"]:\n'
                '    print("0.17.0")\n'
                '    raise SystemExit(0)\n'
                'with open(os.environ["ZIG_LOG"], "a") as fh:\n'
                '    fh.write(json.dumps({"cwd": os.getcwd(), "args": args}) + "\\n")\n'
                'if args[0] == "build-exe":\n'
                '    out = [a.split("=", 1)[1] for a in args if a.startswith("-femit-bin=")][0]\n'
                '    p = pathlib.Path(out)\n'
                '    p.parent.mkdir(parents=True, exist_ok=True)\n'
                '    p.write_text("#!/bin/sh\\nexit 0\\n")\n'
                '    p.chmod(0o755)\n'
                'elif args[0] == "build":\n'
                '    prefix = pathlib.Path(args[args.index("--prefix") + 1])\n'
                '    (prefix / "include").mkdir(parents=True, exist_ok=True)\n'
                '    (prefix / "lib").mkdir(parents=True, exist_ok=True)\n'
                '    (prefix / "lib/libghostty-vt.a").write_bytes(b"!<arch>\\n")\n'
                'elif args[0] == "build-lib":\n'
                '    out = [a.split("=", 1)[1] for a in args if a.startswith("-femit-bin=")][0]\n'
                '    pathlib.Path(out).write_bytes(bytes.fromhex(os.environ["ELF_HEX"]))\n'
                'elif args[0] == "cc":\n'
                '    out = pathlib.Path(args[args.index("-o") + 1])\n'
                '    out.write_bytes(bytes.fromhex(os.environ["ELF_HEX"]))\n',
            )
            fake_maker_src = (
                f'#!{sys.executable}\n'
                'import json, os, pathlib, sys\n'
                'args = sys.argv[1:]\n'
                'with open(os.environ["ZIG_LOG"], "a") as fh:\n'
                '    fh.write(json.dumps({"cwd": os.getcwd(), "args": args}) + "\\n")\n'
                'prefix = pathlib.Path(args[args.index("--prefix") + 1])\n'
                '(prefix / "include").mkdir(parents=True, exist_ok=True)\n'
                '(prefix / "lib").mkdir(parents=True, exist_ok=True)\n'
                '(prefix / "lib/libghostty-vt.a").write_bytes(b"!<arch>\\n")\n'
            )
            fake_zig.write_text(fake_zig.read_text().replace(
                'p.write_text("#!/bin/sh\\nexit 0\\n")',
                f'p.write_text({fake_maker_src!r})',
            ))

            env = dict(os.environ, ZIG_LOG=str(log_file), ELF_HEX=elf_hex)
            cmd = [sys.executable, str(script), '--source', str(src), '--zig', str(fake_zig), '--ndk', str(ndk), '--build-dir', str(build_dir)]
            res1 = subprocess.run(cmd, env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(res1.returncode, 0, res1.stderr)
            isolated_src = build_dir / 'ghostty-source-58deb5fb9250'
            self.assertTrue((isolated_src / 'src/terminal/new_only.zig').is_file())
            self.assertFalse((isolated_src / 'stale_old_commit.zig').exists())

            calls = [json.loads(line) for line in log_file.read_text().splitlines()]
            jni_abi = [a for c in calls if c['args'][0] == 'build-lib' for a in c['args'] if a.startswith('-DLUMA_VTD_ABI_ID=')]
            vtd_abi = [a for c in calls if c['args'][0] == 'cc' for a in c['args'] if a.startswith('-DLUMA_VTD_ABI_ID=')]
            self.assertEqual(len(jni_abi), 1)
            self.assertEqual(jni_abi, vtd_abi)
            for c in calls:
                if c['args'][0] == 'build':
                    self.assertEqual(Path(c['cwd']).resolve(), isolated_src.resolve())

            (isolated_src / 'injected_stale.zig').write_text('stale')
            (src / 'build.zig').write_text('// v2\n')
            res2 = subprocess.run(cmd, env=env, text=True, capture_output=True, timeout=30)
            self.assertEqual(res2.returncode, 0, res2.stderr)
            self.assertFalse((isolated_src / 'injected_stale.zig').exists())
            self.assertEqual((isolated_src / 'build.zig').read_text(), '// v2\n')


if __name__ == '__main__':
    unittest.main()
