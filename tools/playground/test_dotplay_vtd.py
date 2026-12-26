#!/usr/bin/env python3
from contextlib import contextmanager
from pathlib import Path
import base64
import json
import os
import re
import shlex
import socket
import struct
import subprocess
import tempfile
import time
import uuid

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
DAEMON = REPO / "runtime/root/src/main/jniLibs/arm64-v8a/libluma_vtd.so"
PLAYER = HERE / "luma_dotplay.py"
C_PLAYER = HERE / "build" / "luma-dotplay"
VIDEO = HERE / "build" / "dotplay-e2e.mkv"


def pack(frame_type, payload=b""):
    if isinstance(payload, dict):
        payload = json.dumps(payload, separators=(",", ":")).encode()
    return struct.pack("<BBI", frame_type, 0, len(payload)) + payload


def receive_exact(sock, size):
    data = bytearray()
    while len(data) < size:
        chunk = sock.recv(size - len(data))
        if not chunk:
            raise EOFError("socket closed")
        data.extend(chunk)
    return bytes(data)


def receive_frame(sock):
    frame_type, flags, size = struct.unpack("<BBI", receive_exact(sock, 6))
    return frame_type, flags, receive_exact(sock, size) if size else b""


def connect(socket_name, token, abi, role):
    sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    sock.settimeout(5.0)
    try:
        sock.connect("\0" + socket_name)
    except OSError:
        sock.close()
        raise
    sock.sendall(pack(1, {"token": token, "proto": 4, "abiId": abi, "role": role}))
    assert receive_frame(sock)[0] == 2
    return sock


def attach(socket_name, token, abi, window_id, generation, ui=False):
    sock = connect(socket_name, token, abi, "attach")
    sock.sendall(pack(4, {
        "id": window_id,
        "attachGen": generation,
        "uiAck": int(ui),
        "cols": 80,
        "rows": 24,
        "cw": 8,
        "ch": 15,
    }))
    frame_type, _, payload = receive_frame(sock)
    assert frame_type == 5
    assert json.loads(payload)["snapMode"] == "ghostsnp"
    snapshot = bytearray()
    while True:
        frame_type, _, payload = receive_frame(sock)
        if frame_type == 6:
            snapshot.extend(payload)
        elif frame_type == 7:
            return sock, bytes(snapshot)
        else:
            raise AssertionError(f"unexpected frame {frame_type}")


def create_window(control, window_id, script):
    control.sendall(pack(3, {
        "request": 1,
        "id": window_id,
        "name": "DOTPLAY",
        "script": shlex.join(["bash", "--noprofile", "--norc", "-c", script]),
        "size": [80, 24, 8, 15],
    }))
    assert receive_frame(control)[0] == 0x0F


def wait_file(path, timeout=8.0):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.exists():
            return path.read_text()
        time.sleep(0.05)
    raise AssertionError(f"timed out waiting for {path}")


