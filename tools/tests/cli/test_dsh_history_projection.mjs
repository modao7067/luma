import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { realpathSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createChildStream, createPresetController, inboxSnapshot, mutateInbox, inferChildStatusFromEvents, mapSubagentStatus, projectHistory, toolKindFor, toolUpdate } from '../../../apps/gui/app/src/main/assets/cli_bridge/luma_cli/dsh_acp.mjs';

const dsh = process.env.LUMA_DSH_PACKAGE ?? dirname(dirname(realpathSync(
  execFileSync('which', ['dsh'], { encoding: 'utf8' }).trim())));
const api = await import(pathToFileURL(join(dsh, 'node_modules/@deepseek-ai/dsh-session/lib/index.js')).href);

const llm = await import(pathToFileURL(join(dsh, 'node_modules/@deepseek-ai/dsh-llm/lib/index.js')).href);
const user = (seq, id, text, surfaceOp = 'append') => ({
  type: 'user/message', seq, time: seq, surfaceOp,
  data: { id, role: 'user', source: { kind: 'user' }, content: [{ type: 'text', text }] },
});
const assistant = (seq, id, content, extra = {}) => ({
  type: 'assistant/message', seq, time: seq, surfaceOp: 'append',
  data: { turn: 1, step: 1, message: { id, role: 'assistant', content,
    source: { kind: 'model', provider: 'fixture', model: 'fixture' } }, stream: [], ...extra },
});
const events = [
  { type: 'turn/start', seq: 0, time: 0, data: { turn: 1 } },
  user(1, 'same-a', 'repeated'),
  user(2, 'same-b', 'repeated'),
  assistant(3, 'assistant', [
    { type: 'reasoning', text: 'native reasoning' },
    { type: 'text', text: 'native body' },
    { type: 'tool-call', id: 'tool-a', name: 'read', arguments: '{}' },
  ], { interrupted: true }),
  { type: 'tool/call', seq: 4, time: 4,
    data: { turn: 1, step: 1, callId: 'tool-a', name: 'read', arguments: '{}' } },
  { type: 'tool/result', seq: 5, time: 5, surfaceOp: 'append', data: {
    turn: 1, step: 1, error: { code: api.TOOL_OUTCOME_UNKNOWN, name: 'ToolOutcomeUnknownError' },
    message: { id: 'result-a', role: 'tool', toolCallId: 'tool-a', isError: true,
      source: { kind: 'tool', callId: 'tool-a' },
      content: [{ type: 'text', text: 'original native recovery' }] },
  } },
  user(6, 'summary', 'model-only compaction copy', { op: 'replace', startSeq: 1, endSeq: 2 }),
  { type: 'session/title', seq: 7, time: 7, data: { title: 'native title' } },
  { type: 'plan/mode', seq: 8, time: 8, data: { enabled: true } },
  { type: 'goal/change', seq: 9, time: 9, data: { active: true, goal: 'ship feature' } },
  { type: 'subagent/start', seq: 10, time: 10, data: { sessionId: 'child-1', agentName: 'explore', callId: 'tool-a', task: 'inspect repo', turn: 1 } },
  { type: 'subagent/end', seq: 11, time: 11, data: { sessionId: 'child-1', agentName: 'explore', callId: 'tool-a', status: 'done', durationMs: 1200 } },
];

