#!/usr/bin/env python3
import argparse,http.server,json,os,pathlib,re,subprocess,sys,tempfile,threading,time
sys.dont_write_bytecode=True
ROOT=pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0,str(ROOT/'apps/gui/app/src/main/assets/cli_bridge'))
from luma_cli.server import Manager
from luma_cli.dsh import DshSession
class Model(http.server.BaseHTTPRequestHandler):
    requests=[]
    def log_message(self,*a):pass
    def do_POST(self):
        body=json.loads(self.rfile.read(int(self.headers['Content-Length'])));self.requests.append(body)
        last=body.get('messages',[])[-1].get('content',[])
        tool_result=isinstance(last,list) and any(x.get('type')=='tool_result' for x in last if isinstance(x,dict))
        block={'type':'text','text':''};delta={'type':'text_delta','text':'DSH fixture complete.'};stop='end_turn'
        if not tool_result and 'SUBAGENT_FIXTURE' in str(last):
            block={'type':'tool_use','id':'child-call','name':'subagent','input':{}}
            delta={'type':'input_json_delta','partial_json':json.dumps({'name':'worker','description':'Check the fixture','prompt':'Reply with the fixture response.'})};stop='tool_use'
        elif not tool_result and 'TODOS_FIXTURE' in str(last):
            block={'type':'tool_use','id':'plan-call','name':'todo_write','input':{}}
            delta={'type':'input_json_delta','partial_json':json.dumps({'todos':[{'content':'Check the fixture','status':'pending'}]})};stop='tool_use'
        elif not tool_result and 'PTC_FIXTURE' in str(last):
            block={'type':'tool_use','id':'fixture-run-code-'+str(len(self.requests)),'name':'run_code','input':{}}
            delta={'type':'input_json_delta','partial_json':json.dumps({'code':'inspect("LUMA_PTC_EXEC_OK")','description':'Run the owned PTC fixture'})};stop='tool_use'
        elif not tool_result and ('MINIMAL_FIXTURE' in str(last) or 'STANDARD_FIXTURE' in str(last)):
            block={'type':'tool_use','id':'fixture-bash-'+str(len(self.requests)),'name':'bash','input':{}}
            delta={'type':'input_json_delta','partial_json':json.dumps({'command':'printf LUMA_PRESET_EXEC_OK','description':'Run the owned preset fixture','workdir':self.work,'timeout':10000})};stop='tool_use'
        self.send_response(200);self.send_header('Content-Type','text/event-stream');self.end_headers()
        frames=[{'type':'message_start','message':{'id':'fixture','type':'message','role':'assistant','model':body['model'],'content':[],'stop_reason':None,'usage':{'input_tokens':5,'output_tokens':0}}},
            {'type':'content_block_start','index':0,'content_block':block},
            {'type':'content_block_delta','index':0,'delta':delta},
            {'type':'content_block_stop','index':0},
            {'type':'message_delta','delta':{'stop_reason':stop,'stop_sequence':None},'usage':{'output_tokens':4}},
            {'type':'message_stop'}]
        for frame in frames:
            self.wfile.write(('event: '+frame['type']+'\ndata: '+json.dumps(frame)+'\n\n').encode());self.wfile.flush()
