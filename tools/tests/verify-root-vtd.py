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
FRAME_EXIT_EVT = 0x16
EVT_BYTES = 1
EVT_RESIZE_APPLIED = 2
EVT_EXIT = 4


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


def verify_grid_size(ctrl, sock_name, token, abi, folder):
    wid = uuid.uuid4().hex
    capture = Path(folder) / 'grid'
    script = """
import fcntl, struct, sys, termios
with open(sys.argv[1], 'a') as out:
    for _ in range(4):
        print(*struct.unpack('HHHH', fcntl.ioctl(0, termios.TIOCGWINSZ, bytes(8))), file=out, flush=True)
        input()
"""
    import shlex
    ctrl.sendall(pack_frame(FRAME_CREATE, {
        'request': 73, 'id': wid, 'name': 'Grid',
        'script': shlex.join(['python3', '-c', script, str(capture)]),
        'size': [105, 20, 8, 15], 'pixelWidth': 788,
    }))
    assert read_frame(ctrl)[0] == FRAME_CREATED

    def expect(index, size):
        for _ in range(150):
            lines = capture.read_text().splitlines() if capture.exists() else []
            if len(lines) > index:
                assert lines[index] == size, lines
                return
            time.sleep(0.02)
        raise AssertionError('PTY size unavailable')

    expect(0, '20 105 788 300')
    with connect_abstract(sock_name) as att:
        att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(att)[0] == FRAME_HELLO_OK
        att.sendall(pack_frame(FRAME_ATTACH, {'id': wid, 'attachGen': 1, 'cols': 106, 'rows': 20,
                                              'cw': 8, 'ch': 15, 'pixelWidth': 795}))
        read_snapshot(att)
        advance = pack_frame(FRAME_INPUT, struct.pack('<I', 1) + bytes([10]))
        att.sendall(advance)
        expect(1, '20 106 795 300')
        att.sendall(pack_frame(FRAME_RESIZE_REQ, struct.pack('<IHHHHH', 1, 64, 18, 13, 25, 800)) + advance)
        expect(2, '18 64 800 450')
        att.sendall(pack_frame(FRAME_RESIZE_REQ, struct.pack('<IHHHH', 1, 64, 18, 13, 25)) + advance)
        expect(3, '18 64 832 450')
    print('PASS fractional grid create, attach, resize and legacy PTY dimensions')


def verify_capability_filtering(ctrl, sock_name, token, abi, folder):
    import shlex
    wid = uuid.uuid4().hex
    out_path = Path(folder) / 'caps_state'
    script = r"""
import os, sys, tty
tty.setraw(0)
def report(tag, data):
    with open(sys.argv[1], 'w') as out:
        out.write(tag + ':' + data.decode('ascii', 'replace'))
def query():
    os.write(1, b'\x1b_Lv=1,a=q\x1b\\')
    buf = bytearray()
    while not buf.endswith(b'\x1b\\'):
        chunk = os.read(0, 256)
        if not chunk:
            break
        buf.extend(chunk)
    return bytes(buf)
report('detached', query())
os.read(0, 1)
report('legacy', query())
os.read(0, 1)
report('ui', query())
os.read(0, 1)
report('reverted', query())
"""
    ctrl.sendall(pack_frame(FRAME_CREATE, {
        'request': 77, 'id': wid, 'name': 'Caps',
        'script': shlex.join(['python3', '-c', script, str(out_path)]),
        'size': [80, 24, 12, 24],
    }))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CREATED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('Caps window creation timed out')

    def expect_prefix(prefix):
        for _ in range(250):
            if out_path.exists():
                text = out_path.read_text()
                if text.startswith(prefix + ':'):
                    return text[len(prefix) + 1:]
            time.sleep(0.02)
        raise AssertionError('timeout waiting for ' + prefix)

    def assert_legacy(reply):
        assert reply == '\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1\x1b\\', repr(reply)
        for stripped in ('T=1', 'H=1', 'A=1', 'S=1'):
            assert stripped not in reply, (stripped, reply)

    assert_legacy(expect_prefix('detached'))

    with connect_abstract(sock_name) as legacy_att:
        legacy_att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(legacy_att)[0] == FRAME_HELLO_OK
        legacy_att.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24,
        }))
        read_snapshot(legacy_att)
        legacy_att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + b'1'))
        assert_legacy(expect_prefix('legacy'))

    with connect_abstract(sock_name) as ui_att:
        ui_att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(ui_att)[0] == FRAME_HELLO_OK
        ui_att.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 2, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'uiAck': 1,
        }))
        read_snapshot(ui_att)
        ui_att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 2) + b'2'))
        ui_caps = expect_prefix('ui')
        for key in ('v=1', 'a=q', 'ok=1', 'l=2x4:1x2', 'f=1', 'z=1', 'o=1', 'k=1', 'C=1', 'b=1', 'h=1', 'e=1', 'r=1', 'y=1', 'p=1', 'T=1', 'H=1', 'A=1', 'S=1'):
            assert key in ui_caps, (key, ui_caps)

    with connect_abstract(sock_name) as rev_att:
        rev_att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(rev_att)[0] == FRAME_HELLO_OK
        rev_att.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 3, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24,
        }))
        read_snapshot(rev_att)
        rev_att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 3) + b'3'))
        assert_legacy(expect_prefix('reverted'))

    ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': 78, 'id': wid}))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CLOSED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('Caps window close timed out')
    print('PASS structured capability filtering across detached, legacy, uiAck, and reverted states')