const projected = projectHistory(events, api);
const users = projected.messages.filter(row => row.role === 'user');
assert.equal(users.length, 2);
assert.deepEqual(users.map(row => row.text), ['repeated', 'repeated']);
assert(!projected.messages.some(row => row.text.includes('model-only')));
const reasoning = projected.messages.find(row => row.kind === 'reasoning');
assert.equal(reasoning.status, 'cancelled');
assert.equal(reasoning.timestampMs, 3);
assert.equal(reasoning.completedAtMs, 3);
assert.equal(users[0].timestampMs, 1);
const tool = projected.messages.find(row => row.id === 'tool-tool-a');
assert.equal(tool.status, 'unknown');
assert.equal(tool.timestampMs, 4);
assert.equal(tool.completedAtMs, 5);
assert.equal(tool.toolKind, 'read');
assert.equal(tool.outcome, 'original native recovery');
assert.equal(projected.title, 'native title');
assert.equal(projected.throughSeq, 11);
assert.equal(projected.planMode, true);
assert.deepEqual(projected.goal, { active: true, goal: 'ship feature' });
assert.equal(projected.subagents.length, 1);
assert.equal(projected.subagents[0].id, 'child-1');
assert.equal(projected.subagents[0].status, 'succeeded');
assert.equal(users[0].turnId, '1');
assert.deepEqual(projectHistory(events, api), projected);
assert.equal(toolKindFor('bash'), 'execute');
assert.equal(toolKindFor('read'), 'read');
assert.equal(toolKindFor('apply_patch'), 'edit');
assert.equal(toolKindFor('job_output'), 'execute');
assert.equal(toolKindFor('list_agents'), 'read');
assert.equal(toolKindFor('grep'), 'search');
assert.equal(toolKindFor('web_fetch'), 'fetch');
assert.equal(toolKindFor('unknown_tool'), 'other');
const v03Projected = projectHistory([
  { type: 'turn/start', seq: 0, time: 0, data: { turn: 2 } },
  { type: 'plan/mode', seq: 1, time: 1, data: { active: true } },
  { type: 'goal/change', seq: 2, time: 2, data: { operation: 'create', goal: { id: 'g1', objective: 'ship v03', phase: 'active', revision: 1 } } },
  { type: 'tool/call', seq: 3, time: 3, data: { turn: 2, step: 1, callId: 'sub-call-1', name: 'subagent', arguments: JSON.stringify({ name: 'helper', description: 'inspect code', prompt: 'go' }) } },
  { type: 'subagent/catalog', seq: 4, time: 4, data: { version: 3, childId: 'child-v03', childCreatedAt: 4, mode: 'continuable', label: 'inspect code', name: 'helper' } },
  { type: 'todo/write', seq: 5, time: 5, data: { todos: [{ content: 'Run PTC', status: 'in_progress' }] } },
], api);
assert.equal(v03Projected.planMode, true);
assert.deepEqual(v03Projected.goal, { active: true, goal: 'ship v03' });
assert.deepEqual(v03Projected.todoSnapshot, { todos: [{ content: 'Run PTC', status: 'in_progress' }], eventSeq: 5, turnId: '2' });
assert.equal(v03Projected.subagents.length, 1);
assert.equal(v03Projected.subagents[0].id, 'child-v03');
assert.equal(v03Projected.subagents[0].name, 'helper');
assert.equal(v03Projected.subagents[0].itemId, 'tool-sub-call-1');
assert.equal(v03Projected.subagents[0].turnId, '2');
const live = toolUpdate({ method: 'session/update', params: { sessionId: 's', update: {
  sessionUpdate: 'tool_call', toolCallId: 't', title: 'read', kind: 'other', rawInput: { path: '/tmp/x' } } } });
assert.equal(live.params.update.kind, 'read');
assert.deepEqual(live.params.update.locations, [{ path: '/tmp/x' }]);
const updateOnly = { method: 'session/update', params: { sessionId: 's', update: {
  sessionUpdate: 'tool_call_update', toolCallId: 't', status: 'completed' } } };
assert.equal(toolUpdate(updateOnly), updateOnly);
if (llm.expandAssistantStream) {
  const stream = [
    { type: 'reasoning-chunks', index: 4, time0: 1000, dt: [1800], texts: ['first', 'second'] },
    { type: 'text-chunks', index: 5, time0: 5000, dt: [], texts: ['final'] },
  ];
  const event = assistant(2, 'timed', [{ type: 'reasoning', text: 'firstsecond' }, { type: 'text', text: 'final' }], { stream });
  event.time = 8000;
  const [thought, reply] = projectHistory([event], api, llm).messages;
  assert.equal(thought.timestampMs, 1000);
  assert.equal(thought.completedAtMs, 2800);
  assert.equal(reply.timestampMs, 5000);
}

