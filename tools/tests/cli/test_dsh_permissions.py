#!/usr/bin/env python3
import pathlib,sys,unittest
sys.dont_write_bytecode=True
ROOT=pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0,str(ROOT/'apps/gui/app/src/main/assets/cli_bridge'))
from luma_cli.dsh import DshSession
from luma_cli.acp import AcpSession
from luma_cli.kimi import KimiSession
from luma_cli.pi import PiSession
from luma_cli.transport import Rejected

def state(current='workspace-write',session='native',plan_available=True,plan_active=False):
    return {'sessionId':session,'currentValue':current,'planAvailable':plan_available,'planActive':plan_active,'options':[
        {'value':'read-only','name':'Read Only','description':'Read only','sandbox':'read-only','approval':'ask'},
        {'value':'workspace-write','name':'Native workspace','description':'Native description','sandbox':'workspace-write','approval':'ask'},
        {'value':'danger-full-access','name':'Native full','description':'No confinement','sandbox':'danger-full-access','approval':'never'},
        {'value':'auto','name':'Auto (Model Review)','description':'Auto review','sandbox':'danger-full-access','approval':'ask'}]}
def session():
    s=DshSession({'cli':'DeepSeek Harness','cwd':'/tmp','nativeId':'native'},lambda:None)
    s.permission_protocol=True;s.permission_revision=0;s.apply_permissions(state());return s
