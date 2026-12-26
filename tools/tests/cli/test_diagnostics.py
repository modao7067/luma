#!/usr/bin/env python3
import errno
import json
import os
import pathlib
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request

sys.dont_write_bytecode = True
ROOT = pathlib.Path(__file__).resolve().parents[3]
ASSETS = ROOT / 'apps/gui/app/src/main/assets/cli_bridge'
sys.path.insert(0, str(ASSETS))

from luma_cli import diagnostics
from luma_cli.antigravity_native import AntigravityNativeSession
from luma_cli.base import Session
from luma_cli.claude import ClaudeSession
from luma_cli.claude_pty import ClaudePtySession
from luma_cli.diagnostics import Diagnostics, IdMapper, request_context, valid_header_token
from luma_cli.transport import Peer

CANARIES = (
    'CANARY_PROMPT',
    'CANARY_TEXT',
    'CANARY_CMD',
    'CANARY_OUTPUT',
    'CANARY_STDERR',
    'CANARY_ERROR',
    'CANARY_TOOL',
    'CANARY_FILE',
    'CANARY_TITLE',
    'CANARY_DESC',
    'CANARY_OPT',
    'CANARY_Q',
    'CANARY_HEADER',
    'https://secret.example',
    '/secret/path',
)

HARNESS = '''
import json
import sys
from luma_cli.base import Session
from luma_cli.server import Manager, serve
directory, port, token_file, capture = sys.argv[1:5]
manager = Manager(directory)
session = Session({'id': 'sess-local', 'cli': 'fixture', 'cwd': directory, 'receipts': {}}, lambda: None)
session.diag = manager.diag
session.update(connected=True, capabilities={})
def prompt(payload):
    with open(capture, 'w', encoding='utf-8') as f:
        json.dump(payload, f)
    return True
session.prompt = prompt
manager.sessions['sess-local'] = session
serve(int(port), token_file, directory, manager)
'''


def collect_events(recorder, after=0):
    events = []
    cursor = after
    while True:
        page = recorder.snapshot(cursor, 128)
        batch = page['events']
        if not batch:
            break
        events.extend(batch)
        cursor = batch[-1]['seq']
        if len(batch) < 128:
            break
    return events


