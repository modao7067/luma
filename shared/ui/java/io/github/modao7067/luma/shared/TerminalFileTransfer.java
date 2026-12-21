package io.github.modao7067.luma.shared;

import java.io.*;
import java.util.concurrent.*;

final class TerminalFileTransfer {
    static final String SCRIPT="import os,stat,sys,subprocess,shutil,tempfile,resource,re,json\n"
        +"_zh=os.environ.get('LUMA_LANG','zh').lower().startswith('zh')\n"
        +"def _tr(z,e):return z if _zh else e\n"
        +"\n"
        +"def basic_markdown(raw):\n"
        +" def inline(text):\n"
        +"  text=re.sub(r'!?\\[([^\\]\\n]+)\\]\\(([^)\\n]+)\\)',lambda m:m[1]+' \\x1b[34;4m'+m[2]+'\\x1b[0m',text)\n"
        +"  for pattern,style in [(r'\\*\\*([^*\\n]+)\\*\\*','1'),(r'__([^_\\n]+)__','1'),(r'`([^`\\n]+)`','36'),(r'\\*([^*\\n]+)\\*','3')]:\n"
        +"   text=re.sub(pattern,lambda m:'\\x1b['+style+'m'+m[1]+'\\x1b[0m',text)\n"
        +"  return text\n"
        +" lines=raw.decode('utf-8','replace').splitlines();out=[];fence=None\n"
        +" for index,line in enumerate(lines):\n"
        +"  mark=re.match(r'^\\s{0,3}(`{3,}|~{3,})',line)\n"
        +"  if mark:\n"
        +"   if fence is None:fence=(mark[1][0],len(mark[1]));out.append('')\n"
        +"   elif mark[1][0]==fence[0] and len(mark[1])>=fence[1]:fence=None;out.append('')\n"
        +"   else:out.append('  '+line)\n"
        +"   continue\n"
        +"  if fence is not None:out.append('  \\x1b[36m'+line+'\\x1b[0m');continue\n"
        +"  if re.match(r'^\\s{0,3}(=+|-+)\\s*$',line) and index>0 and lines[index-1].strip():\n"
        +"   out[-1]='\\x1b[1;34m'+lines[index-1]+'\\x1b[0m';continue\n"
        +"  heading=re.match(r'^\\s{0,3}#{1,6}\\s+(.+?)\\s*#*$',line)\n"
        +"  if heading:out.extend(['','\\x1b[1;34m'+inline(heading[1])+'\\x1b[0m']);continue\n"
        +"  quote=re.match(r'^\\s{0,3}>\\s?(.*)',line)\n"
        +"  if quote:out.append('│ '+inline(quote[1]));continue\n"
        +"  bullet=re.match(r'^(\\s*)[-+*]\\s+(.*)',line)\n"
        +"  if bullet:out.append(bullet[1]+'• '+inline(bullet[2]));continue\n"
        +"  if re.match(r'^\\s{0,3}([-*_])(?:\\s*\\1){2,}\\s*$',line):out.append('────────');continue\n"
        +"  out.append(inline(line))\n"
        +" return ('\\n'.join(out)+'\\x1b[0m\\n').encode()\n"
        +"\n"
        +"def safe_guest_path(raw):\n"
        +" cur='/'\n"
        +" stack=[s for s in os.path.normpath(raw).split('/') if s and s!='.']\n"
        +" hops=0\n"
        +" while stack:\n"
        +"  seg=stack.pop(0)\n"
        +"  if seg=='..':cur=os.path.dirname(cur.rstrip('/')) or '/';continue\n"
        +"  nxt=os.path.join(cur,seg)\n"
        +"  if nxt in ('/proc','/sys','/dev') or nxt.startswith(('/proc/','/sys/','/dev/')):raise ValueError(_tr('不允许预览系统伪文件系统路径','Previewing system pseudo-filesystem paths is not allowed'))\n"
        +"  if os.path.islink(nxt):\n"
        +"   hops+=1\n"
        +"   if hops>40:raise ValueError(_tr('符号链接层级过深','Too many symbolic link levels'))\n"
        +"   target=os.readlink(nxt)\n"
        +"   joined=target if os.path.isabs(target) else os.path.join(cur,target)\n"
        +"   norm_t=os.path.normpath(joined)\n"
        +"   if norm_t in ('/proc','/sys','/dev') or norm_t.startswith(('/proc/','/sys/','/dev/')):raise ValueError(_tr('不允许预览系统伪文件系统路径','Previewing system pseudo-filesystem paths is not allowed'))\n"
        +"   cur='/';stack=[s for s in norm_t.split('/') if s and s!='.']+stack\n"
        +"  else:cur=nxt\n"
        +" real=os.path.realpath(cur)\n"
        +" if real in ('/proc','/sys','/dev') or real.startswith(('/proc/','/sys/','/dev/')):raise ValueError(_tr('不允许预览系统伪文件系统路径','Previewing system pseudo-filesystem paths is not allowed'))\n"
        +" return real\n"
        +"\n"
        +"def strip_non_sgr(data):\n"
        +" s=data.decode('utf-8','replace');n=len(s);i=0;out=[]\n"
        +" while i<n:\n"
        +"  ch=s[i];o=ord(ch)\n"
        +"  if o==0x1b:\n"
        +"   if i+1>=n:i+=1;continue\n"
        +"   nxt=s[i+1];no=ord(nxt)\n"
        +"   if nxt=='[':\n"
        +"    j=i+2\n"
        +"    while j<n and 0x30<=ord(s[j])<=0x3f:j+=1\n"
        +"    k=j\n"
        +"    while k<n and 0x20<=ord(s[k])<=0x2f:k+=1\n"
        +"    if k<n and 0x40<=ord(s[k])<=0x7e:\n"
        +"     if s[k]=='m' and k==j and j-(i+2)<=128 and all(c in '0123456789;:' for c in s[i+2:j]):out.append(s[i:k+1])\n"
        +"     i=k+1\n"
        +"    else:i=k\n"
        +"   elif nxt in (']','P','_','^','X'):\n"
        +"    j=i+2;is_osc=(nxt==']')\n"
        +"    while j<n:\n"
        +"     co=ord(s[j])\n"
        +"     if is_osc and co==7:j+=1;break\n"
        +"     if co==0x9c:j+=1;break\n"
        +"     if co==0x1b and j+1<n and ord(s[j+1])==0x5c:j+=2;break\n"
        +"     j+=1\n"
        +"    i=j\n"
        +"   elif 0x20<=no<=0x2f:\n"
        +"    j=i+2\n"
        +"    while j<n and 0x20<=ord(s[j])<=0x2f:j+=1\n"
        +"    i=j+1 if (j<n and 0x30<=ord(s[j])<=0x7e) else j\n"
        +"   elif 0x30<=no<=0x7e:i+=2\n"
        +"   else:i+=1\n"
        +"  elif o==0x9b:\n"
        +"   j=i+1\n"
        +"   while j<n and 0x30<=ord(s[j])<=0x3f:j+=1\n"
        +"   while j<n and 0x20<=ord(s[j])<=0x2f:j+=1\n"
        +"   i=j+1 if (j<n and 0x40<=ord(s[j])<=0x7e) else j\n"
        +"  elif o in (0x9d,0x90,0x9f,0x9e,0x98):\n"
        +"   j=i+1;is_osc=(o==0x9d)\n"
        +"   while j<n:\n"
        +"    co=ord(s[j])\n"
        +"    if is_osc and co==7:j+=1;break\n"
        +"    if co==0x9c:j+=1;break\n"
        +"    if co==0x1b and j+1<n and ord(s[j+1])==0x5c:j+=2;break\n"
        +"    j+=1\n"
        +"   i=j\n"
        +"  elif (o<0x20 and o not in (9,10,13)) or o==0x7f or 0x80<=o<=0x9f:i+=1\n"
        +"  else:out.append(ch);i+=1\n"
        +" return ''.join(out).encode('utf-8')\n"
        +"\n"
        +"def looks_binary(data):\n"
        +" head=data[:8192]\n"
        +" if b'\\x00' in head:return True\n"
        +" for sig in (b'\\x7fELF',b'\\x89PNG\\r\\n\\x1a\\n',b'\\xff\\xd8\\xff',b'GIF87a',b'GIF89a',b'%PDF-',b'PK\\x03\\x04',b'PK\\x05\\x06',b'PK\\x07\\x08',b'\\x1f\\x8b',b'\\xfd7zXZ\\x00',b'\\x28\\xb5\\x2f\\xfd',b'OggS',b'fLaC',b'SQLite format 3\\x00',b'\\x00asm',b'dex\\n'):\n"
        +"  if head.startswith(sig):return True\n"
        +" if len(head)>=12 and ((head[:4]==b'RIFF' and head[8:12] in (b'WEBP',b'WAVE')) or head[4:8]==b'ftyp'):return True\n"
        +" return False\n"
        +"\n"
        +"try:\n"
        +" path=os.path.expanduser(sys.argv[1]);limit=int(sys.argv[2]);pid=int(sys.argv[3]) if len(sys.argv)>3 else 0;mode=sys.argv[4] if len(sys.argv)>4 else 'raw';columns=max(12,min(1000,int(sys.argv[5]))) if len(sys.argv)>5 else 80\n"
        +" if not os.path.isabs(path):\n"
        +"  base='/workspace'\n"
        +"  if pid>0:\n"
        +"   try:base=os.readlink('/proc/%d/cwd'%pid)\n"
        +"   except OSError:pass\n"
        +"  path=os.path.normpath(os.path.join(base,path))\n"
        +" safe_target=safe_guest_path(path)\n"
        +" fd=os.open(safe_target,os.O_RDONLY|os.O_NONBLOCK|os.O_NOFOLLOW)\n"
        +" try:\n"
        +"  info=os.fstat(fd)\n"
        +"  if not stat.S_ISREG(info.st_mode):raise ValueError(_tr('只能预览普通文件','Only regular files can be previewed'))\n"
        +"  if mode=='ansi':\n"
        +"   with os.fdopen(fd,'rb') as f:fd=-1;raw=f.read(1024*1024)\n"
        +"   if looks_binary(raw):raise ValueError(_tr('该文件不是可预览的文本','File is not previewable text'))\n"
        +"   markdown=os.path.splitext(path)[1].lower() in ('.md','.markdown','.mdx')\n"
        +"   tool=shutil.which('glow') if markdown else (shutil.which('bat') or shutil.which('batcat'))\n"
        +"   rendered=False\n"
        +"   if tool:\n"
        +"    try:\n"
        +"     with tempfile.TemporaryDirectory(prefix='luma-preview-') as temporary, tempfile.TemporaryFile() as output:\n"
        +"      def bounded():resource.setrlimit(resource.RLIMIT_FSIZE,(8*1024*1024,8*1024*1024))\n"
        +"      env=dict(os.environ,TERM='xterm-256color',COLORTERM='truecolor',CLICOLOR_FORCE='1');env.pop('NO_COLOR',None)\n"
        +"      base_cmd=None\n"
        +"      if markdown:\n"
        +"       style={'document':{'margin':0},'heading':{'bold':True,'color':'#7db2e8','block_suffix':'\\n'},'block_quote':{'indent':1,'indent_token':'│ '},'list':{'level_indent':2},'item':{'block_prefix':'• '},'emph':{'italic':True},'strong':{'bold':True},'strikethrough':{'crossed_out':True},'code':{'color':'#e8a874'},'code_block':{'margin':1,'chroma':{'text':{'color':'#f0efec'},'comment':{'color':'#97958d'},'keyword':{'color':'#d496dc'},'keyword_reserved':{'color':'#d496dc'},'keyword_type':{'color':'#76c7d0'},'operator':{'color':'#b4b3a8'},'punctuation':{'color':'#b4b3a8'},'name':{'color':'#f0efec'},'name_builtin':{'color':'#7db2e8'},'name_function':{'color':'#7db2e8'},'name_class':{'color':'#76c7d0'},'literal_string':{'color':'#8ed198'},'literal_number':{'color':'#e6a575'},'error':{'color':'#e88e88'}}},'link':{'color':'#7db2e8','underline':True},'link_text':{'bold':True},'hr':{'format':'\\n────────\\n'},'task':{'ticked':'[✓] ','unticked':'[ ] '}}\n"
        +"       style_path=os.path.join(temporary,'style.json')\n"
        +"       with open(style_path,'w') as f:json.dump(style,f)\n"
        +"       command=[tool,'--style',style_path,'--width',str(max(8,columns-4)),'-']\n"
        +"      else:\n"
        +"       theme='Nord'\n"
        +"       try:\n"
        +"        themes=subprocess.run([tool,'--no-config','--list-themes'],stdout=subprocess.PIPE,stderr=subprocess.DEVNULL,timeout=2,env=env).stdout\n"
        +"        if b'Luma-Morandi' in themes:theme='Luma-Morandi'\n"
        +"       except (OSError,subprocess.TimeoutExpired):pass\n"
        +"       base_cmd=[tool,'--no-config','--theme='+theme,'--color=always','--paging=never','--style=plain','--wrap=never']\n"
        +"       maps=['*.ndjson:JSON','*.json5:JSON','*.avsc:JSON','Android.bp:JSON','.env:Bourne Again Shell (bash)','.env.*:Bourne Again Shell (bash)','Dockerfile.*:Dockerfile','dockerfile.*:Dockerfile','Containerfile.*:Dockerfile','containerfile.*:Dockerfile','Makefile.*:Makefile','makefile.*:Makefile','*.mdx:Markdown','*.rmd:Markdown','*.qmd:Markdown']\n"
        +"       command=base_cmd+[x for m in maps for x in ('-m',m)]+['--file-name',path,'-']\n"
        +"      result=subprocess.run(command,input=raw,stdout=output,stderr=subprocess.DEVNULL,timeout=10,preexec_fn=bounded,env=env)\n"
        +"      if result.returncode!=0 and base_cmd:\n"
        +"       output.seek(0);output.truncate(0)\n"
        +"       result=subprocess.run(base_cmd+['--file-name',path,'-'],input=raw,stdout=output,stderr=subprocess.DEVNULL,timeout=10,preexec_fn=bounded,env=env)\n"
        +"      if result.returncode==0:output.seek(0);raw=output.read(8*1024*1024);rendered=True\n"
        +"    except (OSError,subprocess.TimeoutExpired):pass\n"
        +"   if markdown and not rendered:raw=basic_markdown(raw)\n"
        +"   raw=strip_non_sgr(raw)\n"
        +"   soft=[(151,149,141),(232,142,136),(142,209,152),(230,165,117),(125,178,232),(212,150,220),(118,199,208),(240,239,236)]\n"
        +"   def soften(match):\n"
        +"    values=match[1].split(b';');out=[];i=0\n"
        +"    while i<len(values):\n"
        +"     part=values[i];value=int(part) if part else 0\n"
        +"     if value in (38,48):\n"
        +"      count=5 if i+1<len(values) and values[i+1]==b'2' else 3\n"
        +"      out.extend(values[i:i+count]);i+=count;continue\n"
        +"     if 30<=value<=37 or 90<=value<=97:\n"
        +"      rgb=soft[value-30 if value<38 else value-90];out.extend(str(x).encode() for x in (38,2,*rgb))\n"
        +"     else:out.append(part)\n"
        +"     i+=1\n"
        +"    return b'\\x1b['+b';'.join(out)+b'm'\n"
        +"   raw=re.sub(rb'\\x1b\\[([0-9;]*)m',soften,raw)\n"
        +"   raw=raw.replace(b'\\r\\n',b'\\n').replace(b'\\n',b'\\r\\n')\n"
        +"   sys.stdout.buffer.write(raw)\n"
        +"   if info.st_size>1024*1024:sys.stdout.buffer.write(('\\r\\n\\x1b[0;90m'+_tr('（仅预览前 1 MiB）','(Showing first 1 MiB)')+'\\x1b[0m\\r\\n').encode())\n"
        +"  else:\n"
        +"   if info.st_size>limit:raise ValueError(_tr('文件超过预览大小限制','File exceeds preview size limit'))\n"
        +"   with os.fdopen(fd,'rb') as f:\n"
        +"    fd=-1\n"
        +"    while True:\n"
        +"     chunk=f.read(65536)\n"
        +"     if not chunk:break\n"
        +"     sys.stdout.buffer.write(chunk)\n"
        +" finally:\n"
        +"  if fd>=0:os.close(fd)\n"
        +"except FileNotFoundError:sys.stderr.write(_tr('找不到文件：','File not found: ')+path);sys.exit(2)\n"
        +"except PermissionError:sys.stderr.write(_tr('没有文件读取权限：','Permission denied reading file: ')+path);sys.exit(3)\n"
        +"except (OSError,ValueError) as error:sys.stderr.write(str(error));sys.exit(4)\n";
    static final class Cancellation {
        private boolean cancelled;
        private Process process;
        synchronized boolean isCancelled(){return cancelled;}
        synchronized boolean attach(Process target){
            if(cancelled)return false;
            process=target;
            return true;
        }
        synchronized void detach(Process target){if(process==target)process=null;}
        void cancel(){
            Process active;
            synchronized(this){
                if(cancelled)return;
                cancelled=true;
                active=process;
                process=null;
            }
            if(active!=null)active.destroyForcibly();
        }
    }
    private static final ThreadLocal<Cancellation> ACTIVE_CANCELLATION=new ThreadLocal<>();
    static Cancellation bindCancellation(Cancellation next){
        Cancellation previous=ACTIVE_CANCELLATION.get();
        if(next==null)ACTIVE_CANCELLATION.remove();else ACTIVE_CANCELLATION.set(next);
        return previous;
    }
    static String quote(String value){return "'"+value.replace("'","'\"'\"'")+"'";}
    static void copy(ProcessBuilder builder,File destination,long limit)throws IOException {
        copy(builder,destination,limit,ACTIVE_CANCELLATION.get());
    }
    static void copy(ProcessBuilder builder,File destination,long limit,Cancellation cancellation)throws IOException {
        if(Thread.currentThread().isInterrupted()||(cancellation!=null&&cancellation.isCancelled()))
            throw new IOException(com.termux.terminal.LumaLang.tr("已取消","Cancelled"));
        builder.environment().putIfAbsent("LUMA_LANG",com.termux.terminal.LumaLang.code());
        Process process=builder.start();
        if(cancellation!=null&&!cancellation.attach(process)){
            process.destroyForcibly();
            throw new IOException(com.termux.terminal.LumaLang.tr("已取消","Cancelled"));
        }
        ScheduledExecutorService timer=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"LumaFileTimeout");t.setDaemon(true);return t;});
        ScheduledFuture<?> timeout=timer.schedule(process::destroyForcibly,30,TimeUnit.SECONDS);
        ByteArrayOutputStream detail=new ByteArrayOutputStream();
        Thread errors=new Thread(()->{try(InputStream in=process.getErrorStream()){byte[]b=new byte[1024];int n;while((n=in.read(b))!=-1){synchronized(detail){if(detail.size()<8192)detail.write(b,0,Math.min(n,8192-detail.size()));}}}catch(IOException ignored){}},"LumaFileErrors");errors.setDaemon(true);errors.start();
        try(InputStream in=process.getInputStream();OutputStream out=new FileOutputStream(destination)){
            byte[]data=new byte[65536];long total=0;int n;
            while((n=in.read(data))!=-1){
                if(Thread.currentThread().isInterrupted()||(cancellation!=null&&cancellation.isCancelled()))throw new IOException(com.termux.terminal.LumaLang.tr("已取消","Cancelled"));
                total+=n;if(total>limit)throw new IOException(com.termux.terminal.LumaLang.tr("文件过大","File is too large"));out.write(data,0,n);
            }
            if(Thread.currentThread().isInterrupted()||(cancellation!=null&&cancellation.isCancelled()))throw new IOException(com.termux.terminal.LumaLang.tr("已取消","Cancelled"));
            boolean finished=process.waitFor(2,TimeUnit.SECONDS);
            if(!finished||process.exitValue()!=0){
                errors.join(100);String message; synchronized(detail){message=detail.toString("UTF-8").trim();}
                if(finished&&process.exitValue()==2&&(message.startsWith("找不到文件：")||message.startsWith("File not found: "))){
                    throw new FileNotFoundException(message);
                }
                throw new IOException(message.isEmpty() ? com.termux.terminal.LumaLang.tr("文件读取失败或超时","File read failed or timed out") : message);
            }
        }catch(InterruptedException e){Thread.currentThread().interrupt();throw new IOException(com.termux.terminal.LumaLang.tr("已取消","Cancelled"),e);}
        finally{
            if(cancellation!=null)cancellation.detach(process);
            timeout.cancel(false);timer.shutdownNow();
            if(cancellation!=null&&cancellation.isCancelled())process.destroyForcibly();else process.destroy();
        }
    }
}
