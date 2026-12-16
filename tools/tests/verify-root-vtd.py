#!/usr/bin/env python3
from pathlib import Path
import argparse
import json
import os
import socket
import struct
import subprocess
import tempfile
import time
import uuid

REPO = Path(__file__).resolve().parents[2]
DEFAULT_BIN = REPO / 'runtime/root/src/main/jniLibs/arm64-v8a/libluma_vtd.so'

FRAME_HELLO = 0x01
FRAME_HELLO_OK = 0x02
FRAME_CREATE = 0x03
FRAME_ATTACH = 0x04
FRAME_ATTACH_META = 0x05
FRAME_SNAP_CHUNK = 0x06
FRAME_SNAP_END = 0x07
FRAME_STREAM_EVT = 0x08
FRAME_INPUT = 0x09
FRAME_RESIZE_REQ = 0x0A
FRAME_APPEARANCE_REQ = 0x0B
FRAME_RESNAP_REQUIRED = 0x0C
FRAME_SCROLL_REQ = 0x0D
FRAME_CREATED = 0x0F
FRAME_ERROR = 0x10
FRAME_CLOSE = 0x14
FRAME_CLOSED = 0x15
EVT_BYTES = 1
EVT_RESIZE_APPLIED = 2


def pack_frame(ftype, payload=b'', flags=0):
    if isinstance(payload, dict):
        payload = json.dumps(payload, separators=(',', ':')).encode()
    return struct.pack('<BBI', ftype, flags, len(payload)) + payload


def recv_exact(sock, n):
    out = bytearray()
    while len(out) < n:
        chunk = sock.recv(n - len(out))
        if not chunk:
            raise EOFError('socket closed')
        out.extend(chunk)
    return bytes(out)


def read_frame(sock, timeout=5.0):
    sock.settimeout(timeout)
    hdr = recv_exact(sock, 6)
    ftype, flags, plen = struct.unpack('<BBI', hdr)
    payload = recv_exact(sock, plen) if plen else b''
    return ftype, flags, payload


def connect_abstract(name):
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(5.0)
    s.connect('\0' + name)
    return s


def read_snapshot(sock):
    ftype, _, payload = read_frame(sock)
    assert ftype == FRAME_ATTACH_META, f'expected ATTACH_META got {ftype}'
    meta = json.loads(payload.decode())
    chunks = bytearray()
    while True:
        ft, _, pl = read_frame(sock)
        if ft == FRAME_SNAP_CHUNK:
            chunks.extend(pl)
        elif ft == FRAME_SNAP_END:
            return meta, bytes(chunks)
        else:
            raise AssertionError(f'unexpected frame during snapshot: {ft}')


