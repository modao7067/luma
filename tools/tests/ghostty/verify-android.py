#!/usr/bin/env python3
import sys as _sys, pathlib as _pl; _sys.path.insert(0, str(next(_p for _p in _pl.Path(__file__).resolve().parents if (_p/'toolenv.py').is_file()))); import toolenv
from pathlib import Path
import argparse,json,subprocess,time,zipfile,shutil
HERE=Path(__file__).resolve().parent;REPO=HERE.parents[2]
parser=argparse.ArgumentParser(description=__doc__)
parser.add_argument('--case',choices=['grid','core','view','host','modes','keyboard','store','input','images','rgbdots','browser','files','background','stream','security','preview','root','vtd','compression','report','paste','events','runtime','all'],nargs='+',default=['all'])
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
for path in (REPO/'shared/ui/java/io/github/modao7067/luma/shared/keys').glob('*.java'):
 (OUT/path.name).write_text(path.read_text().replace('io.github.modao7067.luma.shared','io.github.modao7067.luma.root'))
sources+=list(OUT.glob('*.java'))+[p for p in HERE.glob('*.java') if p.name not in ['NoRootEngineCheck.java','OffscreenBenchCheck.java']]+[REPO/'tools/tests/root-backend/AgentWindowProbe.java']
sources+=[REPO/'runtime/root/src/main/java/io/github/modao7067/luma/root'/(name+'.java') for name in ['ShellService','RootBackend','VtdBackend','RootEntry','RootShellIntegration','DirectPty','TerminalModeStore','ColdStartRepaint','AgentWindowRequest']]
lib=OUT/'libluma_vt_jni.so'
if args.native_lib:shutil.copy2(args.native_lib,lib)
else:
 with zipfile.ZipFile(APK) as z:lib.write_bytes(z.read('lib/arm64-v8a/libluma_vt_jni.so'))
