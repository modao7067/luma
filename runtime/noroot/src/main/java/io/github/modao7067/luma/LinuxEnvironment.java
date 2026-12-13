package io.github.modao7067.luma;

import android.content.Context;
import android.os.Environment;
import com.termux.terminal.TerminalSession;
import com.termux.terminal.TerminalSessionClient;
import com.termux.terminal.TerminalEmulatorFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Arrays;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.TimeUnit;

final class LinuxEnvironment {
    private static volatile boolean syscallAcceleration;
    private static boolean accelerationChecked;
    static synchronized void detectAcceleration(Context c)throws InterruptedException {
        if(accelerationChecked)return;
        Process probe=null;
        boolean supported=false;
        try {
            String script="new(require('node:worker_threads').Worker)(`require('node:worker_threads').parentPort.postMessage(1)`,{eval:true}).on('message',()=>{require('node:child_process').execFileSync('/bin/true');process.stdout.write('LUMA_SECCOMP_OK')})";
            ProcessBuilder builder=new ProcessBuilder(command(c,Arrays.asList("/usr/local/bin/node","-e",script),"/workspace"));
            builder.environment().clear();
            for(String pair:environment(c,true)){int at=pair.indexOf('=');builder.environment().put(pair.substring(0,at),pair.substring(at+1));}
            builder.redirectErrorStream(true);
            probe=builder.start();probe.getOutputStream().close();
            if(probe.waitFor(2,TimeUnit.SECONDS)&&probe.exitValue()==0){
                byte[] buffer=new byte[4096];int n=probe.getInputStream().read(buffer);
                supported=n>0&&new String(buffer,0,n,StandardCharsets.UTF_8).contains("LUMA_SECCOMP_OK");
            }
        }catch(IOException|RuntimeException e){
            android.util.Log.i("Luma","PRoot acceleration probe unavailable; using compatibility mode");
        }finally{
            if(probe!=null){
                if(probe.isAlive())probe.destroyForcibly();
                try{probe.getInputStream().close();}catch(IOException ignored){}
            }
        }
        syscallAcceleration=supported;accelerationChecked=true;
        android.util.Log.i("Luma","PRoot syscall acceleration: "+(supported?"enabled":"compatibility"));
    }
    static File root(Context c){return new File(c.getFilesDir(),"linux/debian");}
    static File workspace(Context c){return new File(c.getFilesDir(),"workspace");}
    static boolean ready(Context c){return new File(root(c),".luma-ready").isFile();}
    static boolean storageGranted(){return Environment.isExternalStorageManager();}
    static File sharedStorage(){return Environment.getExternalStorageDirectory();}
    static boolean storageAvailable(){return storageGranted() && sharedStorage().isDirectory() && sharedStorage().canRead();}
    private static final SecureRandom RANDOM=new SecureRandom();
    static File nativeBridgeTokenFile(Context c){return new File(new File(c.getFilesDir(),"runtime"),"native-bridge.token");}
    private static String generateToken(){
        byte[] bytes=new byte[32];
        RANDOM.nextBytes(bytes);
        StringBuilder out=new StringBuilder(64);
        for(byte b:bytes)out.append(String.format(Locale.ROOT,"%02x",b&255));
        return out.toString();
    }
    private static boolean isValidToken(String token){
        if(token==null||token.length()!=64)return false;
        for(int i=0;i<64;i++){
            char ch=token.charAt(i);
            if(!((ch>='0'&&ch<='9')||(ch>='a'&&ch<='f')))return false;
        }
        return true;
    }
    private static void writePrivateFile(File target,String content)throws IOException {
        File parent=target.getParentFile();
        if(parent!=null && !parent.isDirectory() && !parent.mkdirs())throw new IOException(com.termux.terminal.LumaLang.tr("无法创建目录","Failed to create directory"));
        File temp=File.createTempFile("luma-",".tmp",parent);
        try{
            try{android.system.Os.chmod(temp.getAbsolutePath(),0600);}catch(Exception ignored){}
            try(FileOutputStream out=new FileOutputStream(temp)){out.write(content.getBytes(StandardCharsets.UTF_8));out.getFD().sync();}
            if(Files.isSymbolicLink(target.toPath()))Files.deleteIfExists(target.toPath());
            if(!temp.renameTo(target)){
                Files.deleteIfExists(target.toPath());
                if(!temp.renameTo(target))throw new IOException(com.termux.terminal.LumaLang.tr("无法更新运行文件：","Failed to update runtime file: ")+target);
            }
            try{android.system.Os.chmod(target.getAbsolutePath(),0600);}catch(Exception ignored){}
        }finally{temp.delete();}
    }
    static synchronized String nativeBridgeToken(Context c){
        File file=nativeBridgeTokenFile(c);
        try{
            if(file.isFile()&&!Files.isSymbolicLink(file.toPath())){
                String existing=new String(Files.readAllBytes(file.toPath()),StandardCharsets.UTF_8).trim();
                if(isValidToken(existing)){
                    try{android.system.Os.chmod(file.getAbsolutePath(),0600);}catch(Exception ignored){}
                    return existing;
                }
            }
        }catch(IOException ignored){}
        String token=generateToken();
        try{writePrivateFile(file,token+"\n");}
        catch(IOException e){throw new IllegalStateException(e);}
        return token;
    }
    static synchronized String rotateNativeBridgeToken(Context c)throws IOException {
        String token=generateToken();
        writePrivateFile(nativeBridgeTokenFile(c),token+"\n");
        writeSocketNameFile(c,socketName(c,token));
        return token;
    }
    static String socketName(Context c,String token){return "luma.native."+c.getApplicationInfo().uid+"."+token.substring(0,12);}
    static String socketName(Context c){return socketName(c,nativeBridgeToken(c));}
    static synchronized void writeSocketNameFile(Context c)throws IOException {writeSocketNameFile(c,socketName(c));}
    private static void writeSocketNameFile(Context c,String name)throws IOException {writePrivateFile(new File(new File(c.getFilesDir(),"runtime"),"socket-name"),name+"\n");}
    private static final java.util.Set<String> CHINA_MAINLAND_TIMEZONES=Collections.unmodifiableSet(new java.util.HashSet<>(Arrays.asList(
        "Asia/Shanghai","Asia/Urumqi","Asia/Chongqing","Asia/Chungking","Asia/Harbin","Asia/Kashgar","PRC")));
    static String timezoneId(){
        TimeZone tz=TimeZone.getDefault();
        String id=tz==null?"":tz.getID();
        if(id==null||id.isEmpty()||id.startsWith("/")||id.contains("..")||id.startsWith("GMT"))return "";
        return id;
    }
    static boolean isChinaMainlandTimezone(String tz){
        return tz!=null && CHINA_MAINLAND_TIMEZONES.contains(tz.trim());
    }
    static boolean isChinaMainlandTimezone(){
        return isChinaMainlandTimezone(timezoneId());
    }
    static Map<String,String> chinaMirrorEnvironment(){
        Map<String,String> mirrors=new LinkedHashMap<>();
        mirrors.put("GOPROXY","https://goproxy.cn,direct");
        mirrors.put("RUSTUP_DIST_SERVER","https://rsproxy.cn");
        mirrors.put("RUSTUP_UPDATE_ROOT","https://rsproxy.cn/rustup");
        mirrors.put("COREPACK_NPM_REGISTRY","https://registry.npmmirror.com");
        mirrors.put("YARN_REGISTRY","https://registry.npmmirror.com");
        mirrors.put("YARN_NPM_REGISTRY_SERVER","https://registry.npmmirror.com");
        mirrors.put("NVM_NODEJS_ORG_MIRROR","https://npmmirror.com/mirrors/node");
        mirrors.put("FNM_NODE_DIST_MIRROR","https://npmmirror.com/mirrors/node");
        mirrors.put("NODE_MIRROR","https://npmmirror.com/mirrors/node/");
        return mirrors;
    }
    static TerminalSession session(Context c,TerminalSessionClient client){
        return session(c,client,TerminalEmulatorFactory.nativeFactory());
    }
    static TerminalSession session(Context c,TerminalSessionClient client,TerminalEmulatorFactory factory){
        String[] args=command(c,Arrays.asList("/bin/bash","--login"),"/workspace");
        return new TerminalSession(args[0],c.getFilesDir().getAbsolutePath(),args,environment(c),10000,client,
            pid -> { if(pid>0)android.system.Os.kill(pid,android.system.OsConstants.SIGQUIT); },factory);
    }
    static String[] command(Context c,List<String> guestCommand,String cwd){
        return command(c,guestCommand,cwd,Collections.emptyMap());
    }
    static String[] command(Context c,List<String> guestCommand,String cwd,Map<String,String> extraEnv){
        File temp=new File(c.getCacheDir(),"proot");
        if(!temp.isDirectory() && !temp.mkdirs())throw new IllegalStateException(com.termux.terminal.LumaLang.tr("无法创建临时目录","Failed to create temporary directory"));
        String nativeDir=c.getApplicationInfo().nativeLibraryDir;
        updateDns(c);
        String proot=new File(nativeDir,"libproot_exec.so").getAbsolutePath();
        ArrayList<String> args=new ArrayList<>();
        Collections.addAll(args,proot,"--root-id","--link2symlink","--kill-on-exit","--sysvipc",
            "-r",root(c).getAbsolutePath(),"-w",cwd);
        for(String path:new String[]{"/dev","/proc","/sys"}){
            if(new File(path).isDirectory())Collections.addAll(args,"-b",path);
        }
        Collections.addAll(args,"-b",workspace(c).getAbsolutePath()+":/workspace","-b",temp.getAbsolutePath()+":/dev/shm");
        File runtime=new File(c.getFilesDir(),"runtime");
        if(runtime.isDirectory())Collections.addAll(args,"-b",runtime.getAbsolutePath()+":/opt/luma");
        if(storageAvailable()){
            Collections.addAll(args,"-b",sharedStorage().getAbsolutePath()+":/sdcard");
            Collections.addAll(args,"-b",sharedStorage().getAbsolutePath()+":/storage/emulated/0");
        }
        Map<String,String> guestEnv=new LinkedHashMap<>();
        guestEnv.put("HOME","/root");
        guestEnv.put("USER","root");
        guestEnv.put("LOGNAME","root");
        guestEnv.put("SHELL","/bin/bash");
        guestEnv.put("TERM","xterm-256color");
        guestEnv.put("COLORTERM","truecolor");
        guestEnv.put("LANG","C.UTF-8");
        guestEnv.put("LC_ALL","C.UTF-8");
        guestEnv.put("LUMA_LANG",com.termux.terminal.LumaLang.code());
        guestEnv.put("TMPDIR","/tmp");
        guestEnv.put("PNPM_HOME","/root/.local/share/pnpm");
        String tz=timezoneId();
        if(!tz.isEmpty() && new File(root(c),"usr/share/zoneinfo/"+tz).isFile())guestEnv.put("TZ",tz);
        if(isChinaMainlandTimezone(tz))guestEnv.putAll(chinaMirrorEnvironment());
        guestEnv.put("SSL_CERT_FILE","/etc/ssl/certs/ca-certificates.crt");
        guestEnv.put("NO_PROXY","127.0.0.1,localhost,::1");
        guestEnv.put("no_proxy","127.0.0.1,localhost,::1");
        guestEnv.put("PATH","/opt/luma/bin:/root/.local/share/pnpm/bin:/root/.local/bin:/root/.kimi-code/bin:/root/.opencode/bin:/root/.grok/bin:/root/.qoder/bin:/root/.codebuddy/bin:/root/.cargo/bin:/root/.bun/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin");
        guestEnv.put("LUMA_ENV","debian-proot");
        guestEnv.put("LUMA_WORKSPACE","/workspace");
        guestEnv.put("LUMA_NATIVE_SOCKET",socketName(c));
        if(extraEnv!=null)for(Map.Entry<String,String> entry:extraEnv.entrySet()){
            if(entry.getKey()!=null && entry.getValue()!=null)guestEnv.put(entry.getKey(),entry.getValue());
        }
        Collections.addAll(args,"/usr/bin/env","-i");
        for(Map.Entry<String,String> entry:guestEnv.entrySet())args.add(entry.getKey()+"="+entry.getValue());
        args.addAll(guestCommand);
        return args.toArray(new String[0]);
    }
    static String[] environment(Context c){return environment(c,syscallAcceleration);}
    private static String[] environment(Context c,boolean accelerated){
        File temp=new File(c.getCacheDir(),"proot");temp.mkdirs();
        String nativeDir=c.getApplicationInfo().nativeLibraryDir;
        ArrayList<String> env=new ArrayList<>(Arrays.asList("PATH=/system/bin","HOME="+c.getFilesDir(),"TMPDIR="+temp,
            "PROOT_TMP_DIR="+temp,"PROOT_LOADER="+nativeDir+"/libproot_loader.so"));
        if(!accelerated)env.add("PROOT_NO_SECCOMP=1");
        return env.toArray(new String[0]);
    }
    static void updateDns(Context c){
        File resolv=new File(root(c),"etc/resolv.conf");
        if(!resolv.getParentFile().isDirectory())return;
        List<String> servers=dnsServers(c);
        if(servers.isEmpty()){
            if(resolv.isFile() && resolv.length()>0)return;
            servers=Arrays.asList("223.5.5.5","1.1.1.1");
        }
        StringBuilder text=new StringBuilder("# Generated by Luma from the active Android network\n");
        for(String address:servers)text.append("nameserver ").append(address).append('\n');
        text.append("options timeout:2 attempts:2\n");
        try(FileOutputStream out=new FileOutputStream(resolv)){out.write(text.toString().getBytes(StandardCharsets.UTF_8));}
        catch(IOException e){android.util.Log.w("Luma","Unable to update guest DNS",e);}
    }
    static List<String> dnsServers(Context c){
        ArrayList<String> list=new ArrayList<>();
        ConnectivityManager manager=c.getSystemService(ConnectivityManager.class);
        if(manager==null)return list;
        Network active=manager.getActiveNetwork();if(active==null)return list;
        LinkProperties properties=manager.getLinkProperties(active);
        if(properties==null)return list;
        for(InetAddress address:properties.getDnsServers())list.add(address.getHostAddress());
        return list;
    }
    static List<String> lanIpv4Addresses(Context c){
        ArrayList<String> primary=new ArrayList<>(),fallback=new ArrayList<>();
        ConnectivityManager manager=c.getSystemService(ConnectivityManager.class);
        if(manager==null)return primary;
        for(Network net:manager.getAllNetworks()){
            LinkProperties lp=manager.getLinkProperties(net);
            if(lp==null)continue;
            String iface=lp.getInterfaceName()==null?"":lp.getInterfaceName().toLowerCase();
            boolean vpnOrCell=iface.startsWith("tun") || iface.startsWith("vgate") || iface.startsWith("ppp") || iface.startsWith("ccmni") || iface.startsWith("rmnet");
            for(LinkAddress la:lp.getLinkAddresses()){
                InetAddress addr=la.getAddress();
                if(!(addr instanceof Inet4Address) || addr.isLoopbackAddress() || addr.isLinkLocalAddress())continue;
                String ip=addr.getHostAddress();
                if(vpnOrCell){if(!fallback.contains(ip))fallback.add(ip);}
                else{if(!primary.contains(ip))primary.add(ip);}
            }
        }
        primary.addAll(fallback);
        return primary;
    }
}
