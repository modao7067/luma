#!/usr/bin/env python3
COMMAND_DESCRIPTION = """Build the pinned Android ARM64 Ghostty v1.1.0 core and Luma JNI/VTD; no network or App installation."""
from pathlib import Path
import argparse, hashlib, os, shutil, struct, subprocess

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
GHOSTTY_COMMIT = '58deb5fb9250'
VTD_PROTO_VERSION = 4
VTD_PROTO_REV = 2
parser = argparse.ArgumentParser(description=COMMAND_DESCRIPTION)
parser.add_argument('--source', type=Path, required=True, help='Clean Ghostty 58deb5fb9250 (vt-1.1.0) source (with offline Zig dependencies)')
parser.add_argument('--zig', type=Path, required=True, help='Zig 0.17.0 executable')
parser.add_argument('--ndk', type=Path, required=True, help='Android NDK root')
parser.add_argument('--build-dir', type=Path, default=HERE / 'build')
parser.add_argument('--local-cache', type=Path)
parser.add_argument('--global-cache', type=Path)
args = parser.parse_args()
ORIGINAL = args.source.resolve()
BUILD = args.build_dir.resolve()
SRC = BUILD / f'ghostty-source-{GHOSTTY_COMMIT}'
SRC_STAMP = BUILD / f'.ghostty-source-{GHOSTTY_COMMIT}.stamp'
zig = args.zig.resolve()
ndk = args.ndk.resolve()
version = subprocess.check_output([str(zig), 'version'], text=True).strip()
if version != '0.17.0':
    parser.error('This adapter requires Zig 0.17.0, got ' + version)
if not (ORIGINAL / 'src/lib_vt.zig').is_file():
    parser.error('Missing Ghostty source')


def source_fingerprint(root):
    h = hashlib.sha256()
    h.update(f'{GHOSTTY_COMMIT}\0{root}\0'.encode())
    for rel in ('build.zig', 'build.zig.zon', 'src/lib_vt.zig', 'src/terminal/c/main.zig'):
        candidate = root / rel
        if candidate.is_file():
            h.update(rel.encode() + b'\0' + candidate.read_bytes() + b'\0')
    return h.hexdigest()


abi_hash = hashlib.sha256(f'{GHOSTTY_COMMIT}:v{VTD_PROTO_VERSION}.{VTD_PROTO_REV}:vt-1.1.0'.encode()).hexdigest()[:8]
ABI_ID = f'{GHOSTTY_COMMIT}-{abi_hash}'
BUILD.mkdir(parents=True, exist_ok=True)
expected_stamp = source_fingerprint(ORIGINAL)
if not SRC.is_dir() or not SRC_STAMP.is_file() or SRC_STAMP.read_text().strip() != expected_stamp:
    tmp_src = BUILD / f'.ghostty-source-{GHOSTTY_COMMIT}.{os.getpid()}.tmp'
    if tmp_src.exists():
        shutil.rmtree(tmp_src)
    shutil.copytree(ORIGINAL, tmp_src, ignore=shutil.ignore_patterns('.zig-cache', 'zig-out', '.git', 'result', 'result-*'))
    if SRC.exists():
        shutil.rmtree(SRC)
    os.replace(tmp_src, SRC)
    SRC_STAMP.write_text(expected_stamp + '\n')
shutil.copy2(HERE / 'zig/luma.zig', SRC / 'src/terminal/c/luma.zig')
exports = {
    'checkpoint': 'luma_ghostty_checkpoint',
    'keyboardCheckpoint': 'luma_ghostty_keyboard_checkpoint',
    'keyboardRestore': 'luma_ghostty_keyboard_restore',
    'animationTick': 'luma_ghostty_animation_tick',
    'enableInlineImages': 'luma_ghostty_inline_enable',
    'addInlineImage': 'luma_ghostty_inline_add',
    'selectionValid': 'luma_ghostty_selection_valid',
    'touchCompression': 'luma_ghostty_compression_touch',
    'stateFlags': 'luma_ghostty_state_flags',
    'readColors': 'luma_ghostty_read_colors',
    'colorScheme': 'luma_ghostty_color_scheme',
}
f = SRC / 'src/terminal/c/main.zig'
s = (ORIGINAL / 'src/terminal/c/main.zig').read_text()
for name, symbol in exports.items():
    s += '\npub const ' + symbol + ' = @import("luma.zig").' + name + ';\n'