for (const [reason, expected] of Object.entries({
  completed: 'succeeded', error: 'failed', aborted: 'cancelled', interrupted: 'cancelled',
  'max-tokens': 'failed', refusal: 'failed', blocked: 'failed', unexpected: 'unknown',
})) {
  assert.equal(mapSubagentStatus(reason), expected);
  for (const wire of [reason, { kind: reason }]) {
    assert.equal(mapSubagentStatus(inferChildStatusFromEvents([{ type: 'turn/end', data: { reason: wire } }])), expected);
  }
}

{
  const message = (id, kind) => ({ id, role: 'user', source: { kind }, content: [{ type: 'text', text: 'same text' }] });
  const inbox = {
    nextStep: [],
    nextTurn: [],
    remove(id) {
      for (const lane of [this.nextTurn, this.nextStep]) {
        const index = lane.findIndex(m => m.id === id);
        if (index >= 0) return lane.splice(index, 1).length === 1;
      }
      return false;
    },
  };
  const parent = { inbox, steer(msg) { inbox.nextStep.push(msg); } };
  for (const id of ['worker', 'reviewer']) {
    inbox.nextStep.push(message(id, 'subagent-settled'));
    assert.deepEqual(inboxSnapshot(parent), []);
  }
  inbox.nextTurn.push(message('relay', 'agent-message'), message('queued', 'user'));
  inbox.nextStep.push(message('guide', 'user'));
  assert.deepEqual(inboxSnapshot(parent).map(m => [m.id, m.canSteer]), [['guide', false], ['queued', true]]);
  for (const id of ['worker', 'relay']) {
    for (const action of ['remove', 'steer']) assert.throws(() => mutateInbox(parent, { id, action }), /no longer pending/);
  }
  mutateInbox(parent, { id: 'queued', action: 'steer' });
  assert.throws(() => mutateInbox(parent, { id: 'queued', action: 'steer' }), /no longer pending/);
  mutateInbox(parent, { id: 'guide', action: 'remove' });
  assert.deepEqual(inboxSnapshot(parent).map(m => m.id), ['queued']);
  assert.deepEqual(inbox.nextStep.map(m => m.id), ['worker', 'reviewer', 'queued']);
  assert.deepEqual(inbox.nextTurn.map(m => m.id), ['relay']);
}

const updates = [];
const children = createChildStream(api, llm, update => updates.push(update));
children.parentEvent(events[0]);
children.parentEvent({type: 'tool/call', seq: 1, data: {callId: 'spawn', name: 'subagent', arguments: '{"name":"worker"}'}});
children.parentEvent({type: 'subagent/catalog', seq: 2, data: {childId: 'child', name: 'worker', label: 'task'}});
const offsets = [];
const childEvents = [events[0]];
const childSession = {id: 'child', snapshotEvents(from) { offsets.push(from); return childEvents.slice(from); }};
children.lifecycle('subagent/start', 'child', {runId: 'first'}, childSession);
children.restore({id: 'other'}, [{type: 'turn/end', seq: 0, data: {reason: {kind: 'error'}}}], false);
for (const event of [
  {type: 'tool/call', seq: 1, time: 20, data: {callId: 'read', name: 'read', arguments: '{}'}},
  {type: 'tool/result', seq: 2, time: 30, surfaceOp: 'append', data: {turn: 1, step: 1, message: {
    id: 'res', role: 'tool', toolCallId: 'read', content: [{type: 'text', text: 'ok'}], source: {kind: 'tool', callId: 'read'},
  }}},
  assistant(3, 'reply', [{type: 'text', text: 'done'}]),
]) {
  childEvents.push(event);
  children.update(childSession, event);
}
await new Promise(resolve => setTimeout(resolve, 150));
assert.equal(updates.length, 2);
assert.equal(updates[1].itemId, 'tool-spawn');
assert.equal(updates[1].messages.length, 2);
assert.equal(updates[1].messages[0].outcome, 'ok');
assert.equal(updates[1].messages[0].turnId, '1');
assert.equal(updates[1].detail, 'done');
children.lifecycle('subagent/end', 'child', {runId: 'first', stopReason: 'max-tokens'}, childSession);
assert.deepEqual(offsets, [0, 4]);
assert.equal(updates.at(-1).status, 'failed');
assert.ok(updates.every(row => row.id === 'child'));
children.lifecycle('subagent/start', 'child', {runId: 'second'}, childSession);
children.lifecycle('subagent/end', 'child', {runId: 'first', stopReason: 'completed'}, childSession);
assert.equal(updates.at(-1).status, 'running');
children.close();