def http_call(port, path, payload=None, token=None, origin=None, headers=None, timeout=5):
    request_headers = {'Connection': 'close'}
    if payload is not None:
        request_headers['Content-Type'] = 'application/json'
    if token is not None:
        request_headers['Authorization'] = 'Bearer ' + token
    if origin is not None:
        request_headers['Origin'] = origin
    if headers:
        request_headers.update(headers)
    data = json.dumps(payload).encode('utf-8') if payload is not None else None
    request = urllib.request.Request(f'http://127.0.0.1:{port}{path}', data=data, headers=request_headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode('utf-8')
            return response.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as exc:
        try:
            raw = exc.read().decode('utf-8')
        finally:
            exc.close()
        try:
            parsed = json.loads(raw)
        except ValueError:
            parsed = raw
        return exc.code, parsed


def free_port():
    with socket.socket() as sock:
        sock.bind(('127.0.0.1', 0))
        return sock.getsockname()[1]


def wait_health(port, token, timeout=6.0):
    deadline = time.monotonic() + timeout
    last_error = None
    while time.monotonic() < deadline:
        try:
            status, health = http_call(port, '/health', token=token, timeout=1)
            if status == 200:
                return health
        except Exception as exc:
            last_error = exc
        time.sleep(0.05)
    raise AssertionError(f'bridge did not become ready: {last_error}')


class DiagnosticRecorderTests(unittest.TestCase):
    def test_run_identity_is_random_and_well_formed(self):
        first = Diagnostics()
        second = Diagnostics()
        self.assertRegex(first.run, r'^br-[0-9a-f]{6}$')
        self.assertRegex(second.run, r'^br-[0-9a-f]{6}$')
        self.assertEqual(first.run, first.snapshot()['bridgeRun'])
        self.assertEqual(Diagnostics(run='br-abcdef').run, 'br-abcdef')
        self.assertRegex(Diagnostics(run='not-valid').run, r'^br-[0-9a-f]{6}$')
        self.assertRegex(diagnostics.bridge_run(), r'^br-[0-9a-f]{6}$')
        self.assertEqual(diagnostics.snapshot()['bridgeRun'], diagnostics.bridge_run())

    def test_ring_buffer_overflow_sequence_and_dropped(self):
        recorder = Diagnostics()
        for _ in range(600):
            self.assertIsNotNone(recorder.record('cli.event', source='cli', phase='receive', result='ok'))
        page = recorder.snapshot(0, 128)
        self.assertEqual(page['latestSeq'], 600)
        self.assertEqual(page['dropped'], 88)
        self.assertEqual(len(page['events']), 128)
        self.assertEqual(page['events'][0]['seq'], 89)
        self.assertEqual(page['events'][-1]['seq'], 216)
        events = collect_events(recorder)
        self.assertEqual(len(events), 512)
        self.assertEqual(events[0]['seq'], 89)
        self.assertEqual(events[-1]['seq'], 600)
        self.assertEqual([e['seq'] for e in events], sorted(e['seq'] for e in events))
        self.assertEqual(len({e['seq'] for e in events}), 512)
        self.assertEqual(recorder.snapshot(100, 5)['events'][0]['seq'], 101)
        self.assertEqual(len(recorder.snapshot(100, 5)['events']), 5)
        self.assertEqual(recorder.snapshot(600, 128)['events'], [])
        self.assertEqual(recorder.snapshot(0, 0)['events'], [])
        self.assertEqual(len(recorder.snapshot(0, 999)['events']), 128)
        self.assertEqual(len(recorder.snapshot(0, -3)['events']), 0)

    def test_invalid_events_are_dropped_before_buffer(self):
        recorder = Diagnostics()
        self.assertIsNone(recorder.record('evil.event', prompt='CANARY_PROMPT', text='CANARY_TEXT'))
        sanitized = recorder.record('submit.admitted', source='not-a-source', phase='not-a-phase')
        second = recorder.record('submit.admitted', source='replay', phase='submit')
        self.assertEqual(sanitized['source'], 'live')
        self.assertNotIn('phase', sanitized)
        self.assertEqual(second['source'], 'replay')
        self.assertEqual(second['phase'], 'submit')
        self.assertEqual(recorder.seq, 2)
        self.assertEqual(recorder.dropped, 1)
        self.assertEqual(len(recorder.snapshot()['events']), 2)

    def test_source_module_phase_and_replay_contract(self):
        recorder = Diagnostics()
        cli_event = recorder.record('tool.started', tool='Read', phase='tool', result='running', site='claude.cli')
        self.assertEqual(cli_event['module'], 'cli')
        self.assertEqual(cli_event['source'], 'live')
        self.assertEqual(cli_event['phase'], 'tool')
        self.assertEqual(cli_event['site'], 'claude.cli')
        bridge_snapshot = recorder.record('snapshot.emitted', phase='snapshot', result='ok', site='base.snapshot')
        self.assertEqual(bridge_snapshot['module'], 'bridge')
        self.assertEqual(bridge_snapshot['source'], 'live')
        bridge_lifecycle = recorder.record('bridge.start', phase='start', result='ok', site='server.bridge')
        self.assertEqual(bridge_lifecycle['module'], 'bridge')
        bridge_receive = recorder.record('cli.event', phase='received', result='ok', site='claude_pty.hook')
        self.assertEqual(bridge_receive['module'], 'cli')
        replay = recorder.record('tool.started', tool='Read', phase='tool', result='running', mode='replay')
        self.assertEqual(replay['source'], 'replay')
        self.assertNotIn('mode', replay)
        explicit = recorder.record('tool.started', tool='Read', source='replay', phase='tool', result='running')
        self.assertEqual(explicit['source'], 'replay')
        legacy = recorder.record('stdin.write', source='stdin', phase='written', result='ok', site='transport.stdin')
        self.assertEqual(legacy['source'], 'live')
        self.assertEqual(legacy['module'], 'cli')
        self.assertEqual(legacy['site'], 'transport.stdin')
        bad_site = recorder.record('snapshot.emitted', site='bad site')
        self.assertEqual(bad_site['site'], 'other')

    def test_ring_buffer_is_thread_safe(self):
        recorder = Diagnostics()
        barrier = threading.Barrier(8)
        def worker():
            barrier.wait()
            for _ in range(100):
                recorder.record('cli.event', source='cli', phase='receive', result='ok')
        threads = [threading.Thread(target=worker) for _ in range(8)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(5)
        self.assertEqual(recorder.seq, 800)
        self.assertEqual(recorder.dropped, 288)
        events = collect_events(recorder)
        self.assertEqual(len(events), 512)
        self.assertEqual(events[0]['seq'], 289)
        self.assertEqual(events[-1]['seq'], 800)
        self.assertEqual([e['seq'] for e in events], list(range(289, 801)))

    def test_whitelist_sanitizer_removes_all_free_text(self):
        recorder = Diagnostics()
        entry = recorder.record(
            'tool.started',
            session='raw-session',
            submission='raw-submission',
            tool_call='raw-tool',
            trace='trace-ok',
            attempt='a1',
            tool='custom-mcp CANARY_TOOL /secret/path https://secret.example/hook',
            phase='tool',
            source='cli',
            result='running',
            prompt='CANARY_PROMPT',
            text='CANARY_TEXT',
            command='CANARY_CMD',
            path='/secret/path',
            url='https://secret.example/x',
            error='CANARY_ERROR',
            stderr='CANARY_STDERR',
            reason='https://secret.example/r',
            extra='CANARY_FILE',
            metrics={'rows': 3, 'evil': 'CANARY_TEXT', 'messages': 9, 'negative': -1},
            frames=['com.evil.CANARY_STACK(Evil.java:1)'],
        )
        self.assertIsNotNone(entry)
        self.assertEqual(entry['tool'], 'other')
        self.assertEqual(entry['session'], 's1')
        self.assertEqual(entry['span'], 'w1')
        self.assertEqual(entry['parent'], 't1')
        self.assertEqual(entry['trace'], 'trace-ok')
        self.assertEqual(entry['attempt'], 'a1')
        self.assertEqual(entry['metrics'], {'rows': 3, 'messages': 9})
        self.assertNotIn('frames', entry)
        self.assertEqual(entry['v'], 1)
        self.assertEqual(entry['module'], 'cli')
        self.assertEqual(entry['source'], 'live')
        self.assertEqual(entry['visibility'], 'full')
        self.assertEqual(entry['run'], recorder.run)
        self.assertRegex(entry['ts'], r'^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$')
        self.assertTrue(set(entry).issubset(diagnostics.TOP_LEVEL_KEYS))
        raw = json.dumps(recorder.snapshot(), ensure_ascii=False)
        for canary in CANARIES + ('raw-session', 'raw-submission', 'raw-tool', 'com.evil'):
            self.assertNotIn(canary, raw)
        valid_frames = recorder.record('snapshot.emitted', frames=['io.github.Test.run(SourceFile:12)'], metrics={'rows': 1})
        self.assertEqual(valid_frames['frames'], ['io.github.Test.run(SourceFile:12)'])

    def test_error_tool_and_header_sanitizers(self):
        self.assertEqual(diagnostics.error_type(RuntimeError('CANARY_ERROR')), 'RuntimeError')
        self.assertEqual(diagnostics.error_type(OSError(errno.EACCES, 'CANARY_ERROR')), 'EACCES')
        self.assertEqual(diagnostics.error_type(FileNotFoundError('CANARY_ERROR')), 'ENOENT')
        self.assertEqual(diagnostics.error_type(TimeoutError('CANARY_ERROR')), 'ETIMEDOUT')
        self.assertEqual(diagnostics.error_type('HTTP_500'), 'HTTP_500')
        self.assertEqual(diagnostics.error_type('CANARY_ERROR /secret/path'), 'other')
        self.assertEqual(diagnostics.error_type(ValueError('CANARY_ERROR')), 'ValueError')
        self.assertEqual(diagnostics.map_tool_name('Bash'), 'Bash')
        self.assertEqual(diagnostics.map_tool_name('run_command'), 'CommandExecution')
        self.assertEqual(diagnostics.map_tool_name('ask_question'), 'AskUserQuestion')
        self.assertEqual(diagnostics.map_tool_name('CANARY_TOOL /secret/path'), 'other')
        self.assertEqual(diagnostics.map_tool_name(None), 'other')
        for good in ('a', 'abc-123_x', 'x' * 32, 'a1'):
            self.assertEqual(valid_header_token(good), good)
        for bad in ('', 'A', 'a b', 'a/b', 'a.b', 'a' * 33, 'a\nb', ' a', 'a ', '\u00e9', '../x'):
            self.assertIsNone(valid_header_token(bad))

    def test_opaque_ids_are_independent_stable_and_not_exported(self):
        recorder = Diagnostics()
        first = recorder.record('submit.admitted', session='session-AAA', submission='submission-AAA', tool='Read')
        second = recorder.record('tool.started', session='session-AAA', submission='submission-AAA', tool_call='tool-AAA', tool='Read')
        third = recorder.record('permission.requested', session='session-AAA', submission='submission-AAA', request='request-AAA', tool='Write')
        fourth = recorder.record('submit.admitted', session='session-BBB', submission='submission-BBB')
        repeat = recorder.record('tool.result', session='session-AAA', tool_call='tool-AAA', tool='Read', result='ok')
        self.assertEqual(first['session'], 's1')
        self.assertEqual(first['span'], 't1')
        self.assertEqual(second['session'], 's1')
        self.assertEqual(second['span'], 'w1')
        self.assertEqual(second['parent'], 't1')
        self.assertEqual(third['span'], 'w2')
        self.assertEqual(third['parent'], 't1')
        self.assertEqual(fourth['session'], 's2')
        self.assertEqual(fourth['span'], 't2')
        self.assertEqual(repeat['span'], 'w1')
        raw = json.dumps(recorder.snapshot())
        for canary in ('session-AAA', 'session-BBB', 'submission-AAA', 'submission-BBB', 'tool-AAA', 'request-AAA'):
            self.assertNotIn(canary, raw)
        mapper = IdMapper()
        self.assertEqual(mapper.map('session', 'one'), 's1')
        self.assertEqual(mapper.map('submission', 'one'), 't1')
        self.assertEqual(mapper.map('tool', 'one'), 'w1')
        self.assertEqual(mapper.map('request', 'two'), 'w2')
        self.assertEqual(mapper.map('tool', 'three'), 'w3')
        self.assertEqual(mapper.map('request', 'one'), 'w1')
        self.assertEqual(mapper.map('session', 'one'), 's1')
        self.assertEqual(mapper.map('session', 'two'), 's2')

    def test_request_context_validates_trace_and_attempt(self):
        recorder = Diagnostics()
        with request_context('trace-abc_1', '7'):
            recorder.record('submit.admitted', phase='submit', result='ok')
        with request_context('INVALID TRACE /secret/path', '../attempt'):
            recorder.record('submit.admitted', phase='submit', result='ok')
        with request_context('trace-token', 'a2'):
            recorder.record('submit.admitted', phase='submit', result='ok')
        events = recorder.snapshot()['events']
        self.assertEqual(events[0]['trace'], 'trace-abc_1')
        self.assertEqual(events[0]['attempt'], 7)
        self.assertNotIn('trace', events[1])
        self.assertNotIn('attempt', events[1])
        self.assertEqual(events[2]['trace'], 'trace-token')
        self.assertEqual(events[2]['attempt'], 'a2')


class AdapterInstrumentationTests(unittest.TestCase):
    def test_base_session_records_admission_and_snapshot_without_content(self):
        recorder = Diagnostics()
        session = Session({'id': 'sess-secret', 'cli': 'fixture', 'cwd': '/tmp', 'receipts': {}}, lambda: None)
        session.diag = recorder
        session.update(connected=True, capabilities={})
        session.prompt = lambda payload: True
        with request_context('trace-send', 'a3'):
            result = session.submit({'submissionId': 'sub-secret', 'text': 'CANARY_PROMPT /secret/path https://secret.example/x'})
        self.assertEqual(result['receipt'], 'accepted')
        session.start_delivery_worker = lambda: None
        with request_context('trace-queue', 'a4'):
            admitted = session.admit({'submissionId': 'sub-admit', 'text': 'CANARY_PROMPT_QUEUED'})
        self.assertTrue(admitted['hostAdmitted'])
        session.diag_record('tool.started', submission='sub-secret', tool='Read', phase='tool', result='running', site='base.probe')
        with request_context('other-trace', '9'):
            session.diag_record('tool.started', submission='unknown-sub', tool='Read', phase='tool', result='running', site='base.probe')
        session.snapshot()
        events = collect_events(recorder)
        names = [e['event'] for e in events]
        self.assertIn('submit.admitted', names)
        self.assertIn('snapshot.emitted', names)
        admitted_events = [e for e in events if e['event'] == 'submit.admitted']
        self.assertEqual(len(admitted_events), 2)
        self.assertEqual(admitted_events[0]['session'], 's1')
        self.assertEqual(admitted_events[0]['span'], 't1')
        self.assertEqual(admitted_events[0]['trace'], 'trace-send')
        self.assertEqual(admitted_events[0]['attempt'], 'a3')
        self.assertEqual(admitted_events[0]['phase'], 'submit')
        self.assertEqual(admitted_events[0]['site'], 'base.submit')
        self.assertEqual(admitted_events[0]['module'], 'cli')
        self.assertEqual(admitted_events[0]['source'], 'live')
        self.assertEqual(admitted_events[1]['span'], 't2')
        self.assertEqual(admitted_events[1]['trace'], 'trace-queue')
        self.assertEqual(admitted_events[1]['attempt'], 'a4')
        self.assertEqual(admitted_events[1]['site'], 'base.submit')
        tool_events = [e for e in events if e['event'] == 'tool.started']
        self.assertEqual(len(tool_events), 2)
        self.assertEqual(tool_events[0]['trace'], 'trace-send')
        self.assertEqual(tool_events[0]['attempt'], 'a3')
        self.assertEqual(tool_events[0]['site'], 'base.probe')
        self.assertEqual(tool_events[0]['module'], 'cli')
        self.assertNotIn('trace', tool_events[1])
        self.assertNotIn('attempt', tool_events[1])
        snapshot_event = next(e for e in events if e['event'] == 'snapshot.emitted')
        self.assertEqual(snapshot_event['source'], 'live')
        self.assertEqual(snapshot_event['module'], 'bridge')
        self.assertEqual(snapshot_event['site'], 'base.snapshot')
        self.assertEqual(snapshot_event['phase'], 'snapshot')
        self.assertEqual(snapshot_event['result'], 'ok')
        self.assertNotIn('trace', snapshot_event)
        raw = json.dumps(recorder.snapshot(), ensure_ascii=False)
        for canary in CANARIES + ('sess-secret', 'sub-secret', 'sub-admit', 'CANARY_PROMPT_QUEUED', 'unknown-sub'):
            self.assertNotIn(canary, raw)

    def test_transport_records_process_rpc_stdin_and_cli_events(self):
        recorder = Diagnostics()
        script = (
            "import json,sys\n"
            "print(json.dumps({'type':'ready','detail':'CANARY_EVENT'}),flush=True)\n"
            "for line in sys.stdin:\n"
            "    f=json.loads(line)\n"
            "    if f.get('method')=='shutdown':\n"
            "        print(json.dumps({'id':f['id'],'result':{}}),flush=True)\n"
            "        break\n"
            "    print(json.dumps({'id':f.get('id'),'result':{'method':f.get('method')}}),flush=True)\n"
        )
        sink = lambda event, **fields: recorder.record(event, **fields)
        peer = Peer([sys.executable, '-c', script], '/tmp', lambda frame: None, lambda error: None, diag_sink=sink)
        peer.start_read()
        try:
            self.assertEqual(peer.call('ping'), {'method': 'ping'})
            peer.send({'type': 'user', 'text': 'CANARY_PROMPT', 'url': 'https://secret.example/x'})
            self.assertEqual(peer.call('shutdown'), {})
            peer.proc.wait(timeout=3)
        finally:
            peer.close()
        events = collect_events(recorder)
        names = [e['event'] for e in events]
        self.assertIn('process.start', names)
        self.assertIn('process.exit', names)
        self.assertIn('cli.event', names)
        rpc_writes = [e for e in events if e['event'] == 'rpc.write']
        stdin_writes = [e for e in events if e['event'] == 'stdin.write']
        self.assertGreaterEqual(len(rpc_writes), 2)
        self.assertEqual(len(stdin_writes), 1)
        self.assertTrue(all(e['source'] == 'live' and e['module'] == 'cli' and e['phase'] == 'written' and e['result'] == 'ok' and e['site'] == 'transport.rpc' for e in rpc_writes))
        self.assertTrue(all(e['source'] == 'live' and e['module'] == 'cli' and e['phase'] == 'written' and e['result'] == 'ok' and e['site'] == 'transport.stdin' for e in stdin_writes))
        self.assertTrue(all(e['bytes'] > 0 for e in rpc_writes + stdin_writes))
        cli_events = [e for e in events if e['event'] == 'cli.event']
        self.assertTrue(all(e['source'] == 'live' and e['module'] == 'cli' and e['phase'] == 'received' and e['site'] == 'transport.cli' for e in cli_events))
        starts = [e for e in events if e['event'] == 'process.start']
        exits = [e for e in events if e['event'] == 'process.exit']
        self.assertEqual(starts[0]['source'], 'live')
        self.assertEqual(starts[0]['module'], 'cli')
        self.assertEqual(starts[0]['phase'], 'start')
        self.assertEqual(starts[0]['site'], 'transport.process')
        self.assertEqual(exits[0]['phase'], 'stop')
        self.assertEqual(exits[0]['site'], 'transport.process')
        self.assertEqual(exits[0]['module'], 'cli')
        self.assertEqual(exits[0]['exitCode'], 0)
        self.assertEqual(exits[0]['result'], 'ok')
        raw = json.dumps(recorder.snapshot(), ensure_ascii=False)
        for canary in CANARIES + ('CANARY_EVENT', 'ping', 'shutdown', "'method'"):
            self.assertNotIn(canary, raw)

    def test_claude_adapter_records_tool_and_permission_events(self):
        recorder = Diagnostics()
        session = ClaudeSession({'id': 'claude-sess', 'cli': 'Claude Code', 'cwd': '/tmp', 'receipts': {}}, lambda: None)
        session.diag = recorder
        session.current_submission = 'sub-claude'
        session.project({
            'type': 'assistant',
            'uuid': 'assistant-1',
            'message': {'role': 'assistant', 'content': [{
                'type': 'tool_use',
                'id': 'toolu-secret',
                'name': 'Bash',
                'input': {'command': 'CANARY_CMD /secret/path https://secret.example/x'},
            }]},
        })
        session.project({
            'type': 'user',
            'uuid': 'user-1',
            'message': {'role': 'user', 'content': [{
                'type': 'tool_result',
                'tool_use_id': 'toolu-secret',
                'content': 'CANARY_OUTPUT',
            }]},
        })
        session.project({
            'type': 'assistant',
            'uuid': 'assistant-2',
            'message': {'role': 'assistant', 'content': [{
                'type': 'tool_use',
                'id': 'toolu-custom',
                'name': 'CANARY_TOOL /secret/path',
                'input': {'url': 'https://secret.example/x'},
            }]},
        })
        session.permission_request({
            'request_id': 'request-secret',
            'request': {
                'tool_name': 'Write',
                'input': {'file_path': '/secret/path', 'content': 'CANARY_FILE'},
                'title': 'CANARY_TITLE',
                'description': 'CANARY_DESC',
            },
        })
        sent = []
        session.peer = type('Peer', (), {'send': lambda self, frame: sent.append(frame)})()
        session.answer({'id': 'request-secret', 'choice': 'deny'})
        session._diag_replaying = True
        session.project({
            'type': 'assistant',
            'uuid': 'assistant-3',
            'message': {'role': 'assistant', 'content': [{
                'type': 'tool_use',
                'id': 'toolu-replay',
                'name': 'Read',
                'input': {'file_path': '/secret/path'},
            }]},
        })
        session._diag_replaying = False
        events = collect_events(recorder)
        started = [e for e in events if e['event'] == 'tool.started']
        results = [e for e in events if e['event'] == 'tool.result']
        self.assertEqual(started[0]['tool'], 'Bash')
        self.assertEqual(started[0]['span'], 'w1')
        self.assertEqual(started[0]['parent'], 't1')
        self.assertEqual(started[0]['source'], 'live')
        self.assertEqual(started[0]['module'], 'cli')
        self.assertEqual(started[0]['site'], 'claude.cli')
        self.assertEqual(started[0]['phase'], 'tool')
        self.assertEqual(started[0]['result'], 'running')
        self.assertEqual(started[1]['tool'], 'other')
        self.assertEqual(started[1]['span'], 'w2')
        self.assertEqual(started[2]['tool'], 'Read')
        self.assertEqual(started[2]['source'], 'replay')
        self.assertNotIn('mode', started[2])
        self.assertEqual(results[0]['tool'], 'Bash')
        self.assertEqual(results[0]['result'], 'ok')
        self.assertEqual(results[0]['span'], 'w1')
        self.assertEqual(results[0]['source'], 'live')
        self.assertEqual(results[0]['module'], 'cli')
        self.assertEqual(results[0]['site'], 'claude.cli')
        requested = next(e for e in events if e['event'] == 'permission.requested')
        written = next(e for e in events if e['event'] == 'permission.written')
        self.assertEqual(requested['tool'], 'Write')
        self.assertEqual(requested['span'], 'w3')
        self.assertEqual(requested['phase'], 'requested')
        self.assertEqual(requested['site'], 'claude.cli')
        self.assertEqual(requested['module'], 'cli')
        self.assertEqual(requested['source'], 'live')
        self.assertEqual(requested['result'], 'pending')
        self.assertEqual(written['tool'], 'Write')
        self.assertEqual(written['span'], 'w3')
        self.assertEqual(written['phase'], 'written')
        self.assertEqual(written['site'], 'claude.cli')
        self.assertEqual(written['module'], 'cli')
        self.assertEqual(written['source'], 'live')
        self.assertEqual(written['decision'], 'deny')
        self.assertEqual(written['result'], 'ok')
        self.assertEqual(len(sent), 1)
        raw = json.dumps(recorder.snapshot(), ensure_ascii=False)
        for canary in CANARIES + ('toolu-secret', 'request-secret', 'sub-claude'):
            self.assertNotIn(canary, raw)

    def test_claude_pty_records_hook_tools_permissions_and_stdin(self):
        with tempfile.TemporaryDirectory() as tmp:
            recorder = Diagnostics()
            session = ClaudePtySession({'id': 'pty-sess', 'cli': 'Claude Code', 'cwd': tmp}, lambda: None)
            session.diag = recorder
            session.current_submission = 'sub-pty'
            session._scan_transcript_turn_end = lambda **kwargs: None
            session.sync_owner_runtime_state = lambda: None
            session.on_hook({
                'hook_event_name': 'PreToolUse',
                'tool_name': 'Bash',
                'tool_use_id': 'toolu-pty',
                'tool_input': {'command': 'CANARY_CMD /secret/path'},
            })
            session.on_hook({
                'hook_event_name': 'PostToolUse',
                'tool_name': 'Bash',
                'tool_use_id': 'toolu-pty',
                'tool_response': {'stdout': 'CANARY_OUTPUT'},
            })
            session.on_hook({
                'hook_event_name': 'PostToolUseFailure',
                'tool_name': 'Bash',
                'tool_use_id': 'toolu-fail',
                'tool_response': 'CANARY_STDERR',
                'is_interrupt': True,
            })
            session.wait_hook_decision = lambda *args, **kwargs: {}
            session.on_hook({
                'hook_event_name': 'PermissionRequest',
                'tool_name': 'Edit',
                'tool_use_id': 'toolu-perm',
                'tool_input': {'file_path': '/secret/path', 'content': 'CANARY_FILE'},
            })
            session.pending_requests['pty-perm-toolu-perm'] = {'hookEvent': 'PermissionRequest', 'toolName': 'Edit', 'input': {}}
            session.resolve_hook_waiter = lambda req_id, payload: True
            session.answer({'id': 'pty-perm-toolu-perm', 'choice': 'allow'})
            class Owner:
                def inject_text(self, body, submit=True, submit_delay=0.22):
                    self.body = body
            session.owner = Owner()
            session.prompt_confirm_wait_sec = 0
            session.prompt({'submissionId': 'sub-pty-2', 'text': 'CANARY_PROMPT'})
            session._diag_process_started = True
            session._record_process_exit()
            events = collect_events(recorder)
            names = [e['event'] for e in events]
            self.assertGreaterEqual(names.count('cli.event'), 4)
            started = [e for e in events if e['event'] == 'tool.started']
            results = [e for e in events if e['event'] == 'tool.result']
            self.assertEqual(started[0]['tool'], 'Bash')
            self.assertEqual(started[0]['source'], 'live')
            self.assertEqual(started[0]['module'], 'cli')
            self.assertEqual(started[0]['site'], 'claude_pty.hook')
            self.assertEqual(started[0]['phase'], 'tool')
            self.assertEqual(results[0]['tool'], 'Bash')
            self.assertEqual(results[0]['result'], 'ok')
            self.assertTrue(any(e['result'] == 'cancelled' for e in results))
            requested = [e for e in events if e['event'] == 'permission.requested']
            written = [e for e in events if e['event'] == 'permission.written']
            self.assertEqual(requested[0]['tool'], 'Edit')
            self.assertEqual(requested[0]['source'], 'live')
            self.assertEqual(requested[0]['module'], 'cli')
            self.assertEqual(requested[0]['site'], 'claude_pty.hook')
            self.assertEqual(requested[0]['phase'], 'requested')
            self.assertEqual(written[0]['tool'], 'Edit')
            self.assertEqual(written[0]['decision'], 'allow')
            self.assertEqual(written[0]['site'], 'claude_pty.hook')
            self.assertEqual(written[0]['phase'], 'written')
            self.assertEqual(requested[0]['span'], written[0]['span'])
            stdin_events = [e for e in events if e['event'] == 'stdin.write']
            self.assertTrue(stdin_events)
            self.assertEqual(stdin_events[0]['source'], 'live')
            self.assertEqual(stdin_events[0]['module'], 'cli')
            self.assertEqual(stdin_events[0]['site'], 'claude_pty.stdin')
            self.assertEqual(stdin_events[0]['phase'], 'written')
            self.assertTrue(any(e['event'] == 'process.exit' and e['source'] == 'live' and e['site'] == 'claude_pty.owner' and e['phase'] == 'stop' for e in events))
            cli_events = [e for e in events if e['event'] == 'cli.event']
            self.assertTrue(all(e['source'] == 'live' and e['module'] == 'cli' and e['site'] == 'claude_pty.hook' and e['phase'] == 'received' for e in cli_events))
            raw = json.dumps(recorder.snapshot(), ensure_ascii=False)
            for canary in CANARIES + ('toolu-pty', 'toolu-perm', 'pty-perm-toolu-perm', 'sub-pty'):
                self.assertNotIn(canary, raw)

    def test_antigravity_native_records_rpc_tool_permission_and_process_events(self):
        recorder = Diagnostics()
        session = AntigravityNativeSession({'id': 'agy-sess', 'cli': 'Antigravity', 'cwd': '/tmp', 'nativeId': 'cascade-secret', 'receipts': {}}, lambda: None)
        session.diag = recorder
        session.update(connected=True, capabilities={'queue': False, 'steer': True})
        session._on_state_update({})
        calls = []
        class Api:
            def unary(self, name, body, timeout=30, service=None):
                calls.append((name, body))
                return {}
        session.gateway = type('Gateway', (), {'api': Api()})()
        with request_context('trace-agy', '5'):
            result = session.submit({'submissionId': 'sub-agy', 'text': 'CANARY_PROMPT /secret/path https://secret.example/x'})
        self.assertEqual(result['receipt'], 'accepted')
        self.assertEqual(calls[0][0], 'SendUserCascadeMessage')
        step_running = {
            'type': 'CORTEX_STEP_TYPE_RUN_COMMAND',
            'status': 'CORTEX_STEP_STATUS_RUNNING',
            'metadata': {'toolCall': {'name': 'run_command', 'id': 'call-secret', 'argumentsJson': json.dumps({'CommandLine': 'CANARY_CMD /secret/path'})}},
            'runCommand': {'commandLine': 'CANARY_CMD /secret/path'},
        }
        session._project_step_locked(0, step_running)
        step_done = dict(step_running)
        step_done['status'] = 'CORTEX_STEP_STATUS_DONE'
        step_done['runCommand'] = {'commandLine': 'CANARY_CMD', 'combinedOutput': {'full': 'CANARY_OUTPUT'}}
        session._project_step_locked(0, step_done)
        question = {'id': 'q1', 'question': 'CANARY_Q?', 'options': [{'id': 'o1', 'text': 'CANARY_OPT'}]}
        ask_step = {
            'type': 'CORTEX_STEP_TYPE_ASK_QUESTION',
            'status': 'CORTEX_STEP_STATUS_WAITING',
            'requestedInteraction': {'askQuestion': {'questions': [question]}},
            'askQuestion': {'questions': [question]},
        }
        session._steps[5] = ask_step
        session._sync_waiting_requests_locked()
        req_id = next(iter(session.pending_requests))
        calls.clear()
        session.answer({'id': req_id, 'choice': 'submit', 'answers': {'q1': ['o1']}})
        self.assertEqual(calls[0][0], 'HandleCascadeUserInteraction')
        session._diag_process_started = True
        session.exited(RuntimeError('CANARY_ERROR /secret/path'))
        events = collect_events(recorder)
        names = [e['event'] for e in events]
        self.assertIn('submit.admitted', names)
        self.assertIn('rpc.write', names)
        self.assertIn('cli.event', names)
        self.assertIn('tool.started', names)
        self.assertIn('tool.result', names)
        self.assertIn('permission.requested', names)
        self.assertIn('permission.written', names)
        self.assertIn('process.exit', names)
        rpc_writes = [e for e in events if e['event'] == 'rpc.write']
        self.assertTrue(all(e['source'] == 'live' and e['module'] == 'cli' and e['phase'] == 'written' and e['site'] == 'antigravity_native.rpc' for e in rpc_writes))
        self.assertGreaterEqual(len(rpc_writes), 2)
        self.assertTrue(any(e.get('trace') == 'trace-agy' and e.get('attempt') == 5 for e in rpc_writes))
        submitted = next(e for e in events if e['event'] == 'submit.admitted')
        self.assertEqual(submitted['module'], 'cli')
        self.assertEqual(submitted['phase'], 'submit')
        self.assertEqual(submitted['site'], 'antigravity_native.submit')
        self.assertEqual(submitted['trace'], 'trace-agy')
        self.assertEqual(submitted['attempt'], 5)
        started = next(e for e in events if e['event'] == 'tool.started')
        result_event = next(e for e in events if e['event'] == 'tool.result')
        self.assertEqual(started['tool'], 'CommandExecution')
        self.assertEqual(started['span'], 'w1')
        self.assertEqual(started['module'], 'cli')
        self.assertEqual(started['phase'], 'tool')
        self.assertEqual(started['site'], 'antigravity_native.cli')
        self.assertEqual(result_event['tool'], 'CommandExecution')
        self.assertEqual(result_event['result'], 'ok')
        self.assertEqual(result_event['span'], 'w1')
        requested = next(e for e in events if e['event'] == 'permission.requested')
        written = next(e for e in events if e['event'] == 'permission.written')
        self.assertEqual(requested['tool'], 'AskUserQuestion')
        self.assertEqual(requested['span'], 'w2')
        self.assertEqual(requested['module'], 'cli')
        self.assertEqual(requested['phase'], 'requested')
        self.assertEqual(requested['site'], 'antigravity_native.cli')
        self.assertEqual(written['tool'], 'AskUserQuestion')
        self.assertEqual(written['span'], 'w2')
        self.assertEqual(written['module'], 'cli')
        self.assertEqual(written['phase'], 'written')
        self.assertEqual(written['site'], 'antigravity_native.cli')
        self.assertEqual(written['decision'], 'allow')
        exit_event = next(e for e in events if e['event'] == 'process.exit')
        self.assertEqual(exit_event['source'], 'live')
        self.assertEqual(exit_event['module'], 'cli')
        self.assertEqual(exit_event['phase'], 'stop')
        self.assertEqual(exit_event['site'], 'antigravity_native.gateway')
        self.assertEqual(exit_event['result'], 'failed')
        self.assertEqual(exit_event['errorType'], 'RuntimeError')
        for event in [started, result_event, requested, written, exit_event] + [e for e in events if e['event'] == 'cli.event']:
            self.assertNotIn('trace', event)
            self.assertNotIn('attempt', event)
        raw = json.dumps(recorder.snapshot(), ensure_ascii=False)
        for canary in CANARIES + ('cascade-secret', 'call-secret', 'sub-agy', 'req_id'):
            self.assertNotIn(canary, raw)


class BridgeHttpTests(unittest.TestCase):
    def start_harness(self, directory):
        token = 'fixture-diag-token-' + 'x' * 48
        token_file = pathlib.Path(directory) / 'token'
        token_file.write_text(token, encoding='utf-8')
        capture = pathlib.Path(directory) / 'captured.json'
        harness = pathlib.Path(directory) / 'harness.py'
        harness.write_text('import sys\nsys.path.insert(0, ' + repr(str(ASSETS)) + ')\n' + HARNESS, encoding='utf-8')
        port = free_port()
        env = {'HOME': directory, 'PATH': os.environ.get('PATH', '/usr/bin:/bin'), 'LANG': 'C.UTF-8'}
        proc = subprocess.Popen(
            [sys.executable, '-I', '-B', str(harness), directory, str(port), str(token_file), str(capture)],
            cwd=directory, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        return proc, port, token, capture

    def test_health_and_events_endpoint_all_auth_incremental_and_header_contract(self):
        with tempfile.TemporaryDirectory(prefix='luma-diag-http-') as directory:
            proc, port, token, capture = self.start_harness(directory)
            try:
                health = wait_health(port, token)
                self.assertEqual(health['diagProtocol'], 1)
                self.assertRegex(health['bridgeRun'], r'^br-[0-9a-f]{6}$')
                self.assertEqual(health['protocol'], 1)
                self.assertEqual(health['deliveryProtocol'], 2)
                self.assertEqual(health['queueTakebackProtocol'], 1)
                self.assertEqual(health['conditionalDestroyProtocol'], 1)
                self.assertEqual(health['deltaSyncProtocol'], 1)
                self.assertEqual(health['subagentDetailProtocol'], 1)
                self.assertIn('clis', health)
                self.assertIn('nativeProtocols', health)
                self.assertIn('carrierRevision', health)
                self.assertEqual(http_call(port, '/diagnostics/events')[0], 401)
                self.assertEqual(http_call(port, '/diagnostics/events', token=token, origin='http://localhost')[0], 401)
                self.assertEqual(http_call(port, '/health', origin='http://localhost', token=token)[0], 401)
                status, initial = http_call(port, '/diagnostics/events', token=token)
                self.assertEqual(status, 200)
                self.assertEqual(initial['bridgeRun'], health['bridgeRun'])
                self.assertEqual(set(initial), {'bridgeRun', 'latestSeq', 'dropped', 'events'})
                self.assertGreaterEqual(initial['latestSeq'], 1)
                status, response = http_call(port, '/sessions/sess-local/send', {
                    'submissionId': 'http-sub-one',
                    'text': 'CANARY_PROMPT /secret/path https://secret.example/x',
                }, token=token, headers={
                    'X-Luma-Diag-Trace': 'trace-http_1',
                    'X-Luma-Diag-Attempt': '7',
                })
                self.assertEqual(status, 200)
                self.assertEqual(response['receipt'], 'accepted')
                captured = json.loads(capture.read_text(encoding='utf-8'))
                self.assertEqual(captured['submissionId'], 'http-sub-one')
                self.assertEqual(captured['text'], 'CANARY_PROMPT /secret/path https://secret.example/x')
                captured_raw = json.dumps(captured)
                self.assertNotIn('trace-http_1', captured_raw)
                self.assertNotIn('X-Luma-Diag', captured_raw)
                self.assertNotIn('trace', captured_raw)
                self.assertNotIn('attempt', captured_raw)
                status, page = http_call(port, '/diagnostics/events?after=0&limit=500', token=token)
                self.assertEqual(status, 200)
                self.assertLessEqual(len(page['events']), 128)
                admitted = next(e for e in page['events'] if e['event'] == 'submit.admitted')
                self.assertEqual(admitted['trace'], 'trace-http_1')
                self.assertEqual(admitted['attempt'], 7)
                self.assertEqual(admitted['phase'], 'submit')
                self.assertEqual(admitted['site'], 'base.submit')
                self.assertEqual(admitted['module'], 'cli')
                self.assertEqual(admitted['source'], 'live')
                self.assertRegex(admitted['span'], r'^t[0-9]+$')
                self.assertEqual(admitted['session'], 's1')
                snapshot_event = next(e for e in page['events'] if e['event'] == 'snapshot.emitted')
                self.assertEqual(snapshot_event['module'], 'bridge')
                self.assertEqual(snapshot_event['phase'], 'snapshot')
                self.assertEqual(snapshot_event['source'], 'live')
                self.assertEqual(snapshot_event['site'], 'base.snapshot')
                self.assertNotIn('http-sub-one', json.dumps(page))
                status, response = http_call(port, '/sessions/sess-local/send', {
                    'submissionId': 'http-sub-two',
                    'text': 'CANARY_PROMPT_SECOND',
                }, token=token, headers={
                    'X-Luma-Diag-Trace': 'INVALID TRACE /secret/path',
                    'X-Luma-Diag-Attempt': '../bad',
                })
                self.assertEqual(status, 200)
                status, page = http_call(port, '/diagnostics/events?after=' + str(admitted['seq']), token=token)
                self.assertEqual(status, 200)
                self.assertTrue(all(e['seq'] > admitted['seq'] for e in page['events']))
                second = next(e for e in page['events'] if e['event'] == 'submit.admitted')
                self.assertNotIn('trace', second)
                self.assertNotIn('attempt', second)
                self.assertEqual(second['module'], 'cli')
                self.assertEqual(second['phase'], 'submit')
                self.assertEqual(second['source'], 'live')
                status, empty = http_call(port, '/diagnostics/events?after=' + str(page['latestSeq']), token=token)
                self.assertEqual(status, 200)
                self.assertEqual(empty['events'], [])
                status, paged = http_call(port, '/diagnostics/events?after=0&limit=2', token=token)
                self.assertEqual(status, 200)
                self.assertEqual(len(paged['events']), 2)
                status, fallback = http_call(port, '/diagnostics/events?after=bad&limit=bad', token=token)
                self.assertEqual(status, 200)
                self.assertGreaterEqual(len(fallback['events']), 1)
                dump = json.dumps(http_call(port, '/diagnostics/events?after=0&limit=128', token=token)[1], ensure_ascii=False)
                for canary in CANARIES + ('CANARY_PROMPT_SECOND', 'http-sub-one', 'http-sub-two', 'INVALID TRACE'):
                    self.assertNotIn(canary, dump)
                self.assertIn('trace-http_1', dump)
                self.assertIn('"attempt": 7', dump)
                status, all_events = http_call(port, '/diagnostics/events?after=0&limit=128', token=token)
                self.assertEqual(status, 200)
                self.assertTrue(all(e['source'] in ('live', 'replay', 'startup') for e in all_events['events']))
                self.assertTrue(all(e['module'] in ('bridge', 'cli') for e in all_events['events']))
                self.assertTrue(any(e['event'] == 'bridge.start' and e['module'] == 'bridge' and e['phase'] == 'start' for e in all_events['events']))
            finally:
                if proc.poll() is None:
                    proc.terminate()
                    try:
                        proc.communicate(timeout=6)
                    except subprocess.TimeoutExpired:
                        proc.kill()
                        proc.communicate(timeout=4)

    def test_diagnostics_endpoint_does_not_keep_idle_bridge_alive(self):
        with tempfile.TemporaryDirectory(prefix='luma-diag-idle-') as directory:
            token = 'fixture-diag-idle-token-' + 'x' * 48
            token_file = pathlib.Path(directory) / 'token'
            token_file.write_text(token, encoding='utf-8')
            port = free_port()
            env = {
                'HOME': directory,
                'PATH': os.environ.get('PATH', '/usr/bin:/bin'),
                'LANG': 'C.UTF-8',
                'LUMA_BRIDGE_IDLE_EXIT_SEC': '2',
            }
            proc = subprocess.Popen(
                [sys.executable, '-I', '-B', str(ASSETS / 'main.py'), str(port), str(token_file), str(pathlib.Path(directory) / 'state')],
                cwd=directory, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            try:
                wait_health(port, token)
                started = time.monotonic()
                polls = 0
                while time.monotonic() - started < 2.4 and proc.poll() is None:
                    try:
                        status, body = http_call(port, '/diagnostics/events', token=token, timeout=0.5)
                        if status == 200:
                            polls += 1
                    except Exception:
                        pass
                    time.sleep(0.2)
                returncode = proc.wait(timeout=5)
                self.assertEqual(returncode, 0)
                self.assertGreater(polls, 0)
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait(timeout=4)


if __name__ == '__main__':
    unittest.main(verbosity=2)
