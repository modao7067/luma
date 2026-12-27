#!/usr/bin/env python3
import argparse
from pathlib import Path
import shutil
import subprocess
import tempfile

REPO = Path(__file__).resolve().parents[1]
PLAYGROUND = REPO / "tools" / "playground"
NATIVE = PLAYGROUND / "native"
ASSETS = REPO / "apps" / "gui" / "app" / "src" / "main" / "assets" / "dots"
EXAMPLES = (
    "dots-knead",
    "dots-pet-next",
    "dots-ripple",
    "dots-life",
    "dots-sand",
    "luma-dotplay",
)


def build_all(zig_bin: str) -> None:
    sdk_out = ASSETS / "sdk"
    ex_out = ASSETS / "examples"
    sdk_out.mkdir(parents=True, exist_ok=True)
    ex_out.mkdir(parents=True, exist_ok=True)
    shutil.copy2(PLAYGROUND / "lumadots.py", sdk_out / "lumadots.py")
    shutil.copy2(PLAYGROUND / "luma_dotplay.py", sdk_out / "luma_dotplay.py")
    cflags = [
        "-target", "aarch64-linux-musl",
        "-std=c17", "-Os", "-s",
        "-D_GNU_SOURCE",
        "-DLUMADOTS_NO_ZLIB",
        "-DLUMADOTS_NO_DLOPEN",
        f"-ffile-prefix-map={NATIVE}=.",
        f"-fdebug-prefix-map={NATIVE}=.",
    ]
    with tempfile.TemporaryDirectory(prefix="luma-dots-build-") as tmp:
        tmp_dir = Path(tmp)
        core_obj = tmp_dir / "lumadots_core.o"
        img_obj = tmp_dir / "lumadots_img.o"
        subprocess.run([zig_bin, "cc", *cflags, "-c", str(NATIVE / "lumadots_core.c"), "-o", str(core_obj)], check=True)
        subprocess.run([zig_bin, "cc", *cflags, "-c", str(NATIVE / "lumadots_img.c"), "-o", str(img_obj)], check=True)
        for name in EXAMPLES:
            src = NATIVE / (name.replace("-", "_") + ".c")
            out = ex_out / name
            subprocess.run(
                [zig_bin, "cc", *cflags, "-static", str(src), str(core_obj), str(img_obj), "-lm", "-lpthread", "-o", str(out)],
                check=True,
            )
            out.chmod(0o755)
    print(f"BUILT {len(EXAMPLES)} static ARM64 musl examples + synced Python SDK into {ASSETS}")


def main() -> int:
    parser = argparse.ArgumentParser(description="Sync Python SDK and build static ARM64 musl examples into GUI assets")
    parser.add_argument("--zig", default="zig", help="Path to Zig compiler binary")
    args = parser.parse_args()
    build_all(args.zig)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