let allowed;
let root;
let failLog = false;
const presetEvents = [];
const agent = {
  status: 'idle',
  session: { id: 'preset', snapshotEvents: () => presetEvents, append(type, data) {
    if (failLog) throw new Error('log unavailable');
    presetEvents.push({type, data});
  } },
  ctx: { tools: {
    names: () => ({restrictable: ['bash', 'edit']}),
    restrict(filter) { allowed = filter.allow; return () => { allowed = null; }; },
    setRoot(registry) { assert.ok(!root); root = registry; return () => { root = null; }; },
  } },
};
const controller = createPresetController({loader: {async import(name) {
  if (name.endsWith('-ptc')) throw new Error('PTC unavailable');
  return { NativeToolRegistry: class {} };
}}}, api, new Set());
const first = controller.applyAgentPreset(agent, 'minimal');
assert.ok(controller.blocked('preset'));
await assert.rejects(controller.applyAgentPreset(agent, 'standard'), /idle/);
await first;
await assert.rejects(controller.applyAgentPreset(agent, 'ptc'), /PTC unavailable/);
assert.deepEqual(allowed, ['bash']);
assert.equal(controller.getAgentPreset(agent), 'minimal');
failLog = true;
await assert.rejects(controller.applyAgentPreset(agent, 'standard'), /log unavailable/);
assert.equal(presetEvents.length, 1);
assert.equal(controller.getAgentPreset(agent), 'minimal');
assert.deepEqual(allowed, ['bash']);
assert.ok(!controller.blocked('preset'));
agent.ctx.tools.restrict = () => { throw new Error('restriction failed'); };
await assert.rejects(controller.applyAgentPreset(agent, 'standard'), /reconnect/);
assert.ok(controller.blocked('preset'));
await controller.close('preset');

{
  const delivered = projectHistory([
    { type: 'turn/start', seq: 0, time: 0, data: { turn: 2 } },
    { type: 'tool/call', seq: 1, time: 1000, data: { turn: 2, step: 1, callId: 'present-a', name: 'present', arguments: '{}' } },
    { type: 'deliverables/presented', seq: 2, time: 2200, data: { turn: 2, callId: 'present-a', files: [
      { path: '/work/report.pdf', description: 'Final report' },
      { path: '/work/preview.png' },
      { path: '' },
    ] } },
    { type: 'tool/call', seq: 3, time: 2250, data: { turn: 2, step: 2, callId: 'after-present', name: 'read', arguments: '{}' } },
    assistant(4, 'answer', [{ type: 'text', text: 'Native answer stays untouched.' }], { turn: 2, step: 3 }),
    { type: 'deliverables/presented', seq: 5, time: 2300, data: { turn: 2, callId: 'present-b', files: [
      { path: '/work/report.pdf', description: 'Updated report' },
      { path: '/work/appendix.txt' },
    ] } },
    { type: 'deliverables/presented', seq: 6, time: 2400, data: { turn: 2, callId: '', files: [{ path: '/work/invalid.txt' }] } },
    { type: 'turn/end', seq: 7, time: 2500, data: { turn: 2, reason: { kind: 'completed' } } },
  ], api);
  const rows = delivered.messages.filter(row => row.id.startsWith('dsh-deliverables-'));
  assert.equal(rows.length, 1);
  assert.equal(rows[0].id, 'dsh-deliverables-2');
  assert.equal(rows[0].role, 'assistant');
  assert.equal(rows[0].text, '');
  assert.equal(rows[0].status, 'completed');
  assert.equal(rows[0].turnId, '2');
  assert.equal(rows[0].timestampMs, 2300);
  assert.deepEqual(rows[0].media, [
    { source: '/work/report.pdf', name: 'report.pdf', mimeType: '', description: 'Updated report' },
    { source: '/work/preview.png', name: 'preview.png', mimeType: '' },
    { source: '/work/appendix.txt', name: 'appendix.txt', mimeType: '' },
  ]);
  assert.deepEqual(
    delivered.messages.map(row => row.id),
    ['tool-present-a', 'tool-after-present', 'dsh-message-answer-0', 'dsh-deliverables-2'],
  );
  assert.equal(delivered.messages.find(row => row.id === 'dsh-message-answer-0').text, 'Native answer stays untouched.');
}

