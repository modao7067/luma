#!/usr/bin/env python3
import sys as _sys, pathlib as _pl; _sys.path.insert(0, str(next(_p for _p in _pl.Path(__file__).resolve().parents if (_p/'toolenv.py').is_file()))); import toolenv
from pathlib import Path
import argparse,json,subprocess,time,zipfile,shutil
HERE=Path(__file__).resolve().parent;REPO=HERE.parents[2]
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--case',choices=['core','view','host','modes','keyboard','store','input','images','browser','files','background','stream','security','preview','root','vtd','compression','report','paste','events','runtime','all'],nargs='+',default=['all'])
parser.add_argument('--oracle-dir',type=Path,help='Reuse unchanged frozen oracle inputs from a prior run of this candidate')
parser.add_argument('--apk',type=Path,default=REPO/'apps/gui/app/build/outputs/apk/release/gui-release.apk')
parser.add_argument('--native-lib',type=Path,help='Use an explicitly built candidate JNI library instead of the APK copy')
args=parser.parse_args();APK=args.apk.resolve();OUT=HERE/'build'/str(time.time_ns());OUT.mkdir(parents=True)
if 'all' in args.case or set(args.case)&{'view','background','root'}:
 if args.oracle_dir:
  for p in args.oracle_dir.iterdir():
   if p.name.startswith('oracle-') or p.name.startswith('legacy-'):shutil.copy2(p,OUT/p.name)
  (OUT/'oracle-source.txt').write_text(str(args.oracle_dir.resolve())+'\n')
 else:
  from reference_pixels import produce
  produce(REPO,APK,OUT)
CLASSES=OUT/'classes';DEX=OUT/'dex';CLASSES.mkdir();DEX.mkdir()
android=toolenv.ANDROID_JAR
annotation=REPO/'artifacts/maven/androidx/annotation/annotation-jvm/1.9.1/annotation-jvm-1.9.1.jar'
r=REPO/'runtime/root/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar'
viewR=REPO/'shared/terminal-view/build/intermediates/compile_r_class_jar/debug/generateDebugRFile/R.jar'
sources=[]
for name in ['shared/terminal-emulator/java','shared/terminal-view/java','shared/terminal-ghostty/java']:sources+=list((REPO/name).rglob('*.java'))
(OUT/'MainActivity.java').write_text('package io.github.modao7067.luma.root; public class MainActivity extends android.app.Activity {}')
for name in ['TerminalTheme','LogCallbacks','TerminalEngines', 'ManagedTerminalRequest','TerminalDocuments','TerminalFileTransfer','TerminalLinkOpener','TerminalSystemLinks','TerminalFileProvider','WallpaperImages','LumaUi','TerminalPaste']:(OUT/(name+'.java')).write_text((REPO/'shared/ui/java/io/github/modao7067/luma/shared'/(name+'.java')).read_text().replace('io.github.modao7067.luma.shared','io.github.modao7067.luma.root'))
sources+=list(OUT.glob('*.java'))+[p for p in HERE.glob('*.java') if p.name not in ['NoRootEngineCheck.java','OffscreenBenchCheck.java']]+[REPO/'tools/tests/root-backend/AgentWindowProbe.java']
sources+=[REPO/'runtime/root/src/main/java/io/github/modao7067/luma/root'/(name+'.java') for name in ['ShellService','RootBackend','VtdBackend','RootEntry','RootShellIntegration','DirectPty','TerminalModeStore','ColdStartRepaint','AgentWindowRequest']]
lib=OUT/'libluma_vt_jni.so'
if args.native_lib:shutil.copy2(args.native_lib,lib)
else:
 with zipfile.ZipFile(APK) as z:lib.write_bytes(z.read('lib/arm64-v8a/libluma_vt_jni.so'))