def run_suite(binary_path):
    abi = subprocess.check_output([str(binary_path), '--abi'], text=True).strip()
    assert abi, 'empty abi'
    token = (uuid.uuid4().hex + uuid.uuid4().hex)[:64]
    sock_name = 'luma.test.vtd.' + uuid.uuid4().hex[:12]
    with tempfile.TemporaryDirectory(prefix='luma-vtd-test-') as td:
        token_path = Path(td) / 'token'
        token_path.write_text(token)
        os.chmod(token_path, 0o600)
        env = os.environ.copy()
        env['MALLOC_PERTURB_'] = '222'
        proc = subprocess.Popen(
            [str(binary_path), '--socket', sock_name, '--uid', str(os.getuid()),
             '--token-file', str(token_path), '--live-out-cap-kb', '64', '--idle-compress-ms', '100'],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, env=env,
        )
        try:
            for _ in range(50):
                if proc.poll() is not None:
                    raise RuntimeError(proc.stderr.read().decode())
                try:
                    probe = connect_abstract(sock_name)
                    probe.close()
                    break
                except OSError:
                    time.sleep(0.05)
            else:
                raise RuntimeError('vtd failed to bind socket')

            for i in range(10):
                bad = connect_abstract(sock_name)
                bad.sendall(
                    pack_frame(FRAME_CREATE, {'id': 'a' * 32, 'name': 'x', 'script': 'echo hi'})
                    + pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'control'})
                )
                try:
                    bad.settimeout(1.0)
                    assert bad.recv(64) == b''
                except (ConnectionResetError, BrokenPipeError):
                    pass
                finally:
                    bad.close()

            for i in range(10):
                bad = connect_abstract(sock_name)
                bad.sendall(
                    pack_frame(FRAME_HELLO, {'token': '0' * 64, 'proto': 4, 'abiId': abi, 'role': 'control'})
                    + pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'control'})
                )
                try:
                    bad.settimeout(1.0)
                    assert bad.recv(64) == b''
                except (ConnectionResetError, BrokenPipeError):
                    pass
                finally:
                    bad.close()

            assert proc.poll() is None, 'daemon crashed on malformed/bad-auth frames'

            ctrl = connect_abstract(sock_name)
            ctrl.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'control'}))
            ft, _, pl = read_frame(ctrl)
            assert ft == FRAME_HELLO_OK
            hobj = json.loads(pl.decode())
            assert hobj['abiMatch'] is True and hobj['proto'] == 4

            missing_att = connect_abstract(sock_name)
            missing_att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
            ft, _, _ = read_frame(missing_att)
            assert ft == FRAME_HELLO_OK
            missing_att.sendall(pack_frame(FRAME_ATTACH, {'id': 'f' * 32, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24}))
            ft, _, _ = read_frame(missing_att)
            assert ft == FRAME_ERROR
            missing_att.close()

            wid = uuid.uuid4().hex
            ctrl.sendall(pack_frame(FRAME_CREATE, {
                'request': 1, 'id': wid, 'name': 'W1',
                'script': 'stty -echo; printf "READY_LINE\\n"; while IFS= read -r l; do printf "ECHO:%s\\n" "$l"; done',
                'size': [80, 24, 12, 24],
            }))
            ft, _, pl = read_frame(ctrl)
            assert ft == FRAME_CREATED
            time.sleep(0.15)

            att = connect_abstract(sock_name)
            att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
            ft, _, _ = read_frame(att)
            assert ft == FRAME_HELLO_OK
            att.sendall(pack_frame(FRAME_ATTACH, {'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24}))
            meta, snap = read_snapshot(att)
            assert meta['snapMode'] == 'ghostsnp' and len(snap) > 0
            expected = meta['snapshotNext']

            att.sendall(pack_frame(FRAME_RESIZE_REQ, struct.pack('<IHHHH', 1, 90, 28, 12, 24)))
            att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + b'ping\n'))
            saw_resize = False
            saw_echo = bytearray()
            deadline = time.monotonic() + 4.0
            while time.monotonic() < deadline and not (saw_resize and b'ECHO:ping' in saw_echo):
                ft, _, pl = read_frame(att, timeout=2.0)
                if ft == FRAME_STREAM_EVT:
                    gen, start_seq, kind = struct.unpack_from('<IQB', pl, 0)
                    assert gen == 1 and start_seq == expected, f'seq mismatch {start_seq} != {expected}'
                    body = pl[13:]
                    if kind == EVT_BYTES:
                        expected += len(body)
                        saw_echo.extend(body)
                    elif kind == EVT_RESIZE_APPLIED:
                        expected += 1
                        saw_resize = True
            assert saw_resize and b'ECHO:ping' in saw_echo

            slow = connect_abstract(sock_name)
            slow.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
            ft, _, _ = read_frame(slow)
            assert ft == FRAME_HELLO_OK
            slow.sendall(pack_frame(FRAME_ATTACH, {'id': wid, 'attachGen': 2, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24}))
            _, _ = read_snapshot(slow)
            burst = b''.join(pack_frame(FRAME_RESIZE_REQ, struct.pack('<IHHHH', 2, 70 + (k % 20), 24, 12, 24)) for k in range(5000))
            try:
                slow.sendall(burst)
            except OSError:
                pass
            time.sleep(0.1)
            slow.close()
            assert proc.poll() is None, 'daemon crashed during slow-client resize burst'

            compat = connect_abstract(sock_name)
            compat.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': 'older-abi', 'role': 'attach'}))
            ft, _, pl = read_frame(compat)
            assert ft == FRAME_HELLO_OK and json.loads(pl.decode())['abiMatch'] is False
            compat.sendall(pack_frame(FRAME_ATTACH, {'id': wid, 'attachGen': 3, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'compatMode': 'vt_formatter'}))
            cmeta, csnap = read_snapshot(compat)
            assert cmeta['snapMode'] == 'vt_formatter' and b'ECHO:ping' in csnap
            compat.close()

            att.close()
            ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': 2, 'id': wid}))
            deadline = time.monotonic() + 5.0
            closed_ok = False
            while time.monotonic() < deadline:
                ft, _, pl = read_frame(ctrl, timeout=3.0)
                if ft == FRAME_CLOSED and json.loads(pl.decode()).get('id') == wid:
                    closed_ok = True
                    break
            assert closed_ok
            ctrl.close()
            assert proc.poll() is None
            print(f'PASS luma_vtd protocol/auth/UAF/slow-resize/compat checks ({binary_path.name}, abi={abi})')
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=3)
            err = proc.stderr.read().decode(errors='replace').strip()
            if err:
                raise AssertionError('unexpected daemon stderr: ' + err)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--binary', type=Path, default=DEFAULT_BIN)
    args = parser.parse_args()
    run_suite(args.binary.resolve())


if __name__ == '__main__':
    main()
