import { randomUUID } from 'node:crypto';
import { Readable, Writable } from 'node:stream';

export const name = 'luma-dsh-acp';
export const inject = ['loader', 'agents', 'llm', 'sessionPersistence', 'sessions'];

const PREFIX = 'luma/permissions/';
const HISTORY = 'luma/history/read';
const BALANCE = 'luma/balance/read';
const isZh = () => String(process.env.LUMA_LANG ?? 'zh').trim().toLowerCase().startsWith('zh');
const tr = (zh, en) => (isZh() ? zh : en);

const TOOL_KINDS = {
  bash: 'execute', pwsh: 'execute', run_code: 'execute', terminal_open: 'execute', terminal_send: 'execute',
  terminal_signal: 'execute', terminal_close: 'execute', job_output: 'execute', job_kill: 'execute',
  read: 'read', read_image: 'read', list_subagent_models: 'read', terminal_list: 'read', terminal_read: 'read',
  job_list: 'read', list_agents: 'read', get_goal: 'read', schedule_list: 'read', schedule_view: 'read',
  write: 'edit', edit: 'edit', str_replace_editor: 'edit', apply_patch: 'edit',
  glob: 'search', grep: 'search', session_search: 'search', session_event_search: 'search',
  session_event_trace: 'search', session_trace: 'search',
  web_fetch: 'fetch', web_search: 'fetch', session_event_read: 'read',
};

function builtinPresets() {
  return [
    {
      id: 'standard',
      name: tr('标准模式', 'Standard mode'),
      description: tr(
        '处理代码、文件和资料，适合大多数任务。Agent 会按需使用检索、编辑和终端等工具。',
        'Work with code, files, and information. Suitable for most tasks, with search, editing, terminal commands, and other tools available as needed.',
      ),
    },
    {
      id: 'chat',
      name: tr('聊天模式', 'Chat mode'),
      description: tr(
        '接近 DeepSeek 网页端的对话体验：按需联网搜索、阅读链接后作答。不读写文件，也不运行命令。',
        'A conversation close to DeepSeek Chat on the web. It searches the web and reads links as needed, and does not read or change files or run commands.',
      ),
    },
    {
      id: 'ptc',
      name: tr('PTC 模式', 'PTC mode'),
      description: tr(
        '包含标准模式的所有能力，更适合批量调用工具，并对结果进行筛选、整理、去重、统计或汇总的任务。',
        'Includes all Standard mode capabilities. Better suited to tasks that call tools in batches and then filter, organize, deduplicate, count, or summarize the results.',
      ),
    },
    {
      id: 'minimal',
      name: tr('极简模式', 'Minimal mode'),
      description: tr(
        'Agent 使用终端和图片读取工具，并支持上下文压缩，适合测试和对比其基础表现。',
        'The agent uses a terminal and image reading, with context compaction. Useful for testing and comparing its basic performance.',
      ),
    },
    {
      id: 'cordis',
      name: tr('创造模式', 'Creator mode'),
      description: tr(
        '用对话定制 DSH：让 Agent 编写插件，添加新功能或界面；也能组合工具和提示词，创建自己的模式。',
        'Customize DSH through conversation. Let the agent write plugins that add features or UI, or combine tools and prompts to create your own mode.',
      ),
    },
  ];
}

export function toolKindFor(name) { return TOOL_KINDS[String(name ?? '')] ?? 'other'; }

export function toolUpdate(message) {
  const update = message?.method === 'session/update' ? message.params?.update : undefined;
  if (!update || (update.sessionUpdate !== 'tool_call' && update.sessionUpdate !== 'tool_call_update')) return message;
  if (typeof update.title !== 'string' || !update.title) return message;
  const kind = toolKindFor(update.title);
  if (kind === 'other' && update.kind !== 'other') return message;
  const next = { ...update, kind };
  const raw = update.rawInput;
  if (raw && typeof raw === 'object' && !Array.isArray(raw)) {
    const path = raw.file_path ?? raw.path ?? raw.filePath;
    if (typeof path === 'string' && (kind === 'read' || kind === 'edit')) {
      next.locations = [{ path }];
      if (raw.path === undefined) next.rawInput = { ...raw, path };
    }
    if (kind === 'edit' && typeof raw.old_string === 'string') {
      next.rawInput = { ...next.rawInput, oldString: raw.old_string, newString: raw.new_string };
    }
  }
  return { ...message, params: { ...message.params, update: next } };
}

function extractBlocksText(blocks) {
  return (Array.isArray(blocks) ? blocks : []).map(b => {
    if (typeof b === 'string') return b;
    if (!b || typeof b !== 'object') return '';
    if (b.type === 'text' && typeof b.text === 'string') return b.text;
    if (b.type === 'content') return extractBlocksText(Array.isArray(b.content) ? b.content : [b.content]);
    if (typeof b.text === 'string') return b.text;
    if (typeof b.output === 'string') return b.output;
    return '';
  }).filter(Boolean).join('\n');
}

function extractSessionPreset(events, header) {
  if (Array.isArray(events)) {
    for (let i = events.length - 1; i >= 0; i -= 1) {
      const event = events[i];
      if (event?.type === 'agent-preset/selected' && typeof event.data?.agentPreset === 'string' && event.data.agentPreset.trim()) {
        return event.data.agentPreset.trim();
      }
      if (event?.type === 'agent/preset' && typeof event.data?.id === 'string' && event.data.id.trim()) {
        return event.data.id.trim();
      }
    }
  }
  if (typeof header?.agentPreset === 'string' && header.agentPreset.trim()) {
    return header.agentPreset.trim();
  }
  return 'standard';
}

export function inferChildStatusFromEvents(events) {
  for (let i = events.length - 1; i >= 0; i--) {
    const event = events[i];
    if (event.type === 'turn/start') return 'running';
    if (event.type === 'turn/end') {
      const reason = event.data?.reason;
      return (typeof reason === 'string' ? reason : reason?.kind) || 'unknown';
    }
    if (event.type === 'assistant/message' && !event.data?.turn) return 'completed';
  }
  return 'unknown';
}

export function mapSubagentStatus(nativeStatus) {
  switch (String(nativeStatus ?? '').toLowerCase()) {
    case 'running': return 'running';
    case 'done':
    case 'ok':
    case 'completed':
    case 'succeeded': return 'succeeded';
    case 'aborted':
    case 'canceled':
    case 'cancelled':
    case 'interrupted': return 'cancelled';
    case 'blocked':
    case 'refusal':
    case 'max-tokens':
    case 'failed':
    case 'error': return 'failed';
    default: return 'unknown';
  }
}

function isPresentedFile(value) {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return false;
  const { path, description } = value;
  return typeof path === 'string' && path.trim().length > 0 && (description === undefined || typeof description === 'string');
}

function isPresentedData(value) {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return false;
  const { turn, callId, files } = value;
  return typeof turn === 'number' && Number.isSafeInteger(turn) && turn >= 1 && typeof callId === 'string' && callId.length > 0 && Array.isArray(files);
}

function presentedFileName(path) {
  const at = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
  return at === -1 ? path : path.slice(at + 1);
}

function subagentRole(name, ...candidates) {
  const lowerName = String(name ?? '').trim().toLowerCase();
  for (const candidate of candidates) {
    const value = typeof candidate === 'string' ? candidate.trim() : '';
    if (!value) continue;
    if (lowerName && value.toLowerCase() === lowerName) continue;
    return value;
  }
  return '';
}

function presentedMedia(previous, files) {
  const media = Array.isArray(previous) ? previous.map(entry => ({ ...entry })) : [];
  const bySource = new Map(media.map((entry, index) => [entry?.source, index]));
  for (const file of files) {
    if (!isPresentedFile(file)) continue;
    const description = typeof file.description === 'string' ? file.description.trim() : '';
    const entry = {
      source: file.path,
      name: presentedFileName(file.path),
      mimeType: '',
      ...(description ? { description } : {}),
    };
    const index = bySource.get(entry.source);
    if (index !== undefined) media[index] = entry;
    else {
      bySource.set(entry.source, media.length);
      media.push(entry);
    }
  }
  return media;
}

async function awaitLoaderEntries(entries, timeoutMs = 10_000) {
  if (!entries.length) return;
  let timer;
  try {
    await Promise.race([
      Promise.allSettled(entries.map(async entry => {
        if (!entry.fiber) await entry.refresh?.();
        await entry.fiber?.await?.();
      })),
      new Promise(resolve => { timer = setTimeout(resolve, timeoutMs); }),
    ]);
  } finally {
    clearTimeout(timer);
  }
}

async function awaitNativeServices(ctx) {
  const coreIds = new Set([
    'permission', 'plan-mode', 'goal', 'subagent', 'commands', 'skill',
    'session-query-sqlite', 'tool-todo', 'tool-fs-search', 'tool-goal',
    'agent-team', 'agent-preset-registry', 'compaction-basic', 'token-meter', 'session-title',
    'deepseek-account', 'luma-time-context', 'luma-tool-ask-user', 'luma-tool-present',
  ]);
  const allEntries = [...ctx.loader.entries()];
  const coreEntries = allEntries.filter(item => !item.disabled && coreIds.has(item.id));
  await awaitLoaderEntries(coreEntries, 10_000);
  await Promise.resolve();
  if (ctx.get('permissionPresets')) {
    const autoEntries = allEntries.filter(item => !item.disabled && (item.id === 'luma-auto-review' || item.options?.name === '@deepseek-ai/dsh-experimental-auto-review'));
    await awaitLoaderEntries(autoEntries, 5_000);
  }
}