f.write_text(s)
f = SRC / 'src/lib_vt.zig'
s = (ORIGINAL / 'src/lib_vt.zig').read_text()
for name, symbol in exports.items():
    line = '        @export(&c.' + symbol + ', .{ .name = "' + symbol + '" });'
    s = s.replace('        const c = terminal.c_api;', '        const c = terminal.c_api;\n' + line)
f.write_text(s)
f = SRC / 'src/terminal/osc.zig'
s = (ORIGINAL / 'src/terminal/osc.zig').read_text()
old = '            .@"1337",\n            => switch (c) {\n                \';\' => self.captureTrailing(.fixed),'
assert old in s
s = s.replace(old, old.replace('.fixed', '.allocating'))
f.write_text(s)
f = SRC / 'src/terminal/osc/parsers/iterm2.zig'
s = (ORIGINAL / 'src/terminal/osc/parsers/iterm2.zig').read_text()
s = s.replace('pub fn parse(parser: *Parser, _: ?u8)', 'pub fn parse(parser: *Parser, terminator_ch: ?u8)')
anchor = '    cap.writer.writeByte(0) catch {'
inline = '    const raw = cap.trailing();\n    if (std.mem.startsWith(u8, raw, "File=") or std.mem.startsWith(u8, raw, "MultipartFile=") or\n        std.mem.startsWith(u8, raw, "FilePart=") or std.mem.eql(u8, raw, "FileEnd")) {\n        const count = raw.len;\n        cap.writeSlice("     ") catch return null;\n        const all = cap.trailing();\n        std.mem.copyBackwards(u8, all[5..], all[0..count]);\n        @memcpy(all[0..5], "1337;");\n        parser.command = .{ .unknown = .{ .content = all, .truncated = false,\n            .terminator = @import("../../osc.zig").Terminator.init(terminator_ch) } };\n        return &parser.command;\n    }\n'
assert anchor in s
s = s.replace(anchor, inline + anchor)
f.write_text(s)
f = SRC / 'src/terminal/kitty/graphics_image.zig'
s = (ORIGINAL / 'src/terminal/kitty/graphics_image.zig').read_text()
start = s.index('        var file = std.Io.Dir.cwd().openFile(', s.index('    fn readFile('))
end = s.index('        // We\'ll populate a delete path', start)
s = s[:start] + '''        const fd = luma_open_frame_file(path.ptr, path.len);
        if (fd < 0) return error.InvalidData;
        var file: std.Io.File = .{ .handle = fd, .flags = .{ .nonblocking = false } };

''' + s[end:]
s = 'extern fn luma_open_frame_file(path: [*]const u8, len: usize) c_int;\n' + s
f.write_text(s)


def needs_baseline_maker():
    if os.uname().machine != 'aarch64':
        return False
    cpuinfo = Path('/proc/cpuinfo')
    if not cpuinfo.is_file():
        return False
    for row in cpuinfo.read_text(errors='ignore').splitlines():
        if row.startswith('Features'):
            return 'mops' not in row.split()
    return False