class DshPermissions(unittest.TestCase):
    def test_same_native_ids_labels_and_risk_metadata_are_kept(self):
        s=session();self.assertEqual(s.data['permission'],'workspace-write')
        self.assertTrue(s.data['planModeSupported']);self.assertFalse(s.data['planMode'])
        self.assertEqual(s.data['permissions'][2],{'id':'danger-full-access','label':'Native full','description':'No confinement','sandbox':'danger-full-access','approval':'never'})
        self.assertEqual(s.data['permissions'][3]['id'],'auto')
        self.assertNotIn('plan',[o['id'] for o in s.data['permissions']])
    def test_explicit_set_needs_matching_native_confirmation(self):
        s=session();calls=[]
        def call(method,params):
            calls.append((method,params))
            if method=='luma/permissions/plan':
                return state(s.data['permission'],plan_active=params['enabled'])
            return state(params['value'],plan_active=s.data['planMode'])
        s.call=call
        for target in ('danger-full-access','auto'):
            s.configure({'permission':target})
            self.assertEqual(s.data['permission'],target)
        s.configure({'planMode':True})
        self.assertTrue(s.data['planMode']);self.assertEqual(s.data['permission'],'auto')
        s.configure({'planMode':False})
        self.assertFalse(s.data['planMode']);self.assertEqual(s.data['permission'],'auto')
        self.assertRaises(Rejected,s.configure,{'permission':'plan'})
        self.assertRaises(Rejected,s.configure,{'planMode':'yes'})
        self.assertEqual(calls[0],('luma/permissions/set',{'sessionId':'native','value':'danger-full-access'}))
        self.assertEqual(calls[2],('luma/permissions/plan',{'sessionId':'native','enabled':True}))
        self.assertEqual(calls[3],('luma/permissions/plan',{'sessionId':'native','enabled':False}))
    def test_live_stream_frame_and_deduplication(self):
        s=session();s.chunk_kind=None;s.chunk_id=None;s.live_streamed=set()
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'start','attemptId':'a1'}}})
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'chunk','attemptId':'a1','chunk':{'type':'reasoning-delta','text':'think '}}}})
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'chunk','attemptId':'a1','chunk':{'type':'text-delta','text':'hello '}}}})
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'chunk','attemptId':'a1','chunk':{'type':'text-delta','text':'world'}}}})
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'end','attemptId':'a1'}}})
        s.event({'method':'session/update','params':{'sessionId':'native','update':{'sessionUpdate':'agent_message_chunk','content':{'type':'text','text':'hello world'}}}})
        texts=[r['text'] for r in s.rows.values() if r['role']=='assistant']
        self.assertEqual(texts,['hello world'])
    def test_plan_review_and_user_questions(self):
        s=session();calls=[]
        s.call=lambda m,p:calls.append((m,p)) or {'ok':True}
        s.event({'method':'luma/questions/request','params':{
            'sessionId':'native','requestId':'q-plan',
            'intent':{'kind':'plan-review','approve':'Approve'},
            'questions':[{'header':'Plan','question':'Step 1: test'}],
        }})
        self.assertEqual(len(s.data['requests']),1)
        s.answer({'id':'q-plan','choice':'allow','answers':{'0':['批准计划 (Approve)']}})
        self.assertEqual(calls[-1],('luma/questions/answer',{'sessionId':'native','requestId':'q-plan','answers':{'Step 1: test':'Approve'}}))
    def test_steer_commands_inbox_subagents_and_rename(self):
        s=session();calls=[]
        s.call=lambda m,p:calls.append((m,p)) or {'accepted':True,'handled':True,'title':'Renamed','items':[]}
        s.commands={'plan','goal','preset','compact'}
        s.update(connected=True,running=True,capabilities={'steer':True,'rename':True,'skills':True,'maxSkills':1})
        self.assertTrue(s.can_steer({'text':'redirect now'}))
        self.assertFalse(s.can_steer({'text':'/plan'}))
        s.prompt({'submissionId':'sub-steer','text':'redirect now','steer':True})
        self.assertEqual(calls[-1][0],'luma/prompt/steer')
        s.event({'method':'luma/subagents/updated','params':{'sessionId':'native','subagent':{'id':'child-1','name':'explore','status':'running','messages':[]}}})
        self.assertEqual(s.subagents['child-1']['name'],'explore')
        s.rename('Renamed')
        self.assertEqual(s.data['title'],'Renamed')
    def test_busy_and_non_catalog_targets_never_dispatch(self):
        s=session();s.call=lambda *a: self.fail('Must not dispatch')
        self.assertRaises(Rejected,s.configure,{'permission':'invented'})
        s.update(running=True);self.assertRaises(Rejected,s.configure,{'permission':'danger-full-access'})
    def test_lost_reply_does_not_claim_success_or_retry(self):
        s=session();calls=[]
        def lost(*args):calls.append(args);raise TimeoutError('unknown native result')
        s.call=lost
        self.assertRaises(TimeoutError,s.configure,{'permission':'danger-full-access'})
        self.assertEqual(s.data['permission'],'');self.assertEqual(len(calls),1)
    def test_native_notification_remains_authoritative_when_reply_is_lost(self):
        s=session();calls=[]
        def lost(*args):
            calls.append(args);s.event({'method':'luma/permissions/updated','params':state('danger-full-access')});raise TimeoutError('reply lost')
        s.call=lost;self.assertRaises(TimeoutError,s.configure,{'permission':'danger-full-access'})
        self.assertEqual(s.data['permission'],'danger-full-access');self.assertEqual(len(calls),1)
    def test_rejected_or_empty_ack_refreshes_actual_state_without_repeating_set(self):
        for response in (None,{},state('workspace-write')):
            s=session();calls=[]
            def call(method,params):
                calls.append(method)
                if method.endswith('/read'):return state()
                if response is None:raise Rejected('native refused')
                return response
            s.call=call;self.assertRaises(Rejected,s.configure,{'permission':'danger-full-access'})
            self.assertEqual(s.data['permission'],'workspace-write');self.assertEqual(calls,['luma/permissions/set','luma/permissions/read'])
    def test_foreign_notifications_cannot_change_selection(self):
        s=session();s.event({'method':'luma/permissions/updated','params':state('danger-full-access','foreign')})
        self.assertEqual(s.data['permission'],'workspace-write')
    def test_malformed_private_update_does_not_break_standard_acp(self):
        s=session();s.current_submission=None;s.chunk_kind=None;s.chunk_id=None
        s.event({'method':'luma/permissions/updated','params':{'sessionId':'native','currentValue':None,'options':[]}})
        self.assertEqual(s.data['permissions'],[])
        s.event({'method':'session/update','params':{'sessionId':'native','update':{'sessionUpdate':'agent_message_chunk','content':{'type':'text','text':'Still native ACP'}}}})
        self.assertTrue(any(row.get('text')=='Still native ACP' for row in s.rows.values()))
    def test_other_acp_and_pi_do_not_gain_dsh_presets(self):
        for cls,cli in [(AcpSession,'generic'),(KimiSession,'Kimi Code'),(PiSession,'pi')]:
            s=cls({'cli':cli,'cwd':'/tmp'},lambda:None)
            self.assertEqual(s.data['permissions'],[])
        s=session();s.permission_protocol=False;s.call=lambda *a:self.fail('Unsupported extension must not dispatch')
        self.assertRaises(Rejected,s.configure,{'permission':'danger-full-access'})
    def test_steer_creates_user_row_and_unattributed_command_done_keeps_foreground(self):
        s=session();s.current_submission='fg-1';s.config['receipts']={'fg-1':'unknown'}
        s.update(connected=True,running=True,capabilities={'steer':True})
        s.row({'id':'fg-1','role':'user','text':'initial'})
        s.call=lambda m,p:{'accepted':True}
        self.assertTrue(s.prompt({'submissionId':'st-1','text':'steered msg','steer':True}))
        self.assertEqual(s.rows['st-1']['text'],'steered msg')
        s.event({'method':'session/update','params':{'sessionId':'native','update':{'sessionUpdate':'user_message_chunk','content':{'type':'text','text':'steered msg'}}}})
        self.assertEqual([r['id'] for r in s.rows.values() if r['role']=='user'],['fg-1','st-1'])
        s.event({'method':'luma/command/done','params':{'sessionId':'native','message':'bg command output'}})
        self.assertTrue(s.data['running'])
        self.assertEqual(s.current_submission,'fg-1')
        self.assertEqual(s.config['receipts']['fg-1'],'unknown')
    def test_request_permission_correlates_prior_tool_call_when_only_call_id_is_sent(self):
        s=session();s.current_submission=None;s.chunk_kind=None;s.chunk_id=None
        raw_input={
            'command':'echo hi > /workspace/x',
            'description':'重试写入测试文件以触发审批',
            'justification':'验证写权限升级',
            'sandbox_permissions':'workspace-write',
        }
        s.event({'method':'session/update','params':{'sessionId':'native','update':{
            'sessionUpdate':'tool_call','toolCallId':'call-1','title':'bash','kind':'execute','status':'in_progress','rawInput':raw_input,
        }}})
        s.event({'id':'perm-1','method':'session/request_permission','params':{
            'sessionId':'native','toolCall':{'toolCallId':'call-1'},
            'options':[{'optionId':'allow-once','name':'Allow once','kind':'allow_once'},{'optionId':'reject-once','name':'Reject','kind':'reject_once'}],
        }})
        req=s.data['requests'][-1]
        self.assertEqual(req['title'],'bash')
        self.assertIn('echo hi > /workspace/x',req['body'])
        self.assertIn('验证写权限升级',req['body'])
        self.assertIn('workspace-write',req['body'])
    def test_v03_question_and_plan_review_structured_answers(self):
        self.assertIsNotNone(DshSession.supported_acp_version.fullmatch('0.3.0-rc.1'))
        self.assertIsNotNone(DshSession.supported_acp_version.fullmatch('0.3.2'))
        s=session();calls=[]
        s.call=lambda m,p:calls.append((m,p)) or {'ok':True}
        s.event({'method':'luma/questions/request','params':{
            'sessionId':'native','requestId':'q-v03-plan',
            'questions':[{
                'id':'plan-review','header':'Plan review','question':'Approve this plan and leave plan mode?',
                'detail':'# Full Plan\n\n1. Ship',
                'options':[{'label':'Approve'},{'label':'Keep planning'}],
                'intent':{'kind':'plan-review','approve':'Approve'},
            }],
        }})
        req=s.data['requests'][-1]
        self.assertEqual(req['body'],'# Full Plan\n\n1. Ship')
        self.assertEqual(req['questions'][0]['optionValues'],['Approve','Keep planning'])
        for answers in ({}, {'plan-review': []}, {'plan-review': ['  ']}, {'plan-review':['Approve','Keep planning']}, {'0':['Approve']}):
            with self.assertRaises(Rejected):
                s.answer({'id':'q-v03-plan','choice':'allow','answers':answers})
        self.assertFalse(calls)
        self.assertIn('q-v03-plan',s.pending_requests)
        s.answer({'id':'q-v03-plan','choice':'allow','answers':{'plan-review':['Approve']}})
        self.assertEqual(calls[-1],('luma/questions/answer',{
            'sessionId':'native','requestId':'q-v03-plan',
            'answers':[{'id':'plan-review','selected':['Approve']}],
        }))
        s.event({'method':'luma/questions/request','params':{
            'sessionId':'native','requestId':'q-v03-ask',
            'questions':[{
                'id':'q1','header':'Target','question':'Which target?',
                'options':[{'label':'A'},{'label':'B'}],
            }],
        }})
        s.answer({'id':'q-v03-ask','choice':'allow','answers':{'q1':['\x00raw:Custom target']}})
        self.assertEqual(calls[-1],('luma/questions/answer',{
            'sessionId':'native','requestId':'q-v03-ask',
            'answers':[{'id':'q1','selected':[],'custom':'Custom target'}],
        }))
    def test_plan_feedback_matching_label_remains_custom(self):
        s=session();calls=[]
        s.call=lambda m,p:calls.append(p)
        s.event({'method':'luma/questions/request','params':{
            'sessionId':'native','requestId':'review','questions':[{
                'id':'plan-review','question':'Approve?', 'options':[{'label':'Approve'}],
                'intent':{'kind':'plan-review','approve':'Approve'},
            }],
        }})
        s.answer({'id':'review','choice':'allow','answers':{'plan-review':['\x00raw:Approve']}})
        self.assertEqual(calls[0]['answers'],[{'id':'plan-review','selected':[],'custom':'Approve'}])

    def test_stream_uses_native_time_and_separates_adjacent_attempts(self):
        s=session();s.chunk_kind=s.chunk_id=None
        def frame(kind, **fields):
            s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':kind,**fields}}})
        for n in range(2):
            frame('start',attemptId=str(n))
            for ts in (1700000000000,1700000002345):
                frame('chunk',time=ts+n*5000,chunk={'type':'reasoning-delta','text':'x'})
            frame('end')
        rows=list(s.rows.values())
        self.assertEqual(len(rows),2)
        self.assertEqual(rows[0]['timestampMs'],1700000000000)
        self.assertEqual(rows[0]['completedAtMs'],1700000002345)
        self.assertEqual(rows[1]['timestampMs'],1700000005000)

    def test_interleaved_stream_blocks_keep_native_bounds_and_final_text(self):
        s=session()
        s._handle_stream_frame({'frame':{'type':'start'}})
        for ts,chunk in [
            (1000,{'type':'block-start','index':4,'blockType':'reasoning'}),
            (2000,{'type':'reasoning-delta','index':4,'text':'partial'}),
            (3000,{'type':'text-delta','index':5,'text':'reply'}),
            (3500,{'type':'block-end','index':4,'block':{'type':'reasoning','text':'final'}}),
            (4000,{'type':'usage'}),
        ]:
            s._handle_stream_frame({'frame':{'type':'chunk','time':ts,'chunk':chunk}})
        s._handle_stream_frame({'frame':{'type':'end'}})
        thought,reply=s.rows.values()
        self.assertEqual((thought['text'],thought['timestampMs'],thought['completedAtMs']),('final',1000,3500))
        self.assertEqual((reply['text'],reply['timestampMs'],reply['status']),('reply',3000,'completed'))

    def test_live_timestamps_on_acp_and_dsh_rows(self):
        s=session();s.current_submission=None;s.chunk_kind=None;s.chunk_id=None;s.live_streamed=set()
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'start','attemptId':'a1'}}})
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'chunk','attemptId':'a1','chunk':{'type':'reasoning-delta','text':'plan'}}}})
        s.event({'method':'luma/stream/frame','params':{'sessionId':'native','frame':{'type':'end','attemptId':'a1'}}})
        s.event({'method':'session/update','params':{'sessionId':'native','update':{'sessionUpdate':'tool_call','toolCallId':'t1','title':'read','status':'in_progress'}}})
        s.event({'method':'session/update','params':{'sessionId':'native','update':{'sessionUpdate':'tool_call_update','toolCallId':'t1','status':'completed','rawOutput':'ok'}}})
        reasoning=next(r for r in s.rows.values() if r.get('kind')=='reasoning')
        self.assertGreater(reasoning.get('timestampMs',0),0)
        self.assertGreaterEqual(reasoning.get('completedAtMs',0),reasoning['timestampMs'])
        tool=s.rows['tool-t1']
        self.assertGreater(tool.get('timestampMs',0),0)
        self.assertGreaterEqual(tool.get('completedAtMs',0),tool['timestampMs'])
    def test_patch_boot_failure_falls_back_to_official_acp(self):
        s=DshSession({'cli':'DeepSeek Harness','cwd':'/tmp'},lambda:None)
        attempts=[]
        closed=[]
        class BrokenPeer:
            diagnostic=bytearray(b'SyntaxError: unexpected export in dsh-acp\n')
            def close(self): closed.append(True)
        def fake_acp_connect(self_sess):
            attempts.append(bool(getattr(self_sess,'_disable_patch',False)))
            if len(attempts)==1:
                self_sess._patch_attempted=True
                self_sess.peer=BrokenPeer()
                self_sess.initialize_info=None
                raise ConnectionError('CLI process exited (1)')
            self_sess.initialize_info={'protocolVersion':1,'agentCapabilities':{},'_meta':{}}
            self_sess.update(nativeId='official-1',historyReady=True)
        orig_connect=AcpSession.connect
        orig_balance=DshSession._refresh_balances_async
        AcpSession.connect=fake_acp_connect
        DshSession._refresh_balances_async=lambda self_sess:None
        try:
            s.connect()
        finally:
            AcpSession.connect=orig_connect
            DshSession._refresh_balances_async=orig_balance
        self.assertEqual(attempts,[False,True])
        self.assertEqual(closed,[True])
        self.assertTrue(s.data['connected'])
        self.assertIn('SyntaxError: unexpected export in dsh-acp',s.data['permissionNotice'])
        self.assertIsNone(s.data['error'])
    def test_work_mode_preset_configuration_and_lock_enforcement(self):
        s=session();s.preset_protocol=True;calls=[]
        catalog=[
            {'id':'standard','name':'标准模式','description':'处理代码、文件和资料'},
            {'id':'chat','name':'聊天模式','description':'纯对话与联网搜索'},
            {'id':'ptc','name':'PTC 模式','description':'批量调用工具'},
            {'id':'minimal','name':'极简模式','description':'终端和图片读取'},
            {'id':'cordis','name':'创造模式','description':'定制 DSH 插件'},
        ]
        s.apply_presets({'sessionId':'native','currentPreset':'standard','changeable':True,'presets':catalog})
        self.assertEqual(s.data['preset'],'standard')
        self.assertTrue(s.data['presetChangeable'])
        self.assertEqual([p['id'] for p in s.data['presets']],['standard','chat','ptc','minimal','cordis'])
        def call(method,params,timeout=45):
            calls.append((method,params))
            if method=='luma/presets/set':
                return {'sessionId':'native','currentPreset':params['preset'],'changeable':True,'presets':catalog}
            return {'sessionId':'native','currentPreset':s.data['preset'],'changeable':s.data['presetChangeable'],'presets':catalog}
        s.call=call
        s.configure({'preset':'chat'})
        self.assertEqual(s.data['preset'],'chat')
        self.assertEqual(calls[-1],('luma/presets/set',{'sessionId':'native','preset':'chat'}))
        self.assertRaises(Rejected,s.configure,{'preset':'invented'})
        s.apply_permissions({**state(),'preset':'chat','presetChangeable':False})
        self.assertFalse(s.data['presetChangeable'])
        self.assertRaises(Rejected,s.configure,{'preset':'ptc'})
    def test_remembered_initial_preset_applies_only_on_new_session(self):
        catalog=[
            {'id':'standard','name':'标准模式','description':'处理代码'},
            {'id':'ptc','name':'PTC 模式','description':'批量调用'},
        ]
        s_new=DshSession({'cli':'DeepSeek Harness','cwd':'/tmp','preset':'ptc'},lambda:None)
        s_new.update(nativeId='native')
        new_calls=[]
        def call_new(method,params,timeout=45):
            new_calls.append((method,params))
            if method=='luma/presets/read':
                return {'sessionId':'native','currentPreset':'standard','changeable':True,'presets':catalog}
            if method=='luma/presets/set':
                return {'sessionId':'native','currentPreset':params['preset'],'changeable':True,'presets':catalog}
            return {}
        s_new.call=call_new
        s_new._sync_extensions({'lumaPresets':{'protocol':1,'available':True}},restoring=False)
        self.assertEqual(s_new.data['preset'],'ptc')
        self.assertIn(('luma/presets/set',{'sessionId':'native','preset':'ptc'}),new_calls)
        s_old=DshSession({'cli':'DeepSeek Harness','cwd':'/tmp','nativeId':'native','preset':'ptc'},lambda:None)
        s_old.update(nativeId='native')
        old_calls=[]
        def call_old(method,params,timeout=45):
            old_calls.append((method,params))
            return {'sessionId':'native','currentPreset':'standard','changeable':True,'presets':catalog}
        s_old.call=call_old
        s_old._sync_extensions({'lumaPresets':{'protocol':1,'available':True}},restoring=True)
        self.assertEqual(s_old.data['preset'],'standard')
        self.assertFalse(any(m=='luma/presets/set' for m,_ in old_calls))
    def test_initial_preset_requires_confirmed_match_on_connect_across_failures(self):
        catalog=[
            {'id':'standard','name':'标准模式','description':'处理代码'},
            {'id':'chat','name':'聊天模式','description':'纯对话与联网搜索'},
            {'id':'ptc','name':'PTC 模式','description':'批量调用'},
        ]
        meta={
            'lumaHistory':{'protocol':1,'available':True},
            'lumaPermissions':{'protocol':1,'available':True},
            'lumaPresets':{'protocol':1,'available':True},
        }
        def run_connect(cfg, set_handler, *, read_preset='standard', changeable=True, connect_meta=meta, history_rows=None):
            s=DshSession(dict(cfg),lambda:None)
            calls=[]
            def fake_acp_connect(self_sess):
                self_sess.initialize_info={'protocolVersion':1,'agentCapabilities':{},'_meta':connect_meta}
                self_sess.update(nativeId=self_sess.config.get('nativeId') or 'native')
            def fake_call(method,params=None,timeout=45):
                calls.append((method,params))
                if method=='luma/permissions/read':
                    return state()
                if method=='luma/history/read':
                    return {'sessionId':'native','throughSeq':0,'messages':history_rows or [],'nextOffset':None}
                if method=='luma/presets/read':
                    return {'sessionId':'native','currentPreset':read_preset,'changeable':changeable,'presets':catalog}
                if method=='luma/presets/set':
                    return set_handler(s,params)
                return {}
            s.call=fake_call
            orig_connect=AcpSession.connect
            orig_balance=DshSession._refresh_balances_async
            AcpSession.connect=fake_acp_connect
            DshSession._refresh_balances_async=lambda self_sess:None
            try:
                s.connect()
            finally:
                AcpSession.connect=orig_connect
                DshSession._refresh_balances_async=orig_balance
            return s,calls

        s_ok,calls_ok=run_connect(
            {'cli':'DeepSeek Harness','cwd':'/tmp','preset':'chat'},
            lambda _s,p:{'sessionId':'native','currentPreset':p['preset'],'changeable':True,'presets':catalog},
        )
        self.assertTrue(s_ok.data['connected'])
        self.assertTrue(s_ok.data['historyReady'])
        self.assertEqual(s_ok.data['preset'],'chat')
        self.assertIsNone(s_ok.data['error'])
        self.assertIn(('luma/presets/set',{'sessionId':'native','preset':'chat'}),calls_ok)

        def fail_reject(_s,_p):
            raise Rejected('DSH tool restrictions are unavailable')
        s_rej,calls_rej=run_connect({'cli':'DeepSeek Harness','cwd':'/tmp','preset':'chat'},fail_reject)
        self.assertTrue(s_rej.data['connected'])
        self.assertEqual(s_rej.data['preset'],'standard')
        self.assertTrue(s_rej.data['presetChangeable'])
        self.assertIsNotNone(s_rej.data['error'])
        self.assertIn('chat',s_rej.data['error'])
        self.assertEqual([m for m,_ in calls_rej if m.startswith('luma/presets/')],['luma/presets/read','luma/presets/set','luma/presets/read'])
        s_rej.call=lambda m,p:{'sessionId':'native','currentPreset':p['preset'],'changeable':True,'presets':catalog}
        s_rej.configure({'preset':'chat'})
        self.assertEqual(s_rej.data['preset'],'chat')
        self.assertIsNone(s_rej.data['error'])

        def fail_timeout(_s,_p):
            raise TimeoutError('preset set timed out')
        s_to,_=run_connect({'cli':'DeepSeek Harness','cwd':'/tmp','preset':'chat'},fail_timeout)
        self.assertTrue(s_to.data['connected'])
        self.assertEqual(s_to.data['preset'],'')
        self.assertIsNotNone(s_to.data['error'])

        s_bad,calls_bad=run_connect(
            {'cli':'DeepSeek Harness','cwd':'/tmp','preset':'chat'},
            lambda _s,_p:{'sessionId':'native','currentPreset':'standard','changeable':True,'presets':catalog},
        )
        self.assertTrue(s_bad.data['connected'])
        self.assertEqual(s_bad.data['preset'],'standard')
        self.assertIsNotNone(s_bad.data['error'])
        self.assertEqual([m for m,_ in calls_bad if m.startswith('luma/presets/')],['luma/presets/read','luma/presets/set','luma/presets/read'])

        s_unavail,_=run_connect(
            {'cli':'DeepSeek Harness','cwd':'/tmp','preset':'chat'},
            lambda _s,_p:self.fail('must not call set'),
            connect_meta={'lumaHistory':{'protocol':1,'available':True},'lumaPermissions':{'protocol':1,'available':True}},
        )
        self.assertTrue(s_unavail.data['connected'])
        self.assertEqual(s_unavail.data['preset'],'')
        self.assertIsNotNone(s_unavail.data['error'])

        s_restored,calls_restored=run_connect(
            {'cli':'DeepSeek Harness','cwd':'/tmp','nativeId':'native','preset':'chat'},
            lambda _s,_p:self.fail('restoring existing session must not replay initial preset'),
        )
        self.assertTrue(s_restored.data['connected'])
        self.assertEqual(s_restored.data['preset'],'standard')
        self.assertIsNone(s_restored.data['error'])
        self.assertFalse(any(m=='luma/presets/set' for m,_ in calls_restored))
if __name__=='__main__':unittest.main(verbosity=2)