def host(path):return toolenv.DEVICE_ROOT+'/'+str(Path(path).resolve().relative_to('/workspace'))
commands=[['javac','--release','17','-nowarn','-cp',':'.join(map(str,[android,annotation,r,viewR])),'-d',str(CLASSES),*map(str,sources)],['jar','cf',str(OUT/'check.jar'),'-C',str(CLASSES),'.'],[toolenv.D8,'--lib',android,'--min-api','31','--output',str(DEX),str(OUT/'check.jar'),str(r),str(viewR)]]
cases=['core','view','host','modes','keyboard','store','input','images','browser','files','background','stream','security','preview','root','vtd','compression','report','paste','events','runtime'] if 'all' in args.case else args.case
def capture_ghostsnp_fixture(vtd_bin, out_path):
 import socket,struct,tempfile,uuid
 token=(uuid.uuid4().hex+uuid.uuid4().hex)[:64]
 sock_name='luma.vtd.snapfix.'+uuid.uuid4().hex[:12]
 abi=subprocess.check_output([str(vtd_bin),'--abi'],text=True).strip()
 def pack(ft,pl=b''):
  if isinstance(pl,dict):pl=json.dumps(pl,separators=(',',':')).encode()
  return struct.pack('<BBI',ft,0,len(pl))+pl
 def rexact(s,n):
  b=bytearray()
  while len(b)<n:
   c=s.recv(n-len(b))
   if not c:raise EOFError('eof')
   b.extend(c)
  return bytes(b)
 def rframe(s):
  ft,fl,ln=struct.unpack('<BBI',rexact(s,6))
  return ft,fl,(rexact(s,ln) if ln else b'')
 with tempfile.TemporaryDirectory(prefix='luma-snapfix-') as td:
  tf=Path(td)/'token';tf.write_text(token);tf.chmod(0o600)
  proc=subprocess.Popen([str(vtd_bin),'--socket',sock_name,'--uid',str(subprocess.os.getuid()),'--token-file',str(tf)],stdout=subprocess.PIPE,stderr=subprocess.PIPE)
  try:
   for _ in range(50):
    try:
     p=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM);p.settimeout(2.0);p.connect('\0'+sock_name);p.close();break
    except OSError:time.sleep(0.05)
   ctrl=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM);ctrl.settimeout(5.0);ctrl.connect('\0'+sock_name)
   ctrl.sendall(pack(0x01,{'token':token,'proto':4,'abiId':abi,'role':'control'}))
   assert rframe(ctrl)[0]==0x02
   wid=uuid.uuid4().hex
   ctrl.sendall(pack(0x03,{'request':1,'id':wid,'name':'S','script':'i=1; while [ "$i" -le 2500 ]; do printf "HIST_LINE_%04d_0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ\\n" "$i"; i=$((i+1)); done; printf "GHOSTSNP_MARKER_END\\n"; sleep 5','size':[80,24,12,24]}))
   assert rframe(ctrl)[0]==0x0F
   time.sleep(0.6)
   att=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM);att.settimeout(5.0);att.connect('\0'+sock_name)
   att.sendall(pack(0x01,{'token':token,'proto':4,'abiId':abi,'role':'attach'}))
   assert rframe(att)[0]==0x02
   att.sendall(pack(0x04,{'id':wid,'attachGen':1,'cols':80,'rows':24,'cw':12,'ch':24}))
   ft,_,pl=rframe(att)
   assert ft==0x05 and json.loads(pl.decode()).get('snapMode')=='ghostsnp'
   buf=bytearray()
   while True:
    ft,_,pl=rframe(att)
    if ft==0x06:buf.extend(pl)
    elif ft==0x07:break
    else:raise AssertionError(f'unexpected {ft}')
   out_path.write_bytes(bytes(buf))
   att.close();ctrl.close()
  finally:
   proc.terminate()
   try:proc.wait(timeout=3)
   except subprocess.TimeoutExpired:proc.kill();proc.wait(timeout=3)
for case in cases:
 cls={'security':'io.github.modao7067.luma.ghostty.NativeScrollClearCheck','preview':'com.termux.view.NativePreviewLifecycleCheck','core':'com.termux.terminal.SessionCoreCheck','view':'com.termux.view.ViewViewportCheck','images':'com.termux.view.NativeImageCheck','browser':'com.termux.view.NativeBrowserFrameCheck','files':'io.github.modao7067.luma.ghostty.NativeFrameFileCheck','background':'com.termux.view.NativeBackgroundCheck','stream':'com.termux.view.NativeStreamCheck','host':'com.termux.terminal.NativeHostCheck','modes':'com.termux.terminal.NativeModeCheck','keyboard':'com.termux.terminal.NativeKeyboardCheck','store':'io.github.modao7067.luma.root.NativeModeStoreCheck','input':'com.termux.view.NativeKeyInputCheck','root':'io.github.modao7067.luma.root.NativeRootServiceCheck','vtd':'io.github.modao7067.luma.root.NativeVtdReconnectCheck','compression':'io.github.modao7067.luma.ghostty.NativeCompressionCheck','report':'com.termux.terminal.NativeReportCheck','paste':'com.termux.terminal.NativePasteCheck','events':'com.termux.terminal.NativeEventQueueCheck','runtime':'io.github.modao7067.luma.root.RuntimeLifecycleCheck'}[case]
 params=[host(lib)]
 if case in ['view','images','browser','files','background','stream','security','preview']:params+=[host(APK),host(OUT),host(APK)]
 if case=='root':
  fixture=OUT/'root-fixture';fixture.mkdir();params+=[host(fixture),host(OUT)]
 if case=='vtd':
  fixture=OUT/'vtd-fixture';fixture.mkdir()
  vtd_bin=REPO/'runtime/root/src/main/jniLibs/arm64-v8a/libluma_vtd.so'
  if vtd_bin.is_file():capture_ghostsnp_fixture(vtd_bin,fixture/'sample.ghostsnp')
  params+=[host(fixture)]
 if case=='runtime':
  fixture=OUT/'runtime-fixture';fixture.mkdir();params+=[host(fixture)]
 if case=='store':
  fixture=OUT/'store-fixture';fixture.mkdir();params+=[host(fixture)]
 if case=='input':params+=[host(APK)]
 commands.append(['android-sh','sh',host(HERE/'run-android-luma-boot.sh'),host(DEX),cls,*params])
(OUT/'commands.json').write_text(json.dumps(commands,indent=2)+'\n')
for i,cmd in enumerate(commands):
 log=OUT/('step-'+str(i)+'.log')
 with log.open('w') as stream:r=subprocess.run(cmd,stdout=stream,stderr=subprocess.STDOUT,timeout=120)
 if r.returncode:
  print(log.read_text())
  if i>=3 and cases[i-3]=='view' and (OUT/'view-viewport-check.txt').exists():print((OUT/'view-viewport-check.txt').read_text())
  raise SystemExit(r.returncode)
 if i>=3:
  text=log.read_text()
  if cases[i-3]=='view':text=(OUT/'view-viewport-check.txt').read_text()
  print(text)
print('Evidence:',OUT)