def ensure_baseline_maker(env_map):
    host_dir = BUILD / f'zig-host-baseline-{version}'
    fixed_lib = host_dir / 'lib'
    maker_bin = host_dir / 'maker'
    if not fixed_lib.is_dir():
        host_dir.mkdir(parents=True, exist_ok=True)
        shutil.copytree(zig.parent / 'lib', fixed_lib)
        arm_file = fixed_lib / 'std/zig/system/arm.zig'
        arm_src = arm_file.read_text()
        arm_anchor = '        cpu.features.populateDependencies(cpu.arch.allFeaturesList());\n'
        assert arm_anchor in arm_src
        arm_file.write_text(arm_src.replace(
            arm_anchor,
            arm_anchor + '        cpu.features.removeFeature(@intFromEnum(Target.aarch64.Feature.mops));\n',
            1,
        ))
        maker_file = fixed_lib / 'compiler/Maker.zig'
        maker_src = maker_file.read_text()
        maker_anchor = '        "-fsingle-threaded", //\n'
        assert maker_anchor in maker_src
        maker_file.write_text(maker_src.replace(
            maker_anchor,
            maker_anchor + '        "-mcpu", "baseline", //\n',
            1,
        ))
        compile_file = fixed_lib / 'compiler/Maker/Step/Compile.zig'
        compile_src = compile_file.read_text()
        compile_anchor = '                    zig_args.appendAssumeCapacity("--no-dynamic-linker");\n                }\n            }\n        }\n'
        assert compile_anchor in compile_src
        compile_file.write_text(compile_src.replace(
            compile_anchor,
            '                    zig_args.appendAssumeCapacity("--no-dynamic-linker");\n                }\n            }\n        } else {\n            try zig_args.appendSlice(gpa, &.{ "-mcpu", "baseline" });\n        }\n',
            1,
        ))
    if not maker_bin.is_file():
        subprocess.run([
            str(zig), 'build-exe', '-O', 'ReleaseFast', '-mcpu=baseline',
            '--zig-lib-dir', str(fixed_lib),
            str(fixed_lib / 'compiler/Maker.zig'),
            '-femit-bin=' + str(maker_bin),
        ], env=env_map, check=True)
    return maker_bin, fixed_lib


env = os.environ.copy()
env['ANDROID_NDK_HOME'] = str(ndk)
for key, value in [('ZIG_LOCAL_CACHE_DIR', args.local_cache), ('ZIG_GLOBAL_CACHE_DIR', args.global_cache)]:
    if value:
        env[key] = str(value.resolve())
global_cache = Path(env.get('ZIG_GLOBAL_CACHE_DIR') or (Path.home() / '.cache/zig')).resolve()
use_baseline_maker = needs_baseline_maker()
maker_pair = ensure_baseline_maker(env) if use_baseline_maker else None


def run_zig_build(target_triple, prefix_dir):
    if maker_pair is not None:
        maker_bin, fixed_lib = maker_pair
        cmd = [
            str(maker_bin), 'build',
            '--zig-lib=' + str(fixed_lib),
            '--zig=' + str(zig),
            '--global-cache=' + str(global_cache),
            '--seed=0',
            '-Demit-lib-vt',
            '-Doptimize=ReleaseFast',
            '-Dtarget=' + target_triple,
            '--prefix', str(prefix_dir),
        ]
    else:
        cmd = [
            str(zig), 'build',
            '-Demit-lib-vt',
            '-Doptimize=ReleaseFast',
            '-Dtarget=' + target_triple,
            '--prefix', str(prefix_dir),
        ]
    subprocess.run(cmd, cwd=SRC, env=env, check=True)


android_prefix = BUILD / f'ghostty-{GHOSTTY_COMMIT}'
run_zig_build('aarch64-linux-android', android_prefix)
sysroots = list((ndk / 'toolchains/llvm/prebuilt').glob('*/sysroot'))
if len(sysroots) != 1:
    parser.error('Expected one NDK sysroot')