def verify_io_apc_no_echo(ctrl, sock_name, token, abi, folder):
    import shlex
    wid = uuid.uuid4().hex
    out_path = Path(folder) / 'io_apc_state'
    script = r"""
import os, select, sys, tty
tty.setraw(0)
def save(tag, text):
    with open(sys.argv[1], 'w') as out:
        out.write(tag + ':' + text)
def send_all(buf):
    view = memoryview(buf)
    while view:
        n = os.write(1, view)
        view = view[n:]
def read_until_st():
    buf = bytearray()
    while not buf.endswith(b'\x1b\\'):
        r, _, _ = select.select([0], [], [], 3.0)
        if not r:
            break
        chunk = os.read(0, 4096)
        if not chunk:
            break
        buf.extend(chunk)
    return bytes(buf)
valid_packets = [
    b'\x1b_Lv=1,a=m,e=1\x1b\\',
    b'\x1b[?1049h\x1b_Lv=1,a=m,e=1\x1b\\\x1b[?1049l',
    b'\x1b_Lv=1,a=m,e=1\x1b\\\x1b[!p',
    b'\x1b_Lv=1,a=m,e=0\x1b\\',
    b'\x1b_Lv=1,a=v,d=0\x1b\\',
    b'\x1b_Lv=1,a=v,d=50\x1b\\',
    b'\x1b_Lv=1,a=v,d=200,s=255,k=4\x1b\\',
    b'\x1b_Lv=1,a=v,k=1,s=1,d=15\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=80\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=2,r=8000,c=1,f=s16le\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1;AAAA\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1,z=1;eJwDAAAAAAE=\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1,z=0;' + (b'A' * 90000) + b'\x1b\\',
    b'\x1b_Lv=1,a=a,o=pause,i=1\x1b\\',
    b'\x1b_Lv=1,a=a,o=resume,i=1\x1b\\',
    b'\x1b_Lv=1,a=a,o=flush,i=1\x1b\\',
    b'\x1b_Lv=1,a=a,o=vol,i=1,v=0\x1b\\',
    b'\x1b_Lv=1,a=a,o=vol,i=1,v=100\x1b\\',
    b'\x1b_Lv=1,a=a,o=close,i=1\x1b\\',
    b'\x1b_Lv=1,a=a,o=close,i=0\x1b\\',
    b'\x1b_Lv=1,a=s,c=120\x1b\\',
    b'\x1b_Lv=1,a=s,c=120,p=1\x1b\\',
    b'\x1b_Lv=1,a=s,p=1,c=168\x1b\\',
    b'\x1b_Lv=1,a=s,c=max\x1b\\',
    b'\x1b_Lv=1,a=s,d=1\x1b\\',
    b'\x1b_Lv=1,a=s,d=-2\x1b\\',
    b'\x1b[?1049h\x1b_Lv=1,a=s,c=120\x1b\\\x1b[?1049l',
    b'\x1b_Lv=1,a=s,c=120\x1b\\\x1b[!p',
    b'\x1b_Lv=1,a=s,c=0\x1b\\',
]
invalid_packets = [
    b'\x1b_Lv=1,a=m,e=2\x1b\\',
    b'\x1b_Lv=1,a=m,r=0\x1b\\',
    b'\x1b_Lv=1,a=m\x1b\\',
    b'\x1b_Lv=1,a=m,e=1,x=1\x1b\\',
    b'\x1b_Lv=1,a=v,d=0000000001\x1b\\',
    b'\x1b_Lv=1,a=v,d=201\x1b\\',
    b'\x1b_Lv=1,a=v,d=10,s=0\x1b\\',
    b'\x1b_Lv=1,a=v,d=10,s=256\x1b\\',
    b'\x1b_Lv=1,a=v,d=10,k=5\x1b\\',
    b'\x1b_Lv=1,a=v,s=128\x1b\\',
    b'\x1b_Lv=1,a=v,d=10,d=20\x1b\\',
    b'\x1b_Lv=1,a=v,d=10,x=1\x1b\\',
    b'\x1b_Lv=1,a=v,d=10;AAAA\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=0,r=48000,c=2,f=s16le\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=1,r=7999,c=2,f=s16le\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=1,r=48001,c=2,f=s16le\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=3,f=s16le\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=f32le\x1b\\',
    b'\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=101\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1;\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=0;AAAA\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1;!!!!\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1;abc\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1;A===\x1b\\',
    b'\x1b_Lv=1,a=a,o=data,i=1;' + (b'A' * 90004) + b'\x1b\\',
    b'\x1b_Lv=1,a=a,o=pause,i=0\x1b\\',
    b'\x1b_Lv=1,a=a,o=vol,i=1\x1b\\',
    b'\x1b_Lv=1,a=a,o=vol,i=1,v=101\x1b\\',
    b'\x1b_Lv=1,a=a,o=bogus,i=1\x1b\\',
    b'\x1b_Lv=1,a=s,c=15\x1b\\',
    b'\x1b_Lv=1,a=s,c=401\x1b\\',
    b'\x1b_Lv=1,a=s,d=0\x1b\\',
    b'\x1b_Lv=1,a=s,d=17\x1b\\',
    b'\x1b_Lv=1,a=s,c=120,p=2\x1b\\',
    b'\x1b_Lv=1,a=s,c=max,p=1\x1b\\',
    b'\x1b_Lv=1,a=s,d=1,p=1\x1b\\',
    b'\x1b_Lv=1,a=s,r=0\x1b\\',
]
def run_round(tag):
    for pkt in valid_packets + invalid_packets:
        send_all(pkt)
    send_all(b'\x1b_Lv=1,a=q\x1b\\')
    reply = read_until_st()
    extra = b''
    if select.select([0], [], [], 0.05)[0]:
        extra = os.read(0, 4096)
    save(tag, repr(reply) + '|' + repr(extra))
run_round('detached')
os.read(0, 1)
run_round('ui')
"""
    ctrl.sendall(pack_frame(FRAME_CREATE, {
        'request': 79, 'id': wid, 'name': 'IoApc',
        'script': shlex.join(['python3', '-c', script, str(out_path)]),
        'size': [80, 24, 12, 24],
    }))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CREATED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('IoApc window creation timed out')

    def expect_prefix(prefix):
        for _ in range(250):
            if out_path.exists():
                text = out_path.read_text()
                if text.startswith(prefix + ':'):
                    return text[len(prefix) + 1:]
            time.sleep(0.02)
        raise AssertionError('timeout waiting for ' + prefix)

    legacy_reply = b'\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1\x1b\\'
    full_reply = b'\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1,o=1,k=1,C=1,b=1,h=1,e=1,r=1,y=1,p=1,T=1,H=1,A=1,S=1\x1b\\'
    assert expect_prefix('detached') == repr(legacy_reply) + '|' + repr(b'')

    with connect_abstract(sock_name) as ui_att:
        ui_att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(ui_att)[0] == FRAME_HELLO_OK
        ui_att.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'uiAck': 1,
        }))
        read_snapshot(ui_att)
        ui_att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + b'1'))
        stream = bytearray()
        deadline = time.monotonic() + 5.0
        while time.monotonic() < deadline and b'\x1b_Lv=1,a=q\x1b\\' not in stream:
            ft, _, pl = read_frame(ui_att, timeout=2.0)
            if ft == FRAME_STREAM_EVT and len(pl) > 13 and pl[12] == EVT_BYTES:
                stream.extend(pl[13:])
        assert b'\x1b_Lv=1,a=m,e=1\x1b\\' in stream
        assert b'\x1b_Lv=1,a=v,d=200,s=255,k=4\x1b\\' in stream
        assert b'\x1b_Lv=1,a=a,o=open,i=1,r=48000,c=2,f=s16le,v=80\x1b\\' in stream
        assert b'\x1b_Lv=1,a=s,c=120\x1b\\' in stream
        assert b'\x1b_Lv=1,a=s,c=max\x1b\\' in stream
        assert expect_prefix('ui') == repr(full_reply) + '|' + repr(b'')

    ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': 80, 'id': wid}))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CLOSED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('IoApc window close timed out')
    print('PASS no-echo and validation for a=m, a=v, and a=a across detached and uiAck states')


