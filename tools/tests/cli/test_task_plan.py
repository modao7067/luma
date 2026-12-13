#!/usr/bin/env python3
import json
import pathlib
import sys
import tempfile
import unittest
from unittest import mock

sys.dont_write_bytecode = True
sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[3] / 'apps/gui/app/src/main/assets/cli_bridge'))

from luma_cli.acp import AcpSession
from luma_cli.antigravity_agy_acp import AntigravityAgyAcpSession
from luma_cli.base import item
from luma_cli.claude import ClaudeSession
from luma_cli.claude_pty import ClaudePtySession
from luma_cli.codebuddy import CodeBuddyProjection
from luma_cli.dsh import DshSession
from luma_cli.global_usage import summarize_codex_rollout
from luma_cli.grok import GrokSession
from luma_cli.kimi import KimiSession
from luma_cli.kimi_web import KimiWebSession
from luma_cli.qoder import QoderSession


class TaskPlanBridgeTest(unittest.TestCase):
    def _cfg(self, cli, native_id='sess-1'):
        return {'cli': cli, 'cwd': '/tmp', 'nativeId': native_id}

    def _init_acp(self, session, native_id='sess-1'):
        session.current_submission = None
        session.chunk_id = None
        session.chunk_kind = None
        session.preexisting_tool_ids = set()
        session.update(nativeId=native_id)
        return session

    def test_acp_standard_plan_replace_clear_and_malformed(self):
        s = self._init_acp(AcpSession(self._cfg('Generic'), lambda: None))
        s.row(item('u1', 'user', 'Build feature', origin='native'))
        s.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'sess-1',
                'update': {
                    'sessionUpdate': 'plan',
                    'entries': [
                        {'content': 'Inspect files', 'priority': 'high', 'status': 'completed'},
                        {'content': 'Edit module', 'priority': 'medium', 'status': 'in_progress'},
                        {'content': 'Run checks', 'priority': 'low', 'status': 'pending'},
                    ],
                },
            },
        })
        plan = s.data['taskPlan']
        self.assertEqual(plan['source'], 'acp')
        self.assertEqual(plan['turnOrdinal'], 1)
        self.assertEqual([e['status'] for e in plan['entries']], ['completed', 'in_progress', 'pending'])
        self.assertEqual(plan['entries'][0]['priority'], 'high')
        snap = s.snapshot()
        snap['taskPlan']['entries'][0]['text'] = 'mutated'
        self.assertEqual(s.data['taskPlan']['entries'][0]['text'], 'Inspect files')
        s.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'sess-1',
                'update': {'sessionUpdate': 'plan', 'entries': 'invalid'},
            },
        })
        self.assertEqual(len(s.data['taskPlan']['entries']), 3)
        s.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'sess-1',
                'update': {'sessionUpdate': 'plan', 'entries': []},
            },
        })
        self.assertIsNone(s.data['taskPlan'])

    def test_agy_live_and_transcript_hydrate_and_failed_fallback(self):
        s = self._init_acp(AntigravityAgyAcpSession(self._cfg('Antigravity', 'conv-1'), lambda: None), 'conv-1')
        s.row(item('u1', 'user', 'Verify build', origin='native'))
        steps = [
            {'title': 'Step 1', 'status': 'done'},
            {'title': 'Step 2', 'status': 'in_progress'},
            {'title': 'Step 3', 'status': 'skipped'},
            {'title': 'Step 4', 'status': 'failed'},
            {'title': 'Step 5', 'status': 'pending'},
        ]
        s.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'conv-1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'tc-1',
                    'name': 'update_steps',
                    'title': 'Run update_steps',
                    'rawInput': {'steps': steps},
                    'status': 'completed',
                    'kind': 'other',
                },
            },
        })
        self.assertEqual(s.rows['tool-tc-1']['kind'], 'task_plan')
        self.assertEqual([e['status'] for e in s.data['taskPlan']['entries']], ['completed', 'in_progress', 'skipped', 'failed', 'pending'])
        s.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'conv-1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'tc-bad',
                    'name': 'update_steps',
                    'rawInput': {'steps': 'bad'},
                    'status': 'completed',
                },
            },
        })
        self.assertEqual(s.rows['tool-tc-bad']['kind'], 'tool')
        s.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'conv-1',
                'update': {
                    'sessionUpdate': 'tool_call_update',
                    'toolCallId': 'tc-1',
                    'status': 'failed',
                },
            },
        })
        self.assertEqual(s.rows['tool-tc-1']['kind'], 'tool')

        with tempfile.TemporaryDirectory() as tmp:
            transcript = pathlib.Path(tmp) / 'transcript.jsonl'
            lines = [
                {'step_index': 0, 'type': 'USER_INPUT', 'content': 'Run checks'},
                {
                    'step_index': 1,
                    'type': 'PLANNER_RESPONSE',
                    'status': 'DONE',
                    'tool_calls': [
                        {
                            'name': 'update_steps',
                            'args': {
                                'steps': [
                                    {'title': 'Unit tests', 'status': 'done'},
                                    {'title': 'Lint checks', 'status': 'in_progress'},
                                ]
                            },
                        }
                    ],
                },
                {'step_index': 2, 'type': 'GENERIC', 'status': 'DONE', 'content': 'OK'},
            ]
            transcript.write_text('\n'.join(json.dumps(x) for x in lines) + '\n', encoding='utf-8')
            s2 = AntigravityAgyAcpSession(self._cfg('Antigravity', 'conv-2'), lambda: None)
            s2.update(nativeId='conv-2')
            with mock.patch('luma_cli.antigravity_agy_acp.child_log_path', return_value=str(transcript)):
                s2.refresh_parent_log(hydrate_history=True)
            self.assertEqual(s2.data['taskPlan']['source'], 'agySteps')
            self.assertEqual(s2.data['taskPlan']['turnOrdinal'], 1)
            self.assertEqual([e['text'] for e in s2.data['taskPlan']['entries']], ['Unit tests', 'Lint checks'])
            self.assertEqual(s2.rows['agy-hist:1:tool:0']['kind'], 'task_plan')

    def test_kimi_web_v2_and_kap_turns_and_subagent_isolation(self):
        s = KimiWebSession(self._cfg('Kimi Code'), lambda: None)
        kap_snap = {
            'turns': [
                {
                    'turn_id': 't1',
                    'status': 'running',
                    'items': [
                        {'item_id': 'u1', 'type': 'user_message', 'text': 'Ship feature', 'origin': {'kind': 'user'}},
                        {
                            'item_id': 'tc1',
                            'type': 'tool_call',
                            'name': 'TodoList',
                            'status': 'completed',
                            'input': {'todos': [{'title': 'Read code', 'status': 'done'}, {'title': 'Patch bug', 'status': 'in_progress'}]},
                            'display': {'kind': 'todo_list', 'items': [{'title': 'Read code', 'status': 'done'}, {'title': 'Patch bug', 'status': 'in_progress'}]},
                        },
                        {
                            'item_id': 'tc2',
                            'type': 'tool_call',
                            'name': 'TodoList',
                            'status': 'completed',
                            'input': {},
                            'display': {'kind': 'todo_list', 'items': [{'title': 'Read code', 'status': 'done'}, {'title': 'Patch bug', 'status': 'in_progress'}]},
                        },
                    ],
                }
            ]
        }
        rows = s.project(kap_snap)
        self.assertEqual(rows['tc1']['kind'], 'task_plan')
        self.assertEqual(rows['tc2']['kind'], 'task_plan')
        self.assertEqual(s._last_task_plan['turnOrdinal'], 1)
        self.assertEqual([e['status'] for e in s._last_task_plan['entries']], ['completed', 'in_progress'])
        s.project(kap_snap, prefix='sub:')
        self.assertEqual(s._last_task_plan['sourceItemId'], 'tc1')
        clear_snap = {
            'turns': [
                {
                    'turn_id': 't2',
                    'status': 'completed',
                    'items': [
                        {'item_id': 'u2', 'type': 'user_message', 'text': 'Clear it', 'origin': {'kind': 'user'}},
                        {'item_id': 'tc3', 'type': 'tool_call', 'name': 'TodoList', 'status': 'completed', 'input': {'todos': []}, 'display': {'kind': 'todo_list', 'items': []}},
                    ],
                }
            ]
        }
        s.project(clear_snap)
        self.assertIsNone(s._last_task_plan)

    def test_kimi_acp_replay_and_wire_store_clear(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdir = pathlib.Path(tmp)
            wire = sdir / 'agents' / 'main' / 'wire.jsonl'
            wire.parent.mkdir(parents=True)
            wire_lines = [
                {'type': 'context.append_message', 'message': {'role': 'user', 'content': 'Task'}},
                {'type': 'tools.update_store', 'key': 'todo', 'value': [{'title': 'First', 'status': 'in_progress'}]},
            ]
            wire.write_text('\n'.join(json.dumps(x) for x in wire_lines) + '\n', encoding='utf-8')
            s = KimiSession(self._cfg('Kimi Code', 'k1'), lambda: None)
            s.update(nativeId='k1')
            s._kimi_session_dir = sdir
            s._kimi_session_dir_id = 'k1'
            s._sync_subagents(force=True)
            self.assertEqual(s.data['taskPlan']['entries'][0]['text'], 'First')
            with wire.open('a', encoding='utf-8') as out:
                out.write(json.dumps({'type': 'tools.update_store', 'key': 'todo', 'value': []}) + '\n')
            s._sync_subagents(force=True)
            self.assertIsNone(s.data['taskPlan'])

    def test_claude_todo_write_and_tasks_and_pty_hooks(self):
        s = ClaudeSession(self._cfg('Claude Code'), lambda: None)
        s.row(item('u1', 'user', 'Refactor', origin='native'))
        s.project({
            'uuid': 'm1',
            'message': {
                'role': 'assistant',
                'content': [
                    {
                        'type': 'tool_use',
                        'id': 'tw1',
                        'name': 'TodoWrite',
                        'input': {
                            'todos': [
                                {'content': 'Audit code', 'status': 'completed'},
                                {'content': 'Edit files', 'status': 'in_progress', 'activeForm': 'Editing files'},
                            ]
                        },
                    }
                ],
            },
        })
        self.assertEqual(s.rows['tool-tw1']['kind'], 'task_plan')
        self.assertEqual(s.data['taskPlan']['entries'][1]['activeText'], 'Editing files')

        s._reset_claude_task_plan()
        s.project({
            'uuid': 'm2',
            'message': {
                'role': 'assistant',
                'content': [
                    {'type': 'tool_use', 'id': 'tc1', 'name': 'TaskCreate', 'input': {'subject': 'Write tests', 'activeForm': 'Writing tests'}}
                ],
            },
        })
        s.project({
            'uuid': 'm3',
            'message': {
                'role': 'user',
                'content': [
                    {'type': 'tool_result', 'tool_use_id': 'tc1', 'content': 'Task #42 created successfully'}
                ],
            },
        })
        s.project({
            'uuid': 'm4',
            'message': {
                'role': 'assistant',
                'content': [
                    {'type': 'tool_use', 'id': 'tu1', 'name': 'TaskUpdate', 'input': {'taskId': '42', 'status': 'in_progress'}}
                ],
            },
        })
        self.assertEqual(s.data['taskPlan']['entries'], [{'text': 'Write tests', 'status': 'in_progress', 'activeText': 'Writing tests'}])
        s.project({
            'uuid': 'm5',
            'message': {
                'role': 'assistant',
                'content': [
                    {'type': 'tool_use', 'id': 'tu2', 'name': 'TaskUpdate', 'input': {'taskId': '42', 'status': 'deleted'}}
                ],
            },
        })
        self.assertIsNone(s.data['taskPlan'])

        pty = ClaudePtySession(self._cfg('Claude Code'), lambda: None)
        pty.row(item('u1', 'user', 'Fix', origin='native'))
        pty.wake_tailer = lambda force=False: None
        pty.sync_owner_runtime_state = lambda: None
        pty.on_hook({
            'hook_event_name': 'PreToolUse',
            'tool_name': 'TodoWrite',
            'tool_use_id': 'h1',
            'tool_input': {'todos': [{'content': 'Check logs', 'status': 'in_progress'}]},
        })
        self.assertEqual(pty.rows['tool-h1']['kind'], 'task_plan')
        self.assertEqual(pty.data['taskPlan']['entries'][0]['text'], 'Check logs')

    def test_dsh_only_commits_native_todos_or_completed_legacy_writes(self):
        s = self._init_acp(DshSession(self._cfg('DeepSeek Harness'), lambda: None))
        s.row(item('u', 'user', 'Go', origin='native'))
        def write(ident, status, label=None):
            update = {'sessionUpdate': 'tool_call_update', 'toolCallId': ident, 'status': status}
            if label is not None:
                todos = [{'content': label, 'status': 'pending'}] if label else []
                update.update(sessionUpdate='tool_call', title='todo_write', rawInput={'todos': todos})
            s.event({'method': 'session/update', 'params': {'sessionId': 'sess-1', 'update': update}})
        write('a', 'completed', 'A')
        baseline = s.data['taskPlan']
        write('b', 'in_progress', '')
        self.assertEqual(s.data['taskPlan'], baseline)
        write('b', 'failed')
        write('c', 'in_progress', 'C')
        write('d', 'in_progress', 'D')
        write('c', 'failed')
        write('d', 'failed')
        self.assertEqual(s.data['taskPlan'], baseline)
        write('e', 'in_progress', 'late')
        s.event({'method': 'luma/todos/updated', 'params': {'sessionId': 'sess-1', 'todos': [], 'seq': 5}})
        write('e', 'completed')
        self.assertIsNone(s.data['taskPlan'])
        self.assertEqual(s.rows['tool-e']['kind'], 'task_plan')
        self.assertEqual(s.rows['tool-c']['kind'], 'tool')

    def test_kimi_cancelled_or_pending_todo_never_replaces_confirmed_plan(self):
        s = KimiWebSession(self._cfg('Kimi Code'), lambda: None)
        initial = {'todos': [{'content': 'Keep', 'status': 'pending'}]}
        for status in ('interrupted', 'cancelled', 'running', 'failed', 'pending', 'unknown', None):
            rows = s.project_turns({'turns': [{'turn_id': 't', 'status': 'ended', 'outcome': 'interrupted', 'items': [
                {'type': 'tool_call', 'name': 'TodoList', 'item_id': 'a', 'status': 'ended', 'outcome': 'completed', 'input_text': json.dumps(initial)},
                {'type': 'tool_call', 'name': 'TodoList', 'item_id': 'b', 'status': status if status in ('pending', 'running') else 'ended', 'outcome': status, 'input_text': '{"todos":[]}'},
            ]}]})
            self.assertEqual(rows['b']['kind'], 'tool')
            self.assertEqual(s._last_task_plan['sourceItemId'], 'a')
            rows = s.project({'items': [{'kind': 'turn', 'turnId': 't', 'state': 'interrupted', 'steps': [{'frames': [
                {'kind': 'tool', 'name': 'TodoList', 'frameId': 'a', 'state': 'done', 'input': initial},
                {'kind': 'tool', 'name': 'TodoList', 'frameId': 'b', 'state': status, 'input': {'todos': []}},
            ]}]}]})
            self.assertEqual(rows['b']['kind'], 'tool')
            self.assertEqual(s._last_task_plan['sourceItemId'], 'a')

    def test_dsh_qoder_grok_codebuddy_and_codex_rollout(self):
        dsh = self._init_acp(DshSession(self._cfg('DeepSeek Harness'), lambda: None), 'd1')
        dsh.row(item('u1', 'user', 'Go', origin='native'))
        dsh.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'd1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'd-tc1',
                    'title': 'todo_write',
                    'rawInput': {'todos': [{'content': 'Step A', 'status': 'in_progress'}]},
                    'status': 'completed',
                },
            },
        })
        self.assertEqual(dsh.rows['tool-d-tc1']['kind'], 'task_plan')
        self.assertEqual(dsh.data['taskPlan']['source'], 'dshTodo')
        dsh.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'd1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'd-tc-bad',
                    'title': 'todo_write',
                    'rawInput': {'todos': [{'content': 'Dup', 'status': 'pending'}, {'content': 'Dup', 'status': 'in_progress'}]},
                    'status': 'in_progress',
                },
            },
        })
        dsh.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'd1',
                'update': {
                    'sessionUpdate': 'tool_call_update',
                    'toolCallId': 'd-tc-bad',
                    'status': 'failed',
                },
            },
        })
        self.assertEqual(dsh.rows['tool-d-tc-bad']['kind'], 'tool')
        self.assertEqual([e['text'] for e in dsh.data['taskPlan']['entries']], ['Step A'])
        dsh.event({
            'method': 'luma/todos/updated',
            'params': {
                'sessionId': 'd1',
                'seq': 12,
                'turnId': '1',
                'todos': [{'content': 'PTC step', 'status': 'in_progress'}],
            },
        })
        self.assertEqual(dsh.data['taskPlan']['entries'], [{'text': 'PTC step', 'status': 'in_progress'}])
        dsh.event({
            'method': 'luma/todos/updated',
            'params': {
                'sessionId': 'd1',
                'seq': 13,
                'turnId': '1',
                'todos': [],
            },
        })
        self.assertIsNone(dsh.data['taskPlan'])

        qoder = self._init_acp(QoderSession(self._cfg('Qoder CLI'), lambda: None), 'q1')
        qoder.row(item('u1', 'user', 'Go', origin='native'))
        qoder.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'q1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'q-tc1',
                    'name': 'TodoWrite',
                    'rawInput': {'todos': [{'description': 'Qoder step', 'status': 'pending'}]},
                    'status': 'completed',
                },
            },
        })
        self.assertEqual(qoder.rows['tool-q-tc1']['kind'], 'task_plan')
        self.assertEqual(qoder.data['taskPlan']['entries'][0]['text'], 'Qoder step')

        grok = self._init_acp(GrokSession(self._cfg('Grok Build'), lambda: None), 'g1')
        grok.loading = False
        grok.processing_replay = False
        grok.seen_events = set()
        grok.background_tools = {}
        grok.child_sessions = {}
        grok.row(item('u1', 'user', 'Go', origin='native'))
        grok.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'g1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'g-tc1',
                    'name': 'TodoWrite',
                    'rawInput': {'todos': [{'content': 'First', 'status': 'in_progress'}, {'content': 'Second', 'status': 'pending'}]},
                    'status': 'completed',
                },
            },
        })
        grok.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'g1',
                'update': {
                    'sessionUpdate': 'tool_call',
                    'toolCallId': 'g-tc2',
                    'name': 'TodoWrite',
                    'rawInput': {'merge': True, 'todos': [{'content': 'First', 'status': 'completed'}]},
                    'status': 'completed',
                },
            },
        })
        self.assertEqual([(e['text'], e['status']) for e in grok.data['taskPlan']['entries']], [('First', 'completed'), ('Second', 'pending')])

        cb = self._init_acp(CodeBuddyProjection(self._cfg('CodeBuddy Code'), lambda: None), 'c1')
        cb.replaying_history = False
        cb.external_request = None
        cb.current_submission = None
        cb.row(item('u1', 'user', 'Go', origin='native'))
        cb.event({
            'method': 'session/update',
            'params': {
                'sessionId': 'c1',
                'update': {
                    'sessionUpdate': 'plan',
                    'entries': [{'content': 'CodeBuddy step', 'status': 'in_progress', 'priority': 'high'}],
                },
            },
        })
        self.assertEqual(cb.data['taskPlan']['entries'][0]['text'], 'CodeBuddy step')

        with tempfile.TemporaryDirectory() as tmp:
            rollout = pathlib.Path(tmp) / 'rollout.jsonl'
            rows = [
                {'type': 'event_msg', 'payload': {'type': 'user_message', 'message': 'Run plan'}},
                {
                    'type': 'response_item',
                    'payload': {
                        'type': 'function_call',
                        'name': 'update_plan',
                        'arguments': json.dumps({
                            'explanation': 'Verify changes',
                            'plan': [
                                {'step': 'Edit bridge', 'status': 'completed'},
                                {'step': 'Run tests', 'status': 'inProgress'},
                            ],
                        }),
                    },
                },
            ]
            rollout.write_text('\n'.join(json.dumps(r) for r in rows) + '\n', encoding='utf-8')
            summary = summarize_codex_rollout(rollout, catalog={})
            self.assertEqual(summary['userTurnCount'], 1)
            self.assertEqual(summary['taskPlan']['explanation'], 'Verify changes')
            self.assertEqual([e['status'] for e in summary['taskPlan']['entries']], ['completed', 'in_progress'])


if __name__ == '__main__':
    unittest.main()