export function createPresetController(ctx, sessionApi, prompting) {
  const agentSelectedPresets = new Map();
  const mounts = new Map();
  const switching = new Set();
  const broken = new Set();
  let ptcApi = null;
  let nativeToolApi = null;
  let cordisRunnerApi = null;
  let cordisToolApi = null;
  let personaApi = null;

  async function listPresets() {
    const builtins = builtinPresets();
    const byId = new Map(builtins.map(item => [item.id, item]));
    const reg = ctx.get?.('agentPresets');
    if (reg && typeof reg.list === 'function') {
      try {
        const rows = await reg.list();
        const usable = (Array.isArray(rows) ? rows : [])
          .filter(row => row && typeof row.id === 'string' && row.id && !row.broken)
          .map(row => {
            const fallback = byId.get(row.id);
            return {
              id: row.id,
              name: (typeof row.name === 'string' && row.name.trim()) ? row.name.trim() : (fallback?.name ?? row.id),
              description: (typeof row.description === 'string' && row.description.trim()) ? row.description.trim() : (fallback?.description ?? ''),
            };
          });
        if (usable.length) return usable;
      } catch {}
    }
    return builtins;
  }

  function getAgentPreset(agent) {
    const reg = ctx.get?.('agentPresets');
    if (reg && typeof reg.composedPreset === 'function' && agent?.ctx) {
      try {
        const composed = reg.composedPreset(agent.ctx);
        if (typeof composed === 'string' && composed.trim()) return composed.trim();
      } catch {}
    }
    const id = agent?.session?.id;
    if (id && agentSelectedPresets.has(id)) return agentSelectedPresets.get(id);
    try {
      const events = agent?.session?.snapshotEvents?.() ?? [];
      const fromLog = extractSessionPreset(events, agent?.session?.header);
      if (id) agentSelectedPresets.set(id, fromLog);
      return fromLog;
    } catch {
      return 'standard';
    }
  }

  function canChangePreset(agent) {
    const projections = ctx.get?.('sessionProjections');
    if (agent?.session && projections) {
      try {
        if (typeof projections.getProjections === 'function') {
          const snap = projections.getProjections(agent.session, ['agentPresetSelectable']);
          if (typeof snap?.values?.agentPresetSelectable === 'boolean') return snap.values.agentPresetSelectable;
        }
      } catch {}
    }
    try {
      const events = agent?.session?.snapshotEvents?.() ?? [];
      return !events.some(e => e?.type === 'turn/start' || e?.type === 'request/header');
    } catch {
      return false;
    }
  }

  function blocked(id) {
    return switching.has(id) || broken.has(id);
  }

  async function dispose(id) {
    const effects = mounts.get(id);
    mounts.delete(id);
    if (effects) {
      for (const remove of effects.reverse()) await remove();
    }
  }

  async function mountPersona(agent, config, effects) {
    if (!ctx.get?.('systemPrompt')) return;
    try {
      personaApi ??= await ctx.loader.import('@deepseek-ai/dsh-persona');
      const plugin = personaApi.default ?? personaApi;
      if (!plugin) return;
      const effect = agent.ctx.plugin(plugin, config);
      effects.push(() => effect.dispose());
      await effect.await?.();
    } catch {}
  }

  async function install(agent, presetId, scopedRoot) {
    const tools = agent.ctx.tools;
    const effects = [];
    mounts.set(agent.session.id, effects);
    if (presetId === 'ptc') {
      if (scopedRoot) {
        ptcApi ??= await ctx.loader.import('@deepseek-ai/dsh-tool-registry-ptc');
        const registry = new ptcApi.PtcToolRegistry(agent.ctx, { name: 'run_code', host: 'bound' });
        effects.push(registry.mountRoot());
      } else {
        ptcApi ??= await ctx.loader.import('@deepseek-ai/dsh-tool-executor-ptc');
        effects.push(tools.setExecutor(new ptcApi.PtcExecutor(agent.ctx)));
      }
      return;
    }
    if (scopedRoot) {
      nativeToolApi ??= await ctx.loader.import('@deepseek-ai/dsh-tool-registry-native');
      effects.push(tools.setRoot(new nativeToolApi.NativeToolRegistry()));
    }
    if (presetId === 'chat') {
      const names = tools.names?.(agent)?.restrictable ?? tools.view?.(agent)?.restrictableNames;
      if (!names) throw new Error('DSH tool restrictions are unavailable');
      const allowed = [...names].filter(n => ['web_search', 'web_fetch'].includes(n));
      effects.push(tools.restrict({ allow: allowed }));
      await mountPersona(agent, {
        prefix: '该助手为DeepSeek，由深度求索公司创造。',
        complete: true,
        includeRuntimeContext: false,
      }, effects);
    } else if (presetId === 'minimal') {
      const names = tools.names?.(agent)?.restrictable ?? tools.view?.(agent)?.restrictableNames;
      if (!names) throw new Error('DSH tool restrictions are unavailable');
      const allowed = [...names].filter(n => ['bash', 'pwsh', 'read_image', 'ask_user_question'].includes(n));
      if (!allowed.length) throw new Error('DSH minimal tools are unavailable');
      effects.push(tools.restrict({ allow: allowed }));
      await mountPersona(agent, {
        prefix: 'You are a helpful software engineer assistant.',
        complete: true,
        includeRuntimeContext: false,
      }, effects);
    } else if (presetId === 'cordis') {
      if (!ctx.get?.('cordisInspect')) {
        cordisRunnerApi ??= await ctx.loader.import('@deepseek-ai/dsh-cordis-host-runner');
        const runner = ctx.plugin(cordisRunnerApi.default ?? cordisRunnerApi);
        await runner.await?.();
        if (!ctx.get?.('cordisInspect')) throw new Error('DSH Cordis inspection is unavailable');
      }
      cordisToolApi ??= await ctx.loader.import('@deepseek-ai/dsh-tool-cordis');
      const effect = agent.ctx.plugin(cordisToolApi);
      effects.push(() => effect.dispose());
      await effect.await?.();
      await mountPersona(agent, {
        prefix: 'You are a coding agent powered by the {{model}} model.\nYou help the user customize DeepSeek Harness itself.',
      }, effects);
    }
  }

  async function applyAgentPreset(agent, presetId, recordEvent = true) {
    const id = agent.session.id;
    if (blocked(id) || prompting.has(id) || agent.status !== 'idle') throw new Error('Preset switch requires an idle, healthy session');
    const reg = ctx.get?.('agentPresets');
    const useNative = Boolean(reg && typeof reg.select === 'function' && typeof reg.recompose === 'function');
    const builtins = builtinPresets();
    if (!useNative && !builtins.some(item => item.id === presetId)) throw new Error('Unknown agent preset: ' + presetId);
    const current = getAgentPreset(agent);
    if (recordEvent && !canChangePreset(agent)) throw new Error('Agent preset can only be switched before the first turn starts');
    if (useNative) {
      switching.add(id);
      let attemptedMutation = false;
      let restored = false;
      let before;
      let hasComposed = false;
      if (typeof reg.composedPreset === 'function' && agent?.ctx) {
        try {
          before = reg.composedPreset(agent.ctx);
          hasComposed = true;
        } catch {}
      }
      try {
        const catalog = await listPresets();
        if (!catalog.some(item => item.id === presetId)) throw new Error('Unknown agent preset: ' + presetId);
        attemptedMutation = true;
        try {
          if (recordEvent) {
            await reg.select(agent, presetId);
          } else {
            await reg.recompose(agent.ctx, presetId);
          }
          agentSelectedPresets.set(id, presetId);
        } catch (error) {
          if (!recordEvent) throw error;
          let after;
          let afterKnown = false;
          if (typeof reg.composedPreset === 'function' && agent?.ctx) {
            try {
              after = reg.composedPreset(agent.ctx);
              afterKnown = true;
            } catch {}
          }
          if (hasComposed && afterKnown && after === before) {
            restored = true;
            throw error;
          }
          const rollbackTarget = (typeof before === 'string' && before.trim()) ? before.trim() : current;
          if (!rollbackTarget) throw error;
          await reg.recompose(agent.ctx, rollbackTarget);
          if (typeof reg.composedPreset === 'function' && agent?.ctx) {
            const verified = reg.composedPreset(agent.ctx);
            if (verified !== rollbackTarget) throw new Error('DSH preset rollback did not restore ' + rollbackTarget);
          }
          agentSelectedPresets.set(id, rollbackTarget);
          restored = true;
          throw error;
        }
        return { sessionId: id, currentPreset: presetId, changeable: canChangePreset(agent), presets: await listPresets() };
      } catch (error) {
        if (!attemptedMutation || restored) throw error;
        broken.add(id);
        throw new Error('DSH preset state unavailable; reconnect: ' + error.message);
      } finally {
        switching.delete(id);
      }
    }
    const scopedRoot = typeof agent.ctx.tools.setRoot === 'function' && !agent.ctx.tools.setExecutor;
    switching.add(id);
    let restored = false;
    try {
      await dispose(id);
      try {
        await install(agent, presetId, scopedRoot);
        if (recordEvent && current !== presetId) {
          if (sessionApi.KNOWN_SESSION_EVENT_TYPES?.has?.('agent-preset/selected')) {
            agent.session.append('agent-preset/selected', { agentPreset: presetId });
          } else {
            agent.session.append('agent/preset', { id: presetId });
          }
        }
        agentSelectedPresets.set(id, presetId);
      } catch (error) {
        await dispose(id);
        if (!recordEvent) throw error;
        await install(agent, current, scopedRoot);
        restored = true;
        throw error;
      }
      return { sessionId: id, currentPreset: presetId, changeable: canChangePreset(agent), presets: builtins };
    } catch (error) {
      if (restored) throw error;
      broken.add(id);
      throw new Error('DSH preset state unavailable; reconnect: ' + error.message);
    } finally {
      switching.delete(id);
    }
  }

  async function close(id) {
    agentSelectedPresets.delete(id);
    broken.delete(id);
    await dispose(id);
  }

  return { listPresets, getAgentPreset, canChangePreset, applyAgentPreset, blocked, close };
}

