import json
import pathlib
import re
import shutil
import tempfile
import threading
import uuid
from .acp import AcpSession, _now_ms
from .balances import account_rows, official_result, official_rows
from .base import item, text
from .i18n import tr
from .task_plan import build_task_plan, parse_todo_write
from .transport import Rejected

def _presented_basename(path):
    at = max(path.rfind('/'), path.rfind('\\'))
    return path if at == -1 else path[at + 1:]

def _merge_presented_media(previous, files):
    media = [dict(entry) for entry in (previous or []) if isinstance(entry, dict)]
    indexes = {entry.get('source'): index for index, entry in enumerate(media)}
    for entry in files:
        if not isinstance(entry, dict): continue
        path = entry.get('path')
        description = entry.get('description')
        if not isinstance(path, str) or not path.strip(): continue
        if description is not None and not isinstance(description, str): continue
        desc = description.strip() if isinstance(description, str) else ''
        resource = {'source': path, 'name': _presented_basename(path), 'mimeType': '', **({'description': desc} if desc else {})}
        existing = indexes.get(path)
        if existing is not None:
            media[existing] = resource
        else:
            indexes[path] = len(media)
            media.append(resource)
    return media

class DshSession(AcpSession):
    defer_connected = True
    balance_rows = ()
    cache_usage = None
    last_usage = None
    commands = ()

    def call(self, method, params=None, **kwargs):
        if method == 'luma/questions/answer':
            kwargs.setdefault('pause_for_user', False)
        return super().call(method, params, **kwargs)

    def apply_usage(self, update):
        self.last_usage = update
        if self.cache_usage:
            update = {**update, **{k: v for k, v in self.cache_usage.items() if v is not None}}
        super().apply_usage(update)

    def _set_balance_rows(self, rows):
        with self.lock:
            self.balance_rows = list(rows)
            self.seq += 1

    def _can_refresh_balances(self):
        with self.lock:
            return not self.close_pending and not self.released and bool(self.data.get('connected'))

    def _fetch_balance_rows(self, check_live=False):
        if check_live and not self._can_refresh_balances():
            return None
        try:
            account = self.call('luma/balance/read', {'sessionId': self.data['nativeId']}, timeout=8)
        except Exception:
            account = None
        if check_live and not self._can_refresh_balances():
            return None
        if isinstance(account, dict) and account.get('status') == 'ready' and account.get('wallets'):
            return account_rows(account)
        try:
            official = official_result()
            wallets = official.get('wallets') if official.get('status') == 'ready' else None
            return official_rows(official) if wallets else [{'label': tr('余额', 'Balance'), 'value': tr('不可用', 'Unavailable')}]
        except Exception:
            return [{'label': tr('余额', 'Balance'), 'value': tr('不可用', 'Unavailable')}]

    def refresh_balances(self):
        self._set_balance_rows(self._fetch_balance_rows())

    def _refresh_balances_async(self):
        def worker():
            rows = self._fetch_balance_rows(check_live=True)
            if rows is None:
                return
            with self.lock:
                if self.close_pending or self.released or not self.data.get('connected'):
                    return
                self.balance_rows = list(rows)
                self.seq += 1
        threading.Thread(target=worker, daemon=True, name='LumaDshBalance').start()

    def can_steer(self, payload):
        return (
            bool(self.data['capabilities'].get('steer'))
            and not payload.get('images')
            and not payload.get('text', '').lstrip().startswith('/')
        )

    def snapshot(self, since=None, touch=True):
        value = super().snapshot(since, touch=touch)
        if not value.get('unchanged'):
            if self.balance_rows:
                value['metrics'] = [*value.get('metrics', []), *self.balance_rows]
            if self.data.get('running') and self.data['capabilities'].get('steer'):
                deliveries = self.config.get('deliveries', {})
                for entry in value.get('hostQueue', []):
                    delivery = deliveries.get(entry.get('id'), {})
                    if self.can_steer(delivery.get('payload', {})):
                        entry['canSteer'] = True
        return value

    def release_mode(self):
        if not getattr(self, 'history_protocol', False) or not self.data.get('historyReady'): return None
        return 'process' if any(r.get('role') == 'user' and r.get('origin') != 'local' for r in self.rows.values()) else None

    supported_acp_version = re.compile(r'^0\.(?:2|3)\.\d+(?:-[0-9A-Za-z.-]+)?$')

    def start(self, argv):
        self.permission_protocol = False
        self.permission_revision = 0
        self.preset_protocol = False
        self.preset_revision = 0
        self._initial_preset_error = None
        if not getattr(self, '_disable_patch', False):
            self.permission_unavailable = tr('当前 DSH 版本未提供已验证的权限扩展；保留官方 ACP。', 'Current DSH version lacks verified permission extensions; keeping official ACP.')
        self.permission_patch = None
        self.permission_module = None
        self._patch_attempted = False
        self.commands = set()
        self.stream_blocks = {}
        self.live_streamed = set()
        self.native_queue = []
        self.question_requests = {}
        self.steered_submissions = set()
        self.native_todos = False
        self.active_turn = ''
        self.pending_deliverables = {}
        executable = shutil.which(argv[0])
        manifest = pathlib.Path(executable).resolve().parent.parent / 'package.json' if executable else None
        try:
            package = json.loads(manifest.read_text())
        except (OSError, ValueError, AttributeError):
            package = {}
        if (not getattr(self, '_disable_patch', False)
                and package.get('name') == '@deepseek-ai/dsh'
                and self.supported_acp_version.fullmatch(str(package.get('version', '')))):
            source = pathlib.Path(__file__).with_name('dsh_acp.mjs').absolute()
            with tempfile.NamedTemporaryFile('w', prefix='luma-dsh-acp-', suffix='.mjs', dir='/tmp', delete=False) as f:
                f.write(source.read_text()); self.permission_module = pathlib.Path(f.name)
            module = self.permission_module
            patch = [
                {'id': 'acp', 'name': '@deepseek-ai/dsh-acp', 'disabled': True},
                {'insert': [
                    {'id': 'luma-auto-review', 'name': '@deepseek-ai/dsh-experimental-auto-review'},
                    {'id': 'luma-tool-ask-user', 'name': '@deepseek-ai/dsh-tool-ask-user'},
                    {'id': 'luma-time-context', 'name': '@deepseek-ai/dsh-time-context'},
                    {'id': 'luma-tool-present', 'name': '@deepseek-ai/dsh-tool-present'},
                    {'id': 'luma-dsh-acp', 'name': str(module), 'inject': ['acpAppStartup']},
                ]},
            ]
            with tempfile.NamedTemporaryFile('w', prefix='luma-dsh-acp-', suffix='.json', dir='/tmp', delete=False) as f:
                json.dump(patch, f); self.permission_patch = pathlib.Path(f.name)
            self._patch_attempted = True
            argv = [*argv, '--patch', str(self.permission_patch)]
        try:
            super().start(argv)
        except Exception:
            self.remove_patch(); raise

    def remove_patch(self):
        path = getattr(self, 'permission_patch', None)
        if path: path.unlink(missing_ok=True)
        self.permission_patch = None
        module = getattr(self, 'permission_module', None)
        if module: module.unlink(missing_ok=True)
        self.permission_module = None

    def exited(self, error):
        if getattr(self, '_suppress_exit', False):
            return
        self.remove_patch()
        super().exited(error)

    def destroy_resources(self):
        try: return super().destroy_resources()
        finally: self.remove_patch()

    def finish_observer_close(self):
        try: return super().finish_observer_close()
        finally: self.remove_patch()

    def _fallback_reason(self, exc):
        detail = str(exc).strip()
        diag = getattr(getattr(self, 'peer', None), 'diagnostic', None)
        if diag:
            lines = [ln.strip() for ln in bytes(diag).decode('utf-8', 'replace').splitlines() if ln.strip()]
            if lines:
                tail = lines[-1][:240]
                if tail and tail not in detail:
                    detail = f'{detail} ({tail})' if detail else tail
        return detail or tr('DSH 扩展补丁初始化失败，已降级到官方 ACP', 'DSH extension patch failed to initialize; degraded to official ACP')

    def connect(self):
        restoring = bool(self.config.get('nativeId'))
        self.update(historyReady=False)
        self._disable_patch = False
        self._patch_attempted = False
        self._suppress_exit = False
        self.initialize_info = None
        try:
            super().connect()
        except Exception as exc:
            if not getattr(self, '_patch_attempted', False) or getattr(self, 'initialize_info', None) is not None:
                raise
            self.permission_unavailable = self._fallback_reason(exc)
            self.diagnostic('dsh-patch-fallback', exc)
            old_peer = self.peer
            self.peer = None
            self._suppress_exit = True
            try:
                if old_peer is not None:
                    try: old_peer.close()
                    except Exception: pass
                self.remove_patch()
            finally:
                self._suppress_exit = False
            self._disable_patch = True
            self.update(error=None)
            super().connect()
        self.update(historyReady=False)
        meta = self.initialize_info.get('_meta', {})
        self.native_todos = meta.get('lumaTodos', {}).get('available') is True
        history = meta.get('lumaHistory', {})
        self.history_protocol = history.get('protocol') == 1 and history.get('available') is True
        if self.history_protocol and restoring:
            try:
                self.restore_history()
            except Exception as exc:
                self.update(error=tr('DSH 原生历史读取失败：', 'Failed to read native DSH history: ') + str(exc))
        elif restoring:
            self.update(error=tr('当前 DSH 原生历史读取能力不可用；已有会话引用保持不变。', 'Native DSH history replay is unavailable; existing session reference preserved.'))
        else:
            self.update(historyReady=True)
        capability = meta.get('lumaPermissions', {})
        self.permission_protocol = capability.get('protocol') == 1 and capability.get('available') is True
        available = self.permission_protocol
        if self.permission_protocol:
            try: self.refresh_permissions()
            except Exception as exc:
                self.permission_unavailable = str(exc); available = False; self.update(permission='', permissions=[], planModeSupported=False, planMode=False)
        else:
            self.permission_unavailable = capability.get('reason', self.permission_unavailable)
        self._sync_extensions(meta, restoring=restoring)
        if not available:
            unavail = tr('DSH 官方 ACP 不提供会话模式切换；权限扩展不可用：',
                         'Official DSH ACP does not support mode switching; permission extension unavailable: ') + self.permission_unavailable
            self.update(notice=unavail, permissionNotice=unavail, planModeSupported=False, planMode=False)
        self.update(connected=True)
        self._refresh_balances_async()

    def _sync_extensions(self, meta, restoring=False):
        if not isinstance(meta, dict): return
        commands_cap = meta.get('lumaCommands', {})
        if isinstance(commands_cap, dict) and commands_cap.get('available'):
            try:
                res = self.call('luma/commands/list', {'sessionId': self.data['nativeId']}, timeout=8)
                self.commands = {c['name'] for c in res.get('commands', []) if isinstance(c, dict) and c.get('name')}
            except Exception:
                self.commands = set()
        skills = []
        skills_cap = meta.get('lumaSkills', {})
        if isinstance(skills_cap, dict) and skills_cap.get('available'):
            try:
                res = self.call('luma/skills/list', {'sessionId': self.data['nativeId']}, timeout=8)
                skills = [
                    {'id': s['id'], 'name': s.get('name', s['id']), 'description': s.get('description', ''), 'path': s.get('path', '')}
                    for s in res.get('skills', []) if isinstance(s, dict) and s.get('id')
                ]
            except Exception:
                skills = []
        steer_ok = bool(isinstance(meta.get('lumaSteer'), dict) and meta['lumaSteer'].get('available'))
        rename_ok = bool(isinstance(meta.get('lumaRename'), dict) and meta['lumaRename'].get('available'))
        presets_cap = meta.get('lumaPresets', {})
        self.preset_protocol = isinstance(presets_cap, dict) and presets_cap.get('protocol') == 1 and presets_cap.get('available') is True
        desired_preset = '' if restoring else str(self.config.get('preset') or '').strip()
        preset_error = None
        if self.preset_protocol:
            try:
                self.refresh_presets()
            except Exception as exc:
                self.preset_protocol = False
                self.update(preset='', presets=[], presetChangeable=False)
                if desired_preset:
                    preset_error = tr(
                        f'无法确认目标 Agent 预设（{desired_preset}）：',
                        f'Could not confirm target agent preset ({desired_preset}): ',
                    ) + str(exc)
            else:
                if desired_preset and desired_preset != self.data.get('preset'):
                    if not self.data.get('presetChangeable'):
                        preset_error = tr(
                            f'任务已锁定，无法切换到目标 Agent 预设（{desired_preset}）',
                            f'Preset is locked; cannot switch to target agent preset ({desired_preset})',
                        )
                    elif desired_preset not in {p['id'] for p in self.data.get('presets', [])}:
                        preset_error = tr(
                            f'目标 Agent 预设（{desired_preset}）不在 DSH 原生目录中',
                            f'Target agent preset ({desired_preset}) is not in the native DSH catalog',
                        )
                    else:
                        try:
                            self._apply_dsh_setting(
                                'luma/presets/set', {'preset': desired_preset},
                                self.apply_presets, self.refresh_presets,
                                'preset', desired_preset, 'preset_revision',
                                tr('DSH 尚未确认所选 Agent 预设', 'DSH has not confirmed the selected agent preset'),
                                {'preset': '', 'presets': [], 'presetChangeable': False}, {'preset': ''},
                                timeout=8,
                            )
                        except Exception as exc:
                            preset_error = tr(
                                f'未能切换到目标 Agent 预设（{desired_preset}）：',
                                f'Failed to switch to target agent preset ({desired_preset}): ',
                            ) + str(exc)
        else:
            self.update(preset='', presets=[], presetChangeable=False)
            if desired_preset:
                preset_error = tr(
                    f'当前 DSH ACP 不支持切换目标 Agent 预设（{desired_preset}）',
                    f'Current DSH ACP does not support switching to target agent preset ({desired_preset})',
                )
        self._initial_preset_error = preset_error
        if preset_error and not self.data.get('error'):
            self.update(error=preset_error)
        if steer_ok or rename_ok or skills or getattr(self, 'commands', ()):
            caps = {
                **self.data['capabilities'],
                'steer': steer_ok,
                'skills': bool(skills),
                'maxSkills': 1 if skills else 0,
                'compact': 'compact' in getattr(self, 'commands', ()),
                'rename': rename_ok,
            }
            self.update(skills=skills, capabilities=caps)

    def restore_history(self):
        messages, offset, through = [], 0, None
        subagents = []
        todo_snapshot = None
        while True:
            params = {'sessionId': self.data['nativeId'], 'offset': offset}
            if through is not None: params['throughSeq'] = through
            restored = self.call('luma/history/read', params)
            if restored.get('sessionId') != self.data['nativeId']: raise Rejected(tr('DSH 历史返回了不同会话身份', 'DSH history returned a different session identity'))
            if type(restored.get('throughSeq')) is not int or restored['throughSeq'] < -1: raise Rejected(tr('DSH 原生历史缺少有效快照边界', 'Native DSH history is missing a valid snapshot boundary'))
            if through is not None and restored.get('throughSeq') != through: raise Rejected(tr('DSH 历史分页边界改变', 'DSH history pagination boundary changed'))
            through = restored.get('throughSeq')
            if isinstance(restored.get('subagents'), list) and not subagents:
                subagents = list(restored['subagents'])
            if isinstance(restored.get('todoSnapshot'), dict):
                todo_snapshot = restored['todoSnapshot']
            page = restored.get('messages')
            if not isinstance(page, list) or any(not isinstance(row, dict) or not isinstance(row.get('id'), str) for row in page):
                raise Rejected(tr('DSH 原生历史格式不兼容', 'Incompatible native DSH history format'))
            messages.extend(page)
            following = restored.get('nextOffset')
            if following is None: break
            if type(following) is not int or following <= offset or following != len(messages): raise Rejected(tr('DSH 原生历史分页没有前进', 'Native DSH history pagination did not advance'))
            offset = following
        if len({row['id'] for row in messages}) != len(messages): raise Rejected(tr('DSH 原生历史身份重复', 'Duplicate message IDs in native DSH history'))
        admissions = {native: ident for ident, native in self.config.get('submissionNativeIds', {}).items()}
        for row in messages:
            if row.get('role') == 'user' and row.get('nativeMessageId') in admissions:
                row['id'] = admissions[row['nativeMessageId']]
        with self.lock:
            if self.data['running']: raise Rejected(tr('会话已开始运行，不能覆盖实时输出', 'Session is already running; cannot overwrite live output'))
            self.pending_deliverables = {}
            self.active_turn = ''
            user_ordinal = 0
            user_ordinals_by_seq = []
            latest_plan = None
            latest_plan_seq = -1
            for row in messages:
                if row.get('role') == 'user':
                    user_ordinal += 1
                    row_seq = row.get('eventSeq')
                    if isinstance(row_seq, int):
                        user_ordinals_by_seq.append((row_seq, user_ordinal))
                elif row.get('role') == 'tool' and (row.get('toolName') == 'todo_write' or row.get('text') == 'todo_write') and row.get('status') == 'completed':
                    ok_todo, todo_entries = parse_todo_write(row.get('input'))
                    if ok_todo:
                        row = {**row, 'kind': 'task_plan', 'toolName': 'todo_write'}
                        latest_plan = build_task_plan('dshTodo', todo_entries, user_ordinal, turn_id=row.get('turnId', ''), source_item_id=row.get('id', ''))
                        row_seq = row.get('eventSeq')
                        if isinstance(row_seq, int):
                            latest_plan_seq = row_seq
                self.row(row)
            if isinstance(todo_snapshot, dict) and isinstance(todo_snapshot.get('todos'), list):
                snap_seq = todo_snapshot.get('eventSeq')
                if not isinstance(snap_seq, int) or snap_seq >= latest_plan_seq:
                    ok_todo, todo_entries = parse_todo_write({'todos': todo_snapshot.get('todos')})
                    if ok_todo:
                        snap_ordinal = user_ordinal
                        if isinstance(snap_seq, int) and user_ordinals_by_seq:
                            matching = [ord_val for ev_seq, ord_val in user_ordinals_by_seq if ev_seq <= snap_seq]
                            if matching:
                                snap_ordinal = matching[-1]
                        snap_turn = todo_snapshot.get('turnId') if isinstance(todo_snapshot.get('turnId'), str) else ''
                        snap_source = f'todo-event-{snap_seq}' if isinstance(snap_seq, int) else ''
                        latest_plan = build_task_plan('dshTodo', todo_entries, snap_ordinal, turn_id=snap_turn, source_item_id=snap_source)
            self.set_task_plan(latest_plan)
            for sub in subagents:
                if isinstance(sub, dict) and sub.get('id'):
                    self.subagent(sub['id'], **{k: v for k, v in sub.items() if k != 'id'})
            restored_usage = restored.get('usage')
            if isinstance(restored_usage, dict):
                self.cache_usage = {k: restored_usage.get(k) for k in ('input', 'cacheRead', 'cacheWrite', 'output')}
                self.apply_usage(restored_usage)
            self.update(historyReady=True, title=restored.get('title', ''))

    def apply_permissions(self, value):
        if not isinstance(value, dict): raise Rejected(tr('DSH 原生权限状态不兼容', 'Incompatible native DSH permission state'))
        if value.get('sessionId') != self.data['nativeId']: raise Rejected(tr('DSH 权限状态返回了不同会话身份', 'DSH permission state returned a different session identity'))
        current = value.get('currentValue')
        options = value.get('options')
        if not isinstance(current, str) or not isinstance(options, list): raise Rejected(tr('DSH 原生权限状态不兼容', 'Incompatible native DSH permission state'))
        rows = []
        for option in options:
            if not isinstance(option, dict) or not isinstance(option.get('value'), str) or not isinstance(option.get('name'), str): raise Rejected(tr('DSH 原生权限选项不兼容', 'Incompatible native DSH permission option'))
            rows.append({'id': option['value'], 'label': option['name'], 'description': option.get('description', ''),
                         'sandbox': option.get('sandbox', ''), 'approval': option.get('approval', '')})
        plan_supported = bool(value.get('planAvailable', False))
        plan_active = bool(value.get('planActive', False)) if plan_supported else False
        self.permission_revision += 1
        extra = {}
        if getattr(self, 'preset_protocol', False):
            if isinstance(value.get('preset'), str) and value['preset']:
                extra['preset'] = value['preset']
            if isinstance(value.get('presetChangeable'), bool):
                extra['presetChangeable'] = value['presetChangeable']
        self.update(permission=current, permissions=rows, planModeSupported=plan_supported, planMode=plan_active, permissionNotice=None, **extra)

    def refresh_permissions(self):
        if not self.permission_protocol: raise Rejected(tr('当前 DSH ACP 未提供可用的会话权限切换', 'Current DSH ACP does not support session permission switching'))
        self.apply_permissions(self.call('luma/permissions/read', {'sessionId': self.data['nativeId']}))

    def apply_presets(self, value):
        if not isinstance(value, dict): raise Rejected(tr('DSH 原生 Agent 预设状态不兼容', 'Incompatible native DSH agent preset state'))
        if value.get('sessionId') != self.data['nativeId']: raise Rejected(tr('DSH Agent 预设状态返回了不同会话身份', 'DSH agent preset state returned a different session identity'))
        current = value.get('currentPreset')
        options = value.get('presets')
        if not isinstance(current, str) or not isinstance(options, list): raise Rejected(tr('DSH 原生 Agent 预设状态不兼容', 'Incompatible native DSH agent preset state'))
        rows = []
        for option in options:
            if not isinstance(option, dict) or not isinstance(option.get('id'), str) or not option['id']: raise Rejected(tr('DSH 原生 Agent 预设选项不兼容', 'Incompatible native DSH agent preset option'))
            rows.append({'id': option['id'], 'label': option.get('name') or option['id'], 'description': option.get('description', '')})
        self.preset_revision = getattr(self, 'preset_revision', 0) + 1
        updates = {'preset': current, 'presets': rows, 'presetChangeable': bool(value.get('changeable', False))}
        initial_err = getattr(self, '_initial_preset_error', None)
        if initial_err and self.data.get('error') == initial_err and current == str(self.config.get('preset') or '').strip():
            self._initial_preset_error = None
            updates['error'] = None
        self.update(**updates)

    def refresh_presets(self):
        if not getattr(self, 'preset_protocol', False): raise Rejected(tr('当前 DSH ACP 未提供可用的 Agent 预设切换', 'Current DSH ACP does not support agent preset switching'))
        self.apply_presets(self.call('luma/presets/read', {'sessionId': self.data['nativeId']}, timeout=8))

    def _handle_stream_frame(self, value):
        frame = value.get('frame')
        if not isinstance(frame, dict): return
        ftype = frame.get('type')
        if ftype in ('start', 'end'):
            for block in getattr(self, 'stream_blocks', {}).values():
                self.finish_chunk(end_ms=block['end'], chunk_id=block['id'])
            self.stream_blocks = {}
            if ftype == 'start':
                self.finish_chunk()
                self.chunk_kind = self.chunk_id = None
                self.live_streamed = set()
            return
        chunk = frame.get('chunk')
        if ftype != 'chunk' or not isinstance(chunk, dict): return
        ctype = chunk.get('type')
        final = ctype == 'block-end'
        if final:
            content = chunk.get('block') or {}
            kind = content.get('type')
        elif ctype == 'block-start':
            kind = chunk.get('blockType')
        elif ctype in ('reasoning-delta', 'text-delta'):
            kind = ctype.removesuffix('-delta')
        else: return
        if kind not in ('reasoning', 'text'): return
        index = chunk.get('index', kind)
        ts = frame.get('time')
        if type(ts) is not int or ts <= 0: ts = _now_ms()
        if index not in self.stream_blocks:
            self.stream_blocks[index] = {'id': str(uuid.uuid4()), 'start': ts}
        block = self.stream_blocks[index]
        block['end'] = ts
        if ctype == 'block-start': return
        ident = block['id']
        old = self.rows.get(ident)
        body = content.get('text') if final else (old or {}).get('text', '') + (chunk.get('text') or '')
        if body:
            thought = kind == 'reasoning'
            self.live_streamed.add('agent_thought_chunk' if thought else 'agent_message_chunk')
            turn_id = (old or {}).get('turnId') or getattr(self, 'active_turn', '')
            self.row(item(ident, 'reasoning' if thought else 'assistant', body,
                          kind='reasoning' if thought else '', timestampMs=block['start'],
                          status='completed' if final else 'running', completedAtMs=ts if final and thought else None,
                          **({'turnId': turn_id} if turn_id else {})))
        elif final and old:
            self.finish_chunk(end_ms=ts, chunk_id=ident)
        if final: self.stream_blocks.pop(index)

    def _handle_question_request(self, value):
        req_id = str(value.get('requestId', ''))
        if not req_id: return
        if not hasattr(self, 'question_requests'): self.question_requests = {}
        self.question_requests[req_id] = value
        raw_questions = value.get('questions') or []
        first_q = raw_questions[0] if raw_questions and isinstance(raw_questions[0], dict) else {}
        intent = value.get('intent') or first_q.get('intent') or {}
        if isinstance(intent, dict) and intent.get('kind') == 'plan-review':
            plan_q = first_q
            detail = plan_q.get('detail') or ''
            prompt_text = plan_q.get('question') or tr('请审阅当前计划', 'Please review the current plan')
            body = detail if detail else prompt_text
            raw_opts = [o.get('label', '') for o in (plan_q.get('options') or []) if isinstance(o, dict) and o.get('label')]
            opts = raw_opts if raw_opts else [tr('批准计划 (Approve)', 'Approve plan'), tr('拒绝/取消', 'Reject / Cancel')]
            questions = [{
                'id': str(plan_q.get('id') or '0'),
                'header': plan_q.get('header', 'Plan'),
                'prompt': prompt_text if detail else body,
                'options': opts,
                'optionValues': opts,
                'multiple': False,
            }]
            self.request(
                req_id, {**value, '_cancelChoice': 'deny'}, tr('计划审阅 (Plan Review)', 'Plan Review'), body,
                [{'id': 'allow', 'label': tr('提交', 'Submit')}, {'id': 'deny', 'label': tr('取消', 'Cancel')}],
                questions, submit_choice='allow', skip_choice='deny',
            )
            return
        questions = []
        body_parts = []
        for idx, q in enumerate(raw_questions):
            if not isinstance(q, dict): continue
            q_detail = q.get('detail') or ''
            if q_detail:
                body_parts.append(q_detail)
            opts = [o.get('label', '') for o in (q.get('options') or []) if isinstance(o, dict) and o.get('label')]
            questions.append({
                'id': str(q.get('id') or idx),
                'header': q.get('header', f'Q{idx + 1}'),
                'prompt': q.get('question', ''),
                'options': opts,
                'optionValues': opts,
                'multiple': bool(q.get('multiSelect', False)),
                'allowOther': (q.get('intent') or {}).get('kind') != 'approval',
            })
        self.request(
            req_id, {**value, '_cancelChoice': 'deny'}, 'Answer', '\n\n'.join(body_parts),
            [{'id': 'allow', 'label': tr('提交', 'Submit')}, {'id': 'deny', 'label': tr('跳过', 'Skip')}],
            questions, submit_choice='allow', skip_choice='deny',
        )

    def answer(self, p):
        req_id = str(p.get('id', ''))
        qreq = getattr(self, 'question_requests', {}).get(req_id)
        if not qreq:
            return super().answer(p)
        choice = p.get('choice', '')
        raw_questions = qreq.get('questions') or []
        first_q = raw_questions[0] if raw_questions and isinstance(raw_questions[0], dict) else {}
        intent = qreq.get('intent') or first_q.get('intent') or {}
        payload = {'sessionId': self.data['nativeId'], 'requestId': req_id}
        if choice in ('deny', 'cancel'):
            payload['cancelled'] = True
        elif choice == 'allow':
            plan = isinstance(intent, dict) and intent.get('kind') == 'plan-review'
            has_ids = any(isinstance(q, dict) and q.get('id') for q in raw_questions)
            answer_map = p.get('answers') or {}
            answers = [] if has_ids else {}
            for idx, q in enumerate(raw_questions):
                q_id = str(q.get('id') or idx)
                q_text = q.get('question', '')
                vals = answer_map.get(q_id) if isinstance(answer_map, dict) else None
                if not isinstance(vals, list) or not vals or any(not isinstance(v, str) or not v.removeprefix('\x00raw:').strip() for v in vals):
                    raise Rejected(tr('请回答：', 'Please answer: ') + q_text)
                if (plan or not q.get('multiSelect')) and len(vals) != 1:
                    raise Rejected(tr('此问题只允许一个回答', 'Only one answer is allowed for this question'))
                labels = {o['label'] for o in q.get('options') or [] if isinstance(o, dict) and o.get('label')}
                if plan and not labels:
                    if vals[0] in ('拒绝/取消', 'Reject / Cancel'):
                        payload['cancelled'] = True
                        break
                    approve = intent.get('approve', 'Approve')
                    labels = {approve}
                    if vals[0] in ('批准计划 (Approve)', 'Approve plan', 'Approve'):
                        vals = [approve]
                if has_ids:
                    selected = [v for v in vals if v in labels and not v.startswith('\x00raw:')]
                    custom = ', '.join(v.removeprefix('\x00raw:').strip() for v in vals if v not in selected)
                    if custom and (q.get('intent') or {}).get('kind') == 'approval':
                        raise Rejected(tr('无效审批选项', 'Invalid approval choice'))
                    answers.append({'id': q_id, 'selected': selected, **({'custom': custom} if custom else {})})
                else:
                    answers[q_text] = ', '.join(v.removeprefix('\x00raw:').strip() for v in vals)
            if not payload.get('cancelled'):
                if not answers: raise Rejected(tr('缺少回答', 'Missing answer'))
                payload['answers'] = answers
        else:
            raise Rejected(tr('无效审批选项', 'Invalid approval choice'))
        self.call('luma/questions/answer', payload)
        self.question_requests.pop(req_id, None)
        self.answered(req_id)
        return {}

    def _emit_deliverables_row(self, turn, entry):
        media = entry.get('media')
        if not media:
            return
        ident = f'dsh-deliverables-{turn}'
        with self.lock:
            if ident in self.rows:
                self.rows.pop(ident, None)
        seq = entry.get('seq')
        ts = entry.get('time')
        extra = {'eventSeq': seq} if type(seq) is int else {}
        if type(ts) is int:
            extra['time'] = ts
            if ts > 0:
                extra['timestampMs'] = ts
        self.row(item(ident, 'assistant', '', media=media, status='completed', turnId=str(turn), **extra))

    def _flush_deliverables(self, turn=None):
        pending = getattr(self, 'pending_deliverables', None)
        if not pending:
            return
        with self.lock:
            if turn is not None:
                entry = pending.pop(turn, None)
                ready = [(turn, entry)] if entry else []
            else:
                ready = list(pending.items())
                pending.clear()
        for t, entry in ready:
            self._emit_deliverables_row(t, entry)

    def event(self, frame):
        method = frame.get('method')
        if method == 'luma/turn/start':
            value = frame.get('params', {})
            if isinstance(value, dict) and value.get('sessionId') == self.data['nativeId']:
                turn = value.get('turn')
                if type(turn) is int and turn >= 1:
                    prev_turn = getattr(self, 'active_turn', '')
                    if prev_turn and prev_turn != str(turn):
                        try:
                            self._flush_deliverables(int(prev_turn))
                        except ValueError:
                            self._flush_deliverables()
                    self.active_turn = str(turn)
            return
        if method == 'luma/turn/end':
            value = frame.get('params', {})
            if isinstance(value, dict) and value.get('sessionId') == self.data['nativeId']:
                self.finish_chunk()
                turn = value.get('turn')
                if type(turn) is int and turn >= 1:
                    self._flush_deliverables(turn)
                    if getattr(self, 'active_turn', '') == str(turn):
                        self.active_turn = ''
                else:
                    self._flush_deliverables()
                    self.active_turn = ''
            return
        if method == 'luma/deliverables/presented':
            value = frame.get('params', {})
            if isinstance(value, dict) and value.get('sessionId') == self.data['nativeId']:
                turn = value.get('turn')
                call_id = value.get('callId')
                raw_files = value.get('files')
                if type(turn) is int and turn >= 1 and isinstance(call_id, str) and call_id and isinstance(raw_files, list):
                    if not hasattr(self, 'pending_deliverables'):
                        self.pending_deliverables = {}
                    ident = f'dsh-deliverables-{turn}'
                    base_media = (self.pending_deliverables.get(turn) or {}).get('media') or (self.rows.get(ident) or {}).get('media')
                    media = _merge_presented_media(base_media, raw_files)
                    if media:
                        entry = {'media': media, 'seq': value.get('seq'), 'time': value.get('time')}
                        if self.data.get('running'):
                            self.pending_deliverables[turn] = entry
                        else:
                            self.pending_deliverables.pop(turn, None)
                            self._emit_deliverables_row(turn, entry)
            return
        if method == 'luma/usage/cache':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                self.cache_usage = {key: value.get(key) for key in ('input', 'cacheRead', 'cacheWrite', 'output')}
                self.apply_usage(self.last_usage or self.cache_usage)
            return
        if method == 'luma/submissions/accepted':
            value = frame.get('params', {})
            ident = value.get('submissionId')
            with self.lock:
                valid_ident = isinstance(ident, str) and bool(ident) and (
                    ident == getattr(self, 'current_submission', None)
                    or ident in getattr(self, 'steered_submissions', ())
                    or ident in getattr(self, 'pending_command_texts', {})
                )
                if (getattr(self, 'initialize_info', {}).get('_meta', {}).get('lumaSubmissions', {}).get('protocol') == 1
                        and value.get('sessionId') == self.data['nativeId'] and valid_ident
                        and isinstance(value.get('nativeMessageId'), str) and value['nativeMessageId']):
                    mapping = self.config.setdefault('submissionNativeIds', {})
                    native_msg_id = value['nativeMessageId']
                    mapping_dirty = mapping.get(ident) != native_msg_id
                    mapping[ident] = native_msg_id
                    self.receipt(ident, 'accepted', config_dirty=mapping_dirty)
            return
        if method == 'luma/permissions/updated':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                try: self.apply_permissions(value)
                except (Rejected, ValueError, TypeError) as exc:
                    self.update(permission='', permissions=[], error=tr('DSH 权限状态不可用：', 'DSH permission state unavailable: ') + str(exc))
            return
        if method == 'luma/stream/frame':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                self._handle_stream_frame(value)
            return
        if method == 'luma/questions/request':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                self._handle_question_request(value)
            return
        if method == 'luma/questions/cancelled':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                req_id = str(value.get('requestId', ''))
                if hasattr(self, 'question_requests'):
                    self.question_requests.pop(req_id, None)
                self.answered(req_id)
            return
        if method == 'luma/command/done':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                raw_sub = value.get('submissionId')
                sub_id = raw_sub if isinstance(raw_sub, str) and raw_sub else ''
                if sub_id:
                    pending_cmd = getattr(self, 'pending_command_texts', {}).get(sub_id)
                    if isinstance(pending_cmd, str) and sub_id not in self.rows:
                        self.row(item(sub_id, 'user', pending_cmd, origin='native', status='completed', timestampMs=_now_ms()))
                    if sub_id in self.config.get('receipts', {}):
                        self.receipt(sub_id, 'accepted')
                        self.consumed(sub_id)
                msg = value.get('message') or value.get('text') or ''
                if isinstance(msg, str) and msg.strip():
                    row_id = f'{sub_id}:cmd' if sub_id else str(uuid.uuid4())
                    self.row(item(row_id, 'assistant', msg.strip(), status='completed', timestampMs=_now_ms()))
                if sub_id and sub_id == self.current_submission:
                    self.finish_chunk()
                    self.current_submission = None
                    self.update(running=False)
            return
        if method == 'luma/inbox/updated':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                items = value.get('items') if isinstance(value.get('items'), list) else value.get('queue', [])
                self._set_native_queue(items)
            return
        if method == 'luma/todos/updated':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId'] and isinstance(value.get('todos'), list):
                ok_todo, todo_entries = parse_todo_write({'todos': value.get('todos')})
                if ok_todo:
                    self.native_todos = True
                    turn_id = value.get('turnId') if isinstance(value.get('turnId'), str) else ''
                    seq_val = value.get('seq')
                    source_id = f'todo-event-{seq_val}' if isinstance(seq_val, int) else ''
                    self.set_task_plan(build_task_plan(
                        'dshTodo',
                        todo_entries,
                        self.current_user_turn_ordinal(),
                        turn_id=turn_id,
                        source_item_id=source_id,
                    ))
            return
        if method == 'luma/subagents/updated':
            value = frame.get('params', {})
            if value.get('sessionId') == self.data['nativeId']:
                subs = value.get('subagents') if isinstance(value.get('subagents'), list) else []
                if isinstance(value.get('subagent'), dict):
                    subs = [*subs, value['subagent']]
                for sub in subs:
                    if isinstance(sub, dict) and sub.get('id'):
                        self.subagent(sub['id'], **{k: v for k, v in sub.items() if k != 'id'})
            return
        if method == 'session/update':
            params = frame.get('params', {})
            update = params.get('update', {})
            kind = update.get('sessionUpdate')
            if kind in ('agent_message_chunk', 'agent_thought_chunk') and kind in getattr(self, 'live_streamed', set()):
                return
            if kind in ('tool_call', 'tool_call_update') and getattr(self, 'live_streamed', None):
                self.live_streamed.clear()
            if kind == 'user_message_chunk' and getattr(self, 'steered_echo_queue', None) and self.chunk_kind != 'user_message_chunk':
                steer_id, steer_body = self.steered_echo_queue[0]
                chunk_text = text(update.get('content'))
                if not steer_body or not chunk_text or steer_body.startswith(chunk_text) or chunk_text.startswith(steer_body):
                    self.steered_echo_queue.pop(0)
                    self.finish_chunk()
                    self.chunk_id = steer_id
                    self.chunk_kind = 'user_message_chunk'
                    prev_ts = self.rows.get(steer_id, {}).get('timestampMs') or _now_ms()
                    self.row(item(steer_id, 'user', '', origin='native', timestampMs=prev_ts))
        super().event(frame)
        if method == 'session/update':
            update = frame.get('params', {}).get('update', {})
            kind = update.get('sessionUpdate')
            active_turn = getattr(self, 'active_turn', '')
            if active_turn and kind in ('agent_message_chunk', 'agent_thought_chunk') and self.chunk_id:
                chunk_row = self.rows.get(self.chunk_id)
                if chunk_row and not chunk_row.get('turnId'):
                    self.row({**chunk_row, 'turnId': active_turn})
            if kind in ('tool_call', 'tool_call_update') and update.get('toolCallId'):
                ident = 'tool-' + update['toolCallId']
                row = self.rows.get(ident, {})
                if active_turn and row and not row.get('turnId'):
                    row = {**row, 'turnId': active_turn}
                    self.row(row)
                tname = row.get('toolName') or update.get('name') or update.get('title') or ''
                if tname == 'todo_write' and row.get('status') == 'completed':
                    ok_todo, todo_entries = parse_todo_write(row.get('input'))
                    if ok_todo:
                        self.row({**row, 'kind': 'task_plan', 'toolName': 'todo_write'})
                        if not getattr(self, 'native_todos', False):
                            self.set_task_plan(build_task_plan('dshTodo', todo_entries, self.current_user_turn_ordinal(), source_item_id=ident))

    def queue_change(self, data):
        action = data.get('action')
        ident = data.get('id')
        if any(q.get('id') == ident for q in getattr(self, 'native_queue', [])):
            res = self.call('luma/inbox/mutate', {
                'sessionId': self.data['nativeId'],
                'action': action,
                'id': ident,
                'text': data.get('text', ''),
            })
            items = res.get('items', [])
            self._set_native_queue(items)
            return {}
        if action == 'steer':
            with self.lock:
                delivery = self.config.get('deliveries', {}).get(ident)
                if not delivery or delivery.get('state') != 'queued':
                    raise Rejected(tr('消息已离开待发队列', 'Message is no longer in the pending queue'))
                if not self.data.get('running') or not self.can_steer(delivery.get('payload', {})):
                    raise Rejected(tr('当前消息不支持运行中引导', 'This message cannot steer while running'))
                delivery['payload']['steer'] = True
                self.seq += 1
                self.delivery_wake.set()
            return {}
        return super().queue_change(data)

    def validate_prompt(self, payload):
        super().validate_prompt(payload)
        skills = payload.get('skills') or []
        if len(skills) > 1:
            raise Rejected(tr('DeepSeek Harness 每条消息最多选择一个 Skill', 'DeepSeek Harness allows at most one skill per message'))
        if any(s not in {k['id'] for k in self.data.get('skills', [])} for s in skills):
            raise Rejected(tr('Skill 不在原生目录中', 'Skill is not in the native catalog'))
        raw_text = payload.get('text', '').lstrip()
        if not skills and raw_text:
            head = raw_text.split(maxsplit=1)[0]
            if head in ('/clear', '/reset', '/new'):
                raise Rejected(tr('此原生命令会更换会话 ID；请使用 GUI 新建会话，保留当前会话的身份与历史', 'This native command replaces the session ID; start a new session in GUI to preserve current identity and history'))

    def prompt(self, p):
        ident = p['submissionId']
        body = p.get('text', '')
        skills = p.get('skills') or []
        if skills:
            body = f'/{skills[0]} {body}'.strip()
        if p.get('steer') and self.data.get('running'):
            with self.lock:
                if not hasattr(self, 'steered_submissions'):
                    self.steered_submissions = set()
                self.steered_submissions.add(ident)
            try:
                res = self.call('luma/prompt/steer', {
                    'sessionId': self.data['nativeId'],
                    'submissionId': ident,
                    'text': body,
                })
                if not res.get('accepted'):
                    raise Rejected(res.get('reason') or tr('当前回合无法引导', 'Cannot steer the current turn'))
            except Rejected:
                with self.lock:
                    self.steered_submissions.discard(ident)
                raise
            with self.lock:
                native_msg_id = res.get('nativeMessageId')
                if isinstance(native_msg_id, str) and native_msg_id:
                    self.config.setdefault('submissionNativeIds', {})[ident] = native_msg_id
                self.finish_chunk()
                self.chunk_id = self.chunk_kind = None
                self.row(item(ident, 'user', body, origin='native', status='completed', timestampMs=_now_ms()))
                if not hasattr(self, 'steered_echo_queue'):
                    self.steered_echo_queue = []
                self.steered_echo_queue.append((ident, body))
                self.consumed(ident)
            return True
        stripped = body.lstrip()
        if stripped.startswith('/') and not p.get('images') and getattr(self, 'commands', None):
            cmd_token = stripped[1:].split(maxsplit=1)[0] if len(stripped) > 1 else ''
            if cmd_token in self.commands:
                self.current_submission = ident
                self.update(running=True, error=None)
                if not hasattr(self, 'pending_command_texts'):
                    self.pending_command_texts = {}
                self.pending_command_texts[ident] = stripped
                try:
                    res = self.call('luma/commands/execute', {
                        'sessionId': self.data['nativeId'],
                        'submissionId': ident,
                        'text': stripped,
                    })
                except Exception:
                    if self.current_submission == ident:
                        self.current_submission = None
                        self.update(running=False)
                    raise
                finally:
                    self.pending_command_texts.pop(ident, None)
                if res.get('handled') is True:
                    self.row(item(ident, 'user', stripped, origin='native', status='completed', timestampMs=_now_ms()))
                    snap = res.get('snapshot')
                    if isinstance(snap, dict):
                        try: self.apply_permissions(snap)
                        except Exception: pass
                    out_text = res.get('text', '')
                    if isinstance(out_text, str) and out_text.strip():
                        self.row(item(f'{ident}:cmd', 'assistant', out_text.strip(), status='completed', timestampMs=_now_ms()))
                    if ident in self.config.get('receipts', {}):
                        self.receipt(ident, 'accepted')
                    self.consumed(ident)
                    if not res.get('running'):
                        if self.current_submission == ident:
                            self.current_submission = None
                        self.update(running=False)
                    return True
                if self.current_submission == ident:
                    self.current_submission = None
                    self.update(running=False)
        if skills:
            p = {**p, 'text': body}
        self.live_streamed = set()
        self.steered_echo_queue = []
        self.steered_submissions = set()
        try:
            return super().prompt(p)
        finally:
            self.finish_chunk()
            self._flush_deliverables()

    def compact(self):
        if 'compact' not in getattr(self, 'commands', set()):
            return super().compact()
        return self.submit({'submissionId': str(uuid.uuid4()), 'text': '/compact'})

    def rename(self, title):
        if not self.data['capabilities'].get('rename'):
            return super().rename(title)
        title = (title or '').strip()
        if not title:
            raise Rejected(tr('会话标题不能为空', 'Session title cannot be empty'))
        res = self.call('luma/session/rename', {'sessionId': self.data['nativeId'], 'title': title})
        self.update(title=res.get('title', title))
        return {}

    def configure(self, values):
        has_perm = 'permission' in values
        has_plan = 'planMode' in values
        has_preset = 'preset' in values
        if not has_perm and not has_plan and not has_preset: return super().configure(values)
        if self.data['running']: raise Rejected(tr('请等待回合结束再更改设置', 'Wait for the current turn to finish before changing settings'))
        if (has_perm or has_plan) and not self.permission_protocol: raise Rejected(tr('当前 DSH ACP 未提供可用的会话权限切换', 'Current DSH ACP does not support session permission switching'))
        if has_perm and values['permission'] not in {p['id'] for p in self.data['permissions']}: raise Rejected(tr('权限预设不在 DSH 原生目录中', 'Permission preset is not in the native DSH catalog'))
        if has_plan and (not isinstance(values['planMode'], bool) or not self.data.get('planModeSupported')):
            raise Rejected(tr('当前 DSH 会话未提供独立规划模式切换', 'Independent Plan mode switching is unavailable in this DSH session'))
        if has_preset:
            if not getattr(self, 'preset_protocol', False): raise Rejected(tr('当前 DSH ACP 未提供可用的 Agent 预设切换', 'Current DSH ACP does not support agent preset switching'))
            if not self.data.get('presetChangeable'): raise Rejected(tr('任务开始后已锁定 Agent 预设；请新建会话切换', 'Agent preset is locked after the task starts; start a new session to switch'))
            if values['preset'] not in {p['id'] for p in self.data.get('presets', [])}: raise Rejected(tr('Agent 预设不在 DSH 原生目录中', 'Agent preset is not in the native DSH catalog'))
        other = {k: v for k, v in values.items() if k not in ('permission', 'planMode', 'preset')}
        if other: super().configure(other)
        if has_perm:
            self._apply_dsh_setting(
                'luma/permissions/set', {'value': values['permission']},
                self.apply_permissions, self.refresh_permissions,
                'permission', values['permission'], 'permission_revision',
                tr('DSH 尚未确认所选权限', 'DSH has not confirmed the selected permission'),
                {'permission': '', 'permissions': []}, {'permission': ''},
            )
        if has_plan:
            self._apply_dsh_setting(
                'luma/permissions/plan', {'enabled': values['planMode']},
                self.apply_permissions, self.refresh_permissions,
                'planMode', values['planMode'], 'permission_revision',
                tr('DSH 尚未确认规划模式切换', 'DSH has not confirmed the Plan mode change'),
                {'planMode': False}, {'planMode': False},
            )
        if has_preset:
            self._apply_dsh_setting(
                'luma/presets/set', {'preset': values['preset']},
                self.apply_presets, self.refresh_presets,
                'preset', values['preset'], 'preset_revision',
                tr('DSH 尚未确认所选 Agent 预设', 'DSH has not confirmed the selected agent preset'),
                {'preset': '', 'presets': [], 'presetChangeable': False}, {'preset': ''},
            )
            initial_err = getattr(self, '_initial_preset_error', None)
            if initial_err and self.data.get('error') == initial_err:
                self._initial_preset_error = None
                self.update(error=None)
        return {}

    def _set_native_queue(self, items):
        self.native_queue = [
            {
                'id': str(it['id']),
                'text': it.get('text', ''),
                'canRemove': bool(it.get('canRemove', True)),
                'canSteer': bool(it.get('canSteer', True)),
                'canEdit': bool(it.get('canEdit', False)),
                'hostOwned': False,
            }
            for it in items if isinstance(it, dict) and it.get('id')
        ]
        self.update(queue=list(self.native_queue))

    def _apply_dsh_setting(self, rpc_method, extra_params, apply_fn, refresh_fn, data_key, expected, rev_attr, mismatch_msg, reject_fallback, error_fallback, timeout=None):
        revision = getattr(self, rev_attr, 0)
        try:
            params = {'sessionId': self.data['nativeId'], **extra_params}
            actual = self.call(rpc_method, params) if timeout is None else self.call(rpc_method, params, timeout=timeout)
            apply_fn(actual)
            if self.data[data_key] != expected:
                raise Rejected(mismatch_msg)
        except Rejected:
            try: refresh_fn()
            except Exception: self.update(**reject_fallback)
            raise
        except Exception:
            if getattr(self, rev_attr, 0) == revision:
                self.update(**error_fallback)
            raise

    def refresh(self):
        if self.permission_protocol: self.refresh_permissions()
        if getattr(self, 'preset_protocol', False):
            try: self.refresh_presets()
            except Exception: pass
        self.refresh_balances()
        return {}