def verify_ui_flow(ctrl, sock_name, token, abi, folder):
    import shlex
    wid = uuid.uuid4().hex
    path = Path(folder) / 'slow'
    script = r"""
import os,sys,tty,time,select
tty.setraw(0)
def save(state):
    open(sys.argv[1], 'w').write(state)
save('ready')
os.read(0,1)
os.write(1,b'\x1b_Lv=1,a=q\x1b\\')
caps = os.read(0,256)
assert b'o=1,k=1,C=1,b=1,h=1,e=1,r=1,y=1,p=1' in caps, caps
ack = b'\x1b_Lv=1,a=k,i=74\x1b\\'
os.write(1,ack)
assert not select.select([0],[],[],.1)[0]
save('started')
for i in range(1024):
    os.write(1,b'\x1b[0m'*1024)
save('done')
assert os.read(0,256) == ack
save('ok')
"""
    ctrl.sendall(pack_frame(FRAME_CREATE, {
        'request': 74, 'id': wid, 'name': 'Slow',
        'script': shlex.join(['python3', '-c', script, str(path)]),
        'size': [80, 24, 12, 24],
    }))
    assert read_frame(ctrl)[0] == FRAME_CREATED

    def expect(value):
        for _ in range(250):
            if path.exists() and path.read_text() == value:
                return
            time.sleep(.02)
        raise AssertionError(value)

    expect('ready')
    with connect_abstract(sock_name) as att:
        att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(att)[0] == FRAME_HELLO_OK
        att.sendall(pack_frame(FRAME_ATTACH, {'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24,
                                              'cw': 12, 'ch': 24, 'uiAck': 1}))
        meta, _ = read_snapshot(att)
        assert meta.get('uiAck') == 1
        att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + b'x'))
        expect('started')
        time.sleep(.35)
        assert path.read_text() == 'started'
        ack = b'\x1b_Lv=1,a=k,i=74\x1b\\'
        expected = b'\x1b_Lv=1,a=q\x1b\\' + ack + b'\x1b[0m' * 1048576
        stream = bytearray()
        while len(stream) < len(expected):
            ft, _, pl = read_frame(att)
            assert ft == FRAME_STREAM_EVT, (ft, pl[:60])
            if pl[12] == EVT_BYTES:
                stream.extend(pl[13:])
        assert stream == expected
        expect('done')
        att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + ack))
        expect('ok')
    print('PASS UI-only fence and 4 MiB lossless stalled-client resume at 64 KiB cap')