export function createChildStream(api, llm, publish) {
  const records = new Map();
  const timelines = new Map();
  let parent = {};

  function timeline(id) {
    if (!timelines.has(id)) timelines.set(id, { next: 0, rows: new Map() });
    return timelines.get(id);
  }

  function append(state, events) {
    if (!events.length) return;
    foldHistory(events, api, llm, state);
    state.next = events.at(-1).seq + 1;
    const status = inferChildStatusFromEvents(events);
    if (status !== 'unknown') state.status = status;
  }

  function snapshot(id) {
    const info = records.get(id);
    const state = timeline(id);
    const messages = [...state.rows.values()];
    const nativeStatus = info.nativeStatus || state.status || 'unknown';
    const name = info.name || info.role || info.agentType || 'subagent';
    const role = subagentRole(name, info.role);
    return {
      ...info, id, role, name, agentType: info.agentType || role || 'subagent',
      status: mapSubagentStatus(nativeStatus), nativeStatus,
      task: info.task || messages.find(m => m.role === 'user')?.text?.slice(0, 240) || '',
      detail: info.detail || messages.findLast(m => m.role === 'assistant')?.text?.slice(0, 500) || '',
      messages,
    };
  }

  function schedule(id, immediate) {
    const state = timeline(id);
    if (state.timer && !immediate) return;
    clearTimeout(state.timer);
    const flush = () => {
      state.timer = undefined;
      publish(snapshot(id));
    };
    if (immediate) flush();
    else state.timer = setTimeout(flush, 120);
  }

  function sync(id, session, event) {
    const state = timeline(id);
    if (event && event.seq < state.next) return;
    if (event && event.seq === state.next) append(state, [event]);
    else if (session?.snapshotEvents) {
      const events = session.snapshotEvents(state.next).filter(e => e.seq >= state.next);
      append(state, events);
      if (event && event.seq === state.next) append(state, [event]);
    }
  }

  return {
    entries: () => records.entries(),
    hasHistory: id => Boolean(timelines.get(id)?.next),
    restore(info, events, active) {
      const id = info.id;
      const state = timeline(id);
      if (!state.next) append(state, events);
      const existing = records.get(id) ?? {};
      const merged = { ...info, ...existing };
      for (const key of ['name', 'role', 'agentType', 'itemId', 'turnId', 'task', 'detail']) {
        if (!merged[key] && info[key]) merged[key] = info[key];
      }
      records.set(id, { ...merged, ...(active ? { nativeStatus: 'running' } : {}) });
      return snapshot(id);
    },
    parentEvent(event) {
      if (event.type === 'turn/start') parent = {};
      foldHistory([event], api, llm, parent);
      const id = event.data?.childId;
      if (id && parent.subagents.has(id)) {
        const prev = records.get(id) ?? {};
        const next = parent.subagents.get(id);
        const merged = { ...prev, ...next };
        for (const key of ['itemId', 'turnId', 'task', 'detail', 'nativeStatus', 'runId']) {
          if (!merged[key] && prev[key]) merged[key] = prev[key];
        }
        records.set(id, merged);
        schedule(id, false);
      }
    },
    update(session, event) {
      const id = session.id;
      sync(id, session, event);
      if (records.has(id)) schedule(id, false);
    },
    lifecycle(type, id, payload, session) {
      const previous = records.get(id) ?? {};
      if (type === 'subagent/end' && previous.runId && payload.runId && payload.runId !== previous.runId) return;
      const ending = type === 'subagent/end';
      const call = payload.callId ?? payload.toolCallId;
      const name = payload.name || previous.name || payload.agentName || payload.label || payload.provider || 'subagent';
      const role = subagentRole(name, payload.role, previous.role);
      const itemId = previous.itemId || (call ? 'tool-' + call : '');
      records.set(id, {
        ...previous, id, role, runId: payload.runId,
        name,
        agentType: payload.mode || previous.agentType || payload.provider || role || 'subagent',
        ...(itemId ? { itemId } : {}),
        ...(payload.turn != null && !previous.turnId ? { turnId: String(payload.turn) } : {}),
        ...(payload.task ? { task: payload.task } : {}),
        nativeStatus: ending ? payload.stopReason || payload.status || 'completed' : 'running',
        detail: ending ? extractBlocksText(payload.lastAssistantMessage) || payload.error || '' : '',
      });
      sync(id, session);
      schedule(id, ending || Boolean(itemId));
    },
    close() {
      for (const state of timelines.values()) clearTimeout(state.timer);
      timelines.clear();
      records.clear();
    },
  };
}

function isUserMessage(message) {
  return message?.source?.kind === 'user';
}

export function inboxSnapshot(agent) {
  const inbox = agent.inbox;
  if (!inbox) return [];
  const items = [];
  for (const [target, messages] of [['next-step', inbox.nextStep], ['next-turn', inbox.nextTurn]]) {
    const canSteer = target === 'next-turn';
    for (const msg of messages ?? []) {
      if (!isUserMessage(msg)) continue;
      const text = (msg.content ?? []).filter(b => b?.type === 'text').map(b => b.text).join('');
      items.push({ id: msg.id, target, text, status: canSteer ? tr('待执行', 'Queued') : tr('引导', 'Steer'), canSteer, canEdit: false });
    }
  }
  return items;
}

export function mutateInbox(agent, params) {
  const id = String(params.messageId ?? params.id ?? '');
  if (!id) throw new Error('messageId is required');
  const steer = params.steer === true || params.action === 'steer';
  if (!steer && params.action && !['remove', 'cancel', 'delete'].includes(params.action)) {
    throw new Error('Unsupported DSH inbox action: ' + params.action);
  }
  const inbox = agent.inbox;
  const matches = msg => msg.id === id && isUserMessage(msg);
  const message = inbox?.nextTurn?.find(matches) ?? (steer ? undefined : inbox?.nextStep?.find(matches));
  if (!message || !inbox.remove(id)) throw new Error('User message is no longer pending in the requested inbox');
  if (steer) agent.steer(message);
}

