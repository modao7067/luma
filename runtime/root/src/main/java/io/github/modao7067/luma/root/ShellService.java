package io.github.modao7067.luma.root;

import android.app.*;
import android.content.*;
import android.os.*;
import com.termux.terminal.*;
import io.github.modao7067.luma.diag.DiagConfig;
import io.github.modao7067.luma.diag.DiagFields;
import io.github.modao7067.luma.diag.DiagSanitizer;
import io.github.modao7067.luma.diag.LumaDiagCore;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ShellService extends Service {
    public TerminalSession session;
    private final ArrayList<TerminalSession> sessions=new ArrayList<>();
    private int nextWindowNumber=1;
    public List<TerminalSession> getSessions(){return Collections.unmodifiableList(sessions);}
    public void selectSession(TerminalSession selected){
        if(!sessions.contains(selected))throw new IllegalArgumentException("Unknown window");
        session=selected;
        RemoteWindow window=find(selected);
        if(window!=null){
            android.content.SharedPreferences.Editor edit=getSharedPreferences("root-windows",MODE_PRIVATE).edit().putString("selected",window.id);
            if(managedWorkspace()&&!dedicated(window))edit.putString("ordinarySelected",window.id);
            edit.apply();
        }
        syncAudioForeground();
    }
    private boolean managedWorkspace;
    boolean managedWorkspace(){return managedWorkspace;}
    private static final int MAX_CLIPBOARD_CHARS=262_144;
    private ManagedTerminalRequest savedRequest(String id){
        if(!managedWorkspace())return null;
        try{return ManagedTerminalRequest.restore(getSharedPreferences("root-managed-windows",MODE_PRIVATE).getString(id,null),"root");}
        catch(java.io.IOException|RuntimeException failure){
            android.util.Log.w("UbuntuGlass","Ignoring corrupt managed window record "+id,failure);
            return null;
        }
    }
    private boolean dedicated(RemoteWindow window){
        ManagedTerminalRequest request=savedRequest(window.id);
        return request!=null&&request.isDedicatedTerminal();
    }
    public List<TerminalSession> getOrdinarySessions(){
        ArrayList<TerminalSession> result=new ArrayList<>();
        for(RemoteWindow window:windows.values())if(!dedicated(window))result.add(window.terminal);
        return Collections.unmodifiableList(result);
    }
    boolean allowsSelection(ManagedTerminalRequest request,TerminalSession selected){
        if(!managedWorkspace())return true;
        RemoteWindow window=find(selected);if(window==null)return false;
        return request!=null&&request.isDedicatedTerminal()?request.windowId.equals(window.id):!dedicated(window);
    }
    private TerminalSession ordinarySelection(){
        String selected=getSharedPreferences("root-windows",MODE_PRIVATE).getString("ordinarySelected","");
        List<TerminalSession> ordinary=getOrdinarySessions();
        for(TerminalSession candidate:ordinary)if(find(candidate).id.equals(selected))return candidate;
        return ordinary.isEmpty()?null:ordinary.get(0);
    }
    TerminalSession openOrdinarySession(ManagedTerminalRequest request){
        if(!backendConnected)return null;
        TerminalSession selected=ordinarySelection();
        if(selected!=null){selectSession(selected);return selected;}
        return request==null?createSession():createManagedSession(request);
    }
    private void rememberRequest(ManagedTerminalRequest request){
        if(managedWorkspace()&&!getSharedPreferences("root-managed-windows",MODE_PRIVATE).edit().putString(request.windowId,request.save()).commit())
            throw new IllegalStateException(com.termux.terminal.LumaLang.tr("无法保存窗口归属，未启动终端","Failed to save window ownership; terminal not started"));
    }
    private static final int ENGINE_V3=3,ENGINE_V4=4;
    private LumaDiagCore diag;
    private RootBackend backend;
    private VtdBackend vtdBackend;
    private boolean backendConnected,vtdConnected,legacyConnected,legacyFallbackStarted,legacyProbeDone;
    private final ArrayList<String> savedOrder=new ArrayList<>();
    private long nextDiscoverySeq;
    public boolean isBackendConnected(){return backendConnected;}
    private void syncBackendConnected(){backendConnected=vtdConnected||legacyConnected;}
    private void loadSavedOrder(){
        savedOrder.clear();
        String raw=getSharedPreferences("root-windows",MODE_PRIVATE).getString("order","");
        if(raw==null||raw.isEmpty())return;
        for(String part:raw.split(",")){
            String id=part.trim();
            if(!id.isEmpty()&&!savedOrder.contains(id))savedOrder.add(id);
        }
    }
    private void persistSavedOrder(){
        while(savedOrder.size()>64)savedOrder.remove(0);
        StringBuilder sb=new StringBuilder();
        for(int i=0;i<savedOrder.size();i++){
            if(i>0)sb.append(',');
            sb.append(savedOrder.get(i));
        }
        getSharedPreferences("root-windows",MODE_PRIVATE).edit().putString("order",sb.toString()).apply();
    }
    private static int parseWindowNumber(String name){
        if(name!=null&&name.matches("(窗口|Window) [0-9]+")){
            try{return Integer.parseInt(name.substring(name.indexOf(' ')+1));}
            catch(NumberFormatException ignored){}
        }
        return Integer.MAX_VALUE;
    }
    private static int engineSortRank(RemoteWindow w){
        if(w.engineKind==ENGINE_V3)return 0;
        return w.vtdCompat?1:2;
    }
    private void reorderWindows(){
        if(windows.isEmpty())return;
        ArrayList<RemoteWindow> ordered=new ArrayList<>(windows.values());
        ordered.sort((a,b)->{
            int ia=savedOrder.indexOf(a.id);
            int ib=savedOrder.indexOf(b.id);
            if(ia>=0&&ib>=0)return Integer.compare(ia,ib);
            if(ia>=0)return -1;
            if(ib>=0)return 1;
            int er=Integer.compare(engineSortRank(a),engineSortRank(b));
            if(er!=0)return er;
            int na=parseWindowNumber(a.terminal.mSessionName);
            int nb=parseWindowNumber(b.terminal.mSessionName);
            if(na!=nb)return Integer.compare(na,nb);
            return Long.compare(a.discoverySeq,b.discoverySeq);
        });
        windows.clear();
        sessions.clear();
        boolean orderChanged=false;
        for(RemoteWindow w:ordered){
            windows.put(w.id,w);
            sessions.add(w.terminal);
            if(!savedOrder.contains(w.id)){savedOrder.add(w.id);orderChanged=true;}
        }
        if(orderChanged)persistSavedOrder();
    }
    private void ensureInitialSessionIfReady(){
        if(sessions.isEmpty()&&!managedWorkspace()&&vtdConnected&&legacyProbeDone){
            createSession();
            if(listener!=null)listener.onWindowsChanged();
        }
    }
    private final java.util.Map<String,RemoteWindow> windows=new java.util.LinkedHashMap<>();
    private final java.util.Map<String,Runnable> pendingCloses=new java.util.HashMap<>();
    private final java.util.Map<String,AgentWindowRequest> checkingClaudeWindows=new java.util.HashMap<>();
    private static final String MISSING_WINDOW="Window no longer exists (backend restarted or window closed)";
    static final int MAX_WINDOWS=16;
    private static final int MAX_PENDING_CLAUDE_REQUESTS=16;
    private final java.util.LinkedHashMap<String,AgentWindowRequest> pendingClaudeWindows=new java.util.LinkedHashMap<>();
    public String backendError;
    public void closeDedicatedWindow(String windowId){
        if(!managedWorkspace()||windowId==null)return;
        RemoteWindow window=windows.get(windowId);
        if(window!=null&&dedicated(window)){
            closeSession(window.terminal,()->{if(listener!=null)listener.onWindowsChanged();});
        }
    }
    public void closeSession(TerminalSession closing,Runnable completion){
        RemoteWindow window=find(closing);if(window==null||backend==null)return;
        if(pendingCloses.containsKey(window.id))return;
        if(!backendConnected){if(listener!=null)listener.onBackendError(com.termux.terminal.LumaLang.tr("连接尚未恢复，窗口已保留，请稍后关闭","Connection not restored yet; window kept, try closing later"));return;}
        pendingCloses.put(window.id,completion);
        window.repaint.cancel();window.ready=false;
        if(!window.created&&!window.createSent){completeClose(window);return;}
        sendWindowControl(window,"close",null,null);
    }
    private void completeClose(RemoteWindow window){
        int index=sessions.indexOf(window.terminal);
        if(index<0)return;
        diagEmit("terminal","pty.closed", "phase","closed","result","ok","session",window.id,"mode","root","site","pty.detach");
        boolean wasDedicated=managedWorkspace()&&dedicated(window);
        if(audioController!=null)audioController.closeSession(window.terminal);
        windows.remove(window.id);sessions.remove(window.terminal);foregroundSessions.values().removeIf(active->active==window.terminal);window.terminal.detachExternalPty();
        syncAudioForeground();
        if(managedWorkspace())getSharedPreferences("root-managed-windows",MODE_PRIVATE).edit().remove(window.id).apply();
        getSharedPreferences("root-engines",MODE_PRIVATE).edit().remove(window.id).apply();
        getSharedPreferences("root-scroll",MODE_PRIVATE).edit().remove(window.id).apply();
        if(savedOrder.remove(window.id))persistSavedOrder();
        if(window.modeStore!=null)window.modeStore.file.delete();
        if(window.engineKind==ENGINE_V4&&vtdBackend!=null&&window.vtdEndpoint!=null&&!window.vtdEndpoint.equals(vtdBackend.primarySocket())){
            boolean stillUsed=false;
            for(RemoteWindow other:windows.values()){
                if(other.engineKind==ENGINE_V4&&window.vtdEndpoint.equals(other.vtdEndpoint)){stillUsed=true;break;}
            }
            if(!stillUsed)vtdBackend.retireCompatEndpoint(window.vtdEndpoint);
        }
        if(session==window.terminal)session=managedWorkspace()?(wasDedicated?null:ordinarySelection()):(sessions.isEmpty()?null:sessions.get(Math.min(index,sessions.size()-1)));
        Runnable completion=pendingCloses.remove(window.id);if(completion!=null)completion.run();
    }
    public void renameSession(TerminalSession target,String name){
        RemoteWindow window=find(target);if(window==null)return;
        if(!backendConnected){if(listener!=null)listener.onBackendError(com.termux.terminal.LumaLang.tr("连接尚未恢复，请稍后重命名","Connection not restored yet; try renaming later"));return;}
        target.mSessionName=name;if(window.created)sendWindowControl(window,"rename","name",name);
    }
    private RemoteWindow find(TerminalSession target){
        for(RemoteWindow window:windows.values())if(window.terminal==target)return window;
        return null;
    }
    private void send(String op,String id,String key,Object value){
        if(backend==null)return;
        try{
            org.json.JSONObject request=new org.json.JSONObject().put("op",op).put("id",id);
            if(key!=null)request.put(key,value);backend.send(request);
        }catch(org.json.JSONException e){throw new IllegalStateException(e);}
    }
    private void sendWindowControl(RemoteWindow window,String op,String key,Object value){
        if(window.engineKind==ENGINE_V4&&vtdBackend!=null){
            try{
                int type;
                if("close".equals(op))type=VtdBackend.FRAME_CLOSE;
                else if("rename".equals(op))type=VtdBackend.FRAME_RENAME;
                else if("inspect".equals(op))type=VtdBackend.FRAME_INSPECT;
                else return;
                org.json.JSONObject body=new org.json.JSONObject().put("id",window.id);
                if(key!=null)body.put(key,value);
                vtdBackend.sendControl(window.vtdEndpoint,type,body);
            }catch(org.json.JSONException e){throw new IllegalStateException(e);}
            return;
        }
        send(op,window.id,key,value);
    }
    public interface Listener {
        default void onOrientationRequest(TerminalSession session, int mode) {}
        default void onRawTouchModeChanged(TerminalSession session, boolean active) {}
        default void onHapticRequest(TerminalSession session, int durationMs, int strength, int preset) {}
        default void onScaleRequest(TerminalSession session, int targetCols, int stepPixels) {}
        default void onImmersiveRequest(TerminalSession session, boolean portraitImmersive) {}
        void onScreenChanged(TerminalSession session);
        void onColorsChanged(TerminalSession session);
        void onCursorChanged();
        void onSessionStateChanged(TerminalSession session);
        void onWindowsChanged();
        void onBackendError(String message);
    }
    private TerminalSessionClient.AudioController audioController;
    public boolean hasAudioController(){return audioController!=null;}
    public void ensureAudioController(TerminalSessionClient.AudioController controller){
        if(controller==null)return;
        if(audioController==null){
            audioController=controller;
            syncAudioForeground();
        }else if(audioController!=controller){
            controller.shutdown();
        }
    }
    private void syncAudioForeground(){
        if(audioController==null)return;
        TerminalSession active=null;
        if(!listeners.isEmpty()){
            for(java.util.Map.Entry<Object,TerminalSession> entry:foregroundSessions.entrySet()){
                if(listeners.containsKey(entry.getKey()) && entry.getValue()!=null && sessions.contains(entry.getValue())){
                    active=entry.getValue();
                    if(active==session)break;
                }
            }
        }
        audioController.setForegroundSession(active);
    }
    private final java.util.IdentityHashMap<Object,Listener> listeners=new java.util.IdentityHashMap<>();
    private final java.util.IdentityHashMap<Object,TerminalSession> foregroundSessions=new java.util.IdentityHashMap<>();
    public void registerListener(Object owner,Listener subscriber){
        listeners.put(java.util.Objects.requireNonNull(owner),java.util.Objects.requireNonNull(subscriber));
        syncAudioForeground();
    }
    public void unregisterListener(Object owner){
        listeners.remove(owner);
        foregroundSessions.remove(owner);
        syncAudioForeground();
    }
    public void setForegroundSession(Object owner,TerminalSession active){
        java.util.Objects.requireNonNull(owner);
        if(active==null)foregroundSessions.remove(owner);
        else foregroundSessions.put(owner,active);
        syncAudioForeground();
    }
    public void clearForegroundSession(Object owner){
        foregroundSessions.remove(owner);
        syncAudioForeground();
    }
    boolean canCopyToClipboard(TerminalSession source){
        if(source==null || listeners.isEmpty() || !sessions.contains(source) || source!=session)return false;
        for(java.util.Map.Entry<Object,TerminalSession> entry:foregroundSessions.entrySet()){
            if(listeners.containsKey(entry.getKey()) && entry.getValue()==source)return true;
        }
        return false;
    }
    private java.util.List<Listener> listenerSnapshot(){return new ArrayList<>(listeners.values());}
    private final Listener listener=new Listener(){
        public void onOrientationRequest(TerminalSession session,int mode){for(Listener subscriber:listenerSnapshot())subscriber.onOrientationRequest(session,mode);}
        public void onRawTouchModeChanged(TerminalSession session,boolean active){for(Listener subscriber:listenerSnapshot())subscriber.onRawTouchModeChanged(session,active);}
        public void onHapticRequest(TerminalSession session,int durationMs,int strength,int preset){for(Listener subscriber:listenerSnapshot())subscriber.onHapticRequest(session,durationMs,strength,preset);}
        public void onScaleRequest(TerminalSession session,int targetCols,int stepPixels){for(Listener subscriber:listenerSnapshot())subscriber.onScaleRequest(session,targetCols,stepPixels);}
        public void onImmersiveRequest(TerminalSession session,boolean portraitImmersive){for(Listener subscriber:listenerSnapshot())subscriber.onImmersiveRequest(session,portraitImmersive);}
        public void onScreenChanged(TerminalSession session){for(Listener subscriber:listenerSnapshot())subscriber.onScreenChanged(session);}
        public void onColorsChanged(TerminalSession session){for(Listener subscriber:listenerSnapshot())subscriber.onColorsChanged(session);}
        public void onCursorChanged(){for(Listener subscriber:listenerSnapshot())subscriber.onCursorChanged();}
        public void onSessionStateChanged(TerminalSession session){for(Listener subscriber:listenerSnapshot())subscriber.onSessionStateChanged(session);}
        public void onBackendError(String message){for(Listener subscriber:listenerSnapshot())subscriber.onBackendError(message);}
        public void onWindowsChanged(){for(Listener subscriber:listenerSnapshot())subscriber.onWindowsChanged();}
    };
    public final class LocalBinder extends Binder { public ShellService get(){return ShellService.this;} }
    private final LocalBinder binder=new LocalBinder();
    private final Client client=new Client();
    private static String diagBuildId(Context context,String versionName,int versionCode){
        try{
            Class<?> buildConfig=Class.forName("io.github.modao7067.luma.gui.BuildConfig",false,context.getClassLoader());
            Object value=buildConfig.getField("DIAG_BUILD_ID").get(null);
            if(value instanceof String && ((String)value).matches("[A-Za-z0-9._+-]{1,120}"))return (String)value;
        }catch(Throwable ignored){}
        String fallback=versionName+"-"+versionCode+"-nogit-unknown";
        return fallback.matches("[A-Za-z0-9._+-]{1,120}")?fallback:"unknown";
    }
    private static LumaDiagCore initDiag(Context context){
        Context app=context.getApplicationContext()!=null?context.getApplicationContext():context;
        String versionName="unknown";
        int versionCode=0;
        try{
            android.content.pm.PackageInfo info=app.getPackageManager().getPackageInfo(app.getPackageName(),0);
            if(info.versionName!=null)versionName=info.versionName;
            versionCode=info.versionCode;
        }catch(Exception ignored){}
        File external=app.getExternalFilesDir(null);
        File logDir=external==null?null:new File(external,"log");
        DiagConfig config=new DiagConfig.Builder()
            .logDir(logDir)
            .stagingDir(new File(app.getFilesDir(),"diag-staging"))
            .stateDir(new File(app.getFilesDir(),"diag-state"))
            .proc("root")
            .buildId(diagBuildId(app,versionName,versionCode))
            .versionName(versionName)
            .versionCode(versionCode)
            .versionInfo("defaultEnvironment","root")
            .build();
        return LumaDiagCore.initialize(config);
    }
    private static void diagEmit(String module,String event,Object... fields){
        LumaDiagCore core=LumaDiagCore.get();
        if(core!=null)core.emit(module,event,DiagFields.of(fields));
    }
    private static void diagUrgent(String module,String event,Object... fields){
        LumaDiagCore core=LumaDiagCore.get();
        if(core!=null)core.emitUrgent(module,event,DiagFields.of(fields));
    }
    @Override public void onCreate(){
        super.onCreate();
        diag=initDiag(this);
        managedWorkspace=getResources().getBoolean(R.bool.root_gui_managed);
        loadSavedOrder();
        TerminalTheme.initialize();
        if (!io.github.modao7067.luma.ghostty.GhosttyNative.configureFrameDirectory(getCacheDir()))
            android.util.Log.w("LumaFrames","Scoped file handoff unavailable; inline graphics remain enabled");
        NotificationManager nm=getSystemService(NotificationManager.class);
        if(nm!=null)nm.deleteNotificationChannel("ubuntu");
        startBackend();
    }
    private void startBackend(){
        diagEmit("runtime","backend.start", "phase","begin","mode","root","site","terminal","protocol","vtd");
        try {
            backend=new RootBackend(this,new RootBackend.Listener(){
                public void onEvent(org.json.JSONObject event){handleEvent(event);}
                public void onDisconnected(String message){
                    legacyConnected=false;
                    syncBackendConnected();
                    diagEmit("runtime","backend.disconnected", "phase","disconnected","reason","disconnected","mode","root","site","terminal","protocol","legacy-json");
                    if(!vtdConnected)backendDisconnected(message);
                }
                public void onProbeFinished(){
                    if(!legacyProbeDone){
                        legacyProbeDone=true;
                        ensureInitialSessionIfReady();
                    }
                }
            },managedWorkspace());
            vtdBackend=new VtdBackend(this,new VtdBackend.Listener(){
                public void onControlFrame(String endpoint,boolean compat,int type,org.json.JSONObject body){
                    handleVtdControl(endpoint,compat,type,body);
                }
                public void onDisconnected(String message){
                    vtdConnected=false;
                    if(vtdBackend!=null)invalidateVtdEndpoint(vtdBackend.primarySocket());
                    syncBackendConnected();
                    diagEmit("runtime","backend.disconnected", "phase","disconnected","reason","disconnected","mode","root","site","terminal","protocol","vtd");
                    if(!legacyConnected)backendDisconnected(message);
                }
                public void onUnavailable(String message){
                    vtdConnected=false;
                    if(vtdBackend!=null)invalidateVtdEndpoint(vtdBackend.primarySocket());
                    syncBackendConnected();
                    diagEmit("runtime","backend.unavailable", "phase","failed","reason","unavailable","mode","root","site","terminal","protocol","vtd");
                    if(!legacyFallbackStarted&&backend!=null){
                        legacyFallbackStarted=true;
                        backend.start();
                    }
                }
                public void onCompatDisconnected(String endpoint){
                    invalidateVtdEndpoint(endpoint);
                }
            });
            vtdBackend.start();
            backend.startExistingOnly();
            diagEmit("runtime","backend.start", "phase","started","result","ok","mode","root","site","terminal","protocol","vtd");
        }catch(java.io.IOException e){
            diagUrgent("runtime","backend.start", "phase","failed","result","error","errorType",DiagSanitizer.errorType(e),"mode","root","site","terminal","protocol","vtd");
            backendError=e.getMessage();
            if(listener!=null)listener.onBackendError(backendError);
        }
    }
    private void invalidateVtdEndpoint(String endpoint){
        if(endpoint==null||endpoint.isEmpty())return;
        for(RemoteWindow window:windows.values()){
            if(window.engineKind==ENGINE_V4&&endpoint.equals(window.vtdEndpoint)){
                window.invalidateVtdAttachment();
            }
        }
    }
    private void backendDisconnected(String message){
        backendConnected=false;
        backendError=message;
        for(RemoteWindow window:windows.values()){
            window.repaint.cancel();
            if(audioController!=null&&window.terminal!=null)audioController.closeSession(window.terminal);
        }
        if(listener!=null)listener.onBackendError(message);
    }
    public void retryBackend(){
        if(backendConnected)return;
        backendError=null;
        if(vtdBackend!=null)vtdBackend.retryStartup();
        if(legacyFallbackStarted&&backend!=null)backend.retryStartup();
        else if(vtdBackend==null&&backend==null)startBackend();
    }
    public TerminalSession createSession(){
        if(backend==null||!backendConnected){
            if(listener!=null)listener.onBackendError(backendError==null?com.termux.terminal.LumaLang.tr("后端连接中，请稍候","Connecting to backend, please wait"):backendError);
            return null;
        }
        if(windows.size()>=MAX_WINDOWS){if(listener!=null)listener.onBackendError(com.termux.terminal.LumaLang.tr("终端窗口已达上限，请先关闭不用的窗口","Maximum terminal windows reached; close unused windows first"));return null;}
        String id=java.util.UUID.randomUUID().toString().replace("-","");
        getSharedPreferences("root-engines",MODE_PRIVATE).edit().putString(id,TerminalEngines.GHOSTTY).apply();
        RemoteWindow window=addWindow(id,com.termux.terminal.LumaLang.tr("窗口 ","Window ")+nextWindowNumber++);
        window.created=false;
        session=window.terminal;
        return session;
    }
    TerminalSession openManagedSession(ManagedTerminalRequest request){
        if(backend==null||!backendConnected)return null;
        if(managedWorkspace()&&request.isOrdinaryTerminal())return openOrdinarySession(request);
        RemoteWindow existing=windows.get(request.windowId);
        if(existing!=null){
            if(managedWorkspace()){
                ManagedTerminalRequest old=savedRequest(existing.id);
                if(old!=null&&!old.terminalMode.equals(request.terminalMode))throw new IllegalStateException(com.termux.terminal.LumaLang.tr("窗口归属不匹配","Window ownership mismatch"));
                rememberRequest(request);existing.startupScript=managedScript(request);
            }
            if(pendingCloses.containsKey(existing.id)){
                if(request.isProgramTerminal())return null;
                pendingCloses.put(existing.id,()->{
                    if(managedWorkspace())createManagedSession(request);
                    if(listener!=null)listener.onWindowsChanged();
                });
                return null;
            }
            if(existing.alive){selectSession(existing.terminal);return existing.terminal;}
            if(request.isProgramTerminal()){selectSession(existing.terminal);return existing.terminal;}
            closeSession(existing.terminal,()->{
                if(managedWorkspace())createManagedSession(request);
                if(listener!=null)listener.onWindowsChanged();
            });
            return null;
        }
        return createManagedSession(request);
    }
    private String managedScript(ManagedTerminalRequest request){
        return managedWorkspace()?RootShellIntegration.managedScript(getCacheDir(),getApplicationInfo().uid,request.script,request.isOrdinaryTerminal()):request.script;
    }
    private TerminalSession createManagedSession(ManagedTerminalRequest request){
        if(windows.size()>=MAX_WINDOWS)throw new IllegalStateException(com.termux.terminal.LumaLang.tr("终端窗口已达上限，请先关闭不用的窗口","Maximum terminal windows reached; close unused windows first"));
        rememberRequest(request);
        rememberEngine(request.windowId,TerminalEngines.GHOSTTY);
        RemoteWindow window=addWindow(request.windowId,request.title);
        window.startupScript=managedScript(request);window.created=false;
        selectSession(window.terminal);
        return window.terminal;
    }
    private void requestClaudeWindow(AgentWindowRequest request){
        if(pendingClaudeWindows.containsKey(request.windowId)||checkingClaudeWindows.containsKey(request.windowId))return;
        RemoteWindow existing=windows.get(request.windowId);
        if(existing!=null&&backendConnected){
            if(!existing.alive)reopenClaudeWindow(existing,request);
            else {checkingClaudeWindows.put(request.windowId,request);sendWindowControl(existing,"inspect",null,null);}
            return;
        }
        if(!backendConnected){
            if(pendingClaudeWindows.size()>=MAX_PENDING_CLAUDE_REQUESTS){
                android.util.Log.w("UbuntuGlass","Claude window request queue is full; existing requests retained");
                return;
            }
            pendingClaudeWindows.put(request.windowId,request);
            return;
        }
        openClaudeWindow(request);
    }
    private void reopenClaudeWindow(RemoteWindow old,AgentWindowRequest request){
        pendingClaudeWindows.put(request.windowId,request);
        closeSession(old.terminal,()->{
            AgentWindowRequest next=pendingClaudeWindows.remove(request.windowId);
            if(next!=null)openClaudeWindow(next);
            if(listener!=null)listener.onWindowsChanged();
        });
    }
    private void closeClaudeWindow(AgentWindowRequest request){
        pendingClaudeWindows.remove(request.windowId);checkingClaudeWindows.remove(request.windowId);
        RemoteWindow window=windows.get(request.windowId);
        if(window!=null)closeSession(window.terminal,()->{if(listener!=null)listener.onWindowsChanged();});
    }
    private void flushClaudeWindows(){
        if(!backendConnected||pendingClaudeWindows.isEmpty())return;
        for(AgentWindowRequest request:new ArrayList<>(pendingClaudeWindows.values())){
            pendingClaudeWindows.remove(request.windowId);
            openClaudeWindow(request);
        }
    }
    private void openClaudeWindow(AgentWindowRequest request){
        if(!backendConnected||windows.size()>=MAX_WINDOWS||windows.containsKey(request.windowId))return;
        if(!getSharedPreferences("root-engines",MODE_PRIVATE).contains(request.windowId))
            rememberEngine(request.windowId,TerminalEngines.GHOSTTY);
        RemoteWindow window=addWindow(request.windowId,request.title);
        window.startupScript=request.startupScript();
        window.created=false;
        window.terminal.updateSize(80,24,0,0);
        if(session==null){
            session=window.terminal;
            if(listener!=null)listener.onWindowsChanged();
        }else if(listener!=null)listener.onSessionStateChanged(window.terminal);
    }
    private void rememberEngine(String id,String engine){
        getSharedPreferences("root-engines",MODE_PRIVATE).edit().putString(id,TerminalEngines.GHOSTTY).apply();
    }
    private RemoteWindow addWindow(String id,String name){
        RemoteWindow w=addWindow(id,name,vtdConnected?ENGINE_V4:ENGINE_V3,vtdBackend!=null?vtdBackend.primarySocket():null,false);
        if(!savedOrder.contains(id)){savedOrder.add(id);persistSavedOrder();}
        return w;
    }
    private RemoteWindow addWindow(String id,String name,int engineKind,String vtdEndpoint,boolean vtdCompat){
        RemoteWindow window=new RemoteWindow(id,engineKind,vtdEndpoint,vtdCompat,++nextDiscoverySeq);
        window.terminal=new TerminalSession(window,10000,client,TerminalEngines.factory());
        window.terminal.mSessionName=name;
        windows.put(id,window);sessions.add(window.terminal);
        return window;
    }
    public void reconnectSession(){
        if(!backendConnected){retryBackend();return;}
        RemoteWindow window=find(session);
        if(window!=null){
            if(window.alive){
                window.vtdResnapFailures=0;
                if(window.terminal.getEmulator()==null)window.terminal.updateSize(window.cols,window.rows,window.cw,window.ch);
                else if(window.engineKind==ENGINE_V4?window.needsVtdAttach():!window.ready){
                    if(window.engineKind==ENGINE_V4&&window.ready)window.invalidateVtdAttachment();
                    window.attach();
                }
            }
            else {
                String name=window.terminal.mSessionName;
                ManagedTerminalRequest request=savedRequest(window.id);
                closeSession(window.terminal,()->{
                    if(request!=null)createManagedSession(request);else {createSession();renameSession(session,name);}
                    if(listener!=null)listener.onWindowsChanged();
                });
            }
        }
    }
    private void handleEvent(org.json.JSONObject event){
        try{
            String kind=event.getString("event");
            if(kind.equals("list")){
                if(event.getInt("version")!=3)throw new org.json.JSONException(com.termux.terminal.LumaLang.tr("后端版本不匹配","Backend version mismatch"));
                legacyConnected=true;
                syncBackendConnected();
                String selected=getSharedPreferences("root-windows",MODE_PRIVATE).getString("selected","");
                org.json.JSONArray entries=event.getJSONArray("windows");
                java.util.Set<String> present=new java.util.HashSet<>();
                checkingClaudeWindows.clear();
                for(int i=0;i<entries.length();i++){
                    org.json.JSONObject entry=entries.getJSONObject(i);
                    String id=entry.getString("id");present.add(id);
                    RemoteWindow window=windows.get(id);
                    if(window==null){
                        window=addWindow(id,entry.getString("name"),ENGINE_V3,null,false);
                        ManagedTerminalRequest request=savedRequest(id);
                        if(request!=null)window.startupScript=managedScript(request);
                    }else if(window.engineKind==ENGINE_V3){
                        window.terminal.mSessionName=entry.getString("name");
                    }
                    if(window.engineKind!=ENGINE_V3)continue;
                    window.created=true;
                    window.alive=entry.optBoolean("running");
                    if(!window.alive){window.ready=false;window.terminal.externalProcessExited(entry.optInt("exit",-1));}
                    if(session==null||id.equals(selected))session=window.terminal;
                    trackWindowNumber(window.terminal.mSessionName);
                }
                for(RemoteWindow old:new ArrayList<>(windows.values())){
                    if(old.engineKind==ENGINE_V3&&!present.contains(old.id))completeClose(old);
                }
                reorderWindows();
                for(String id:new ArrayList<>(pendingCloses.keySet())){
                    RemoteWindow w=windows.get(id);
                    if(w!=null&&w.engineKind==ENGINE_V3)send("close",id,null,null);
                }
                for(RemoteWindow window:new ArrayList<>(windows.values())){
                    if(window.engineKind!=ENGINE_V3)continue;
                    if(window.alive&&!pendingCloses.containsKey(window.id)){
                        if(window.ready)window.sendSize(window.cols,window.rows,window.cw,window.ch);
                        else window.attach();
                    }else if(!window.alive&&managedWorkspace()&&dedicated(window)&&!pendingCloses.containsKey(window.id)){
                        closeSession(window.terminal,null);
                    }
                }
                backendError=null;
                if(sessions.isEmpty()&&!managedWorkspace()&&legacyFallbackStarted)createSession();
                if(listener!=null)listener.onWindowsChanged();
                flushClaudeWindows();
                return;
            }
            String id=event.optString("id","");RemoteWindow window=windows.get(id);
            if(kind.equals("error")){
                String message=event.optString("message",com.termux.terminal.LumaLang.tr("后端操作失败","Backend operation failed"));
                AgentWindowRequest check=checkingClaudeWindows.remove(id);
                if(window!=null&&MISSING_WINDOW.equals(message)&&(check!=null||pendingCloses.containsKey(id))){
                    completeClose(window);
                    if(check!=null)openClaudeWindow(check);
                    if(listener!=null)listener.onWindowsChanged();
                    return;
                }
                if(window!=null&&!window.created){
                    completeClose(window);
                    if(listener!=null)listener.onWindowsChanged();
                }
                if(pendingCloses.containsKey(id)){pendingCloses.remove(id);if(window!=null)window.ready=window.alive;}
                backendError=event.optString("message",com.termux.terminal.LumaLang.tr("后端操作失败","Backend operation failed"));
                if(listener!=null)listener.onBackendError(backendError);return;
            }
            if(window==null)return;
            if(kind.equals("created")){
                window.created=true;
                diagEmit("terminal","pty.created", "phase","created","result","ok","session",window.id,"mode","root","protocol","legacy-json","site","pty.create");
                if(!window.terminal.mSessionName.equals(event.getJSONObject("window").optString("name")))
                    send("rename",id,"name",window.terminal.mSessionName);
                window.attach();return;
            }
            if(kind.equals("info")){
                AgentWindowRequest check=checkingClaudeWindows.remove(id);
                if(check!=null&&!event.getJSONObject("window").optBoolean("running")){
                    window.alive=false;reopenClaudeWindow(window,check);return;
                }
                org.json.JSONArray size=event.getJSONObject("window").optJSONArray("size");
                if(size!=null&&size.length()==4)window.repaint.sizeConfirmed(size.getInt(0),size.getInt(1),size.getInt(2),size.getInt(3));
            }else if(kind.equals("exit")){
                window.repaint.cancel();window.ready=false;window.alive=false;
                if(audioController!=null)audioController.closeSession(window.terminal);
                diagUrgent("terminal","pty.exit", "phase","exit","result","exited","exitCode",event.optInt("exit",-1),"session",window.id,"mode","root","protocol","legacy-json","site","pty.exit");
                window.terminal.externalProcessExited(event.getInt("exit"));
                if(managedWorkspace()&&dedicated(window))closeSession(window.terminal,()->{if(listener!=null)listener.onWindowsChanged();});
            }else if(kind.equals("closed")){
                completeClose(window);
            }
        }catch(org.json.JSONException|IllegalArgumentException|IllegalStateException e){backendError=e.getMessage();if(listener!=null)listener.onBackendError(backendError);}
    }
    private void trackWindowNumber(String name){
        if(name!=null&&name.matches("(窗口|Window) [0-9]+"))try{
            int number=Integer.parseInt(name.substring(name.indexOf(' ')+1));
            if(number<Integer.MAX_VALUE)nextWindowNumber=Math.max(nextWindowNumber,number+1);
        }catch(NumberFormatException ignored){}
    }
    public void flushViewportScrollStates(){
        for(RemoteWindow window:windows.values())window.flushScrollState();
    }
    private void applyVtdWindowMetadata(RemoteWindow window,org.json.JSONObject obj){
        if(window==null||obj==null)return;
        if(obj.has("title"))window.terminal.setFallbackTitle(obj.optString("title",""));
        if(obj.has("cmdState")||obj.has("statusMsg")||obj.has("statusKind")){
            window.terminal.restoreSemanticState(
                obj.optInt("cmdState",window.terminal.getCommandState()),
                obj.optInt("statusKind",TerminalSession.STATUS_KIND_NONE),
                obj.optInt("statusProgress",-1),
                obj.optString("statusMsg",""),
                obj.optString("statusApp",""));
        }
        if(obj.has("scrollBack")){
            int sb=obj.optInt("scrollBack",-1);
            if(sb>=0)window.serverScrollBack=sb;
        }
    }
    private void handleVtdControl(String endpoint,boolean compat,int type,org.json.JSONObject body){
        try{
            if(type==VtdBackend.FRAME_HELLO_OK){
                if(body.optInt("proto")!=4)throw new org.json.JSONException(com.termux.terminal.LumaLang.tr("后端版本不匹配","Backend version mismatch"));
                boolean useCompat=compat||!body.optBoolean("abiMatch",false);
                if(!compat){
                    vtdConnected=true;
                    syncBackendConnected();
                }
                String selected=getSharedPreferences("root-windows",MODE_PRIVATE).getString("selected","");
                org.json.JSONArray entries=body.optJSONArray("windows");
                java.util.Set<String> present=new java.util.HashSet<>();
                if(entries!=null){
                    for(int i=0;i<entries.length();i++){
                        org.json.JSONObject entry=entries.getJSONObject(i);
                        String id=entry.getString("id");
                        present.add(id);
                        RemoteWindow window=windows.get(id);
                        if(window==null){
                            window=addWindow(id,entry.optString("name",id),ENGINE_V4,endpoint,useCompat);
                            ManagedTerminalRequest request=savedRequest(id);
                            if(request!=null)window.startupScript=managedScript(request);
                        }else if(window.engineKind==ENGINE_V4&&endpoint.equals(window.vtdEndpoint)){
                            window.terminal.mSessionName=entry.optString("name",window.terminal.mSessionName);
                        }
                        if(window.engineKind!=ENGINE_V4||!endpoint.equals(window.vtdEndpoint))continue;
                        window.created=true;
                        window.alive=entry.optBoolean("running",true);
                        applyVtdWindowMetadata(window,entry);
                        if(!window.alive){window.ready=false;window.terminal.externalProcessExited(entry.optInt("exit",-1));}
                        if(session==null||id.equals(selected))session=window.terminal;
                        trackWindowNumber(window.terminal.mSessionName);
                    }
                }
                for(RemoteWindow old:new ArrayList<>(windows.values())){
                    if(old.engineKind==ENGINE_V4&&endpoint.equals(old.vtdEndpoint)&&!present.contains(old.id))completeClose(old);
                }
                reorderWindows();
                for(String id:new ArrayList<>(pendingCloses.keySet())){
                    RemoteWindow w=windows.get(id);
                    if(w!=null&&w.engineKind==ENGINE_V4&&endpoint.equals(w.vtdEndpoint))sendWindowControl(w,"close",null,null);
                }
                for(RemoteWindow window:new ArrayList<>(windows.values())){
                    if(window.engineKind!=ENGINE_V4||!endpoint.equals(window.vtdEndpoint))continue;
                    if(window.alive&&!pendingCloses.containsKey(window.id)){
                        window.vtdResnapFailures=0;
                        if(window.needsVtdAttach()){
                            if(window.ready)window.invalidateVtdAttachment();
                            window.attach();
                        }
                    }else if(!window.alive&&managedWorkspace()&&dedicated(window)&&!pendingCloses.containsKey(window.id)){
                        closeSession(window.terminal,null);
                    }
                }
                if(!compat){
                    backendError=null;
                    if(sessions.isEmpty()&&!managedWorkspace()&&legacyProbeDone)createSession();
                }
                if(listener!=null)listener.onWindowsChanged();
                flushClaudeWindows();
                return;
            }
            String id=body.optString("id","");
            RemoteWindow window=windows.get(id);
            if(type==VtdBackend.FRAME_ERROR){
                String message=body.optString("message",com.termux.terminal.LumaLang.tr("后端操作失败","Backend operation failed"));
                AgentWindowRequest check=checkingClaudeWindows.remove(id);
                if(window!=null&&MISSING_WINDOW.equals(message)&&(check!=null||pendingCloses.containsKey(id))){
                    completeClose(window);
                    if(check!=null)openClaudeWindow(check);
                    if(listener!=null)listener.onWindowsChanged();
                    return;
                }
                if(window!=null&&!window.created){
                    completeClose(window);
                    if(listener!=null)listener.onWindowsChanged();
                }
                if(pendingCloses.containsKey(id)){pendingCloses.remove(id);if(window!=null)window.ready=window.alive;}
                backendError=message;
                if(listener!=null)listener.onBackendError(backendError);
                return;
            }
            if(window==null)return;
            if(type==VtdBackend.FRAME_CREATED){
                window.created=true;
                diagEmit("terminal","pty.created", "phase","created","result","ok","session",window.id,"mode","root","protocol","vtd","site","pty.create");
                org.json.JSONObject wobj=body.optJSONObject("window");
                if(wobj!=null&&!window.terminal.mSessionName.equals(wobj.optString("name")))
                    sendWindowControl(window,"rename","name",window.terminal.mSessionName);
                window.attach();
                return;
            }
            if(type==VtdBackend.FRAME_INFO){
                AgentWindowRequest check=checkingClaudeWindows.remove(id);
                org.json.JSONObject wobj=body.optJSONObject("window");
                if(wobj!=null)applyVtdWindowMetadata(window,wobj);
                if(check!=null&&wobj!=null&&!wobj.optBoolean("running",true)){
                    window.alive=false;reopenClaudeWindow(window,check);
                }
            }else if(type==VtdBackend.FRAME_STATE_EVT){
                applyVtdWindowMetadata(window,body);
                if(listener!=null)listener.onSessionStateChanged(window.terminal);
            }else if(type==VtdBackend.FRAME_EXIT_EVT){
                int exitCode=body.optInt("exit",-1);
                window.ready=false;window.alive=false;window.lastExitCode=exitCode;
                if(audioController!=null)audioController.closeSession(window.terminal);
                diagUrgent("terminal","pty.exit", "phase","exit","result","exited","exitCode",exitCode,"session",window.id,"mode","root","protocol","vtd","site","pty.exit");
                window.terminal.externalProcessExited(exitCode);
                if(managedWorkspace()&&dedicated(window))closeSession(window.terminal,()->{if(listener!=null)listener.onWindowsChanged();});
            }else if(type==VtdBackend.FRAME_CLOSED){
                completeClose(window);
            }
        }catch(org.json.JSONException|IllegalArgumentException|IllegalStateException e){
            backendError=e.getMessage();
            if(listener!=null)listener.onBackendError(backendError);
        }
    }
    private final class RemoteWindow implements TerminalSession.PtyProvider {
        final String id;
        final int engineKind;
        final String vtdEndpoint;
        final boolean vtdCompat;
        final long discoverySeq;
        TerminalSession terminal;boolean ready,started,created=true,alive=true,createSent,opening,detached;
        String startupScript;
        int cols=80,rows=24,cw=0,ch=0;
        int serverCols,serverRows,serverCw,serverCh;
        int attachGen;
        int vtdResnapFailures;
        int lastExitCode;
        boolean pendingResizeAfterHydration;
        boolean allowExitedFinalResnap;
        boolean exitedFinalResnapConsumed;
        int serverScrollBack=-1;
        int pendingScrollBack;
        int lastSentScrollBack=-1;
        boolean hasLocalScroll;
        final Runnable scrollSyncTask=this::flushScrollState;
        final Runnable vtdResnapTask=this::runVtdResnapshot;
        private boolean canResnapshotExitedWindow(){
            return engineKind==ENGINE_V4&&!detached&&!(managedWorkspace()&&dedicated(this))
                &&windows.get(id)==RemoteWindow.this&&isVtdEndpointConnected();
        }
        private void runVtdResnapshot(){
            if(detached||ready||opening||windows.get(id)!=RemoteWindow.this||!isVtdEndpointConnected())return;
            if(!alive){
                if(!allowExitedFinalResnap||exitedFinalResnapConsumed||!canResnapshotExitedWindow())return;
                exitedFinalResnapConsumed=true;
                allowExitedFinalResnap=false;
            }
            attach();
        }
        VtdBackend.Attachment vtdAttachment;
        TerminalModeStore modeStore;
        final Handler repaintHandler=new Handler(Looper.getMainLooper());
        final ColdStartRepaint repaint=new ColdStartRepaint(new ColdStartRepaint.Host(){
            public long now(){return SystemClock.uptimeMillis();}
            public void later(Runnable task,long delay){repaintHandler.postDelayed(task,delay);}
            public void remove(Runnable task){repaintHandler.removeCallbacks(task);}
            public void resize(int columns,int lines,int width,int height){sendSize(columns,lines,width,height);}
            public void inspect(){send("inspect",id,null,null);}
            public void redraw(){send("redraw",id,null,null);}
        });
        int keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_UNAVAILABLE;
        boolean keeperKeyboardTracking,keyboardConfident;
        void checkpointModes(){
            if(engineKind==ENGINE_V4||modeStore==null||detached||terminal.getEmulator()==null)return;
            int[] values=terminal.getEmulator().exportModeState();values[70]=terminal.getCommandState();
            int[] keyboard=terminal.getEmulator().exportKeyboardState();
            if(keyboard!=null)modeStore.save(values,keyboard,keyboardConfident);
        }
        private static String keyboardStatusName(int status){
            switch(status){
                case TerminalEmulator.KEYBOARD_RESTORE_FRESH:return "FRESH";
                case TerminalEmulator.KEYBOARD_RESTORE_FULL:return "FULL";
                case TerminalEmulator.KEYBOARD_RESTORE_STALE:return "STALE";
                default:return "UNAVAILABLE";
            }
        }
        RemoteWindow(String id,int engineKind,String vtdEndpoint,boolean vtdCompat,long discoverySeq){
            this.id=id;
            this.engineKind=engineKind;
            this.vtdEndpoint=vtdEndpoint;
            this.vtdCompat=vtdCompat;
            this.discoverySeq=discoverySeq;
        }
        @Override public boolean defersLocalResize(){return engineKind==ENGINE_V4;}
        @Override public void onViewportScrollChanged(int scrollBackRows){
            if(engineKind!=ENGINE_V4||detached)return;
            int clamped=Math.max(0,scrollBackRows);
            pendingScrollBack=clamped;
            hasLocalScroll=true;
            repaintHandler.removeCallbacks(scrollSyncTask);
            repaintHandler.postDelayed(scrollSyncTask,120L);
        }
        void flushScrollState(){
            repaintHandler.removeCallbacks(scrollSyncTask);
            if(engineKind!=ENGINE_V4||!hasLocalScroll)return;
            int value=Math.max(0,pendingScrollBack);
            if(value!=lastSentScrollBack&&vtdAttachment!=null&&ready&&!detached){
                lastSentScrollBack=value;
                vtdAttachment.sendScroll(value);
            }
            android.content.SharedPreferences.Editor ed=getSharedPreferences("root-scroll",MODE_PRIVATE).edit();
            if(value>0)ed.putInt(id,value);else ed.remove(id);
            ed.apply();
        }
        private int resolveRestoreScroll(org.json.JSONObject meta){
            int srv=meta.optInt("scrollBack",-1);
            if(srv<0)srv=serverScrollBack;
            int saved=getSharedPreferences("root-scroll",MODE_PRIVATE).getInt(id,0);
            int target=srv>=0?srv:saved;
            if(hasLocalScroll&&pendingScrollBack>0)target=Math.max(target,pendingScrollBack);
            return Math.max(0,target);
        }
        private org.json.JSONObject currentAppearance(){
            if(terminal==null||terminal.getEmulator()==null)return null;
            int[] colors=terminal.getEmulator().mColors.mCurrentColors;
            if(colors==null||colors.length<258)return null;
            try{
                org.json.JSONArray pal=new org.json.JSONArray();
                for(int i=0;i<256;i++)pal.put(colors[i]&0xffffff);
                int bg=colors[257]&0xffffff;
                double lum=Math.sqrt(((bg>>16)&0xff)*((bg>>16)&0xff)*0.241+((bg>>8)&0xff)*((bg>>8)&0xff)*0.691+(bg&0xff)*(bg&0xff)*0.068);
                return new org.json.JSONObject().put("palette",pal).put("fg",colors[256]&0xffffff).put("bg",bg).put("dark",lum<130.0);
            }catch(org.json.JSONException ignored){return null;}
        }
        boolean isVtdEndpointConnected(){
            if(vtdBackend==null)return false;
            if(vtdEndpoint==null||vtdEndpoint.equals(vtdBackend.primarySocket()))return vtdConnected;
            return vtdBackend.isCompatConnected(vtdEndpoint);
        }
        boolean needsVtdAttach(){
            return engineKind==ENGINE_V4&&(!ready||vtdAttachment==null||!vtdAttachment.isAlive());
        }
        private void cancelEmulatorHydration(){
            TerminalEmulator emu=terminal==null?null:terminal.getEmulator();
            if(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator){
                ((io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu).cancelSnapshotHydration();
            }
        }
        void invalidateVtdAttachment(){
            if(engineKind!=ENGINE_V4)return;
            if(audioController!=null&&terminal!=null)audioController.closeSession(terminal);
            diagEmit("terminal","pty.detach", "phase","detach","reason","invalidate","session",id,"mode","root","protocol","vtd","site","pty.detach");
            repaintHandler.removeCallbacks(vtdResnapTask);
            attachGen++;
            opening=false;
            ready=false;
            pendingResizeAfterHydration=false;
            cancelEmulatorHydration();
            if(vtdAttachment!=null){vtdAttachment.releaseUiPipe();vtdAttachment.close();vtdAttachment=null;}
        }
        private void scheduleVtdResnapshot(int expectedGen,String reason){
            if(detached||expectedGen!=attachGen||engineKind!=ENGINE_V4)return;
            diagEmit("terminal","pty.reconnect", "phase","reconnect","reason",reason,"session",id,"mode","root","protocol","vtd","site","pty.attach");
            android.util.Log.i("UbuntuGlass","VTD resnapshot id="+id+" reason="+reason);
            invalidateVtdAttachment();
            if(!isVtdEndpointConnected())return;
            if(!alive){
                if(exitedFinalResnapConsumed||!canResnapshotExitedWindow())return;
                allowExitedFinalResnap=true;
            }else if(!exitedFinalResnapConsumed){
                allowExitedFinalResnap=true;
            }
            boolean failure="ready_failed".equals(reason)||"decode_error".equals(reason)
                ||"compat_snapshot_failed".equals(reason)||"compat_emulator_unavailable".equals(reason)
                ||"emulator_unavailable".equals(reason)||"stream_error".equals(reason);
            long delayMs=50L;
            if(failure){
                vtdResnapFailures++;
                if(vtdResnapFailures>5){
                    backendError=com.termux.terminal.LumaLang.tr("终端快照恢复失败，请重试连接","Terminal snapshot restore failed; retry connection");
                    if(listener!=null)listener.onBackendError(backendError);
                    return;
                }
                delayMs=50L<<(Math.min(vtdResnapFailures-1,4));
            }
            repaintHandler.postDelayed(vtdResnapTask,delayMs);
        }
        void attachVtd(){
            if(!started||!created||opening||detached||vtdBackend==null)return;
            if(ready&&vtdAttachment!=null&&vtdAttachment.isAlive())return;
            diagEmit("terminal","pty.attach", "phase","begin","session",id,"mode","root","protocol","vtd","site","pty.attach");
            repaintHandler.removeCallbacks(vtdResnapTask);
            cancelEmulatorHydration();
            if(vtdAttachment!=null){vtdAttachment.releaseUiPipe();vtdAttachment.close();vtdAttachment=null;}
            ready=false;
            opening=true;
            pendingResizeAfterHydration=false;
            lastSentScrollBack=-1;
            final int gen=++attachGen;
            vtdAttachment=vtdBackend.openAttachment(vtdEndpoint,vtdCompat,id,gen,cols,rows,cw,ch,terminal.getPtyPixelWidth(),currentAppearance(),new VtdBackend.AttachListener(){
                public void onSnapshotReady(org.json.JSONObject meta,long snapPipe,VtdBackend.Attachment att){
                    if(detached||gen!=attachGen||windows.get(id)!=RemoteWindow.this){att.releaseUiPipe();att.close();return;}
                    opening=false;
                    alive=meta.optBoolean("running",true);
                    serverCols=meta.optInt("cols",cols);
                    serverRows=meta.optInt("rows",rows);
                    serverCw=meta.optInt("cw",cw);
                    serverCh=meta.optInt("ch",ch);
                    TerminalEmulator emu=terminal.getEmulator();
                    if(!(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)){
                        att.releaseUiPipe();scheduleVtdResnapshot(gen,"emulator_unavailable");return;
                    }
                    io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator gEmu=(io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu;
                    int restoreScroll=resolveRestoreScroll(meta);
                    boolean ok=gEmu.applyServerSnapshotReady(snapPipe,serverCols,serverRows,serverCw,serverCh,restoreScroll,
                        ()->scheduleVtdResnapshot(gen,"history_dropped"),
                        ()->{
                            if(!detached&&gen==attachGen&&ready&&pendingResizeAfterHydration){
                                pendingResizeAfterHydration=false;
                                if(cols!=serverCols||rows!=serverRows||cw!=serverCw||ch!=serverCh)att.sendResize(cols,rows,cw,ch,terminal.getPtyPixelWidth());
                            }
                        },
                        ()->scheduleVtdResnapshot(gen,"decode_error"),
                        att::releaseUiPipe);
                    if(!ok){att.releaseUiPipe();scheduleVtdResnapshot(gen,"ready_failed");return;}
                    applyVtdWindowMetadata(RemoteWindow.this,meta);
                    rememberEngine(id,TerminalEngines.GHOSTTY);
                    terminal.bindManagedTransport(meta.optInt("pid",1),new TerminalSession.ManagedTransport(){
                        public boolean write(byte[] data,int offset,int count){return att.sendInput(data,offset,count);}
                        public void close(){if(vtdAttachment==att)cancelEmulatorHydration();att.releaseUiPipe();att.close();}
                    });
                    ready=alive;
                    diagEmit("terminal","pty.attached", "phase","attached","result","ok","session",id,"mode","root","protocol","vtd","site","pty.attach");
                    if(ready&&(cols!=serverCols||rows!=serverRows||cw!=serverCw||ch!=serverCh)){
                        if(gEmu.isHydratingHistory()){
                            if(cols!=serverCols)scheduleVtdResnapshot(gen,"width_changed_during_attach");
                            else pendingResizeAfterHydration=true;
                        }else{
                            att.sendResize(cols,rows,cw,ch,terminal.getPtyPixelWidth());
                        }
                    }
                    if(alive){
                        exitedFinalResnapConsumed=false;
                        allowExitedFinalResnap=false;
                    }else{
                        exitedFinalResnapConsumed=true;
                        allowExitedFinalResnap=false;
                        int exitCode=meta.optInt("exit",lastExitCode);
                        lastExitCode=exitCode;
                        diagUrgent("terminal","pty.exit", "phase","exit","result","exited","exitCode",exitCode,"session",id,"mode","root","protocol","vtd","site","pty.exit");
                        terminal.externalProcessExited(exitCode);
                    }
                    if(listener!=null)listener.onSessionStateChanged(terminal);
                }
                public void onSnapshotChunk(){
                    if(detached||gen!=attachGen)return;
                    TerminalEmulator emu=terminal.getEmulator();
                    if(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)
                        ((io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu).notifySnapshotChunkArrived();
                }
                public void onSnapshotEnd(int evtGen){
                    if(detached||evtGen!=attachGen||vtdAttachment==null)return;
                    vtdResnapFailures=0;
                    vtdAttachment.enableLiveInput();
                    if(hasLocalScroll&&pendingScrollBack!=lastSentScrollBack)flushScrollState();
                }
                public void onCompatVtSnapshot(org.json.JSONObject meta,byte[] vtBytes,VtdBackend.Attachment att){
                    if(detached||gen!=attachGen||windows.get(id)!=RemoteWindow.this){att.close();return;}
                    opening=false;
                    alive=meta.optBoolean("running",true);
                    serverCols=meta.optInt("cols",cols);
                    serverRows=meta.optInt("rows",rows);
                    serverCw=meta.optInt("cw",cw);
                    serverCh=meta.optInt("ch",ch);
                    TerminalEmulator emu=terminal.getEmulator();
                    if(!(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)){
                        scheduleVtdResnapshot(gen,"compat_emulator_unavailable");
                        return;
                    }
                    io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator gEmu=(io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu;
                    boolean ok=gEmu.applyVtCompatSnapshot(
                        vtBytes,serverCols,serverRows,serverCw,serverCh,resolveRestoreScroll(meta));
                    if(!ok){
                        scheduleVtdResnapshot(gen,"compat_snapshot_failed");
                        return;
                    }
                    vtdResnapFailures=0;
                    applyVtdWindowMetadata(RemoteWindow.this,meta);
                    rememberEngine(id,TerminalEngines.GHOSTTY);
                    att.enableLiveInput();
                    terminal.bindManagedTransport(meta.optInt("pid",1),new TerminalSession.ManagedTransport(){
                        public boolean write(byte[] data,int offset,int count){return att.sendInput(data,offset,count);}
                        public void close(){att.close();}
                    });
                    ready=alive;
                    diagEmit("terminal","pty.attached", "phase","attached","result","ok","session",id,"mode","root","protocol","vtd","site","pty.attach");
                    if(ready&&(cols!=serverCols||rows!=serverRows||cw!=serverCw||ch!=serverCh)){
                        att.sendResize(cols,rows,cw,ch,terminal.getPtyPixelWidth());
                    }
                    if(hasLocalScroll&&pendingScrollBack!=lastSentScrollBack)flushScrollState();
                    if(alive){
                        exitedFinalResnapConsumed=false;
                        allowExitedFinalResnap=false;
                    }else{
                        exitedFinalResnapConsumed=true;
                        allowExitedFinalResnap=false;
                        int exitCode=meta.optInt("exit",lastExitCode);
                        lastExitCode=exitCode;
                        diagUrgent("terminal","pty.exit", "phase","exit","result","exited","exitCode",exitCode,"session",id,"mode","root","protocol","vtd","site","pty.exit");
                        terminal.externalProcessExited(exitCode);
                    }
                    if(listener!=null)listener.onSessionStateChanged(terminal);
                }
                public void onBytes(int evtGen,byte[] data){
                    if(detached||evtGen!=attachGen)return;
                    terminal.deliverManagedBytes(data,0,data.length);
                }
                public void onResizeApplied(int evtGen,int c,int r,int w,int h){
                    if(detached||evtGen!=attachGen)return;
                    serverCols=c;serverRows=r;serverCw=w;serverCh=h;
                    TerminalEmulator emu=terminal.getEmulator();
                    if(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator){
                        io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator gEmu=(io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu;
                        if(gEmu.isHydratingHistory()&&c!=gEmu.mColumns){
                            scheduleVtdResnapshot(evtGen,"width_resize_during_hydration");
                            return;
                        }
                    }
                    terminal.applyManagedResize(c,r,w,h);
                }
                public void onAppearanceApplied(int evtGen,int fg,int bg,boolean dark){
                    if(detached||evtGen!=attachGen)return;
                    TerminalEmulator emu=terminal.getEmulator();
                    if(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)
                        ((io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu).applyServerAppearance(fg,bg);
                }
                public void onExit(int evtGen,int exitCode){
                    if(detached||evtGen!=attachGen)return;
                    ready=false;alive=false;lastExitCode=exitCode;
                    if(audioController!=null)audioController.closeSession(terminal);
                    diagUrgent("terminal","pty.exit", "phase","exit","result","exited","exitCode",exitCode,"session",id,"mode","root","protocol","vtd","site","pty.exit");
                    terminal.externalProcessExited(exitCode);
                }
                public void onResnapshotNeeded(int evtGen,String reason){
                    scheduleVtdResnapshot(evtGen,reason);
                }
                public void onInputRejected(int evtGen,String message){
                    if(detached||evtGen!=attachGen)return;
                    String display=(message==null||message.isEmpty())
                        ?com.termux.terminal.LumaLang.tr("终端输入缓冲区已满，本次输入未写入","Terminal input buffer is full; input was not written")
                        :message;
                    if(listener!=null)listener.onBackendError(display);
                }
                public void onError(int evtGen,String message){
                    if(detached||evtGen!=attachGen)return;
                    opening=false;ready=false;
                    cancelEmulatorHydration();
                    if(vtdAttachment!=null){vtdAttachment.releaseUiPipe();vtdAttachment.close();vtdAttachment=null;}
                    if(alive&&isVtdEndpointConnected())scheduleVtdResnapshot(evtGen,"stream_error");
                    else if(listener!=null)listener.onBackendError(message);
                }
            });
        }
        void attach(){
            if(engineKind==ENGINE_V4){attachVtd();return;}
            if(!started||!created||opening||ready||detached)return;
            try{if(modeStore==null)modeStore=new TerminalModeStore(getFilesDir(),id);}
            catch(java.io.IOException e){backendError=e.getMessage();if(listener!=null)listener.onBackendError(backendError);return;}
            opening=true;
            backend.openPty(id,modeStore,new RootBackend.PtyListener(){
                public void onPty(DirectPty pty,org.json.JSONObject info){
                    opening=false;
                    if(detached||windows.get(id)!=RemoteWindow.this){if(pty!=null)pty.release();return;}
                    try{
                        org.json.JSONObject entry=info.getJSONObject("window");
                        alive=entry.optBoolean("running");
                        int keeperCaps=info.optInt("modeStateCaps",0);
                        keeperKeyboardTracking=(keeperCaps&2)!=0;
                        boolean reattached=info.optBoolean("reattached");
                        TerminalModeStore.Checkpoint saved=modeStore.load();
                        keyboardConfident=false;
                        String keyboardReason;
                        if(saved.modes!=null){
                            int partial=saved.keyboard!=null&&saved.keyboard.length>20?(saved.keyboard[20]&0xff):0;
                            terminal.getEmulator().restoreModeState(saved.modes,partial);
                            terminal.restoreCommandState(saved.modes[70]);
                            if(saved.keyboard==null){
                                keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_UNAVAILABLE;
                                keyboardReason=saved.orphan?"no-bound-annex(orphan)":"no-bound-annex";
                            }else if(terminal.getEmulator().restoreKeyboardState(saved.keyboard)==0){
                                if(reattached&&saved.confident&&keeperKeyboardTracking){
                                    keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_FULL;
                                    keyboardReason="bound+confident+keeper";
                                    keyboardConfident=true;
                                }else{
                                    keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_STALE;
                                    keyboardReason=!reattached?"first-lease-bound"
                                        :!saved.confident?"unconfident":"legacy-keeper";
                                }
                            }else{
                                keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_UNAVAILABLE;
                                keyboardReason="native-restore-failed";
                            }
                        }else if(!reattached&&saved.empty){
                            keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_FRESH;
                            keyboardConfident=true;
                            keyboardReason="empty-start";
                        }else{
                            keyboardRestoreStatus=TerminalEmulator.KEYBOARD_RESTORE_UNAVAILABLE;
                            keyboardConfident=false;
                            keyboardReason=reattached
                                ? (saved.orphan?"no-checkpoint(orphan)":"no-checkpoint")
                                : (saved.orphan?"residue-annex":"residue-no-v1");
                        }
                        terminal.getEmulator().setKeyboardRestoreState(keyboardRestoreStatus,keeperKeyboardTracking);
                        android.util.Log.i("UbuntuGlass","Keyboard restore="+keyboardStatusName(keyboardRestoreStatus)
                            +" reason="+keyboardReason+" keeperTracking="+keeperKeyboardTracking);
                        terminal.getEmulator().setModeChangeListener(RemoteWindow.this::checkpointModes);
                        checkpointModes();
                        rememberEngine(id,TerminalEngines.GHOSTTY);
                        if(pty!=null){
                            terminal.attachExternalPty(entry.getInt("pid"),pty.input,pty.output,pty::release);
                            ready=alive;
                            diagEmit("terminal","pty.attached", "phase","attached","result","ok","session",id,"mode","root","protocol","legacy-json","site","pty.attach");
                            if(reattached)diagEmit("terminal","pty.reconnected", "phase","reconnected","result","ok","session",id,"mode","root","protocol","legacy-json","site","pty.attach");
                            if(ready){
                                resize(cols,rows,cw,ch);
                                if(info.optBoolean("reattached"))repaint.start(cols,rows,cw,ch);
                            }
                        }
                        if(!alive){
                            int exitCode=entry.optInt("exit",0);
                            diagUrgent("terminal","pty.exit", "phase","exit","result","exited","exitCode",exitCode,"session",id,"mode","root","protocol","legacy-json","site","pty.exit");
                            terminal.externalProcessExited(exitCode);
                        }
                    }catch(org.json.JSONException|IllegalStateException|IllegalArgumentException e){
                        if(pty!=null)pty.release();
                        if(listener!=null)listener.onBackendError(e.getMessage());
                    }
                }
                public void onError(String message){
                    opening=false;backendError=message;
                    if(listener!=null&&!detached)listener.onBackendError(message);
                }
            });
        }
        public void start(TerminalSession terminal,int columns,int lines,int width,int height){
            started=true;cols=columns;rows=lines;cw=width;ch=height;
            if(!created&&!createSent){
                createSent=true;
                diagUrgent("terminal","pty.create", "phase","requested","session",id,"mode","root","protocol",engineKind==ENGINE_V4?"vtd":"legacy-json","site","pty.create");
                String script=startupScript!=null?startupScript:RootShellIntegration.startupScript(getCacheDir(),getApplicationInfo().uid);
                try{
                    if(engineKind==ENGINE_V4&&vtdBackend!=null){
                        org.json.JSONObject body=new org.json.JSONObject().put("id",id)
                            .put("name",terminal.mSessionName).put("script",script)
                            .put("pixelWidth",terminal.getPtyPixelWidth())
                            .put("size",new org.json.JSONArray().put(cols).put(rows).put(cw).put(ch));
                        org.json.JSONObject app=currentAppearance();
                        if(app!=null)body.put("appearance",app);
                        vtdBackend.sendControl(vtdEndpoint,VtdBackend.FRAME_CREATE,body);
                    }else{
                        backend.send(new org.json.JSONObject().put("op","create").put("id",id)
                            .put("name",terminal.mSessionName).put("script",script)
                            .put("pixelWidth",terminal.getPtyPixelWidth())
                            .put("size",new org.json.JSONArray().put(cols).put(rows).put(cw).put(ch)));
                    }
                }catch(org.json.JSONException e){throw new IllegalStateException(e);}
            }else attach();
        }
        public void resize(int columns,int lines,int width,int height){
            if(engineKind==ENGINE_V4){
                cols=columns;rows=lines;cw=width;ch=height;
                if(!ready||vtdAttachment==null||detached)return;
                if(cols==serverCols&&rows==serverRows&&cw==serverCw&&ch==serverCh)return;
                TerminalEmulator emu=terminal.getEmulator();
                if(emu instanceof io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator
                    &&((io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator)emu).isHydratingHistory()){
                    if(cols!=serverCols)scheduleVtdResnapshot(attachGen,"rotate_during_hydration");
                    else pendingResizeAfterHydration=true;
                    return;
                }
                vtdAttachment.sendResize(cols,rows,cw,ch,terminal.getPtyPixelWidth());
                return;
            }
            if(columns==cols&&lines==rows&&width==cw&&height==ch&&repaint.isActive())return;
            repaint.cancel();cols=columns;rows=lines;cw=width;ch=height;
            sendSize(cols,rows,cw,ch);
        }
        void sendSize(int columns,int lines,int width,int height){
            if(engineKind==ENGINE_V4){
                if(vtdConnected&&ready&&!detached&&vtdAttachment!=null)vtdAttachment.sendResize(columns,lines,width,height,terminal.getPtyPixelWidth());
                return;
            }
            if(backendConnected&&ready&&!detached&&backend!=null){
                try{
                    backend.send(new org.json.JSONObject().put("op","resize").put("id",id)
                        .put("pixelWidth",terminal.getPtyPixelWidth())
                        .put("size",new org.json.JSONArray().put(columns).put(lines).put(width).put(height)));
                }catch(org.json.JSONException e){throw new IllegalStateException(e);}
            }
        }
        public void closeWindow(){repaint.cancel();sendWindowControl(this,"close",null,null);}
        public void detach(){
            flushScrollState();
            if(audioController!=null)audioController.closeSession(terminal);
            diagEmit("terminal","pty.detach", "phase","detach","reason","close","session",id,"mode","root","site","pty.detach");
            repaintHandler.removeCallbacks(vtdResnapTask);
            repaint.cancel();detached=true;ready=false;
            attachGen++;
            cancelEmulatorHydration();
            if(vtdAttachment!=null){vtdAttachment.releaseUiPipe();vtdAttachment.close();vtdAttachment=null;}
            if(terminal.getEmulator()!=null)terminal.getEmulator().setModeChangeListener(null);
            if(modeStore!=null)modeStore.close();
        }
    }
    @Override public IBinder onBind(Intent intent){return binder;}
    @Override public int onStartCommand(Intent intent,int flags,int id){
        if(intent!=null&&AgentWindowRequest.ACTION_CLOSE_CLAUDE.equals(intent.getAction())){
            AgentWindowRequest request=AgentWindowRequest.parseClose(intent.getStringExtra(AgentWindowRequest.EXTRA_SESSION));
            if(request!=null)closeClaudeWindow(request);
            else android.util.Log.w("UbuntuGlass","Ignored malformed Claude close request");
        }else if(intent!=null&&AgentWindowRequest.ACTION_OPEN_CLAUDE.equals(intent.getAction())){
            AgentWindowRequest request=AgentWindowRequest.parse(
                intent.getStringExtra(AgentWindowRequest.EXTRA_SESSION),intent.getStringExtra(AgentWindowRequest.EXTRA_TITLE));
            if(request==null)android.util.Log.w("UbuntuGlass","Ignored malformed Claude window request");
            else requestClaudeWindow(request);
        }
        return START_NOT_STICKY;
    }
    @Override public void onDestroy(){
        flushViewportScrollStates();
        listeners.clear();
        foregroundSessions.clear();
        if(audioController!=null){audioController.shutdown();audioController=null;}
        if(vtdBackend!=null)vtdBackend.close();
        if(backend!=null)backend.close();
        for(TerminalSession window:new ArrayList<>(sessions))window.detachExternalPty();
        windows.clear();pendingCloses.clear();pendingClaudeWindows.clear();checkingClaudeWindows.clear();
        sessions.clear();
        session=null;
        super.onDestroy();
    }
    private static String clampClipboardText(CharSequence input){
        if(input==null)return "";
        int len=input.length();
        if(len<=MAX_CLIPBOARD_CHARS)return input.toString();
        int end=MAX_CLIPBOARD_CHARS;
        if(end>0 && Character.isHighSurrogate(input.charAt(end-1)))end--;
        return input.subSequence(0,end).toString();
    }
    private String readBoundedClipboardUri(android.net.Uri uri){
        try(android.content.res.AssetFileDescriptor afd=getContentResolver().openTypedAssetFileDescriptor(uri,"text/*",null)){
            if(afd==null)return null;
            try(java.io.Reader reader=new java.io.InputStreamReader(afd.createInputStream(),java.nio.charset.StandardCharsets.UTF_8)){
                StringBuilder out=new StringBuilder();
                char[] buf=new char[8192];
                int n;
                while(out.length()<MAX_CLIPBOARD_CHARS && (n=reader.read(buf,0,Math.min(buf.length,MAX_CLIPBOARD_CHARS-out.length())))!=-1){
                    out.append(buf,0,n);
                }
                if(out.length()>0 && Character.isHighSurrogate(out.charAt(out.length()-1)))out.setLength(out.length()-1);
                return out.toString();
            }
        }catch(Exception ignored){
            return null;
        }
    }
    private final class Client extends LogCallbacks implements TerminalSessionClient {
        public void onEmulatorError(TerminalSession s,String message){backendError=message;if(listener!=null)listener.onBackendError(message);}
        public void onInputBufferFull(TerminalSession s,int rejectedBytes){if(listener!=null)listener.onBackendError(com.termux.terminal.LumaLang.tr("终端输入缓冲区已满，本次输入未写入","Terminal input buffer is full; input was not written"));}
        public void onTextChanged(TerminalSession s){RemoteWindow window=find(s);if(window!=null)window.repaint.output();if(listener!=null && sessions.contains(s))listener.onScreenChanged(s);}
        public void onTitleChanged(TerminalSession s){if(listener!=null && sessions.contains(s))listener.onSessionStateChanged(s);}
        public void onOrientationRequest(TerminalSession s,int mode){if(listener!=null&&sessions.contains(s))listener.onOrientationRequest(s,mode);}
        public void onRawTouchModeChanged(TerminalSession s,boolean active){if(listener!=null&&sessions.contains(s))listener.onRawTouchModeChanged(s,active);}
        public void onHapticRequest(TerminalSession s,int durationMs,int strength,int preset){if(listener!=null&&sessions.contains(s))listener.onHapticRequest(s,durationMs,strength,preset);}
        public void onScaleRequest(TerminalSession s,int targetCols,int stepPixels){if(listener!=null&&sessions.contains(s))listener.onScaleRequest(s,targetCols,stepPixels);}
        public void onImmersiveRequest(TerminalSession s,boolean portraitImmersive){if(listener!=null&&sessions.contains(s))listener.onImmersiveRequest(s,portraitImmersive);}
        public void onAudioPacket(TerminalSession s,byte[] packet){if(audioController!=null&&s!=null&&packet!=null&&sessions.contains(s))audioController.handlePacket(s,packet);}
        public void onCommandStateChanged(TerminalSession s){RemoteWindow window=find(s);if(window!=null)window.checkpointModes();if(listener!=null && sessions.contains(s))listener.onSessionStateChanged(s);}
        public void onSessionFinished(TerminalSession s){if(listener!=null && sessions.contains(s))listener.onSessionStateChanged(s);}
        public void onColorsChanged(TerminalSession s){if(listener!=null && sessions.contains(s))listener.onColorsChanged(s);}
        public void onTerminalCursorStateChange(boolean b){if(listener!=null)listener.onCursorChanged();}
        public void setTerminalShellPid(TerminalSession s,int pid){android.util.Log.i("UbuntuGlass","PTY shell pid="+pid);}
        public Integer getTerminalCursorStyle(){return 0;}
        public void onBell(TerminalSession s){}
        public void onCopyTextToClipboard(TerminalSession s,String text){
            if(text==null || !canCopyToClipboard(s))return;
            ClipboardManager cm=getSystemService(ClipboardManager.class);
            if(cm==null)return;
            try{
                cm.setPrimaryClip(ClipData.newPlainText("Terminal",clampClipboardText(text)));
            }catch(RuntimeException ignored){}
        }
        public void onPasteTextFromClipboard(TerminalSession s){
            if(s==null || s.getEmulator()==null)return;
            ClipboardManager cm=getSystemService(ClipboardManager.class);
            if(cm==null || !cm.hasPrimaryClip())return;
            ClipData clip;
            try{clip=cm.getPrimaryClip();}catch(RuntimeException ignored){return;}
            if(clip==null || clip.getItemCount()==0)return;
            ClipData.Item item=clip.getItemAt(0);
            if(item==null)return;
            CharSequence raw=item.getText();
            String pasted=null;
            if(raw!=null){
                pasted=clampClipboardText(raw);
            }else if(item.getUri()!=null){
                pasted=readBoundedClipboardUri(item.getUri());
            }else{
                Intent intent=item.getIntent();
                if(intent!=null)pasted=clampClipboardText(intent.toUri(Intent.URI_INTENT_SCHEME));
            }
            if(pasted!=null && !pasted.isEmpty() && s.getEmulator()!=null)s.getEmulator().paste(pasted);
        }
    }
}