def host(path):return toolenv.DEVICE_ROOT+'/'+str(Path(path).resolve().relative_to('/workspace'))
commands=[['javac','--release','17','-nowarn','-cp',':'.join(map(str,[android,annotation,r,viewR])),'-d',str(CLASSES),*map(str,sources)],['jar','cf',str(OUT/'check.jar'),'-C',str(CLASSES),'.'],[toolenv.D8,'--lib',android,'--min-api','31','--output',str(DEX),str(OUT/'check.jar'),str(r),str(viewR)]]
cases=['grid','core','view','host','modes','keyboard','store','input','images','rgbdots','browser','files','background','stream','security','preview','root','vtd','compression','report','paste','events','runtime'] if 'all' in args.case else args.case
def capture_rgbdots_ghostsnp_fixture(vtd_bin, fixture_dir):
 import base64,shlex,socket,struct,tempfile,uuid,zlib
 eight_dot=[0xff2211,0x22ee33,0x1155ff,0xffcc00,0xff33cc,0x00ddff,0xff7722,0xa040ff]
 want_2x4=bytes(b for c in eight_dot for b in ((c>>16)&255,(c>>8)&255,c&255))
 eight_sym=[0xff0000,0x22ee44,0x2288ff,0xffcc11,0xff2266,0x00ddee,0xcc44ff,0xff8822]
 want_1x2=bytes(b for i,c in enumerate(eight_sym) for b in (i,(c>>16)&255,(c>>8)&255,c&255))
 cols,rows=56,60
 dw,dh=cols*2,rows*4
 tall=bytearray(dw*dh*3)
 for dy in range(dh):
  cr=dy//4;rb=(cr*19+40)&255;gb=255-((cr*13)&255)
  for dx in range(dw):
   p=(dy*dw+dx)*3;dg=((dx+dy)%17)==0
   tall[p]=255 if dg else rb;tall[p+1]=240 if dg else gb;tall[p+2]=32 if dg else ((dx*7+cr*5+30)&255)
 want_tall=bytes(tall)
 (fixture_dir/'want-2x4.bin').write_bytes(want_2x4)
 (fixture_dir/'want-1x2.bin').write_bytes(want_1x2)
 (fixture_dir/'want-tall.bin').write_bytes(want_tall)
 def enc_action(action,iid,c,r,lay,raw,compressed=False,extra=''):
  out=[];payload=zlib.compress(raw,1) if compressed else raw
  for n,off in enumerate(range(0,len(payload),3072)):
   chunk=payload[off:off+3072];m=1 if off+3072<len(payload) else 0
   b64=base64.b64encode(chunk).decode('ascii')
   if n==0:out.append(f'\x1b_Lv=1,a={action},i={iid},c={c},r={r},l={lay},n=0,t={len(raw)},z={1 if compressed else 0}{extra},m={m};{b64}\x1b\\')
   else:out.append(f'\x1b_Lv=1,a={action},i={iid},n={n},m={m};{b64}\x1b\\')
  return ''.join(out)
 def enc_apc(iid,c,r,lay,raw):return enc_action('t',iid,c,r,lay,raw)
 def video_frame(i):return bytes(((i*23)&255,(i*47)&255,(i*71)&255))*8
 want_video=video_frame(10);want_video_next=video_frame(11)
 (fixture_dir/'want-video.bin').write_bytes(want_video)
 want_ink=bytes((i*37+90)%200+40 for i in range(16*24))
 (fixture_dir/'want-ink.bin').write_bytes(want_ink)
 ink_line='\x1b7\x1b[30G'+'\u28ff'*16+'\x1b[30G'+enc_action('p',1,16,1,'2x4',want_ink,True)+'\x1b8'
 (fixture_dir/'want-video-next.bin').write_bytes(want_video_next)
 video_stream=enc_action('t',9,1,1,'2x4',video_frame(0),True,',b=26,d=42,h=40,e=15')+''.join(enc_action('f',9,1,1,'2x4',video_frame(i),True) for i in range(1,11))
 evict=''.join('\x1b[1;70H'+enc_apc(i,1,1,'2x4',video_frame(2)) for i in [1,10,11,12,13,14,15,16,17])+'\x1b[24;1H'
 payload_path=fixture_dir/'stream.bin'
 payload_path.write_bytes((enc_apc(1,1,1,'2x4',want_2x4)+enc_apc(2,4,1,'1x2',want_1x2)+enc_apc(3,cols,rows,'2x4',want_tall)+evict+video_stream+'PROMPT_VTD_OK'+ink_line).encode())
 probe_ok=fixture_dir/'probe.ok'
 emitter=(
  "import os,select,sys,termios,time,tty\n"
  "fd=0;old=termios.tcgetattr(fd);tty.setraw(fd)\n"
  "try:\n"
  " os.write(1,b'\\x1b_Lv=1,a=q\\x1b\\\\\\x1b[c')\n"
  " buf=bytearray();dl=time.monotonic()+1.0\n"
  " while time.monotonic()<dl:\n"
  "  r,_,_=select.select([fd],[],[],0.05)\n"
  "  if r:\n"
  "   buf.extend(os.read(fd,256))\n"
  "   if b'c' in buf and b'ok=1,l=2x4:1x2' in buf:break\n"
  "finally:termios.tcsetattr(fd,termios.TCSADRAIN,old)\n"
  "open(sys.argv[2],'wb').write(bytes(buf))\n"
  "data=open(sys.argv[1],'rb').read()\n"
  "os.write(1,data)\n"
  "time.sleep(5)\n"
 )
 token=(uuid.uuid4().hex+uuid.uuid4().hex)[:64]
 sock_name='luma.vtd.rgbdots.'+uuid.uuid4().hex[:12]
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
 def attach_snap(wid,gen):
  att=socket.socket(socket.AF_UNIX,socket.SOCK_STREAM);att.settimeout(5.0);att.connect('\0'+sock_name)
  try:
   att.sendall(pack(0x01,{'token':token,'proto':4,'abiId':abi,'role':'attach'}))
   assert rframe(att)[0]==0x02
   att.sendall(pack(0x04,{'id':wid,'attachGen':gen,'cols':80,'rows':24,'cw':8,'ch':15}))
   ft,_,pl=rframe(att)
   assert ft==0x05 and json.loads(pl.decode()).get('snapMode')=='ghostsnp'
   buf=bytearray()
   while True:
    ft,_,pl=rframe(att)
    if ft==0x06:buf.extend(pl)
    elif ft==0x07:return bytes(buf)
    else:raise AssertionError(f'unexpected {ft}')
  finally:
   att.close()
 with tempfile.TemporaryDirectory(prefix='luma-rgbvtd-') as td:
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
   cmd=shlex.join(['python3','-c',emitter,str(payload_path),str(probe_ok)])
   ctrl.sendall(pack(0x03,{'request':1,'id':wid,'name':'RGB','script':cmd,'size':[80,24,8,15]}))
   assert rframe(ctrl)[0]==0x0F
   deadline=time.monotonic()+4.0
   while time.monotonic()<deadline and not probe_ok.exists():time.sleep(0.05)
   assert probe_ok.exists(),'luma-vtd RGB emitter did not complete probe'
   probe_reply=probe_ok.read_bytes()
   assert b'\x1b_Lv=1,a=q,ok=1,l=2x4:1x2,f=1,z=1\x1b\\' in probe_reply,f'unexpected vtd probe reply: {probe_reply!r}'
   time.sleep(0.4)
   snap1=attach_snap(wid,1)
   time.sleep(0.1)
   snap2=attach_snap(wid,2)
   assert len(snap1)>0 and len(snap2)>0
   (fixture_dir/'rgbdots-snap1.ghostsnp').write_bytes(snap1)
   (fixture_dir/'rgbdots-snap2.ghostsnp').write_bytes(snap2)
   active=uuid.uuid4().hex
   state=fixture_dir/'resume-stream.bin'
   prefix=enc_apc(1,1,1,'2x4',video_frame(0))
   blocks=enc_action('t',2,16,10,'2x4',bytes([51])*3840,False,',C=1,d=42')
   cut=blocks.index('\x1b\\')+2
   controls=['m,e=1','s,c=120,p=1','s,d=1','a,o=open,i=1,r=48000,c=2,f=s16le,v=75','a,o=vol,i=1,v=35','a,o=data,i=1;AAAAAA==','a,o=pause,i=1','a,o=open,i=2,r=8000,c=1,f=s16le','a,o=close,i=2','v,d=10','o,m=toggle']
   state.write_bytes((prefix+''.join('\x1b_Lv=1,a='+item+'\x1b\\' for item in controls)+blocks[:cut]).encode())
   (fixture_dir/'resume-tail.bin').write_bytes(blocks[cut:].encode())
   cmd=shlex.join(['bash','-c','cat "$1"; read -r line','resume',str(state)])
   ctrl.sendall(pack(0x03,{'request':2,'id':active,'name':'Resume','script':cmd,'size':[80,24,8,15]}))
   assert rframe(ctrl)[0]==0x0F
   for gen in range(1,50):
    time.sleep(.03)
    snap=attach_snap(active,gen)
    if bytes([51])*3072 in snap:break
   assert bytes([51])*3072 in snap
   (fixture_dir/'resume.ghostsnp').write_bytes(snap)
   ctrl.close()
  finally:
   proc.terminate()
   try:proc.wait(timeout=3)
   except subprocess.TimeoutExpired:proc.kill();proc.wait(timeout=3)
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
 cls={'grid':'com.termux.view.GridCheck','security':'io.github.modao7067.luma.ghostty.NativeScrollClearCheck','preview':'com.termux.view.NativePreviewLifecycleCheck','core':'com.termux.terminal.SessionCoreCheck','view':'com.termux.view.ViewViewportCheck','images':'com.termux.view.NativeImageCheck','rgbdots':'com.termux.view.RgbDotsCheck','browser':'com.termux.view.NativeBrowserFrameCheck','files':'io.github.modao7067.luma.ghostty.NativeFrameFileCheck','background':'com.termux.view.NativeBackgroundCheck','stream':'com.termux.view.NativeStreamCheck','host':'com.termux.terminal.NativeHostCheck','modes':'com.termux.terminal.NativeModeCheck','keyboard':'com.termux.terminal.NativeKeyboardCheck','store':'io.github.modao7067.luma.root.NativeModeStoreCheck','input':'com.termux.view.NativeKeyInputCheck','root':'io.github.modao7067.luma.root.NativeRootServiceCheck','vtd':'io.github.modao7067.luma.root.NativeVtdReconnectCheck','compression':'io.github.modao7067.luma.ghostty.NativeCompressionCheck','report':'com.termux.terminal.NativeReportCheck','paste':'com.termux.terminal.NativePasteCheck','events':'com.termux.terminal.NativeEventQueueCheck','runtime':'io.github.modao7067.luma.root.RuntimeLifecycleCheck'}[case]
 params=[host(lib)]
 if case in ['grid','view','images','browser','files','background','stream','security','preview']:params+=[host(APK),host(OUT),host(APK)]
 if case=='rgbdots':
  fixture=OUT/'rgbdots-fixture';fixture.mkdir()
  vtd_bin=REPO/'runtime/root/src/main/jniLibs/arm64-v8a/libluma_vtd.so'
  capture_rgbdots_ghostsnp_fixture(vtd_bin,fixture)
  params+=[host(APK),host(OUT),host(APK),host(fixture)]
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