export async function apply(ctx) {
  await awaitNativeServices(ctx);
  const native = await ctx.loader.import('@deepseek-ai/dsh-acp');
  const { ndJsonStream } = await ctx.loader.import('@agentclientprotocol/sdk');
  const { interpolate } = await ctx.loader.import('@deepseek-ai/cordis-plugin-loader');
  const { resolveConfig } = await ctx.loader.import('@deepseek-ai/cordis');
  const sessionApi = await ctx.loader.import('@deepseek-ai/dsh-session');
  let llmApi = null;
  let userQuestionsApi = null;
  try { llmApi = await ctx.loader.import('@deepseek-ai/dsh-llm'); } catch {}

  const original = [...ctx.loader.entries()].find(entry => entry.options.id === 'acp' && entry.options.name === '@deepseek-ai/dsh-acp');
  if (!original || typeof native.apply !== 'function') throw new Error('Luma DSH adapter requires the official ACP entry');
  const config = resolveConfig(native, interpolate(original.ctx, original.options.config ?? {}));
  const wire = ndJsonStream(Writable.toWeb(process.stdout), Readable.toWeb(process.stdin));
  const output = wire.writable.getWriter();
  const pending = new Map();
  const owned = new Map();
  const prompting = new Set();
  const admissions = new Map();
  const steerAdmissions = new Map();
  const pendingQuestions = new Map();
  const pendingApprovals = new Map();
  const approvalMetaByCallId = new Map();
  const toolCallsBySession = new Map();
  const childStreams = new Map();
  function children(id) {
    if (!childStreams.has(id)) {
      childStreams.set(id, createChildStream(sessionApi, llmApi, subagent => {
        if (!owned.has(id)) return;
        void output.write({ jsonrpc: '2.0', method: 'luma/subagents/updated',
          params: { sessionId: id, subagent } }).catch(() => {});
      }));
    }
    return childStreams.get(id);
  }
  const scheduled = new Set();
  const cacheUsage = new Map();
  const activeCommandSubmissions = new Map();
  let questionSeq = 0;
  let approvalSeq = 0;

  const resolveApprovalReason = request => {
    const dr = request?.displayReason;
    if (dr && typeof dr === 'object') {
      const localized = isZh() ? (dr.zh ?? dr['zh-CN']) : dr.en;
      if (typeof localized === 'string' && localized.trim()) return localized.trim();
      if (typeof dr.en === 'string' && dr.en.trim()) return dr.en.trim();
    }
    return typeof request?.reason === 'string' ? request.reason.trim() : '';
  };

  const service = () => {
    const value = ctx.get('permissionPresets');
    return value && ['catalog', 'current', 'set'].every(key => typeof value[key] === 'function') ? value : undefined;
  };
  const capability = () => ({ protocol: 1, available: !!service(), ...(!service() ? { reason: 'DSH native permission preset service is unavailable' } : {}) });

  function requireAgent(id) {
    const agent = owned.get(id);
    if (!agent || ctx.agents.get(id) !== agent) throw new Error('Session is not owned by this ACP connection');
    return agent;
  }

  function getPlanState(agent) {
    const planMode = ctx.get('planMode');
    if (!planMode || typeof planMode.get !== 'function') return { available: false, active: false };
    try {
      const state = planMode.get(agent);
      const active = Boolean(state && (state.pending !== undefined ? state.pending : state.active));
      return { available: typeof planMode.set === 'function', active, state };
    } catch {
      return { available: false, active: false };
    }
  }

  function getGoalState(agent) {
    const goals = ctx.get('goals');
    if (!goals) return null;
    try {
      if (typeof goals.get === 'function') {
        const current = goals.get(agent);
        return current ? { id: current.id, objective: current.objective, status: current.phase ?? current.status ?? '' } : null;
      }
      if (typeof goals.list === 'function') {
        const list = goals.list(agent.session.id) ?? [];
        const active = list.find(g => g.status === 'active' || g.status === 'paused') ?? list.at(-1) ?? null;
        return active ? { id: active.id, objective: active.objective, status: active.status } : null;
      }
    } catch {
      return null;
    }
    return null;
  }

  const presets = createPresetController(ctx, sessionApi, prompting);
  const { listPresets, getAgentPreset, canChangePreset, applyAgentPreset } = presets;

  function snapshot(id) {
    const agent = requireAgent(id); const permissions = service();
    if (!permissions) throw new Error('DSH native permission preset service is unavailable');
    const catalog = permissions.catalog();
    if (!Array.isArray(catalog.options)) throw new Error('DSH permission catalog is incompatible');
    const options = catalog.options.map(option => {
      if (typeof option.value !== 'string' || typeof option.name !== 'string') throw new Error('DSH permission option is incompatible');
      let spec;
      if (typeof permissions.resolve === 'function') {
        try { spec = permissions.resolve(option.value); } catch {}
      }
      if (!spec) spec = permissions.presets?.[option.value];
      return { value: option.value, name: option.name, description: typeof option.description === 'string' ? option.description : '',
        sandbox: typeof spec?.sandbox === 'string' ? spec.sandbox : '', approval: typeof spec?.approval === 'string' ? spec.approval : '' };
    });
    const plan = getPlanState(agent);
    const currentValue = permissions.current(agent.session);
    return {
      sessionId: id,
      currentValue,
      options,
      planAvailable: Boolean(plan.available),
      planActive: Boolean(plan.active),
      preset: getAgentPreset(agent),
      presetChangeable: canChangePreset(agent),
      goal: getGoalState(agent),
    };
  }

  async function readSessionEvents(sessionId) {
    const live = owned.get(sessionId)?.session ?? ctx.get('sessions')?.get?.(sessionId);
    if (live && typeof live.snapshotEvents === 'function') {
      return live.snapshotEvents();
    }
    const query = ctx.get('sessionQuery');
    if (query && typeof query.readSession === 'function') {
      try {
        const snap = await query.readSession(sessionId);
        if (Array.isArray(snap?.events)) return snap.events;
      } catch {}
    }
    return [];
  }

  async function buildSubagentsSnapshot(parentId, parentProjected = null) {
    const parentAgent = owned.get(parentId);
    const byId = new Map();
    const projectedParent = parentProjected ?? projectHistory(await readSessionEvents(parentId), sessionApi, llmApi);
    for (const entry of projectedParent?.subagents ?? []) {
      if (!entry?.id) continue;
      byId.set(entry.id, { ...entry });
    }
    const tracked = children(parentId);
    for (const [cid, info] of tracked.entries()) {
      byId.set(cid, { ...byId.get(cid), ...info });
    }
    const projections = ctx.get('sessionProjections');
    if (parentAgent && projections) {
      try {
        let entries = [];
        if (typeof projections.getProjections === 'function') {
          const projectedSnap = projections.getProjections(parentAgent.session, ['subagentCatalog']);
          if (Array.isArray(projectedSnap?.values?.subagentCatalog)) entries = projectedSnap.values.subagentCatalog;
        } else if (typeof projections.read === 'function') {
          const cat = projections.read(parentAgent.session, 'subagentCatalog');
          if (Array.isArray(cat?.entries)) entries = cat.entries;
        }
        for (const entry of entries) {
          const cid = entry?.id ?? entry?.sessionId ?? entry?.childSessionId;
          if (!cid) continue;
          const prev = byId.get(cid) ?? {};
          const callId = entry.callId ?? entry.toolCallId ?? '';
          const name = entry.name || entry.label || prev.name || entry.agentName || entry.mode || 'subagent';
          const role = subagentRole(name, entry.role, prev.role);
          byId.set(cid, {
            ...prev,
            id: cid,
            name,
            role,
            agentType: entry.mode || prev.agentType || role || 'subagent',
            ...(prev.itemId || callId ? { itemId: prev.itemId || ('tool-' + callId) } : {}),
            ...(prev.turnId || entry.turn != null ? { turnId: prev.turnId || String(entry.turn) } : {}),
            ...(prev.task || entry.task || entry.label ? { task: prev.task || entry.task || entry.label } : {}),
            ...(entry.status || prev.nativeStatus ? { nativeStatus: entry.status || prev.nativeStatus } : {}),
          });
        }
      } catch {}
    }
    const subagentsSvc = ctx.get('subagents');
    if (subagentsSvc) {
      try {
        let listed = [];
        if (typeof subagentsSvc.listDescendants === 'function') {
          listed = (await subagentsSvc.listDescendants(parentId)) ?? [];
        } else if (typeof subagentsSvc.listChildren === 'function') {
          listed = (await subagentsSvc.listChildren(parentId)) ?? [];
        }
        for (const entry of listed) {
          if (entry.kind === 'diagnostic') continue;
          const cid = entry?.id ?? entry?.sessionId ?? entry?.childSessionId;
          if (!cid) continue;
          const prev = byId.get(cid) ?? {};
          const ancestor = entry.parentId && entry.parentId !== parentId ? byId.get(entry.parentId) : undefined;
          const callId = entry.callId ?? entry.toolCallId ?? '';
          const itemId = prev.itemId || (callId ? 'tool-' + callId : '') || ancestor?.itemId || '';
          const turnId = prev.turnId || (entry.turn != null ? String(entry.turn) : '') || ancestor?.turnId || '';
          const name = entry.name || entry.label || prev.name || entry.agentName || entry.mode || entry.provider || 'subagent';
          const role = subagentRole(name, entry.role, prev.role);
          byId.set(cid, {
            ...prev,
            id: cid,
            name,
            role,
            agentType: entry.mode || entry.provider || prev.agentType || role || 'subagent',
            ...(itemId ? { itemId } : {}),
            ...(turnId ? { turnId } : {}),
            ...(prev.task || entry.task || entry.label ? { task: prev.task || entry.task || entry.label } : {}),
            ...(entry.status || prev.nativeStatus ? { nativeStatus: entry.status || prev.nativeStatus } : {}),
          });
        }
      } catch {}
    }
    const results = [];
    for (const [cid, info] of byId) {
      const events = tracked.hasHistory(cid) ? [] : await readSessionEvents(cid);
      const active = ctx.agents.get(cid)?.status === 'running';
      results.push(tracked.restore(info, events, active));
    }
    return results;
  }

  function changed(id) {
    if (!owned.has(id) || scheduled.has(id)) return;
    scheduled.add(id);
    queueMicrotask(() => {
      scheduled.delete(id);
      try { void output.write({ jsonrpc: '2.0', method: PREFIX + 'updated', params: snapshot(id) }).catch(() => {}); }
      catch {  }
    });
  }

  const commandsSvc = ctx.get('commands');
  if (commandsSvc && typeof commandsSvc.register === 'function') {
    try {
      commandsSvc.register({
        name: 'preset',
        description: 'Inspect or switch the session agent preset (standard, chat, ptc, minimal, cordis) before the first turn',
        input: { hint: '[standard|chat|ptc|minimal|cordis]' },
        handler: async ({ agent, rawInput }) => {
          if (!agent) return { kind: 'error', text: 'No active agent.' };
          const target = (rawInput || '').trim().toLowerCase();
          if (!target) {
            const current = getAgentPreset(agent);
            const catalog = await listPresets();
            const list = catalog.map(p => `${p.id === current ? '* ' : '  '}${p.id} (${p.name}) — ${p.description}`).join('\n');
            return { kind: 'success', text: `Current agent preset: ${current}\n${list}` };
          }
          try {
            await applyAgentPreset(agent, target, true);
            changed(agent.session.id);
            return { kind: 'success', text: `Switched agent preset to "${target}".` };
          } catch (err) {
            return { kind: 'error', text: String(err?.message ?? err) };
          }
        },
      });
    } catch {}
  }

  ctx.on('session/event', (session, event) => {
    const parentId = session?.header?.parentSession;
    if (parentId && owned.has(parentId)) children(parentId).update(session, event);
    if (owned.get(session.id)?.session !== session) return;
    if (event.type === 'turn/start' || event.type === 'subagent/catalog'
        || event.type === 'tool/call' || event.type === 'tool/result'
        || (event.type === 'tool/ptc-dispatch-start' && ['subagent', 'subagent_fork'].includes(event.data?.name))) {
      children(session.id).parentEvent(event);
    }
    if (event.type === 'turn/start' && Number.isSafeInteger(event.data?.turn) && event.data.turn >= 1) {
      void output.write({
        jsonrpc: '2.0',
        method: 'luma/turn/start',
        params: {
          sessionId: session.id,
          turn: event.data.turn,
          ...(Number.isFinite(event.seq) ? { seq: event.seq } : {}),
          ...(Number.isFinite(event.time) ? { time: event.time } : {}),
        },
      }).catch(() => {});
    }
    if (event.type === 'turn/end') {
      void output.write({
        jsonrpc: '2.0',
        method: 'luma/turn/end',
        params: {
          sessionId: session.id,
          ...(Number.isSafeInteger(event.data?.turn) && event.data.turn >= 1 ? { turn: event.data.turn } : {}),
          ...(Number.isFinite(event.seq) ? { seq: event.seq } : {}),
          ...(Number.isFinite(event.time) ? { time: event.time } : {}),
        },
      }).catch(() => {});
    }
    if (event.type === 'todo/write' && Array.isArray(event.data?.todos)) {
      const turnId = String(event.data.turn ?? ctx.agents.turnBoundaryOf?.(session)?.lastTurn ?? '');
      void output.write({
        jsonrpc: '2.0',
        method: 'luma/todos/updated',
        params: { sessionId: session.id, seq: event.seq, turnId, todos: event.data.todos },
      }).catch(() => {});
    }
    if (event.data?.usage && typeof event.data.usage === 'object') {
      const usage = event.data.usage;
      const prev = cacheUsage.get(session.id) ?? { input: 0, cacheRead: 0, cacheWrite: 0, output: 0, seenSeqs: new Set() };
      if (!Number.isFinite(event.seq) || !prev.seenSeqs.has(event.seq)) {
        if (Number.isFinite(event.seq)) prev.seenSeqs.add(event.seq);
        if (Number.isFinite(usage.inputTokens)) prev.input += usage.inputTokens;
        if (Number.isFinite(usage.cacheReadTokens)) prev.cacheRead += usage.cacheReadTokens;
        if (Number.isFinite(usage.cacheWriteTokens)) prev.cacheWrite += usage.cacheWriteTokens;
        if (Number.isFinite(usage.outputTokens)) prev.output += usage.outputTokens;
      }
      cacheUsage.set(session.id, prev);
      void output.write({
        jsonrpc: '2.0',
        method: 'luma/usage/cache',
        params: { sessionId: session.id, input: prev.input, cacheRead: prev.cacheRead, cacheWrite: prev.cacheWrite, output: prev.output },
      }).catch(() => {});
    }
    if (event.type === 'session/title') {
      void output.write({ jsonrpc: '2.0', method: 'session/update', params: { sessionId: session.id,
        update: { sessionUpdate: 'session_info_update', title: event.data.title } } }).catch(() => {});
    }
    if (event.type === 'command/done') {
      const submissionId = activeCommandSubmissions.get(session.id)?.[0] ?? '';
      void output.write({
        jsonrpc: '2.0',
        method: 'luma/command/done',
        params: {
          sessionId: session.id,
          seq: event.seq,
          ...(submissionId ? { submissionId } : {}),
          command: event.data?.command ?? '',
          text: event.data?.text ?? '',
        },
      }).catch(() => {});
      changed(session.id);
    }
    if (event.type === 'deliverables/presented' && isPresentedData(event.data)) {
      const files = event.data.files.filter(isPresentedFile).map(file => ({
        path: file.path,
        ...(typeof file.description === 'string' ? { description: file.description } : {}),
      }));
      if (files.length) {
        void output.write({
          jsonrpc: '2.0',
          method: 'luma/deliverables/presented',
          params: {
            sessionId: session.id,
            turn: event.data.turn,
            callId: event.data.callId,
            files,
            ...(Number.isFinite(event.seq) ? { seq: event.seq } : {}),
            ...(Number.isFinite(event.time) ? { time: event.time } : {}),
          },
        }).catch(() => {});
      }
    }
    if (event.type === 'agent/inbox/spliced') {
      const agent = owned.get(session.id);
      if (agent) {
        void output.write({
          jsonrpc: '2.0',
          method: 'luma/inbox/updated',
          params: { sessionId: session.id, queue: inboxSnapshot(agent) },
        }).catch(() => {});
      }
    }
    if (['permission/preset', 'sandbox/mode', 'approval/policy', 'plan/mode', 'goal/change', 'agent/preset', 'agent-preset/selected', 'turn/start'].includes(event.type)) {
      changed(session.id);
    }
  });

  ctx.on('permission-presets/catalog-changed', () => { for (const id of owned.keys()) changed(id); });

  ctx.on('agent/assistant-stream', ({ agent, frame }) => {
    const id = agent?.session?.id;
    if (!id || owned.get(id) !== agent || !frame) return;
    void output.write({
      jsonrpc: '2.0',
      method: 'luma/stream/frame',
      params: { sessionId: id, frame },
    }).catch(() => {});
  });

  ctx.on('user-questions/request', async (request, next) => {
    const agent = request?.agent;
    const id = agent?.session?.id;
    if (!id || owned.get(id) !== agent) return next();
    const rpcId = `luma-question-${++questionSeq}`;
    return new Promise((resolve, reject) => {
      const cleanup = () => {
        pendingQuestions.delete(rpcId);
        request.signal?.removeEventListener?.('abort', onAbort);
      };
      const onAbort = () => {
        cleanup();
        void output.write({
          jsonrpc: '2.0',
          method: 'luma/questions/cancelled',
          params: { sessionId: id, requestId: rpcId },
        }).catch(() => {});
        const err = new Error('User question aborted');
        err.name = 'AbortError';
        reject(err);
      };
      if (request.signal?.aborted) {
        onAbort();
        return;
      }
      request.signal?.addEventListener?.('abort', onAbort, { once: true });
      pendingQuestions.set(rpcId, {
        resolve: value => { cleanup(); resolve(value); },
        reject: err => { cleanup(); reject(err); },
      });
      const firstIntent = request.intent ?? (Array.isArray(request.questions) ? request.questions.find(q => q?.intent)?.intent : null) ?? null;
      void output.write({
        jsonrpc: '2.0',
        id: rpcId,
        method: 'luma/questions/request',
        params: {
          sessionId: id,
          requestId: rpcId,
          questions: request.questions ?? [],
          intent: firstIntent,
          wait: request.wait ?? null,
        },
      }).catch(() => {});
    });
  });

  ctx.on('approval/request', (request, next) => {
    const agent = request?.agent;
    const id = agent?.session?.id;
    if (!id || owned.get(id) !== agent) return next();
    const reason = resolveApprovalReason(request);
    const toolName = typeof request?.toolName === 'string' ? request.toolName.trim() : '';
    if (request.callId !== undefined) {
      const cid = String(request.callId);
      approvalMetaByCallId.set(cid, { sessionId: id, toolName, reason });
      if (approvalMetaByCallId.size > 128) {
        const oldest = approvalMetaByCallId.keys().next().value;
        if (oldest !== undefined) approvalMetaByCallId.delete(oldest);
      }
      return next();
    }
    const rpcId = `luma-approval-${++approvalSeq}`;
    return new Promise(resolve => {
      let settled = false;
      const cleanup = () => {
        pendingApprovals.delete(rpcId);
        request.signal?.removeEventListener?.('abort', onAbort);
      };
      const finish = outcome => {
        if (settled) return;
        settled = true;
        cleanup();
        resolve(outcome);
      };
      const onAbort = () => {
        void output.write({
          jsonrpc: '2.0',
          method: 'luma/questions/cancelled',
          params: { sessionId: id, requestId: rpcId },
        }).catch(() => {});
        finish('cancelled');
      };
      if (request.signal?.aborted) {
        onAbort();
        return;
      }
      request.signal?.addEventListener?.('abort', onAbort, { once: true });
      pendingApprovals.set(rpcId, { sessionId: id, finish });
      void output.write({
        jsonrpc: '2.0',
        id: rpcId,
        method: 'session/request_permission',
        params: {
          sessionId: id,
          toolCall: {
            title: toolName || tr('工具授权', 'Tool permission'),
            ...(reason ? { rawInput: { reason } } : {}),
          },
          options: [
            { optionId: 'allow-once', name: 'Allow once', kind: 'allow_once' },
            { optionId: 'reject-once', name: 'Reject', kind: 'reject_once' },
          ],
        },
      }).catch(() => {});
    });
  });

  for (const type of ['subagent/start', 'subagent/end']) {
    ctx.on(type, payload => {
      const parentId = payload?.parentSessionId;
      const id = payload?.id ?? payload?.childSessionId;
      if (!id || !owned.has(parentId)) return;
      children(parentId).lifecycle(type, id, payload, ctx.agents.get(id)?.session);
    });
  }

  ctx.on('agent/inbox/inserted', ({ agent, message }) => {
    const id = agent.session.id;
    if (owned.get(id) !== agent || !isUserMessage(message)) return;
    const steerSub = steerAdmissions.get(message.id);
    if (typeof steerSub === 'string' && steerSub) {
      steerAdmissions.delete(message.id);
      void output.write({ jsonrpc: '2.0', method: 'luma/submissions/accepted', params: {
        sessionId: id, submissionId: steerSub, nativeMessageId: message.id,
      } }).catch(() => {});
      return;
    }
    const admission = admissions.get(id);
    if (!admission || admission.confirmed || typeof admission.submissionId !== 'string') return;
    admission.confirmed = true;
    void output.write({ jsonrpc: '2.0', method: 'luma/submissions/accepted', params: {
      sessionId: id, submissionId: admission.submissionId, nativeMessageId: message.id,
    } }).catch(() => {});
  });

  async function history(message) {
    const id = message.params?.sessionId;
    try {
      const agent = requireAgent(id);
      if (prompting.has(id) || agent.status !== 'idle') throw new Error('History hydration requires the native session to be idle');
      const query = ctx.get('sessionQuery');
      if (!query || typeof query.readSession !== 'function') throw new Error('DSH native session query service is unavailable');
      const snapshot = await query.readSession(id);
      if (snapshot.session.id !== id || requireAgent(id) !== agent) throw new Error('Native history identity changed during read');
      if (prompting.has(id) || agent.status !== 'idle') throw new Error('Native work started during history read; keep the live session');
      const projected = projectHistory(snapshot.events, sessionApi, llmApi);
      if (projected.usage) {
        cacheUsage.set(id, {
          input: projected.usage.input,
          cacheRead: projected.usage.cacheRead,
          cacheWrite: projected.usage.cacheWrite,
          output: projected.usage.output,
          seenSeqs: new Set(snapshot.events.map(e => e.seq).filter(Number.isFinite)),
        });
      }
      const offset = message.params?.offset ?? 0;
      if (!Number.isSafeInteger(offset) || offset < 0 || offset > projected.messages.length) throw new Error('Invalid history page offset');
      if (message.params?.throughSeq !== undefined && message.params.throughSeq !== projected.throughSeq) throw new Error('Native history changed between pages; reconnect to synchronize');
      const end = Math.min(offset + 200, projected.messages.length);
      const subagents = offset === 0 ? await buildSubagentsSnapshot(id, projected) : undefined;
      return { jsonrpc: '2.0', id: message.id, result: {
        sessionId: id,
        title: projected.title,
        throughSeq: projected.throughSeq,
        usage: projected.usage,
        messages: projected.messages.slice(offset, end),
        nextOffset: end < projected.messages.length ? end : null,
        ...(projected.todoSnapshot !== undefined ? { todoSnapshot: projected.todoSnapshot } : {}),
        ...(subagents !== undefined ? { subagents } : {}),
      } };
    } catch (error) {
      return { jsonrpc: '2.0', id: message.id, error: { code: -32602, message: String(error.message ?? error) } };
    }
  }

  async function control(message) {
    const p = message.params ?? {}; const id = p.sessionId;
    try {
      const agent = requireAgent(id);
      if (message.method === BALANCE) {
        const account = ctx.get('deepseekAccount');
        if (!account || typeof account.getBalance !== 'function') return { jsonrpc: '2.0', id: message.id, result: { status: 'unavailable', reason: 'DSH account service is unavailable' } };
        let value;
        try { value = await account.getBalance({ version: '0.0.0', locale: 'zh-CN', timezoneOffsetSeconds: -new Date().getTimezoneOffset() * 60 }); }
        catch { return { jsonrpc: '2.0', id: message.id, result: { status: 'unavailable', reason: 'DSH account query failed' } }; }
        if (!value || value.status !== 'ready') return { jsonrpc: '2.0', id: message.id, result: { status: 'unavailable', reason: 'DSH account is not signed in' } };
        const wallet = row => ({ currency: typeof row?.currency === 'string' ? row.currency : '', total: typeof row?.balance === 'string' ? row.balance : '' });
        return { jsonrpc: '2.0', id: message.id, result: { status: 'ready',
          wallets: (value.value || []).map(wallet), bonus: (value.bonusWallets || []).map(wallet) } };
      }
      if (message.method === PREFIX + 'set') {
        if (prompting.has(id) || agent.status !== 'idle') throw new Error('Wait for the native session to become idle before changing permissions');
        const before = snapshot(id);
        if (!before.options.some(option => option.value === p.value)) throw new Error('Permission preset is not in the native catalog');
        service().set(agent.session, p.value);
        const actual = snapshot(id);
        if (actual.currentValue !== p.value) throw new Error('DSH did not confirm the selected permission preset');
        return { jsonrpc: '2.0', id: message.id, result: actual };
      }
      if (message.method === PREFIX + 'plan') {
        if (prompting.has(id) || agent.status !== 'idle') throw new Error('Wait for the native session to become idle before changing plan mode');
        if (typeof p.enabled !== 'boolean') throw new Error('planMode enabled boolean is required');
        const planMode = ctx.get('planMode');
        if (!planMode || typeof planMode.set !== 'function' || typeof planMode.get !== 'function') throw new Error('DSH planMode service is unavailable');
        planMode.set(agent, p.enabled);
        const actual = snapshot(id);
        if (actual.planActive !== p.enabled) throw new Error('DSH did not confirm the requested plan mode');
        return { jsonrpc: '2.0', id: message.id, result: actual };
      }
      if (message.method === PREFIX + 'read') {
        return { jsonrpc: '2.0', id: message.id, result: snapshot(id) };
      }
      if (message.method === 'luma/presets/read') {
        return { jsonrpc: '2.0', id: message.id, result: {
          sessionId: id,
          currentPreset: getAgentPreset(agent),
          changeable: canChangePreset(agent),
          presets: await listPresets(),
        } };
      }
      if (message.method === 'luma/presets/set') {
        const result = await applyAgentPreset(agent, String(p.preset ?? '').trim(), true);
        changed(id);
        return { jsonrpc: '2.0', id: message.id, result };
      }
      if (message.method === 'luma/commands/list') {
        const commands = ctx.get('commands');
        const list = commands && typeof commands.list === 'function' ? commands.list(agent) : [];
        return { jsonrpc: '2.0', id: message.id, result: { commands: list } };
      }
      if (message.method === 'luma/commands/execute') {
        const commands = ctx.get('commands');
        if (!commands || typeof commands.execute !== 'function') throw new Error('DSH commands service is unavailable');
        let line = typeof p.text === 'string' ? p.text.trim() : '';
        if (!line) {
          const cmdName = String(p.name ?? '').trim().replace(/^\/+/, '');
          const cmdArgs = typeof p.args === 'string' ? p.args.trim() : '';
          line = cmdArgs ? `/${cmdName} ${cmdArgs}` : `/${cmdName}`;
        }
        if (!line.startsWith('/')) line = '/' + line;
        const submissionId = typeof p.submissionId === 'string' ? p.submissionId.trim() : '';
        const commandQueue = activeCommandSubmissions.get(id) ?? [];
        if (submissionId) {
          commandQueue.push(submissionId);
          activeCommandSubmissions.set(id, commandQueue);
        }
        const ac = new AbortController();
        let outcome;
        try {
          outcome = await commands.execute(agent, line, [], ac.signal);
        } finally {
          if (submissionId) {
            const idx = commandQueue.indexOf(submissionId);
            if (idx >= 0) commandQueue.splice(idx, 1);
            if (commandQueue.length === 0 && activeCommandSubmissions.get(id) === commandQueue) {
              activeCommandSubmissions.delete(id);
            }
          }
        }
        changed(id);
        if (!outcome) {
          return { jsonrpc: '2.0', id: message.id, result: { executed: false, handled: false } };
        }
        if (submissionId) {
          void output.write({
            jsonrpc: '2.0',
            method: 'luma/submissions/accepted',
            params: { sessionId: id, submissionId, nativeMessageId: `cmd:${submissionId}` },
          }).catch(() => {});
        }
        const res = outcome.result ?? {};
        let snap = null;
        try { snap = snapshot(id); } catch {}
        return {
          jsonrpc: '2.0',
          id: message.id,
          result: {
            executed: true,
            handled: true,
            kind: res.kind ?? 'success',
            text: typeof res.text === 'string' ? res.text : '',
            running: agent.status !== 'idle',
            ...(snap ? { snapshot: snap } : {}),
          },
        };
      }
      if (message.method === 'luma/questions/answer') {
        const reqId = String(p.requestId ?? '');
        const q = pendingQuestions.get(reqId);
        if (!q) throw new Error('Question request is no longer pending');
        if (p.cancelled) {
          userQuestionsApi ??= await ctx.loader.import('@deepseek-ai/dsh-user-questions').catch(() => null);
          const err = typeof userQuestionsApi?.UserQuestionError === 'function'
            ? new userQuestionsApi.UserQuestionError('User question cancelled', 'ASK_CANCELLED')
            : Object.assign(new Error('User question cancelled'), { name: 'AbortError', code: 'ASK_CANCELLED' });
          q.reject(err);
        } else {
          const answers = Array.isArray(p.answers) ? p.answers
            : Object.entries(p.answers ?? {}).map(([question, answer]) => ({ question, answer: String(answer ?? '') }));
          q.resolve({ answers });
        }
        return { jsonrpc: '2.0', id: message.id, result: { ok: true } };
      }
      if (message.method === 'luma/skills/list') {
        const skillsSvc = ctx.get('skills');
        let skills = [];
        if (skillsSvc && typeof skillsSvc.list === 'function') {
          const cwd = typeof p.cwd === 'string' && p.cwd ? p.cwd : (agent.session?.header?.cwd || process.cwd());
          const rawSkills = await skillsSvc.list({ cwd, scope: agent });
          skills = (Array.isArray(rawSkills) ? rawSkills : [])
            .filter(s => s?.invocation?.userInvocable !== false)
            .map(s => ({
              id: s.name,
              name: s.name,
              description: s.description ?? '',
              path: s.path ?? s.location ?? '',
            }));
        }
        return { jsonrpc: '2.0', id: message.id, result: { skills } };
      }
      if (message.method === 'luma/session/rename') {
        const title = String(p.title ?? '').trim();
        if (!title) throw new Error('Session title must be a non-empty string');
        agent.session.append('session/title', { title, source: { kind: 'user' } });
        return { jsonrpc: '2.0', id: message.id, result: { title } };
      }
      if (message.method === 'luma/prompt/steer') {
        const text = String(p.text ?? '');
        if (!text.trim()) throw new Error('Steer text must be non-empty');
        const msg = typeof llmApi?.createUserMessage === 'function'
          ? llmApi.createUserMessage({ content: [{ type: 'text', text }], source: { kind: 'user' } })
          : { id: randomUUID(), role: 'user', content: [{ type: 'text', text }], source: { kind: 'user' } };
        const submissionId = typeof p.submissionId === 'string' ? p.submissionId.trim() : '';
        if (submissionId) steerAdmissions.set(msg.id, submissionId);
        agent.steer(msg);
        return { jsonrpc: '2.0', id: message.id, result: { accepted: true, steered: true, nativeMessageId: msg.id } };
      }
      if (message.method === 'luma/inbox/read' || message.method === 'luma/inbox/mutate') {
        if (message.method === 'luma/inbox/mutate') mutateInbox(agent, p);
        const queue = inboxSnapshot(agent);
        return { jsonrpc: '2.0', id: message.id, result: { sessionId: id, queue, items: queue } };
      }
      if (message.method === 'luma/subagents/read') {
        const subagents = await buildSubagentsSnapshot(id);
        return { jsonrpc: '2.0', id: message.id, result: { sessionId: id, subagents } };
      }
      throw new Error('Unknown Luma operation');
    } catch (error) {
      return { jsonrpc: '2.0', id: message.id, error: { code: -32602, message: String(error.message ?? error) } };
    }
  }

  const input = new ReadableStream({ async start(controller) {
    const reader = wire.readable.getReader();
    try {
      while (true) {
        const next = await reader.read(); if (next.done) break;
        const message = next.value;
        if (message && typeof message.id === 'string' && pendingQuestions.has(message.id) && !message.method) {
          const q = pendingQuestions.get(message.id);
          if (message.error || message.result?.cancelled) {
            const err = new Error(message.error?.message || 'User question cancelled');
            err.name = 'AbortError';
            q.reject(err);
          } else {
            q.resolve(message.result ?? { answers: [] });
          }
          continue;
        }
        if (message && typeof message.id === 'string' && pendingApprovals.has(message.id) && !message.method) {
          const pendingApproval = pendingApprovals.get(message.id);
          if (message.error || message.result?.outcome?.outcome === 'cancelled') {
            pendingApproval.finish('cancelled');
          } else {
            pendingApproval.finish(message.result?.outcome?.optionId === 'allow-once' ? 'allowed-once' : 'rejected');
          }
          continue;
        }
        if (message?.method === HISTORY) {
          if ('id' in message) {
            void history(message).then(reply => output.write(reply)).catch(() => {});
          }
          continue;
        }
        if (message && 'id' in message && ['session/prompt', 'luma/commands/execute', 'luma/prompt/steer'].includes(message.method)
            && presets.blocked(message.params?.sessionId)) {
          await output.write({ jsonrpc: '2.0', id: message.id, error: { code: -32602, message: 'Preset switch in progress or failed; check the session before prompting' } });
          continue;
        }
        if (message?.method === BALANCE || (typeof message?.method === 'string' && message.method.startsWith('luma/'))) {
          if ('id' in message) {
            void control(message).then(reply => output.write(reply)).catch(() => {});
          }
          continue;
        }
        if (message && 'id' in message && typeof message.method === 'string') {
          pending.set(message.id, { method: message.method, sessionId: message.params?.sessionId });
          if (message.method === 'session/prompt') {
            const id = message.params?.sessionId;
            if (!prompting.has(id)) admissions.set(id, { requestId: message.id, submissionId: message.params?._meta?.lumaSubmissionId });
            prompting.add(id);
          }
        }
        controller.enqueue(message);
      }
      controller.close();
    } catch (error) { controller.error(error); }
  } });

  const stream = { readable: input, writable: new WritableStream({ async write(message) {
    const request = pending.get(message.id);
    if (request && !message.method) {
      pending.delete(message.id);
      if (request.method === 'initialize' && message.result) {
        message = {
          ...message,
          result: {
            ...message.result,
            _meta: {
              ...message.result._meta,
              lumaPermissions: capability(),
              lumaSubmissions: { protocol: 1 },
              lumaHistory: { protocol: 1, available: typeof ctx.get('sessionQuery')?.readSession === 'function' },
              lumaTodos: { available: sessionApi.KNOWN_SESSION_EVENT_TYPES?.has?.('todo/write') === true },
              lumaStream: { protocol: 1, available: true },
              lumaSteer: { protocol: 1, available: true },
              lumaQuestions: { protocol: 1, available: true },
              lumaCommands: { protocol: 1, available: Boolean(ctx.get('commands')) },
              lumaSkills: { protocol: 1, available: Boolean(ctx.get('skills')) },
              lumaSubagents: { protocol: 1, available: true },
              lumaPresets: { protocol: 1, available: true },
              lumaRename: { protocol: 1, available: true },
            },
          },
        };
      }
      if (['session/new', 'session/resume'].includes(request.method) && message.result) {
        const id = message.result.sessionId ?? request.sessionId; const agent = ctx.agents.get(id);
        if (agent) {
          owned.set(id, agent);
          const restoredPreset = getAgentPreset(agent);
          if (restoredPreset && restoredPreset !== 'standard') {
            try {
              await applyAgentPreset(agent, restoredPreset, false);
            } catch (error) {
              owned.delete(id);
              await output.write({ jsonrpc: '2.0', id: message.id, error: { code: -32603, message: String(error.message ?? error) } });
              return;
            }
          }
        }
      }
      if (request.method === 'session/prompt' && admissions.get(request.sessionId)?.requestId === message.id) {
        prompting.delete(request.sessionId); admissions.delete(request.sessionId);
      }
      if (request.method === 'session/close' && message.result) {
        const id = request.sessionId;
        owned.delete(id);
        prompting.delete(id);
        admissions.delete(id);
        cacheUsage.delete(id);
        childStreams.get(id)?.close();
        childStreams.delete(id);
        activeCommandSubmissions.delete(id);
        toolCallsBySession.delete(id);
        for (const [cid, meta] of approvalMetaByCallId) {
          if (meta.sessionId === id) approvalMetaByCallId.delete(cid);
        }
        for (const [, pendingApproval] of [...pendingApprovals]) {
          if (pendingApproval.sessionId === id) pendingApproval.finish('cancelled');
        }
        await presets.close(id);
      }
    }
    let out = toolUpdate(message);
    if (out?.method === 'session/update') {
      const sid = out.params?.sessionId;
      const u = out.params?.update;
      if (sid && u && (u.sessionUpdate === 'tool_call' || u.sessionUpdate === 'tool_call_update') && typeof u.toolCallId === 'string' && u.toolCallId) {
        let sessionTools = toolCallsBySession.get(sid);
        if (!sessionTools) {
          sessionTools = new Map();
          toolCallsBySession.set(sid, sessionTools);
        }
        const prev = sessionTools.get(u.toolCallId) ?? {};
        sessionTools.set(u.toolCallId, {
          ...(prev.title || u.title ? { title: (typeof u.title === 'string' && u.title) ? u.title : prev.title } : {}),
          ...(u.kind !== undefined || prev.kind !== undefined ? { kind: u.kind ?? prev.kind } : {}),
          ...(u.rawInput !== undefined || prev.rawInput !== undefined ? { rawInput: u.rawInput !== undefined ? u.rawInput : prev.rawInput } : {}),
        });
        if (sessionTools.size > 128) {
          const oldest = sessionTools.keys().next().value;
          if (oldest !== undefined) sessionTools.delete(oldest);
        }
      }
    }
    if (out?.method === 'session/request_permission' && out.params?.toolCall) {
      const sid = out.params.sessionId;
      const tc = out.params.toolCall;
      const cid = typeof tc.toolCallId === 'string' ? tc.toolCallId : '';
      const cached = cid && sid ? toolCallsBySession.get(sid)?.get(cid) : undefined;
      const meta = cid ? approvalMetaByCallId.get(cid) : undefined;
      if (cid) approvalMetaByCallId.delete(cid);
      const nextToolCall = { ...tc };
      if (!nextToolCall.title) {
        const resolvedTitle = cached?.title || meta?.toolName;
        if (resolvedTitle) nextToolCall.title = resolvedTitle;
      }
      if (!nextToolCall.kind && cached?.kind) nextToolCall.kind = cached.kind;
      let raw = nextToolCall.rawInput !== undefined ? nextToolCall.rawInput : cached?.rawInput;
      if (meta?.reason) {
        if (raw && typeof raw === 'object' && !Array.isArray(raw)) {
          if (!raw.justification && !raw.reason && !raw.description) raw = { ...raw, reason: meta.reason };
        } else if (raw === undefined) {
          raw = { reason: meta.reason };
        }
      }
      if (raw !== undefined) nextToolCall.rawInput = raw;
      out = { ...out, params: { ...out.params, toolCall: nextToolCall } };
    }
    await output.write(out);
  } }) };
  native.apply(ctx, { ...config, stream });
}

