#!/usr/bin/env bash
set -euo pipefail
luma_project=$(cd "$(dirname "$0")/.." && pwd)
src="$luma_project/src/main/cpp/service-launch.c"
out_dir="$luma_project/src/main/jniLibs/arm64-v8a"
out="$out_dir/libluma_service_launch.so"
host_arch=$(uname -m)
cc_cmd=()
use_zig=0
resolve_zig_bin() {
    local candidate="$1"
    if [[ -d "$candidate" ]]; then
        echo "$candidate/zig"
    else
        echo "$candidate"
    fi
}
if [[ -n "${LUMA_MUSL_GCC:-}" ]]; then
    cc_cmd=("$LUMA_MUSL_GCC")
elif [[ -n "${LUMA_ZIG:-${ZIG:-}}" ]]; then
    zig_bin=$(resolve_zig_bin "${LUMA_ZIG:-${ZIG:-}}")
    cc_cmd=("$zig_bin" cc -target aarch64-linux-musl)
    use_zig=1
elif command -v aarch64-linux-musl-gcc >/dev/null 2>&1; then
    cc_cmd=(aarch64-linux-musl-gcc)
elif [[ "$host_arch" == "aarch64" ]] && [[ -x /usr/bin/musl-gcc ]]; then
    cc_cmd=(/usr/bin/musl-gcc)
elif [[ "$host_arch" == "aarch64" ]] && command -v musl-gcc >/dev/null 2>&1; then
    cc_cmd=(musl-gcc)
elif command -v zig >/dev/null 2>&1; then
    cc_cmd=(zig cc -target aarch64-linux-musl)
    use_zig=1
else
    echo "AArch64 musl compiler not found; install aarch64-linux-musl-gcc or set LUMA_ZIG (host musl-gcc is only valid on aarch64)" >&2
    exit 1
fi
if [[ ! -x "${cc_cmd[0]}" ]] && ! command -v "${cc_cmd[0]}" >/dev/null 2>&1; then
    echo "compiler not found: ${cc_cmd[0]}" >&2
    exit 1
fi
strip_bin="${LUMA_STRIP:-}"
if [[ -z "$strip_bin" && "$use_zig" -eq 0 ]]; then
    for candidate in aarch64-linux-musl-strip aarch64-linux-gnu-strip llvm-strip; do
        if command -v "$candidate" >/dev/null 2>&1; then
            strip_bin="$candidate"
            break
        fi
    done
    if [[ -z "$strip_bin" && "$host_arch" == "aarch64" ]] && command -v strip >/dev/null 2>&1; then
        strip_bin="strip"
    fi
fi
mkdir -p "$out_dir"
tmp="$out.$$.tmp"
trap 'rm -f "$tmp"' EXIT
common_flags=(
    -Os
    -ffunction-sections -fdata-sections
    -Wall -Wextra -Werror
    -fstack-protector-strong
    -D_FORTIFY_SOURCE=2
    -Wl,--gc-sections,-z,max-page-size=16384,-z,noexecstack,-z,relro,-z,now
)
if [[ "$use_zig" -eq 1 && -z "$strip_bin" ]]; then
    common_flags+=(-Wl,--strip-all)
fi
if "${cc_cmd[@]}" -static-pie -fPIE "${common_flags[@]}" "$src" -o "$tmp" 2>/dev/null; then
    :
else
    "${cc_cmd[@]}" -static "${common_flags[@]}" "$src" -o "$tmp"
fi
if [[ -n "$strip_bin" ]]; then
    "$strip_bin" "$tmp"
fi
python3 - "$tmp" <<'PY'
import pathlib, struct, sys

data = pathlib.Path(sys.argv[1]).read_bytes()
if len(data) < 0x40 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
    raise SystemExit("built service-launch binary is not a little-endian ELF64 file")
machine = struct.unpack_from("<H", data, 18)[0]
if machine != 183:
    raise SystemExit(f"built service-launch binary has wrong ELF machine {machine} (expected 183 / AArch64)")
phoff = struct.unpack_from("<Q", data, 32)[0]
phentsize, phnum = struct.unpack_from("<HH", data, 54)
if phentsize < 56 or phnum == 0 or phoff + phentsize * phnum > len(data):
    raise SystemExit("built service-launch binary has invalid ELF program headers")
loads = 0
for i in range(phnum):
    p_type, p_flags, _off, _vaddr, _paddr, _filesz, _memsz, p_align = struct.unpack_from("<IIQQQQQQ", data, phoff + i * phentsize)
    if p_type == 3:
        raise SystemExit("built service-launch binary must be statically linked (found PT_INTERP)")
    if p_type == 1:
        loads += 1
        if p_align < 0x4000:
            raise SystemExit(f"built service-launch binary PT_LOAD alignment {hex(p_align)} < 0x4000")
    if p_type == 0x6474E551 and (p_flags & 1):
        raise SystemExit("built service-launch binary has executable GNU_STACK")
if loads == 0:
    raise SystemExit("built service-launch binary has no PT_LOAD segments")
PY
chmod 0755 "$tmp"
mv -f "$tmp" "$out"
trap - EXIT