{
  const ptcProjected = projectHistory([
    { type: 'turn/start', seq: 0, time: 0, data: { turn: 3 } },
    { type: 'tool/call', seq: 1, time: 100, data: { turn: 3, step: 1, callId: 'rc-1', name: 'run_code', arguments: '{}' } },
    { type: 'tool/ptc-dispatch-start', seq: 2, time: 110, data: { rootCallId: 'rc-1', parentCallId: 'rc-1', subCallId: 'rc-1:ptc:1', name: 'subagent', arguments: { name: 'audit-claude', description: 'Audit Claude bridge' } } },
    { type: 'tool/ptc-dispatch-start', seq: 3, time: 115, data: { rootCallId: 'rc-1', parentCallId: 'rc-1', subCallId: 'rc-1:ptc:2', name: 'subagent', arguments: { name: 'audit-kimi', description: 'Audit Kimi bridge', agent_preset: 'ptc' } } },
    { type: 'subagent/catalog', seq: 4, time: 120, data: { version: 3, childId: 'child-claude', mode: 'continuable', label: 'Audit Claude bridge', name: 'audit-claude' } },
    { type: 'subagent/catalog', seq: 5, time: 125, data: { version: 3, childId: 'child-kimi', mode: 'continuable', label: 'Audit Kimi bridge', name: 'audit-kimi' } },
  ], api);
  assert.equal(ptcProjected.subagents.length, 2);
  assert.equal(ptcProjected.subagents[0].itemId, 'tool-rc-1');
  assert.equal(ptcProjected.subagents[0].turnId, '3');
  assert.equal(ptcProjected.subagents[0].name, 'audit-claude');
  assert.equal(ptcProjected.subagents[0].role, '');
  assert.equal(ptcProjected.subagents[1].itemId, 'tool-rc-1');
  assert.equal(ptcProjected.subagents[1].turnId, '3');
  assert.equal(ptcProjected.subagents[1].name, 'audit-kimi');
  assert.equal(ptcProjected.subagents[1].role, 'ptc');
}

{
  const liveUpdates = [];
  const liveChildren = createChildStream(api, llm, update => liveUpdates.push(update));
  liveChildren.parentEvent({ type: 'turn/start', seq: 0, time: 0, data: { turn: 4 } });
  liveChildren.parentEvent({ type: 'tool/call', seq: 1, time: 10, data: { turn: 4, step: 1, callId: 'rc-live', name: 'run_code', arguments: '{}' } });
  liveChildren.parentEvent({ type: 'tool/ptc-dispatch-start', seq: 2, time: 11, data: { rootCallId: 'rc-live', parentCallId: 'rc-live', subCallId: 'rc-live:ptc:1', name: 'subagent', arguments: { name: 'audit-codex', description: 'Audit Codex' } } });
  const liveChildSession = { id: 'child-live', snapshotEvents() { return []; } };
  liveChildren.lifecycle('subagent/start', 'child-live', { runId: 'r-live', provider: 'spawn', parentSessionId: 'parent', id: 'child-live', local: true }, liveChildSession);
  assert.equal(liveUpdates.length, 0);
  liveChildren.parentEvent({ type: 'subagent/catalog', seq: 3, time: 12, data: { version: 3, childId: 'child-live', mode: 'continuable', label: 'Audit Codex', name: 'audit-codex' } });
  await new Promise(resolve => setTimeout(resolve, 150));
  assert.equal(liveUpdates.length, 1);
  assert.equal(liveUpdates[0].itemId, 'tool-rc-live');
  assert.equal(liveUpdates[0].turnId, '4');
  assert.equal(liveUpdates[0].name, 'audit-codex');
  assert.equal(liveUpdates[0].role, '');
  assert.equal(liveUpdates[0].status, 'running');
  liveChildren.close();
}