function blockTimes(stream, llm) {
  if (!stream?.length || !llm?.expandAssistantStream) return [];
  const blocks = new Map();
  try {
    for (const { time, chunk } of llm.expandAssistantStream(stream)) {
      if (!Number.isSafeInteger(chunk.index) || time <= 0) continue;
      const block = blocks.get(chunk.index) ?? { start: time };
      block.end = time;
      blocks.set(chunk.index, block);
    }
  } catch {
    return [];
  }
  return [...blocks.values()];
}

export function projectHistory(events, api, llm) {
  const state = {};
  const summary = foldHistory(events, api, llm, state);
  if (state.deliverables?.size) {
    for (const entry of state.deliverables.values()) {
      if (!entry?.media?.length) continue;
      const id = 'dsh-deliverables-' + entry.turn;
      state.rows.delete(id);
      state.rows.set(id, { id, role: 'assistant', text: '', status: 'completed', media: entry.media, ...entry.source });
    }
    state.deliverables.clear();
  }
  return {
    ...summary,
    messages: [...state.rows.values()],
    ...(state.subagents.size ? { subagents: [...state.subagents.values()] } : {}),
  };
}

function foldHistory(events, api, llm, state) {
  const rows = state.rows ??= new Map();
  const subagents = state.subagents ??= new Map();
  const subagentCalls = state.calls ??= [];
  const activeTools = state.activeTools ??= [];
  const pendingDeliverables = state.deliverables ??= new Map();
  let title = ''; let turn = state.turn ?? ''; let planMode; let goal; let todoSnapshot;
  let totalInput = 0, totalCacheRead = 0, totalCacheWrite = 0, totalOutput = 0, hasUsage = false, lastUsed = null, lastSize = null;
  const add = row => rows.set(row.id, row);
  const body = extractBlocksText;
  const flushDeliverables = turnKey => {
    if (!turnKey || !pendingDeliverables.has(turnKey)) return;
    const entry = pendingDeliverables.get(turnKey);
    pendingDeliverables.delete(turnKey);
    if (!entry?.media?.length) return;
    const id = 'dsh-deliverables-' + entry.turn;
    rows.delete(id);
    add({ id, role: 'assistant', text: '', status: 'completed', media: entry.media, ...entry.source });
  };
  const trackSubagentCall = (dispatchId, callId, toolName, rawArgs, turnId) => {
    if (!dispatchId || !callId || (toolName !== 'subagent' && toolName !== 'subagent_fork')) return;
    if (subagentCalls.some(c => c.dispatchId === dispatchId)) return;
    let parsed = null;
    if (typeof rawArgs === 'string') {
      try { parsed = JSON.parse(rawArgs); } catch {}
    } else if (rawArgs && typeof rawArgs === 'object') {
      parsed = rawArgs;
    }
    subagentCalls.push({
      dispatchId,
      callId,
      turnId,
      toolName,
      name: typeof parsed?.name === 'string' ? parsed.name : '',
      description: typeof parsed?.description === 'string' ? parsed.description : '',
      agentPreset: typeof parsed?.agent_preset === 'string' ? parsed.agent_preset.trim() : '',
      used: false,
    });
  };
  for (const event of events) {
    if (!event || typeof event !== 'object') continue;
    const data = event.data;
    if (event.type === 'turn/start' && data?.turn != null) {
      const nextTurn = String(data.turn);
      if (turn && turn !== nextTurn) flushDeliverables(turn);
      turn = nextTurn;
    }
    if (event.type === 'turn/end') {
      flushDeliverables(data?.turn == null ? turn : String(data.turn));
    }
    if (event.type === 'todo/write' && Array.isArray(data?.todos)) {
      todoSnapshot = {
        todos: data.todos,
        eventSeq: event.seq,
        turnId: data?.turn == null ? turn : String(data.turn),
      };
    }
    if (event.type === 'plan/mode' && typeof (data?.active ?? data?.enabled) === 'boolean') planMode = Boolean(data.active ?? data.enabled);
    if (event.type === 'goal/change' && data && typeof data === 'object') {
      if (data.operation === 'clear') {
        goal = { active: false, goal: '' };
      } else if (data.goal && typeof data.goal === 'object') {
        goal = { active: data.goal.phase === 'active', goal: data.goal.objective ?? '' };
      } else {
        goal = { active: Boolean(data.active), goal: data.goal ?? '' };
      }
    }
    if (event.type === 'subagent/catalog' && data?.childId) {
      const matched = subagentCalls.find(c => !c.used && data.name && c.name === data.name)
        ?? subagentCalls.find(c => !c.used && data.label && c.description === data.label)
        ?? [...subagentCalls].reverse().find(c => !c.used && c.turnId === turn)
        ?? [...subagentCalls].reverse().find(c => !c.used);
      if (matched) matched.used = true;
      const fallback = matched ? null : ([...activeTools].reverse().find(c => c.turnId === turn) ?? activeTools.at(-1) ?? null);
      const anchorCallId = matched?.callId || fallback?.callId || '';
      const prev = subagents.get(data.childId) ?? {};
      const name = data.name || data.label || prev.name || data.mode || 'subagent';
      const inferredRole = matched?.agentPreset || (matched?.toolName === 'subagent_fork' ? 'fork' : '');
      const role = subagentRole(name, prev.role, data.role, inferredRole);
      subagents.set(data.childId, {
        ...prev,
        id: data.childId,
        name,
        role,
        agentType: data.mode || prev.agentType || inferredRole || 'subagent',
        itemId: prev.itemId || (anchorCallId ? 'tool-' + anchorCallId : ''),
        turnId: prev.turnId || matched?.turnId || fallback?.turnId || turn,
        task: prev.task || data.label || '',
      });
    } else if (event.type === 'subagent/start' && data?.sessionId) {
      const name = data.agentName || data.label || data.mode || 'subagent';
      const role = subagentRole(name, data.role);
      subagents.set(data.sessionId, {
        id: data.sessionId,
        name,
        role,
        agentType: data.mode || role || 'subagent',
        itemId: data.callId ? 'tool-' + data.callId : '',
        turnId: data.turn == null ? turn : String(data.turn),
        task: data.task ?? '',
        status: 'running',
        nativeStatus: 'running',
      });
    } else if (event.type === 'subagent/end' && data?.sessionId) {
      const prev = subagents.get(data.sessionId) ?? { id: data.sessionId };
      const nativeStatus = data.status ?? 'done';
      const status = mapSubagentStatus(nativeStatus);
      const name = data.agentName || prev.name || 'subagent';
      const role = subagentRole(name, prev.role, data.role);
      subagents.set(data.sessionId, {
        ...prev,
        name,
        role,
        agentType: prev.agentType || data.mode || role || 'subagent',
        itemId: prev.itemId || (data.callId ? 'tool-' + data.callId : ''),
        turnId: prev.turnId || (data.turn == null ? turn : String(data.turn)),
        status,
        nativeStatus,
      });
    }
    if (event.type === 'request/context' && Number.isFinite(data?.contextWindow) && data.contextWindow > 0) {
      lastSize = data.contextWindow;
    }
    if (data?.usage && typeof data.usage === 'object') {
      const u = data.usage;
      const inp = Number.isFinite(u.inputTokens) ? u.inputTokens : 0;
      const cr = Number.isFinite(u.cacheReadTokens) ? u.cacheReadTokens : 0;
      const cw = Number.isFinite(u.cacheWriteTokens) ? u.cacheWriteTokens : 0;
      const out = Number.isFinite(u.outputTokens) ? u.outputTokens : 0;
      if (inp + cr + cw + out > 0) {
        hasUsage = true;
        totalInput += inp;
        totalCacheRead += cr;
        totalCacheWrite += cw;
        totalOutput += out;
      }
      const promptTok = inp + cr + cw;
      if (Number.isFinite(u.totalTokens) && u.totalTokens > 0) lastUsed = u.totalTokens;
      else if (promptTok > 0) lastUsed = promptTok;
    }
    const ts = Number.isFinite(event.time) && event.time > 0 ? Math.trunc(event.time) : 0;
    const source = {
      eventSeq: event.seq,
      time: event.time,
      ...(ts ? { timestampMs: ts } : {}),
      turnId: data?.turn == null ? turn : String(data.turn),
    };
    if (event.type === 'deliverables/presented' && isPresentedData(data)) {
      const turnKey = String(data.turn);
      const id = 'dsh-deliverables-' + data.turn;
      const previous = pendingDeliverables.get(turnKey)?.media ?? rows.get(id)?.media;
      const media = presentedMedia(previous, data.files);
      if (media.length) pendingDeliverables.set(turnKey, { turn: data.turn, media, source });
    }
    if (event.type === 'session/title' && typeof data?.title === 'string') title = data.title;
    if (event.type === 'command/done' && typeof data?.text === 'string' && data.text.trim()) {
      const id = 'dsh-command-' + event.seq;
      add({ id, role: 'system', kind: 'status', title: '/' + (data.command || 'command'),
        text: data.text.trim(), status: 'completed', ...source });
    }
    if (event.type === 'tool/ptc-dispatch-start' && data?.subCallId) {
      const anchorCallId = data.rootCallId || data.parentCallId || data.subCallId;
      trackSubagentCall(data.subCallId, anchorCallId, data.name, data.arguments, source.turnId);
    }
    if (event.type === 'tool/call' && data?.callId) {
      trackSubagentCall(data.callId, data.callId, data.name, data.arguments, source.turnId);
      if (!activeTools.some(c => c.callId === data.callId)) {
        activeTools.push({ callId: data.callId, turnId: source.turnId });
      }
      const id = 'tool-' + data.callId;
      add({ ...rows.get(id), id, role: 'tool', kind: 'tool', text: data.name, toolName: data.name,
        toolKind: toolKindFor(data.name), input: data.arguments, status: 'unknown', ...source });
    }
    if (event.type === 'tool/result') {
      const doneCallId = data?.message?.toolCallId;
      if (doneCallId) {
        const idx = activeTools.findIndex(c => c.callId === doneCallId);
        if (idx >= 0) activeTools.splice(idx, 1);
      }
    }
    if (!api.isAppendSurfaceEvent(event)) continue;
    const message = api.deriveEventMessage(event);
    if (!message) continue;
    if (event.type === 'user/message' && isUserMessage(message)) {
      const attachments = message.content.filter(b => b.type === 'image' || b.type === 'file');
      add({ id: 'dsh-message-' + message.id, role: 'user', text: body(message.content), status: 'completed',
        nativeMessageId: message.id, content: message.content, ...(attachments.length ? { detail: JSON.stringify(attachments) } : {}), ...source });
    } else if (event.type === 'assistant/message') {
      const times = blockTimes(data.stream, llm);
      message.content.forEach((block, index) => {
        const id = 'dsh-message-' + message.id + '-' + index;
        if (block.type === 'text' || block.type === 'reasoning') {
          add({ id, role: block.type === 'reasoning' ? 'reasoning' : 'assistant', text: block.text,
            kind: block.type === 'reasoning' ? 'reasoning' : '', status: data?.interrupted ? 'cancelled' : 'completed',
            nativeMessageId: message.id, ...source,
            ...(times[index] ? { timestampMs: times[index].start } : {}),
            ...(block.type === 'reasoning' && (times[index]?.end || ts) ? { completedAtMs: times[index]?.end || ts } : {}) });
        } else if (block.type === 'tool-call') {
          trackSubagentCall(block.id, block.id, block.name, block.arguments, source.turnId);
          add({ id: 'tool-' + block.id, role: 'tool', kind: 'tool', text: block.name, toolName: block.name,
            toolKind: toolKindFor(block.name), input: block.arguments, status: 'unknown', nativeMessageId: message.id, ...source });
        }
      });
    } else if (event.type === 'tool/result') {
      const id = 'tool-' + message.toolCallId;
      const prev = rows.get(id);
      const status = data?.error?.code === api.TOOL_OUTCOME_UNKNOWN ? 'unknown' : message.isError ? 'failed' : 'completed';
      add({ ...prev, id, role: 'tool', kind: 'tool', text: prev?.text ?? tr('工具', 'Tool'),
        outcome: body(message.content), status, nativeResultMessageId: message.id,
        resultEventSeq: event.seq, ...(!prev ? source : {}), ...(ts ? { completedAtMs: ts } : {}) });
    }
  }
  state.turn = turn;
  const usage = hasUsage ? { used: lastUsed, ...(lastSize ? { size: lastSize } : {}), input: totalInput, cacheRead: totalCacheRead, cacheWrite: totalCacheWrite, output: totalOutput } : null;
  return {
    title,
    throughSeq: events.at(-1)?.seq ?? -1,
    usage,
    ...(planMode !== undefined ? { planMode } : {}),
    ...(goal !== undefined ? { goal } : {}),
    ...(todoSnapshot !== undefined ? { todoSnapshot } : {}),
  };
}