@contextmanager
def daemon():
    token = (uuid.uuid4().hex + uuid.uuid4().hex)[:64]
    socket_name = "luma.dotplay." + uuid.uuid4().hex[:12]
    abi = subprocess.check_output([str(DAEMON), "--abi"], text=True).strip()
    with tempfile.TemporaryDirectory(prefix="dotplay-vtd-") as temp:
        root = Path(temp)
        token_path = root / "token"
        token_path.write_text(token)
        token_path.chmod(0o600)
        process = subprocess.Popen([
            str(DAEMON), "--socket", socket_name, "--uid", str(os.getuid()),
            "--token-file", str(token_path),
        ], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
        control = None
        try:
            deadline = time.monotonic() + 3.0
            while time.monotonic() < deadline:
                try:
                    control = connect(socket_name, token, abi, "control")
                    break
                except OSError:
                    time.sleep(0.03)
            if control is None:
                raise AssertionError("daemon did not start")
            yield root, socket_name, token, abi, control
        finally:
            if control is not None:
                control.close()
            process.terminate()
            try:
                process.wait(timeout=3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=3)
            if process.returncode not in (0, -15):
                print(process.stderr.read().decode("utf-8", "replace"))
            process.stderr.close()


def make_video():
    VIDEO.parent.mkdir(exist_ok=True)
    if VIDEO.exists():
        return
    command = [
        "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
        "-f", "rawvideo", "-pix_fmt", "rgb24", "-s", "32x18", "-r", "30",
        "-i", "pipe:0", "-an", "-c:v", "ffv1", "-level", "3", "-g", "1",
        "-pix_fmt", "bgr0", str(VIDEO),
    ]
    process = subprocess.Popen(command, stdin=subprocess.PIPE)
    try:
        for index in range(90):
            color = (255, 0, 0) if index < 45 else (0, 0, 255)
            process.stdin.write(bytes(color) * (32 * 18))
        process.stdin.close()
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()


def natural_playback():
    with daemon() as (root, socket_name, token, abi, control):
        status = root / "status"
        script = (
            f"python3 {shlex.quote(str(PLAYER))} {shlex.quote(str(VIDEO))} "
            f"-w 4 --fps 30 --duration 3; rc=$?; "
            f"printf 'DOTPLAY_RC=%s\\n' \"$rc\"; printf '%s' \"$rc\" > {shlex.quote(str(status))}"
        )
        window_id = uuid.uuid4().hex
        create_window(control, window_id, script)
        assert wait_file(status) == "0"
        attachment, snapshot = attach(socket_name, token, abi, window_id, 2)
        attachment.close()
        blue = re.search(rb"(?:[\x00-\x03]{2}\xff){32}", snapshot)
        assert blue, "final blue native RGB frame is absent from GHOSTSNP"
        assert b"DOTPLAY_RC=0" in snapshot
        print("PASS real luma-vtd natural playback, DA1 flow control and final-frame snapshot")


def interrupted_playback():
    with daemon() as (root, socket_name, token, abi, control):
        status = root / "status"
        termios_path = root / "termios"
        residual = root / "residual"
        script = (
            f"python3 {shlex.quote(str(PLAYER))} {shlex.quote(str(VIDEO))} "
            f"-w 4 --fps 30 --duration 30 --loop; rc=$?; "
            f"stty -a > {shlex.quote(str(termios_path))}; "
            f"IFS= read -r -t 0.05 -N 1 left; printf '%s' \"${{#left}}\" > {shlex.quote(str(residual))}; "
            f"printf '%s' \"$rc\" > {shlex.quote(str(status))}; "
            f"printf 'DOTPLAY_INT_RC=%s\\n' \"$rc\""
        )
        window_id = uuid.uuid4().hex
        create_window(control, window_id, script)
        time.sleep(0.8)
        attachment, _ = attach(socket_name, token, abi, window_id, 1)
        attachment.sendall(pack(9, struct.pack("<I", 1) + b"\x03"))
        attachment.close()
        assert wait_file(status) == "130"
        assert wait_file(residual) == "0"
        flags = set(re.split(r"[\s;]+", termios_path.read_text()))
        assert "echo" in flags and "icanon" in flags
        assert "-echo" not in flags and "-icanon" not in flags
        attachment, snapshot = attach(socket_name, token, abi, window_id, 2)
        attachment.close()
        assert re.search(
            rb"(?:[\x00-\x03]{2}\xff){32}|(?:\xff[\x00-\x03]{2}){32}", snapshot
        )
        assert b"DOTPLAY_INT_RC=130" in snapshot
        print("PASS real luma-vtd SIGINT, preserved frame, restored termios and empty input")


def resumed_playback():
    with daemon() as (root, socket_name, token, abi, control):
        status = root / "status"
        start = root / "go"
        script = (
            f"while [ ! -f {start} ]; do sleep 0.02; done; "
            f"python3 {shlex.quote(str(PLAYER))} {shlex.quote(str(VIDEO))} -L --fps 10 --duration 2; "
            f"printf '%s' \"$?\" > {status}"
        )
        window_id = uuid.uuid4().hex
        create_window(control, window_id, script)
        a, _ = attach(socket_name, token, abi, window_id, 1, True)
        start.touch()
        buf = bytearray()
        marker = re.compile(rb'\x1b_Lv=1,a=k,i=([0-9]+)\x1b\\')
        def more():
            ft, _, pl = receive_frame(a)
            assert ft == 8, ft
            if pl[12] == 1:
                buf.extend(pl[13:])
        while b"a=o,m=landscape" not in buf:
            more()
        a.sendall(pack(10, struct.pack("<IHHHHH",1, 120, 30, 10, 20, 1200)))
        while len(marker.findall(buf)) < 2:
            more()
        assert b'a=t,i=1,c=103,r=29,' in buf, bytes(buf[:190])
        last = marker.findall(buf)[-1]
        a.close()
        time.sleep(.75)
        assert not status.exists()
        a, _ = attach(socket_name, token, abi, window_id, 2, True)
        buf.clear()
        seen = []
        while b'a=o,m=auto' not in buf:
            more()
            for m in list(marker.finditer(buf))[len(seen):]:
                seen.append(m[1])
                a.sendall(pack(9, struct.pack("<I", 2) + m[0]))
        assert seen[0] == last and len(seen) > 2 and b'a=f,i=1' in buf
        assert wait_file(status) == "0"
        a.close()
        print("PASS -L resizes before frame 1, UI fences survive disconnect, a=f resumes and auto unlocks")


def alt_screen_playback():
    with daemon() as (root, socket_name, token, abi, control):
        status = root / "status"
        start = root / "go"
        script = (
            f"while [ ! -f {start} ]; do sleep 0.02; done; "
            f"python3 {shlex.quote(str(PLAYER))} {shlex.quote(str(VIDEO))} "
            f"--alt --fps 30 --duration 0.5; "
            f"printf '%s' \"$?\" > {shlex.quote(str(status))}"
        )
        window_id = uuid.uuid4().hex
        create_window(control, window_id, script)
        a, _ = attach(socket_name, token, abi, window_id, 1, True)
        a.sendall(pack(10, struct.pack("<IHHHHH", 1, 100, 24, 8, 15, 800)))
        start.touch()
        buf = bytearray()
        marker = re.compile(rb"\x1b_Lv=1,a=k,i=([0-9]+)\x1b\\")
        seen = 0
        deadline = time.monotonic() + 8.0
        while b"\x1b[0m\x1b[?1049l" not in buf and time.monotonic() < deadline:
            ft, _, pl = receive_frame(a)
            assert ft == 8, ft
            if pl[12] == 1:
                buf.extend(pl[13:])
                matches = list(marker.finditer(buf))
                for m in matches[seen:]:
                    a.sendall(pack(9, struct.pack("<I", 1) + m[0]))
                seen = len(matches)
        assert wait_file(status) == "0"
        a.close()
        assert b"\x1b[?1049h\x1b[48;2;0;0;0m\x1b[2J\x1b[H" in buf
        assert b"\x1b[?1000h\x1b[?1006h" in buf
        assert b"\x1b[?1006l\x1b[?1000l\x1b[0m\x1b[?1049l\x1b[39m\x1b[?25h" in buf
        if b",C=1," in buf:

            assert b"\x1b[1;8H\x1b_Lv=1,a=t,i=1,c=85,r=24," in buf
        print("PASS real luma-vtd --alt centered black-curtain playback and clean restore")


def _run_vtd_ui_capture(script, cols=80, rows=24, timeout=10.0):
    with daemon() as (root, socket_name, token, abi, control):
        status = root / "status"
        start = root / "go"
        wrapped = (
            f"while [ ! -f {shlex.quote(str(start))} ]; do sleep 0.02; done; "
            f"{script}; rc=$?; printf '%s' \"$rc\" > {shlex.quote(str(status))}"
        )
        window_id = uuid.uuid4().hex
        create_window(control, window_id, wrapped)
        a, _ = attach(socket_name, token, abi, window_id, 1, True)
        a.sendall(pack(10, struct.pack("<IHHHHH", 1, cols, rows, 8, 15, cols * 8)))
        start.touch()
        buf = bytearray()
        marker = re.compile(rb"\x1b_Lv=1,a=k,i=([0-9]+)\x1b\\")
        seen = 0
        deadline = time.monotonic() + timeout
        a.settimeout(0.2)
        try:
            while time.monotonic() < deadline:
                try:
                    ft, _, pl = receive_frame(a)
                except socket.timeout:
                    if status.exists():
                        break
                    continue
                if ft == 8 and len(pl) > 13 and pl[12] == 1:
                    buf.extend(pl[13:])
                    matches = list(marker.finditer(buf))
                    for m in matches[seen:]:
                        a.sendall(pack(9, struct.pack("<I", 1) + m[0]))
                    seen = len(matches)
                if status.exists() and b"\x1b[?25h" in buf:
                    break
        finally:
            a.close()
        return wait_file(status), bytes(buf)


def braille_ink_vtd_playback():
    cmd_py = (
        f"python3 {shlex.quote(str(PLAYER))} {shlex.quote(str(VIDEO))} "
        f"-m braille -w 8 --fps 30 --duration 0.2 --gamma 1.0 --no-zlib"
    )
    rc_py, buf_py = _run_vtd_ui_capture(cmd_py)
    assert rc_py == "0", rc_py
    assert b",a=p,i=1,c=8," in buf_py, "Python braille missing a=p"
    assert b"\xe2\xa3\xbf" in buf_py, "Python braille missing UTF-8 braille glyph"
    for forbidden in (b",b=", b",d=", b",h=", b",e="):
        assert forbidden not in buf_py

    if C_PLAYER.exists():
        cmd_c = (
            f"{shlex.quote(str(C_PLAYER))} {shlex.quote(str(VIDEO))} "
            f"-m braille -w 8 --fps 30 --duration 0.2 --gamma 1.0 --no-zlib"
        )
        rc_c, buf_c = _run_vtd_ui_capture(cmd_c)
        assert rc_c == "0", rc_c
        assert b",a=p,i=1,c=8," in buf_c, "C braille missing a=p"

        def norm(b):
            s = b[b.index(b"\x1b[?25l") : b.rindex(b"\x1b[?25h") + 6]
            return re.sub(rb"\x1b_Lv=1,a=k,i=\d+\x1b\\", b"", s)
        assert norm(buf_c) == norm(buf_py), "C vs Python braille VTD frame bytes differ!"
    print("PASS real luma-vtd -m braille (p=1, a=p, byte-exact C vs Python)")


def pipe_and_rotation_vtd_playback():
    with tempfile.TemporaryDirectory(prefix="dotplay-vtd-media-") as tmp:
        raw_mp4 = Path(tmp) / "raw.mp4"
        rot_mp4 = Path(tmp) / "rot90.mp4"
        subprocess.check_call([
            "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
            "-f", "lavfi", "-i", "color=red:s=64x36:r=10:d=0.2",
            "-vf", "drawbox=x=0:y=0:w=32:h=36:color=blue:t=fill",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", str(raw_mp4),
        ])
        subprocess.check_call([
            "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
            "-display_rotation", "90", "-i", str(raw_mp4), "-c", "copy", str(rot_mp4),
        ])
        exe = shlex.quote(str(C_PLAYER)) if C_PLAYER.exists() else f"python3 {shlex.quote(str(PLAYER))}"

        rc_rot, buf_rot = _run_vtd_ui_capture(
            f"{exe} {shlex.quote(str(rot_mp4))} --fps 20 --no-zlib"
        )
        assert rc_rot == "0", rc_rot
        m = re.search(rb"a=t,i=1,c=(\d+),r=(\d+),", buf_rot)
        assert m, "rotated video did not emit a=t"
        c, r = int(m.group(1)), int(m.group(2))
        assert c < 2 * r, f"expected portrait grid for 90-deg video, got {c}x{r}"


        raw_file = Path(tmp) / "frames.rgb"
        raw_file.write_bytes(bytes((40, 200, 90)) * (16 * 16) * 3)
        rc_pipe, buf_pipe = _run_vtd_ui_capture(
            f"{exe} --pipe 16x16 -w 8 --fps 30 - < {shlex.quote(str(raw_file))}"
        )
        assert rc_pipe == "0", rc_pipe
        assert b"a=t,i=1,c=8,r=4," in buf_pipe, "pipe mode did not probe /dev/tty for native a=t!"
    print("PASS real luma-vtd rotated portrait MP4 + /dev/tty raw pipe mode")


def audio_vtd_playback():
    with tempfile.TemporaryDirectory(prefix="dotplay-vtd-av-") as tmp:
        av = Path(tmp) / "av.mp4"
        subprocess.check_call([
            "/usr/bin/ffmpeg", "-nostdin", "-v", "error", "-y",
            "-f", "lavfi", "-i", "testsrc2=s=64x36:r=15:d=0.4",
            "-f", "lavfi", "-i", "sine=frequency=440:sample_rate=48000:duration=0.4",
            "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-ac", "2", str(av),
        ])
        runners = [("PY", f"python3 {shlex.quote(str(PLAYER))}")]
        if C_PLAYER.exists():
            runners.append(("C", shlex.quote(str(C_PLAYER))))
        for label, exe in runners:
            rc, buf = _run_vtd_ui_capture(
                f"{exe} {shlex.quote(str(av))} -w 8 --fps 20 --volume 75"
            )
            assert rc == "0", (label, rc)
            assert b"a=a,o=open,i=1,r=48000,c=2,f=s16le,v=75" in buf, f"{label} missing audio open in VTD"
            assert b"a=a,o=data,i=1;" in buf, f"{label} missing audio data in VTD"
            assert b"a=a,o=close,i=1" in buf, f"{label} missing audio close in VTD"

            rc_low, low = _run_vtd_ui_capture(f"{exe} {shlex.quote(str(av))} -w 8 --fps 2")
            chunks = re.findall(rb"a=a,o=data,i=1;([A-Za-z0-9+/=]+)\x1b\\", low)
            seconds = sum(len(base64.b64decode(chunk)) for chunk in chunks) / 192000
            assert rc_low == "0" and seconds >= .39, (label, "missing low-fps tail", seconds)

            rc_no, buf_no = _run_vtd_ui_capture(
                f"{exe} {shlex.quote(str(av))} -w 8 --fps 20 --no-audio"
            )
            assert rc_no == "0", (label, rc_no)
            assert b"a=a," not in buf_no, f"{label} emitted a=a under --no-audio in VTD"
    print("PASS real luma-vtd audio a=a (open/data/close + low-fps EOF + --no-audio, C & Python)")


def main():
    make_video()
    natural_playback()
    resumed_playback()
    alt_screen_playback()
    interrupted_playback()
    braille_ink_vtd_playback()
    pipe_and_rotation_vtd_playback()
    audio_vtd_playback()
    print("DOTPLAY VTD CHECK OK")


if __name__ == "__main__":
    main()