{
  let composed = 'standard';
  let failLog = false;
  let failRollback = false;
  let failBeforeRecompose = false;
  let recomposeCalls = [];
  const nativeEvents = [];
  const reg = {
    async list() {
      return [
        { id: 'standard', name: 'Standard', description: 'Default' },
        { id: 'minimal', name: 'Minimal', description: 'Minimal' },
        { id: 'ptc', name: 'PTC', description: 'PTC' },
      ];
    },
    composedPreset() { return composed; },
    async recompose(agentCtx, id) {
      recomposeCalls.push(id);
      if (failRollback) throw new Error('rollback failed');
      composed = id;
      return { id };
    },
    async select(targetAgent, id) {
      if (failBeforeRecompose) throw new Error('This session has already started');
      const preset = await this.recompose(targetAgent.ctx, id);
      targetAgent.session.append('agent-preset/selected', { agentPreset: preset.id });
      return preset.id;
    },
  };
  const nativeController = createPresetController({ get(name) { return name === 'agentPresets' ? reg : undefined; } }, api, new Set());
  const nativeAgent = {
    id: 'native-preset',
    status: 'idle',
    ctx: {},
    session: {
      id: 'native-preset',
      snapshotEvents: () => nativeEvents,
      append(type, data) {
        if (failLog) throw new Error('log unavailable');
        nativeEvents.push({ type, data });
      },
    },
  };
  await nativeController.applyAgentPreset(nativeAgent, 'minimal', true);
  assert.equal(composed, 'minimal');
  assert.equal(nativeController.getAgentPreset(nativeAgent), 'minimal');
  assert.ok(!nativeController.blocked('native-preset'));

  recomposeCalls = [];
  await assert.rejects(nativeController.applyAgentPreset(nativeAgent, 'unknown', true), /Unknown agent preset/);
  assert.deepEqual(recomposeCalls, []);
  assert.ok(!nativeController.blocked('native-preset'));

  failBeforeRecompose = true;
  await assert.rejects(nativeController.applyAgentPreset(nativeAgent, 'ptc', true), /already started/);
  assert.deepEqual(recomposeCalls, []);
  assert.equal(composed, 'minimal');
  assert.ok(!nativeController.blocked('native-preset'));
  failBeforeRecompose = false;

  failLog = true;
  await assert.rejects(nativeController.applyAgentPreset(nativeAgent, 'ptc', true), /log unavailable/);
  assert.deepEqual(recomposeCalls, ['ptc', 'minimal']);
  assert.equal(composed, 'minimal');
  assert.equal(nativeController.getAgentPreset(nativeAgent), 'minimal');
  assert.ok(!nativeController.blocked('native-preset'));

  recomposeCalls = [];
  await assert.rejects((async () => {
    const origRecompose = reg.recompose;
    reg.recompose = async (agentCtx, id) => {
      recomposeCalls.push(id);
      if (id === 'minimal') throw new Error('rollback failed');
      composed = id;
      return { id };
    };
    try {
      await nativeController.applyAgentPreset(nativeAgent, 'ptc', true);
    } finally {
      reg.recompose = origRecompose;
    }
  })(), /reconnect/);
  assert.deepEqual(recomposeCalls, ['ptc', 'minimal']);
  assert.ok(nativeController.blocked('native-preset'));
  await assert.rejects(nativeController.applyAgentPreset(nativeAgent, 'standard', true), /idle/);
  await nativeController.close('native-preset');
  assert.ok(!nativeController.blocked('native-preset'));

  failRollback = true;
  await assert.rejects(nativeController.applyAgentPreset(nativeAgent, 'ptc', false), /reconnect/);
  assert.ok(nativeController.blocked('native-preset'));
  await nativeController.close('native-preset');
}

console.log('PASS constructed native-type projection events with installed official helpers: repeated text keeps native IDs; compaction retains human history; interrupted prefix; unknown tool result; native title and stable provenance.');