def read_proc_cpu_ticks(pid):
    data = Path(f'/proc/{pid}/stat').read_text()
    fields = data.split(') ', 1)[1].split()
    return int(fields[11]) + int(fields[12])


def verify_paused_hup_no_spin(ctrl, sock_name, token, abi, folder, vtd_pid):
    import shlex
    wid = uuid.uuid4().hex
    ready_file = Path(folder) / 'paused_hup_ready'
    written_file = Path(folder) / 'paused_hup_written'
    script = r"""
import os, select, sys, tty
tty.setraw(0)
with open(sys.argv[1], 'w') as out:
    out.write('ready')
os.read(0, 1)
os.set_blocking(1, False)
chunk = b'P' * 4096
total = 0
while True:
    _, w, _ = select.select([], [1], [], 0.25)
    if not w:
        break
    try:
        n = os.write(1, chunk)
    except BlockingIOError:
        break
    if n <= 0:
        break
    total += n
    if total >= 16 * 1024 * 1024:
        break
with open(sys.argv[2], 'w') as out:
    out.write(str(total))
os._exit(7)
"""
    ctrl.sendall(pack_frame(FRAME_CREATE, {
        'request': 75, 'id': wid, 'name': 'PausedHup',
        'script': shlex.join(['python3', '-c', script, str(ready_file), str(written_file)]),
        'size': [80, 24, 12, 24],
    }))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CREATED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('PausedHup window creation timed out')

    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline and not ready_file.exists():
        time.sleep(0.02)
    assert ready_file.exists(), 'PausedHup child never became ready'

    with connect_abstract(sock_name) as att:
        att.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8192)
        att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(att)[0] == FRAME_HELLO_OK
        att.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'uiAck': 1,
        }))
        meta, _ = read_snapshot(att)
        assert meta.get('uiAck') == 1
        expected_seq = meta['snapshotNext']
        att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + b'g'))

        saw_ctrl_exit = False
        deadline = time.monotonic() + 8.0
        while time.monotonic() < deadline and not saw_ctrl_exit:
            ft, _, pl = read_frame(ctrl, timeout=4.0)
            if ft == FRAME_EXIT_EVT:
                eobj = json.loads(pl.decode())
                if eobj.get('id') == wid:
                    assert eobj.get('exit') == 7, eobj
                    saw_ctrl_exit = True
        assert saw_ctrl_exit and written_file.exists(), 'paused child did not exit with code 7'
        total_written = int(written_file.read_text().strip())
        assert total_written > 0

        time.sleep(0.05)
        ticks_before = read_proc_cpu_ticks(vtd_pid)
        time.sleep(0.45)
        ticks_after = read_proc_cpu_ticks(vtd_pid)
        clk_tck = os.sysconf('SC_CLK_TCK')
        cpu_ms = (ticks_after - ticks_before) * 1000.0 / clk_tck
        assert cpu_ms < 80.0, f'luma-vtd spun CPU during paused EPOLLHUP: {cpu_ms:.1f}ms in 450ms'

        received_bytes = 0
        stream_exit_code = None
        deadline = time.monotonic() + 6.0
        while time.monotonic() < deadline and (received_bytes < total_written or stream_exit_code is None):
            ft, _, pl = read_frame(att, timeout=3.0)
            assert ft == FRAME_STREAM_EVT, (ft, pl[:80])
            gen, start_seq, kind = struct.unpack_from('<IQB', pl, 0)
            assert gen == 1 and start_seq == expected_seq, f'seq mismatch {start_seq} != {expected_seq}'
            body = pl[13:]
            if kind == EVT_BYTES:
                expected_seq += len(body)
                received_bytes += len(body)
            elif kind == EVT_EXIT:
                expected_seq += 1
                stream_exit_code = struct.unpack_from('<I', body, 0)[0]
            else:
                expected_seq += 1
        assert received_bytes == total_written, f'bytes mismatch {received_bytes} != {total_written}'
        assert stream_exit_code == 7, f'expected EVT_EXIT 7 got {stream_exit_code}'

    ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': 76, 'id': wid}))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CLOSED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('PausedHup window close timed out')
    print(f'PASS paused-PTY EPOLLHUP zero-spin ({cpu_ms:.1f}ms/450ms) and lossless EOF+exit delivery ({total_written}B)')