def run(unsupported_permissions=False, without_permission_service=False, preset=None, projection=False):
    if unsupported_permissions: DshSession.supported_acp_version = re.compile(r"(?!)")
    with tempfile.TemporaryDirectory(prefix='luma-dsh-roundtrip-') as tmp:
        home=pathlib.Path(tmp);work=home/'work';work.mkdir();Model.work=str(work)
        server=http.server.ThreadingHTTPServer(('127.0.0.1',0),Model);threading.Thread(target=server.serve_forever,daemon=True).start()
        os.environ.clear();os.environ.update(HOME=tmp,PATH='/usr/local/bin:/usr/bin:/bin',LANG='C.UTF-8',DSH_HOME=tmp+'/dsh',XDG_CONFIG_HOME=tmp+'/config',XDG_DATA_HOME=tmp+'/data',XDG_CACHE_HOME=tmp+'/cache',
            DEEPSEEK_API_KEY='luma-fixture-not-real',DEEPSEEK_BASE_URL=f'http://127.0.0.1:{server.server_port}',NO_COLOR='1',DO_NOT_TRACK='1')
        if without_permission_service:
            (home/'dsh').mkdir()
            (home/'dsh/cordis.patch.yml').write_text('- id: permission\n  disabled: true\n')
        manager=Manager(home/'bridge')
        try:
            s=manager.connect({'id':'fixture','cli':'DeepSeek Harness','cwd':str(work)});native=s.data['nativeId']
            assert not s.data['capabilities']['queue']
            if unsupported_permissions or without_permission_service:
                assert s.data['permissions']==[]
                assert '权限扩展不可用' in s.data['notice']
                capability=s.initialize_info.get('_meta',{}).get('lumaPermissions',{})
                if without_permission_service: assert capability.get('protocol')==1 and capability.get('available') is False,capability
                else: assert capability=={},capability
                print('Native permission capability:',json.dumps(capability,ensure_ascii=False),'options:',s.data['permissions'])
            else:
                expected={'read-only','workspace-write','danger-full-access'}
                if subprocess.check_output(['dsh','--version'],text=True).strip().startswith('0.3.'):expected.add('auto')
                assert {p['id'] for p in s.data['permissions']} == expected
            if preset:
                catalog=s.call('luma/presets/read',{'sessionId':native})
                assert {p['id'] for p in catalog['presets']}=={'standard','chat','ptc','minimal','cordis'}
                assert 'Python' not in next(p['description'] for p in catalog['presets'] if p['id']=='ptc')
                assert s.data['presetChangeable'] is True
                assert {p['id'] for p in s.data['presets']}=={'standard','chat','ptc','minimal','cordis'}
                sequence=('ptc','standard') if preset=='standard' else ('minimal','standard','ptc') if preset=='ptc' else (preset,)
                for target in sequence:
                    s.configure({'preset':target})
                    assert s.data['preset']==target
            s.configure({'effort':'off'});assert s.data['effort']=='off'
            def submit_and_wait(ident,text):
                s.submit({'submissionId':ident,'text':text})
                deadline=time.monotonic()+40
                while time.monotonic()<deadline:
                    snap=s.snapshot()
                    if not snap['running']:break
                    time.sleep(.1)
                assert not snap['running'],snap
                assert any('DSH fixture complete.' in r['text'] for r in snap['messages']),snap
                assert snap['receipts'][ident]=='accepted'
                return snap
            prompt_text=preset.upper()+'_FIXTURE' if preset else 'Reply with the fixture response.'
            snap=submit_and_wait('fixture-prompt',prompt_text)
            if projection:
                live=submit_and_wait('fixture-child','SUBAGENT_FIXTURE')
                child,=live['subAgents']
                assert child['itemId']=='tool-child-call' and child['status']=='succeeded',child
                assert any(m['role']=='assistant' for m in child['messages']),child
                plan=submit_and_wait('fixture-plan','TODOS_FIXTURE')['taskPlan']
                assert plan and plan['sourceItemId'].startswith('todo-event-'),plan
            if preset:
                names={t['name'] for t in Model.requests[-1].get('tools',[])}
                if preset=='ptc':assert names=={'run_code'},names
                elif preset=='chat':assert names<={'web_search','web_fetch'} and 'bash' not in names and 'read' not in names,names
                elif preset=='minimal':assert 'bash' in names and names<={'bash','read_image','ask_user_question'},names
                elif preset=='standard':assert 'bash' in names and 'run_code' not in names,names
                elif preset=='cordis':assert 'bash' in names and 'cordis_inspect' in names,names
                assert s.data['presetChangeable'] is False
                if preset in ('ptc','minimal','standard'):
                    expected='LUMA_PTC_EXEC_OK' if preset=='ptc' else 'LUMA_PRESET_EXEC_OK'
                    assert any(r.get('role')=='tool' and r.get('status')=='completed' and expected in r.get('outcome','') for r in snap['messages']),snap['messages']
            s.peer.close();s=manager.connect({'id':'fixture','cli':'DeepSeek Harness','cwd':str(work),'nativeId':native})
            assert s.data['nativeId']==native
            assert s.data['effort']=='off'
            assert s.snapshot()['receipts']['fixture-prompt']=='accepted'
            if projection:
                restored=s.snapshot()
                child_after,=restored['subAgents']
                assert child_after['id']==child['id'] and child_after['status']=='succeeded',child_after
                assert child_after['messages']==child['messages'],(child_after,child)
                assert restored['taskPlan']==plan,(restored['taskPlan'],plan)
            if preset:
                restored=s.call('luma/presets/read',{'sessionId':native})
                assert restored['currentPreset']==preset
                assert restored['changeable'] is False
                assert s.data['preset']==preset and s.data['presetChangeable'] is False
            if preset=='ptc':
                resumed=submit_and_wait('fixture-ptc-resumed','PTC_FIXTURE')
                names={t['name'] for t in Model.requests[-1].get('tools',[])}
                assert names=={'run_code'},names
                assert sum('LUMA_PTC_EXEC_OK' in r.get('outcome','') for r in resumed['messages'])==2
            print('PASS DSH native ACP prompt, text, receipt, model config, same-ID context resume; projection',projection,'preset',preset,'local model requests',len(Model.requests))
        except Exception:
            for s in manager.sessions.values():
                if s.peer:print('isolated stderr',s.peer.diagnostic.decode(errors='replace'))
            raise
        finally:
            for s in manager.sessions.values():
                if s.peer:s.peer.close()
            server.shutdown();server.server_close()
if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--unsupported-permissions',action='store_true',help='Exercise the standard ACP fallback without the DSH extension')
    p.add_argument('--without-native-permission-service',action='store_true',help='Exercise the same-process handshake when native service is absent')
    p.add_argument('--preset',choices=['standard','chat','ptc','minimal','cordis'],help='Exercise a native agent preset through real model tool calls')
    p.add_argument('--projection',action='store_true',help='Check child and task plan projection across resume')
    args=p.parse_args()
    run(args.unsupported_permissions,args.without_native_permission_service,args.preset,args.projection)
