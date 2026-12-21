import json,os,pathlib,pty,select,sys,tempfile,threading,time,unittest,subprocess
from unittest.mock import patch
ROOT=pathlib.Path(__file__).resolve().parents[3]
sys.dont_write_bytecode=True
sys.path.insert(0,str(ROOT/'apps/gui/app/src/main/assets/cli_bridge'))
from luma_cli.base import Session
from luma_cli.pi import PiSession
from luma_cli.pi_native import PiNativeSession,probe_pi_native,REQUIRED_SDK_EXPORTS
from luma_cli.acp import AcpSession
from luma_cli.native_owner import NativeOwner
from luma_cli.server import Conflict,Manager,_write_json_atomic
from luma_cli.i18n import tr
from luma_cli.transport import Rejected
class Contracts(unittest.TestCase):
 def test_new_carrier_declares_consumption_per_adapter_not_globally(self):
  old=PiSession({'cli':'pi','cwd':'/tmp'},lambda:None)
  old.receipt('same-a','accepted');old.receipt('same-b','accepted')
  self.assertEqual(old.snapshot()['inputEvidenceProtocol'],0)
  self.assertEqual(old.snapshot()['consumedSubmissions'],{})
  for cls in (PiNativeSession,AcpSession):
   self.assertEqual(cls({'cli':'fixture','cwd':'/tmp'},lambda:None).snapshot()['inputEvidenceProtocol'],1)
 def test_front_identity_change_retains_old_ledger(self):
  config={'cli':'fixture','cwd':'/tmp','nativeId':'old','receipts':{'old-request':'unknown'}}
  session=PiNativeSession(config,lambda:None);session.update(connected=True,canOpenTui=True)
  session.event({'type':'luma_state','_nativeId':'new','model':{}})
  self.assertFalse(session.data['connected']);self.assertFalse(session.data['canOpenTui'])
  self.assertEqual(config['nativeId'],'old');self.assertEqual(config['receipts']['old-request'],'unknown')
 def test_durable_host_book_survives_restart_without_replaying_unknown(self):
  with tempfile.TemporaryDirectory(prefix='luma-receipt-book-') as tmp:
   module=(ROOT/'apps/gui/app/src/main/assets/cli_bridge/native/host-server.mjs').as_uri()
   file=tmp+'/receipts.json'
   def run(body):
    script="import {receiptBook} from "+json.dumps(module)+";const book=receiptBook("+json.dumps(file)+",()=> 'native',()=>{});"+body
    subprocess.run(['node','--input-type=module','-e',script],check=True)
   run("book.begin('a',{text:'same',images:[]});")
   run("if(book.begin('a',{images:[],text:'same'}).fresh||book.entries.a.state!=='unknown')throw Error('replayed');if(!book.begin('b',{text:'same',images:[]}).fresh)throw Error('text dedup');book.settle('b','accepted',{consumed:true});")
   run("if(!book.entries.b.consumed||book.begin('b',{text:'same',images:[]}).fresh)throw Error('lost receipt');let rejected=false;try{book.begin('b',{text:'different'});}catch{rejected=true;}if(!rejected)throw Error('payload identity changed');")
 def test_private_bundled_tmux_without_system_tmux(self):
  with tempfile.TemporaryDirectory(prefix='luma-bundled-tmux-') as tmp:
   session=Session({'cli':'fixture','cwd':tmp,'ownerDirectory':tmp+'/owner'},lambda:None)
   with patch('luma_cli.native_owner.shutil.which',return_value=None):
    owner=NativeOwner(session)
    try:
     self.assertIn(b'tmux 3.5a',owner.tmux('-V').stdout)
     owner.launch_tui(['/bin/sh','-c','read value; printf "%s" "$value"; sleep 5'])
     owner.tmux('send-keys','TMUX_FIXTURE','Enter')
     self.assertTrue(owner.alive());self.assertEqual(owner.terminal()['instanceId'],session.config['nativeOwner']['instanceId'])
    finally:owner.tmux('kill-server',check=False)
 def test_tmux_terminal_attach_forces_utf8_without_locale_env(self):
  with tempfile.TemporaryDirectory(prefix='luma-tmux-utf8-') as tmp:
   session=Session({'cli':'fixture','cwd':tmp,'ownerDirectory':tmp+'/owner','nativeId':'11111111-2222-4333-8444-555555555555'},lambda:None)
   session.update(nativeId='11111111-2222-4333-8444-555555555555')
   owner=NativeOwner(session)
   try:
    owner.launch_tui(['/bin/sh','-c','printf "UTF8_OK:汉↓•\\n"; sleep 5'])
    argv=owner.terminal()['argv']
    self.assertIn('-u',argv)
    self.assertIn('attach-session',argv)
    time.sleep(0.25)
    master,slave=pty.openpty()
    proc=None
    try:
     clean_env={'PATH':os.environ.get('PATH','/usr/bin:/bin'),'TERM':'xterm-256color'}
     proc=subprocess.Popen(argv,stdin=slave,stdout=slave,stderr=slave,env=clean_env,close_fds=True)
     os.close(slave)
     slave=-1
     out=bytearray()
     want='UTF8_OK:汉↓•'.encode('utf-8')
     deadline=time.monotonic()+3.0
     while time.monotonic()<deadline and want not in out:
      r,_,_=select.select([master],[],[],0.1)
      if not r:continue
      try:chunk=os.read(master,4096)
      except OSError:break
      if not chunk:break
      out.extend(chunk)
     self.assertIn(want,bytes(out))
    finally:
     if slave>=0:os.close(slave)
     if proc is not None:
      proc.terminate()
      try:proc.wait(timeout=1)
      except subprocess.TimeoutExpired:proc.kill()
     os.close(master)
   finally:owner.tmux('kill-server',check=False)
 def test_pi_native_probe_accepts_newer_semver_only_when_sdk_contract_holds(self):
  with tempfile.TemporaryDirectory(prefix='luma-pi-probe-') as tmp:
   pkg=pathlib.Path(tmp)/'pi-pkg';dist=pkg/'dist';(dist/'core').mkdir(parents=True);(dist/'cli').mkdir(parents=True);(dist/'bundle').mkdir(parents=True)
   cli_bin=dist/'bundle/cli.js';cli_bin.write_text('#!/usr/bin/env node\n');cli_bin.chmod(0o755)
   (dist/'index.js').write_text('\n'.join(f'export function {s}(){{}}' for s in REQUIRED_SDK_EXPORTS))
   (dist/'core/project-trust.js').write_text('export function resolveProjectTrusted(){}')
   (dist/'cli/project-trust.js').write_text('export function createProjectTrustContext(){}')
   (dist/'core/http-dispatcher.js').write_text('export function applyHttpProxySettings(){}\nexport function configureHttpDispatcher(){}')
   (dist/'core/agent-session.js').write_text('const preflightResult = options?.preflightResult;')
   for ver in ('1.5.0','1.5.7','1.6.0-rc.1','1.6.1'):
    (pkg/'package.json').write_text(json.dumps({'version':ver}))
    found,ok,reason,resolved=probe_pi_native(str(cli_bin))
    self.assertTrue(found and ok,reason);self.assertEqual(resolved,pkg)
   (pkg/'package.json').write_text(json.dumps({'version':'1.4.9'}))
   self.assertEqual(probe_pi_native(str(cli_bin))[:2],(True,False))
   (pkg/'package.json').write_text(json.dumps({'version':'1.6.1'}))
   (dist/'core/http-dispatcher.js').write_text('export function applyHttpProxySettings(){}')
   found,ok,reason,_=probe_pi_native(str(cli_bin))
   self.assertEqual((found,ok),(True,False));self.assertIn(tr('契约','contract'),reason)
   (dist/'core/http-dispatcher.js').unlink()
   self.assertEqual(probe_pi_native(str(cli_bin))[:2],(True,False))
   (dist/'core/http-dispatcher.js').write_text('export function applyHttpProxySettings(){}\nexport function configureHttpDispatcher(){}')
   (dist/'core/agent-session.js').write_text('// preflight removed')
   found,ok,reason,_=probe_pi_native(str(cli_bin))
   self.assertEqual((found,ok),(True,False));self.assertIn(tr('契约','contract'),reason)
 def test_pi_host_fails_contract_when_http_dispatcher_is_missing(self):
  with tempfile.TemporaryDirectory(prefix='luma-pi-host-contract-') as tmp:
   root=pathlib.Path(tmp);dist=root/'pi-pkg/dist';(dist/'core').mkdir(parents=True);(dist/'cli').mkdir(parents=True)
   (dist/'index.js').write_text('\n'.join(f'export function {s}(){{}}' for s in REQUIRED_SDK_EXPORTS))
   (dist/'core/project-trust.js').write_text('export function resolveProjectTrusted(){}')
   (dist/'cli/project-trust.js').write_text('export function createProjectTrustContext(){}')
   sock=str(root/'host.sock')
   opts=root/'host.json'
   opts.write_text(json.dumps({'socket':sock,'receipts':str(root/'receipts.json'),'sdk':str(dist/'index.js'),'nativeId':'n1','agentDir':str(root/'agent')}))
   host=ROOT/'apps/gui/app/src/main/assets/cli_bridge/native/pi-host.mjs'
   proc=subprocess.run(['node',str(host),str(opts)],capture_output=True,text=True)
   self.assertNotEqual(proc.returncode,0)
   err=pathlib.Path(sock+'.error')
   self.assertTrue(err.is_file())
   self.assertIn('SDK',err.read_text(encoding='utf-8'))
   (dist/'core/http-dispatcher.js').write_text('export function applyHttpProxySettings(){}')
   err.unlink()
   proc=subprocess.run(['node',str(host),str(opts)],capture_output=True,text=True)
   self.assertNotEqual(proc.returncode,0)
   self.assertTrue(err.is_file())
   self.assertIn('SDK',err.read_text(encoding='utf-8'))
 def test_new_session_falls_back_to_standard_protocol_without_migrating_existing_or_explicit_sessions(self):
  with tempfile.TemporaryDirectory(prefix='luma-protocol-fallback-') as tmp:
   work=pathlib.Path(tmp)/'work';work.mkdir();state=pathlib.Path(tmp)/'state'
   with patch('luma_cli.server.probe_pi_native',return_value=(True,False,'contract','/usr/bin/pi')), \
        patch.object(PiSession,'connect',lambda s:s.update(connected=True,permissionNotice=s.capability_notice())):
    m=Manager(state)
    pi_s=m.connect({'id':'new-pi','cli':'pi','cwd':str(work)})
    self.assertIs(type(pi_s),PiSession);self.assertEqual(pi_s.config['nativeProtocol'],'pi-rpc');self.assertIn(tr('契约','contract'),pi_s.data['permissionNotice']);self.assertEqual(pi_s.data['notice'],'')
   with patch('luma_cli.server.probe_pi_native',return_value=(False,False,'missing',None)), \
        patch.object(PiNativeSession,'connect',lambda s:None):
    missing_s=Manager(state).connect({'id':'missing-pi','cli':'pi','cwd':str(work)})
    self.assertIs(type(missing_s),PiNativeSession);self.assertEqual(missing_s.config['nativeProtocol'],'pi-native-sdk-v1')
   with patch('luma_cli.pi_native.probe_pi_native',return_value=(True,False,'原生双端 Pi 需要 1.5.0 或更新版本','/usr/bin/pi')):
    with self.assertRaisesRegex(Rejected,'1.5.0'):
     Manager(state).connect({'id':'explicit-pi','cli':'pi','cwd':str(work),'nativeProtocol':'pi-native-sdk-v1'})
    (state/'persisted-pi.json').write_text(json.dumps({'id':'persisted-pi','cli':'pi','cwd':str(work),'nativeProtocol':'pi-native-sdk-v1'}))
    with self.assertRaisesRegex(Rejected,'1.5.0'):
     Manager(state).connect({'id':'persisted-pi','cli':'pi','cwd':str(work)})
    self.assertEqual(json.loads((state/'persisted-pi.json').read_text())['nativeProtocol'],'pi-native-sdk-v1')
 def test_owner_connect_surfaces_host_contract_error_immediately(self):
  with tempfile.TemporaryDirectory(prefix='luma-owner-err-') as tmp:
   s=Session({'cli':'fixture','cwd':tmp,'ownerDirectory':tmp+'/owner'},lambda:None)
   owner=NativeOwner(s)
   pathlib.Path(owner.socket+'.error').write_text('契约不兼容测试哨兵',encoding='utf-8')
   with self.assertRaisesRegex(Rejected,'契约不兼容测试哨兵'):
    owner.connect(lambda e:None,lambda e:None)
   self.assertFalse(pathlib.Path(owner.socket+'.error').exists())
 def test_destroy_guard_rejects_creation_unknown_and_identity_mismatch_while_preserving_archive(self):
  with tempfile.TemporaryDirectory(prefix='luma-destroy-guard-') as tmp:
   state=pathlib.Path(tmp)/'state'
   m=Manager(state)
   cfg_path=state/'s-unknown.json'
   cfg_path.write_text(json.dumps({'id':'s-unknown','cli':'fixture','cwd':'/workspace/a','creationUnknown':True,'nativeId':''}))
   sess=Session({'id':'s-unknown','cli':'fixture','cwd':'/workspace/a','creationUnknown':True,'nativeId':''},lambda:None)
   self.assertTrue(sess.snapshot()['creationUnknown'])
   with m.lock:
    m.sessions['s-unknown']=sess
   with self.assertRaises(Conflict):
    m.destroy('s-unknown',{'deleteState':True,'expectedNativeId':'','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(cfg_path.is_file())
   self.assertIn('s-unknown',m.sessions)
   res_archive=m.destroy('s-unknown',{'deleteState':True})
   self.assertTrue(res_archive['destroyed'])
   self.assertFalse(cfg_path.exists())
   cfg_mismatch=state/'s-mismatch.json'
   cfg_mismatch.write_text(json.dumps({'id':'s-mismatch','cli':'fixture','cwd':'/workspace/b','creationUnknown':False,'nativeId':'new-native'}))
   with self.assertRaises(Conflict):
    m.destroy('s-mismatch',{'deleteState':True,'expectedNativeId':'old-native','expectedCwd':'/workspace/b','rejectCreationUnknown':True})
   self.assertTrue(cfg_mismatch.is_file())
   with self.assertRaises(Conflict):
    m.destroy('s-mismatch',{'deleteState':True,'expectedNativeId':'new-native','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(cfg_mismatch.is_file())
   res_ok=m.destroy('s-mismatch',{'deleteState':True,'expectedNativeId':'new-native','expectedCwd':'/workspace/b','rejectCreationUnknown':True})
   self.assertTrue(res_ok['destroyed'])
   self.assertFalse(cfg_mismatch.exists())
 def test_guarded_destroy_and_concurrent_native_id_bind_do_not_deadlock_or_clobber_new_identity(self):
  with tempfile.TemporaryDirectory(prefix='luma-destroy-lock-order-') as tmp:
   state=pathlib.Path(tmp)/'state'
   m=Manager(state)
   key='s-race'
   cfg_path=state/(key+'.json')
   config={'id':key,'cli':'fixture','cwd':'/workspace/a','creationUnknown':True,'nativeId':'old-native'}
   _write_json_atomic(cfg_path,config)
   save_lock=m.save_locks.setdefault(key,threading.RLock())
   entered_save=threading.Event()
   allow_save=threading.Event()
   def save():
    entered_save.set()
    allow_save.wait(timeout=0.2)
    with save_lock:
     _write_json_atomic(cfg_path,config)
   sess=Session(config,save)
   with m.lock:
    m.sessions[key]=sess
   errors=[]
   destroy_outcomes=[]
   def run_bind():
    try:sess._bind_native_id('new-native')
    except BaseException as exc:errors.append(('bind',exc))
   def run_destroy():
    entered_save.wait(timeout=1.0)
    time.sleep(0.02)
    allow_save.set()
    try:
     res=m.destroy(key,{'deleteState':True,'expectedNativeId':'old-native','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
     destroy_outcomes.append(('ok',res))
    except Conflict as exc:
     destroy_outcomes.append(('conflict',str(exc)))
    except BaseException as exc:
     errors.append(('destroy',exc))
   t_bind=threading.Thread(target=run_bind,daemon=True)
   t_destroy=threading.Thread(target=run_destroy,daemon=True)
   t_bind.start();t_destroy.start()
   t_bind.join(timeout=2.0);t_destroy.join(timeout=2.0)
   self.assertFalse(t_bind.is_alive())
   self.assertFalse(t_destroy.is_alive())
   self.assertEqual(errors,[])
   self.assertEqual(len(destroy_outcomes),1)
   self.assertEqual(destroy_outcomes[0][0],'conflict')
   self.assertTrue(cfg_path.is_file())
   persisted=json.loads(cfg_path.read_text(encoding='utf-8'))
   self.assertEqual(persisted['nativeId'],'new-native')
   self.assertFalse(persisted['creationUnknown'])
   self.assertIn(key,m.sessions)
 def test_destroy_guard_rejects_corrupt_or_missing_field_state_and_allows_confirmed_absent_or_match(self):
  with tempfile.TemporaryDirectory(prefix='luma-destroy-corrupt-') as tmp:
   state=pathlib.Path(tmp)/'state'
   m=Manager(state)
   corrupt_path=state/'s-corrupt.json'
   corrupt_raw='{"id":"s-corrupt","cwd":"/workspace/a","nativeId":"n1"'
   corrupt_path.write_text(corrupt_raw,encoding='utf-8')
   with self.assertRaises(Conflict):
    m.destroy('s-corrupt',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(corrupt_path.is_file())
   self.assertEqual(corrupt_path.read_text(encoding='utf-8'),corrupt_raw)
   list_path=state/'s-list.json'
   list_path.write_text('["invalid"]',encoding='utf-8')
   with self.assertRaises(Conflict):
    m.destroy('s-list',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(list_path.is_file())
   nocwd_path=state/'s-nocwd.json'
   nocwd_path.write_text(json.dumps({'id':'s-nocwd','cli':'fixture','nativeId':'n1','creationUnknown':False}),encoding='utf-8')
   with self.assertRaises(Conflict):
    m.destroy('s-nocwd',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(nocwd_path.is_file())
   absent_res=m.destroy('s-absent',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(absent_res['destroyed'])
   valid_path=state/'s-valid.json'
   valid_path.write_text(json.dumps({'id':'s-valid','cli':'fixture','cwd':'/workspace/a/','nativeId':'n1','creationUnknown':False}),encoding='utf-8')
   valid_res=m.destroy('s-valid',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue(valid_res['destroyed'])
   self.assertFalse(valid_path.exists())
 def test_stale_background_connect_cannot_write_back_after_guarded_destroy(self):
  import luma_cli.server as srv
  with tempfile.TemporaryDirectory(prefix='luma-stale-connect-') as tmp:
   root=pathlib.Path(tmp);state=root/'state';a=root/'a';b=root/'b';a.mkdir();b.mkdir()
   m=Manager(state);key='s-stale'
   paused=threading.Event();release=threading.Event();done=threading.Event();outcome={}
   class Fake(Session):
    def connect(self):
     if self.config['cwd']==str(a):
      paused.set();release.wait(timeout=2.0)
      try:
       self.config['creationUnknown']=True;self.save();outcome['a']='saved'
      except Conflict:
       outcome['a']='rejected';raise
      finally:done.set()
     else:
      self.config['nativeId']='b-thread';self.config['creationUnknown']=False;self.save()
   with patch.object(srv,'ADAPTERS',{'fixture':Fake}):
    m.connect({'id':key,'cli':'fixture','cwd':str(a)},background=True)
    self.assertTrue(paused.wait(timeout=2.0))
    res=m.destroy(key,{'deleteState':True,'expectedNativeId':None,'expectedCwd':str(a),'rejectCreationUnknown':True})
    self.assertTrue(res['destroyed'])
    m.connect({'id':key,'cli':'fixture','cwd':str(b)},background=False)
    release.set()
    self.assertTrue(done.wait(timeout=2.0))
    time.sleep(0.05)
   self.assertEqual(outcome['a'],'rejected')
   persisted=json.loads((state/(key+'.json')).read_text(encoding='utf-8'))
   self.assertEqual((persisted['cwd'],persisted['nativeId'],persisted['creationUnknown']),(str(b),'b-thread',False))
   self.assertEqual(m.sessions[key].config['cwd'],str(b))
   m2=Manager(state)
   self.assertEqual(json.loads((state/(key+'.json')).read_text(encoding='utf-8'))['nativeId'],'b-thread')
 def test_guarded_destroy_refuses_native_residue_without_state_but_archive_still_clears(self):
  with tempfile.TemporaryDirectory(prefix='luma-destroy-residue-') as tmp:
   state=pathlib.Path(tmp)/'state'
   m=Manager(state)
   native=state/'s-res.native';native.mkdir(parents=True);(native/'receipts.json').write_text('{}',encoding='utf-8')
   with self.assertRaises(Conflict):
    m.destroy('s-res',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})
   self.assertTrue((native/'receipts.json').is_file())
   self.assertTrue(m.destroy('s-res',{'deleteState':True})['destroyed'])
   self.assertFalse(native.exists())
   self.assertTrue(m.destroy('s-none',{'deleteState':True,'expectedNativeId':'n1','expectedCwd':'/workspace/a','rejectCreationUnknown':True})['destroyed'])
if __name__=='__main__':unittest.main(verbosity=2)