def verify_frozen_ui_ack_unblocks_pty(ctrl, sock_name, token, abi, td):
    import shlex
    wid = uuid.uuid4().hex
    ready_file = Path(td) / 'frozen-ui.ready'
    done_file = Path(td) / 'frozen-ui.done'
    script = (
        'import os, pathlib, sys, time\n'
        'pathlib.Path(sys.argv[1]).write_text("1")\n'
        'os.read(0, 1)\n'
        't0 = time.monotonic()\n'
        'chunk = (b"X" * 1023 + b"\\n") * 2\n'
        'for _ in range(1536):\n'
        '    os.write(1, chunk)\n'
        'os.write(1, b"FROZEN_UNBLOCKED_OK\\n")\n'
        'pathlib.Path(sys.argv[2]).write_text(f"{time.monotonic() - t0:.3f}")\n'
        'time.sleep(2.0)\n'
    )
    ctrl.sendall(pack_frame(FRAME_CREATE, {
        'request': 77, 'id': wid, 'name': 'FrozenUiAck', 'cwd': '/tmp',
        'script': shlex.join(['python3', '-c', script, str(ready_file), str(done_file)]),
        'size': [80, 24, 12, 24],
    }))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CREATED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('FrozenUiAck window creation timed out')

    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline and not ready_file.exists():
        time.sleep(0.02)
    assert ready_file.exists(), 'FrozenUiAck child never became ready'

    with connect_abstract(sock_name) as att:
        att.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 8192)
        att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
        assert read_frame(att)[0] == FRAME_HELLO_OK
        att.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'uiAck': 1,
        }))
        meta, _ = read_snapshot(att)
        assert meta.get('uiAck') == 1
        att.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 1) + b'g\n'))

        deadline = time.monotonic() + 5.5
        while time.monotonic() < deadline and not done_file.exists():
            time.sleep(0.05)
        assert done_file.exists(), 'PTY writer deadlocked while uiAck client was frozen'
        elapsed = float(done_file.read_text().strip())
        assert elapsed >= 1.5, f'expected pty_paused timer fallback, finished too fast ({elapsed:.2f}s)'

        saw_resnap = False
        drain_deadline = time.monotonic() + 4.0
        while time.monotonic() < drain_deadline:
            try:
                ft, _, pl = read_frame(att, timeout=1.5)
            except (EOFError, OSError):
                break
            if ft == FRAME_RESNAP_REQUIRED:
                body = json.loads(pl.decode())
                assert body.get('reason') == 'slow_client', body
                saw_resnap = True
                break
        assert saw_resnap, 'frozen uiAck client never received FRAME_RESNAP_REQUIRED(slow_client)'

    with connect_abstract(sock_name) as fresh:
        fresh.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': 'older-abi', 'role': 'attach'}))
        assert read_frame(fresh)[0] == FRAME_HELLO_OK
        fresh.sendall(pack_frame(FRAME_ATTACH, {
            'id': wid, 'attachGen': 2, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'compatMode': 'vt_formatter',
        }))
        _, csnap = read_snapshot(fresh)
        assert b'FROZEN_UNBLOCKED_OK' in csnap, f'missing tail output after frozen client fallback: {csnap[-200:]!r}'

    ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': 78, 'id': wid}))
    deadline = time.monotonic() + 5.0
    while time.monotonic() < deadline:
        ft, _, pl = read_frame(ctrl, timeout=3.0)
        if ft == FRAME_CLOSED and json.loads(pl.decode()).get('id') == wid:
            break
    else:
        raise AssertionError('FrozenUiAck window close timed out')
    print(f'PASS frozen uiAck client unblocks PTY in {elapsed:.2f}s via slow_client resnap')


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

            verify_grid_size(ctrl, sock_name, token, abi, td)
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

            paste_wid = uuid.uuid4().hex
            ctrl.sendall(pack_frame(FRAME_CREATE, {
                'request': 10, 'id': paste_wid, 'name': 'W_PASTE',
                'script': 'stty raw -echo; python3 -c "import hashlib,sys; '
                          'a=sys.stdin.buffer.read(262144); print(\'PLAIN:\'+str(len(a))+\':\'+hashlib.sha256(a).hexdigest(), flush=True); '
                          'b=sys.stdin.buffer.read(262156); print(\'BRACKET:\'+str(len(b))+\':\'+hashlib.sha256(b).hexdigest(), flush=True); '
                          'import time; time.sleep(30)"',
                'size': [80, 24, 12, 24],
            }))
            ft, _, pl = read_frame(ctrl)
            assert ft == FRAME_CREATED
            time.sleep(0.2)

            patt = connect_abstract(sock_name)
            patt.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
            ft, _, _ = read_frame(patt)
            assert ft == FRAME_HELLO_OK
            patt.sendall(pack_frame(FRAME_ATTACH, {'id': paste_wid, 'attachGen': 10, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24}))
            pmeta, _ = read_snapshot(patt)
            pexpected = pmeta['snapshotNext']

            import hashlib
            plain_body = (b'A' * 262143) + b'Z'
            bracket_body = b'\x1b[200~' + (b'B' * 262143) + b'Y' + b'\x1b[201~'
            assert len(plain_body) == 262144 and len(bracket_body) == 262156
            patt.sendall(
                pack_frame(FRAME_INPUT, struct.pack('<I', 10) + plain_body)
                + pack_frame(FRAME_RESIZE_REQ, struct.pack('<IHHHH', 10, 88, 26, 12, 24))
                + pack_frame(FRAME_INPUT, struct.pack('<I', 10) + bracket_body)
            )
            want_plain = ('PLAIN:262144:' + hashlib.sha256(plain_body).hexdigest()).encode()
            want_bracket = ('BRACKET:262156:' + hashlib.sha256(bracket_body).hexdigest()).encode()
            pout = bytearray()
            psaw_resize = False
            deadline = time.monotonic() + 8.0
            while time.monotonic() < deadline and not (want_plain in pout and want_bracket in pout and psaw_resize):
                ft, _, pl = read_frame(patt, timeout=4.0)
                assert ft == FRAME_STREAM_EVT, f'unexpected frame during max paste: {ft} {pl!r}'
                gen, start_seq, kind = struct.unpack_from('<IQB', pl, 0)
                assert gen == 10 and start_seq == pexpected
                body = pl[13:]
                if kind == EVT_BYTES:
                    pexpected += len(body)
                    pout.extend(body)
                elif kind == EVT_RESIZE_APPLIED:
                    pexpected += 1
                    psaw_resize = True
            assert want_plain in pout and want_bracket in pout and psaw_resize

            blk_wid = uuid.uuid4().hex
            ctrl.sendall(pack_frame(FRAME_CREATE, {
                'request': 11, 'id': blk_wid, 'name': 'W_BLK',
                'script': 'stty raw -echo; sleep 30',
                'size': [80, 24, 12, 24],
            }))
            ft, _, _ = read_frame(ctrl)
            assert ft == FRAME_CREATED
            time.sleep(0.15)
            batt = connect_abstract(sock_name)
            batt.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'attach'}))
            ft, _, hpl = read_frame(batt)
            assert ft == FRAME_HELLO_OK
            hjson = json.loads(hpl.decode())
            assert hjson.get('maxFrameIn') == 256 * 1024 + 64, f'expected maxFrameIn in HELLO_OK: {hjson!r}'
            batt.sendall(pack_frame(FRAME_ATTACH, {'id': blk_wid, 'attachGen': 11, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24}))
            _, _ = read_snapshot(batt)
            chunk = b'X' * 200000
            for _ in range(4):
                batt.sendall(pack_frame(FRAME_INPUT, struct.pack('<I', 11) + chunk))
            saw_full_err = False
            deadline = time.monotonic() + 4.0
            while time.monotonic() < deadline:
                ft, _, pl = read_frame(batt, timeout=2.0)
                if ft == FRAME_ERROR:
                    eobj = json.loads(pl.decode())
                    emsg = eobj.get('message', '')
                    if eobj.get('code') == 'input_rejected' and ('input buffer full' in emsg.lower() or '输入缓冲区已满' in emsg):
                        saw_full_err = True
                        break
            assert saw_full_err, 'expected structured input_rejected FRAME_ERROR when PTY pending write buffer overflows'
            batt.sendall(pack_frame(FRAME_RESIZE_REQ, struct.pack('<IHHHH', 11, 82, 24, 12, 24)))
            saw_resize_after_reject = False
            deadline = time.monotonic() + 3.0
            while time.monotonic() < deadline:
                ft, _, pl = read_frame(batt, timeout=2.0)
                if ft == FRAME_STREAM_EVT and len(pl) >= 21 and pl[12] == EVT_RESIZE_APPLIED:
                    saw_resize_after_reject = True
                    break
            assert saw_resize_after_reject, 'attach stream must stay alive after input_rejected FRAME_ERROR'
            batt.close()
            patt.close()
            for close_req, close_id in ((12, paste_wid), (13, blk_wid)):
                ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': close_req, 'id': close_id}))
                deadline = time.monotonic() + 5.0
                while time.monotonic() < deadline:
                    ft, _, pl = read_frame(ctrl, timeout=3.0)
                    if ft == FRAME_CLOSED and json.loads(pl.decode()).get('id') == close_id:
                        break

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
            verify_capability_filtering(ctrl, sock_name, token, abi, td)
            verify_io_apc_no_echo(ctrl, sock_name, token, abi, td)
            verify_ui_flow(ctrl, sock_name, token, abi, td)
            verify_paused_hup_no_spin(ctrl, sock_name, token, abi, td, proc.pid)
            verify_frozen_ui_ack_unblocks_pty(ctrl, sock_name, token, abi, td)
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