sysroot = sysroots[0]
crt = sysroot / 'usr/lib/aarch64-linux-android/29'
libc = BUILD / 'libc-android-29.txt'
libc.write_text(
    'include_dir=' + str(sysroot / 'usr/include')
    + '\nsys_include_dir=' + str(sysroot / 'usr/include/aarch64-linux-android')
    + '\ncc_dir=' + str(crt)
    + '\ncrt_dir=' + str(crt)
    + '\nmsvc_lib_dir=\nkernel32_lib_dir=\ndarwin_sdk_dir=\n'
)
out = BUILD / 'out/libluma_vt_jni.so'
out.parent.mkdir(exist_ok=True)
subprocess.run([
    str(zig), 'build-lib', '-dynamic', '-lc', '-ljnigraphics',
    '-O', 'ReleaseSafe', '-target', 'aarch64-linux-android',
    '-z', 'max-page-size=16384',
    '--libc', str(libc),
    f'-DLUMA_VTD_ABI_ID="{ABI_ID}"',
    '-I', str(android_prefix / 'include'),
    '-I', str(sysroot / 'usr/include'),
    '-L', str(crt),
    '-femit-bin=' + str(out),
    str(HERE / 'jni/luma_vt_jni.c'),
    str(android_prefix / 'lib/libghostty-vt.a'),
], env=env, check=True)
package = HERE / 'jniLibs/arm64-v8a/libluma_vt_jni.so'
package.parent.mkdir(parents=True, exist_ok=True)
tmp_jni = package.with_suffix('.so.tmp')
shutil.copy2(out, tmp_jni)
os.replace(tmp_jni, package)
print('Built and staged', package)

vtd_src = REPO / 'backend/root/luma_vtd.c'
if vtd_src.is_file():
    vtd_prefix = BUILD / f'ghostty-musl-{GHOSTTY_COMMIT}'
    run_zig_build('aarch64-linux-musl', vtd_prefix)
    vtd_out = BUILD / 'out/libluma_vtd.so'
    subprocess.run([
        str(zig), 'cc', '-target', 'aarch64-linux-musl', '-O2', '-fPIE',
        '-Wall', '-Wextra', '-Werror',
        '-Wl,-z,max-page-size=16384', '-Wl,-z,noexecstack', '-Wl,--gc-sections', '-Wl,-s',
        f'-DLUMA_VTD_ABI_ID="{ABI_ID}"',
        '-I', str(vtd_prefix / 'include'),
        str(vtd_src),
        str(vtd_prefix / 'lib/libghostty-vt.a'),
        '-o', str(vtd_out),
    ], env=env, check=True)
    data = vtd_out.read_bytes()
    if len(data) < 0x40 or data[:4] != b'\x7fELF' or data[4] != 2 or data[5] != 1 or struct.unpack_from('<HH', data, 16) != (3, 183):
        raise SystemExit('libluma_vtd.so must be AArch64 ELF64 PIE')
    phoff = struct.unpack_from('<Q', data, 32)[0]
    phentsize, phnum = struct.unpack_from('<HH', data, 54)
    loads = 0
    for i in range(phnum):
        p_type, p_flags, _off, _va, _pa, _fs, _ms, p_align = struct.unpack_from('<IIQQQQQQ', data, phoff + i * phentsize)
        if p_type == 3:
            raise SystemExit('libluma_vtd.so must be statically linked')
        if p_type == 1:
            loads += 1
            if p_align < 0x4000:
                raise SystemExit('libluma_vtd.so PT_LOAD align < 16KB')
        if p_type == 0x6474E551 and (p_flags & 1):
            raise SystemExit('libluma_vtd.so GNU_STACK executable')
    if loads == 0:
        raise SystemExit('libluma_vtd.so has no PT_LOAD')
    vtd_pkg = REPO / 'runtime/root/src/main/jniLibs/arm64-v8a/libluma_vtd.so'
    vtd_pkg.parent.mkdir(parents=True, exist_ok=True)
    tmp_vtd = vtd_pkg.with_suffix('.so.tmp')
    shutil.copy2(vtd_out, tmp_vtd)
    os.chmod(tmp_vtd, 0o755)
    os.replace(tmp_vtd, vtd_pkg)
    print('Built and staged', vtd_pkg, 'abi', ABI_ID)