def verify_locale_defaults(binary_path, abi, extra_env, expected_lang):
    token = (uuid.uuid4().hex + uuid.uuid4().hex)[:64]
    sock_name = 'luma.test.vtd.loc.' + uuid.uuid4().hex[:12]
    with tempfile.TemporaryDirectory(prefix='luma-vtd-loc-') as td:
        token_path = Path(td) / 'token'
        token_path.write_text(token)
        os.chmod(token_path, 0o600)
        env = {k: v for k, v in os.environ.items() if k not in ('LANG', 'LC_ALL', 'LC_CTYPE')}
        env.update(extra_env)
        proc = subprocess.Popen(
            [str(binary_path), '--socket', sock_name, '--uid', str(os.getuid()), '--token-file', str(token_path)],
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
                raise RuntimeError('vtd failed to bind socket for locale check')
            ctrl = connect_abstract(sock_name)
            ctrl.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': abi, 'role': 'control'}))
            ft, _, _ = read_frame(ctrl)
            assert ft == FRAME_HELLO_OK
            wid = uuid.uuid4().hex
            ctrl.sendall(pack_frame(FRAME_CREATE, {
                'request': 1, 'id': wid, 'name': 'W_LOC',
                'script': 'printf "LOC=%s|IUTF8=%s\\n" "${LANG-}" "$(stty -a | grep -o -- \'-*iutf8\' | head -n1)"; sleep 5',
                'size': [80, 24, 12, 24],
            }))
            ft, _, _ = read_frame(ctrl)
            assert ft == FRAME_CREATED
            time.sleep(0.2)
            att = connect_abstract(sock_name)
            att.sendall(pack_frame(FRAME_HELLO, {'token': token, 'proto': 4, 'abiId': 'older-abi', 'role': 'attach'}))
            ft, _, _ = read_frame(att)
            assert ft == FRAME_HELLO_OK
            att.sendall(pack_frame(FRAME_ATTACH, {
                'id': wid, 'attachGen': 1, 'cols': 80, 'rows': 24, 'cw': 12, 'ch': 24, 'compatMode': 'vt_formatter',
            }))
            _, snap = read_snapshot(att)
            want = f'LOC={expected_lang}|IUTF8=iutf8'.encode()
            if want not in snap:
                deadline = time.monotonic() + 3.0
                buf = bytearray(snap)
                while time.monotonic() < deadline and want not in buf:
                    ft, _, pl = read_frame(att, timeout=1.0)
                    if ft == FRAME_STREAM_EVT and len(pl) > 13 and pl[12] == EVT_BYTES:
                        buf.extend(pl[13:])
                assert want in buf, f'expected {want!r} in PTY output, got {bytes(buf)!r}'
            att.close()
            ctrl.sendall(pack_frame(FRAME_CLOSE, {'request': 2, 'id': wid}))
            ctrl.close()
        finally:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=3)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--binary', type=Path, default=DEFAULT_BIN)
    args = parser.parse_args()
    binary = args.binary.resolve()
    abi = subprocess.check_output([str(binary), '--abi'], text=True).strip()
    run_suite(binary)
    verify_locale_defaults(binary, abi, {}, 'C.UTF-8')
    verify_locale_defaults(binary, abi, {'LANG': 'en_US.UTF-8'}, 'en_US.UTF-8')


if __name__ == '__main__':
    main()
