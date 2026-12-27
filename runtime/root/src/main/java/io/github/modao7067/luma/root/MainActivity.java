package io.github.modao7067.luma.root;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import com.termux.terminal.*;
import com.termux.view.*;
import io.github.modao7067.luma.root.keys.*;
import java.io.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

public final class MainActivity extends Activity {
    private TerminalView terminal;
    private CursorTrailView cursorTrail;
    private TerminalHeader terminalHeader;
    private LumaUi.PhoneChrome phoneChrome;
    private LumaHapticsEngine hapticsEngine;
    private final Map<TerminalSession, Integer> sessionScaleOverrides = new HashMap<>();
    private final Map<TerminalSession, Integer> sessionScaleTargetCols = new HashMap<>();

    private int effectiveFontPixels(TerminalSession session) {
        Integer override = session == null ? null : sessionScaleOverrides.get(session);
        if (override != null && override > 0) return override;
        return TerminalFontSize.pixels(fontSize, getResources().getDisplayMetrics().density);
    }

    private void applySessionScale(TerminalSession session, int targetCols, int stepPixels) {
        if (session == null) return;
        float density = getResources().getDisplayMetrics().density;
        TerminalView view = terminalViews.get(session);
        if (view == null && session == displayedSession()) view = terminal;
        if (targetCols == 0 && stepPixels == 0) {
            sessionScaleOverrides.remove(session);
            sessionScaleTargetCols.remove(session);
            if (view != null) view.setTextSize(TerminalFontSize.pixels(fontSize, density));
            return;
        }
        int nextPx;
        if (targetCols > 0) {
            sessionScaleTargetCols.put(session, targetCols);
            int width = view != null && view.getWidth() > 0 ? view.getWidth() : getResources().getDisplayMetrics().widthPixels;
            nextPx = TerminalFontSize.pixelsForColumns(width, targetCols, density);
        } else {
            sessionScaleTargetCols.remove(session);
            int curPx = view != null ? view.getTextSize() : effectiveFontPixels(session);
            nextPx = TerminalFontSize.stepPixels(curPx, stepPixels, density);
        }
        sessionScaleOverrides.put(session, nextPx);
        if (view != null) view.setTextSize(nextPx);
    }

    private void resyncTargetColumnScales() {
        if (sessionScaleTargetCols.isEmpty()) return;
        float density = getResources().getDisplayMetrics().density;
        int fallbackWidth = getResources().getDisplayMetrics().widthPixels;
        for (Map.Entry<TerminalSession, Integer> entry : sessionScaleTargetCols.entrySet()) {
            TerminalSession s = entry.getKey();
            Integer cols = entry.getValue();
            if (s == null || cols == null || cols <= 0) continue;
            TerminalView view = terminalViews.get(s);
            int width = view != null && view.getWidth() > 0 ? view.getWidth() : fallbackWidth;
            int px = TerminalFontSize.pixelsForColumns(width, cols, density);
            sessionScaleOverrides.put(s, px);
            if (view != null) view.setTextSize(px);
        }
    }

    private void syncDisplayFrameRate() {
        Display display = getDisplay();
        if (display == null) return;
        Display.Mode current = display.getMode();
        if (current == null) return;
        Display.Mode best = current;
        Display.Mode[] modes = display.getSupportedModes();
        if (modes != null) {
            for (Display.Mode mode : modes) {
                if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                    && mode.getPhysicalHeight() == current.getPhysicalHeight()
                    && mode.getRefreshRate() > best.getRefreshRate()) {
                    best = mode;
                }
            }
        }
        float rate = best.getRefreshRate();
        if (!Float.isFinite(rate) || rate <= 0f) rate = 60f;
        terminalFrameRate = rate;
        Window window = getWindow();
        if (window != null) {
            WindowManager.LayoutParams attributes = window.getAttributes();
            if (attributes != null && (attributes.preferredDisplayModeId != best.getModeId()
                    || attributes.preferredRefreshRate != terminalFrameRate)) {
                WindowManager.LayoutParams copy = new WindowManager.LayoutParams();
                copy.copyFrom(attributes);
                copy.preferredDisplayModeId = best.getModeId();
                copy.preferredRefreshRate = terminalFrameRate;
                window.setAttributes(copy);
            }
        }
        if (cursorTrail != null) cursorTrail.setTargetFrameRate(terminalFrameRate);
        if (Build.VERSION.SDK_INT >= 35) {
            if (terminal != null) terminal.setRequestedFrameRate(terminalFrameRate);
            for (TerminalView view : terminalViews.values()) {
                if (view != null && view != terminal) view.setRequestedFrameRate(terminalFrameRate);
            }
        }
    }

    private void syncSystemChrome() {
        if (phoneChrome != null) phoneChrome.sync(this, getResources().getConfiguration());
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration config) {
        super.onConfigurationChanged(config);
        syncDisplayFrameRate();
        if (phoneChrome != null) phoneChrome.sync(this, config);
        if (prefs != null) applyAppearance();
        if (terminalArea != null) terminalArea.post(this::resyncTargetColumnScales);
    }

    @Override public void onMultiWindowModeChanged(boolean multi, android.content.res.Configuration config) {
        super.onMultiWindowModeChanged(multi, config);
        syncDisplayFrameRate();
        if (phoneChrome != null) phoneChrome.sync(this, config != null ? config : getResources().getConfiguration());
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) syncSystemChrome();
    }

    private TerminalLinkOpener linkOpener;
    private final LinkedHashMap<TerminalSession, TerminalView> terminalViews = new LinkedHashMap<>();
    private boolean resumed;
    private ShellService service;
    private boolean bound;
    private ImageView wallpaper;
    private boolean wallpaperLoaded;
    private View tint;
    private FrameLayout terminalArea;
    private WindowGridOverlay windowOverlay;
    private int terminalBackdropColor = Color.TRANSPARENT;
    private TextView title;
    private boolean statusPending;
    private final java.util.concurrent.ExecutorService wallpaperWorker = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r,"LumaRootWallpaper"); t.setDaemon(true); return t;
    });
    private final Object wallpaperLock = new Object();
    private volatile int wallpaperGeneration;
    private TerminalKeyBar keyBar;
    private SharedPreferences prefs;
    private float fontSize;
    private boolean backdropPending;
    private LumaUi.Sheet activeSheet;
    private final TerminalPaste.Pending pendingPaste = new TerminalPaste.Pending();
    private float terminalFrameRate = 60f;
    private ManagedTerminalRequest managedTerminalRequest;
    private boolean terminalClosing;
    private boolean programStarted;
    private android.window.OnBackInvokedCallback backCallback;
    private final String foregroundToken = java.util.UUID.randomUUID().toString();
    private boolean activityStarted;
    private final Handler foregroundHandler = new Handler(Looper.getMainLooper());
    private final Runnable foregroundHeartbeat = new Runnable() {
        public void run() {
            if (activityStarted && isSessionTerminal() && !terminalClosing && !isFinishing()) {
                ForegroundTerminalTracker.record(MainActivity.this, foregroundToken, managedTerminalRequest);
                foregroundHandler.postDelayed(this, 60_000L);
            }
        }
    };
    private void syncForegroundTerminal() {
        foregroundHandler.removeCallbacks(foregroundHeartbeat);
        if (activityStarted && isSessionTerminal() && !terminalClosing && !isFinishing()) {
            ForegroundTerminalTracker.record(this, foregroundToken, managedTerminalRequest);
            foregroundHandler.postDelayed(foregroundHeartbeat, 60_000L);
        } else {
            ForegroundTerminalTracker.clear(this, foregroundToken);
        }
    }
    private void syncClipboardForeground() {
        if (service == null) return;
        service.setForegroundSession(MainActivity.this, resumed ? displayedSession() : null);
    }
    private boolean managedWorkspace(){return getResources().getBoolean(R.bool.root_gui_managed);}
    private boolean isSessionTerminal(){return managedWorkspace()&&managedTerminalRequest!=null&&managedTerminalRequest.isSessionTerminal();}
    private boolean isProgramTerminal(){return managedWorkspace()&&managedTerminalRequest!=null&&managedTerminalRequest.isProgramTerminal();}
    private boolean isDedicatedTerminal(){return managedWorkspace()&&managedTerminalRequest!=null&&managedTerminalRequest.isDedicatedTerminal();}
    private void updateDomainControls(){
        if(terminalHeader!=null)terminalHeader.setSessionLocked(isDedicatedTerminal());
        if(keyBar!=null)keyBar.setWindowsLocked(isDedicatedTerminal());
    }

    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((ShellService.LocalBinder) binder).get();
            if (!service.hasAudioController()) service.ensureAudioController(new LumaAudioEngine());
            service.registerListener(MainActivity.this, new ShellService.Listener() {
                public void onOrientationRequest(TerminalSession session, int mode) {
                    if (resumed && session == displayedSession()) LumaUi.requestOrientation(MainActivity.this, mode);
                }
                public void onRawTouchModeChanged(TerminalSession session, boolean active) {
                    TerminalView view = terminalViews.get(session);
                    if (view != null) view.onRawTouchModeChanged(active);
                }
                public void onHapticRequest(TerminalSession session, int durationMs, int strength, int preset) {
                    if (resumed && session == displayedSession() && hapticsEngine != null) {
                        hapticsEngine.trigger(terminal, durationMs, strength, preset);
                    }
                }
                public void onScaleRequest(TerminalSession session, int targetCols, int stepPixels) {
                    applySessionScale(session, targetCols, stepPixels);
                }
                public void onScreenChanged(TerminalSession session) {
                    TerminalView view = terminalViews.get(session);
                    if (view != null) view.onScreenUpdated();
                    if (terminalHeader != null) terminalHeader.onSessionOutput(session);
                    if (windowOverlay != null) windowOverlay.onSessionOutput(session);
                    if (keyBar != null) keyBar.onScreenUpdated(session);
                    if (session == displayedSession()) scheduleBackdropUpdate();
                }
                public void onColorsChanged(TerminalSession session) {
                    TerminalView view = terminalViews.get(session);
                    if (view != null) view.invalidate();
                    if (windowOverlay != null) windowOverlay.onSessionOutput(session);
                    if (session == displayedSession()) scheduleBackdropUpdate();
                }
                public void onCursorChanged() {
                    if (terminal != null) {
                        terminal.syncCursorTrail();
                        terminal.invalidate();
                    }
                    if (cursorTrail != null && cursorTrail.isTrailEnabled()) cursorTrail.invalidate();
                    if (keyBar != null) keyBar.onScreenUpdated(displayedSession());
                }
                public void onSessionStateChanged(TerminalSession session) {
                    if (isProgramTerminal() && session == displayedSession() && !session.isRunning() && !terminalClosing && !isFinishing()) {
                        leaveTerminal();
                        return;
                    }
                    scheduleStatusUpdate();
                }
                public void onWindowsChanged() {
                    dismissActiveSheet();
                    for(TerminalSession old:new java.util.ArrayList<>(terminalViews.keySet())){
                        if(!service.getSessions().contains(old)){
                            sessionScaleOverrides.remove(old);
                            sessionScaleTargetCols.remove(old);
                            TerminalView view=terminalViews.remove(old);
                            view.setCursorTrailView(null);
                            view.setTerminalCursorBlinkerState(false,true);terminalArea.removeView(view);
                        }
                    }
                    if(isProgramTerminal()&&programStarted&&displayedSession()==null&&!terminalClosing&&!isFinishing()){
                        leaveTerminal();
                        return;
                    }
                    if(displayedSession()==null){openManagedTerminalIfReady();selectWindow(service.session);}
                    warmSessionsForPreview();
                    updateTitle();
                }
                public void onBackendError(String message) {
                    if (!isFinishing()) terminalClosing = false;
                    Toast.makeText(MainActivity.this,message,Toast.LENGTH_LONG).show();
                    scheduleStatusUpdate();
                }
            });
            openManagedTerminalIfReady();
            if(displayedSession()==null)selectWindow(service.session);
            syncClipboardForeground();
            if(service.backendError!=null)Toast.makeText(MainActivity.this,service.backendError,Toast.LENGTH_LONG).show();
        }
        public void onServiceDisconnected(ComponentName name) { service = null; }
    };

    private void takeManagedTerminalRequest(Intent intent){
        try {ManagedTerminalRequest request=ManagedTerminalRequest.take(this,intent,"root");if(request!=null)managedTerminalRequest=request;}
        catch(java.io.IOException error){Toast.makeText(this,error.getMessage(),Toast.LENGTH_LONG).show();if(managedWorkspace()){terminalClosing=true;finish();}}
    }
    private void openManagedTerminalIfReady(){
        if(service==null||terminalClosing)return;
        TerminalSession displayed=displayedSession();
        if(managedWorkspace()&&displayed!=null&&service.allowsSelection(managedTerminalRequest,displayed)&&terminal.getVisibility()==View.VISIBLE)return;
        if(!managedWorkspace()&&managedTerminalRequest==null)return;
        try {
            if(isProgramTerminal()&&programStarted){
                if(!service.isBackendConnected())return;
                TerminalSession existing=null;
                for(TerminalSession candidate:service.getSessions()){
                    if(service.allowsSelection(managedTerminalRequest,candidate)){existing=candidate;break;}
                }
                if(existing==null||!existing.isRunning()){leaveTerminal();return;}
                selectWindow(existing);
                updateDomainControls();
                syncForegroundTerminal();
                return;
            }
            TerminalSession opened=managedTerminalRequest==null?service.openOrdinarySession(null):service.openManagedSession(managedTerminalRequest);
            if(opened!=null){
                if(isProgramTerminal()){
                    programStarted=true;
                    if(!opened.isRunning()){leaveTerminal();return;}
                }
                if(!managedWorkspace())managedTerminalRequest=null;
                selectWindow(opened);
            }
            updateDomainControls();
            syncForegroundTerminal();
        }catch(IllegalStateException error){
            Toast.makeText(this,error.getMessage(),Toast.LENGTH_LONG).show();
            if(managedWorkspace()){terminalClosing=true;leaveTerminal();}else managedTerminalRequest=null;
        }
    }
    @Override protected void onSaveInstanceState(Bundle state){
        if(managedTerminalRequest!=null)state.putString("lumaManagedTerminal",managedTerminalRequest.save());
        state.putBoolean("lumaProgramStarted",programStarted);
        super.onSaveInstanceState(state);
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);setIntent(intent);
        dismissActiveSheet();pendingPaste.cancel();
        hideKeyboard();
        if(managedWorkspace()){managedTerminalRequest=null;terminalClosing=false;programStarted=false;if(terminal!=null)terminal.setVisibility(View.GONE);}
        takeManagedTerminalRequest(intent);updateDomainControls();
        syncForegroundTerminal();
        openManagedTerminalIfReady();if(service!=null)selectWindow(service.session);
    }

    private int dp(float n) {
        return LumaUi.dp(this, n);
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        if(Build.VERSION.SDK_INT>=33){backCallback=this::handleTerminalBack;getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);}
        if(state!=null)try{
            managedTerminalRequest=ManagedTerminalRequest.restore(state.getString("lumaManagedTerminal"),"root");
            programStarted=state.getBoolean("lumaProgramStarted",false);
        }
        catch(java.io.IOException error){Toast.makeText(this,error.getMessage(),Toast.LENGTH_LONG).show();if(managedWorkspace()){finish();return;}}
        takeManagedTerminalRequest(getIntent());
        if(isFinishing())return;
        hapticsEngine = new LumaHapticsEngine(this);
        BundledTerminalFonts.initialize(getAssets());
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        syncDisplayFrameRate();
        prefs = getSharedPreferences(getString(R.string.root_appearance_preferences), MODE_PRIVATE);
        fontSize = TerminalFontSize.clamp(prefs.getFloat("font", TerminalFontSize.DEFAULT),
                getResources().getDisplayMetrics().density);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(LumaUi.BG_BASE);
        FrameLayout mainLayer = new FrameLayout(this);
        root.addView(mainLayer, new FrameLayout.LayoutParams(-1, -1));
        if(!managedWorkspace()){
            wallpaper = new ImageView(this);
            wallpaper.setScaleType(ImageView.ScaleType.CENTER_CROP);
            mainLayer.addView(wallpaper, new FrameLayout.LayoutParams(-1, -1));
            tint = new View(this);
            mainLayer.addView(tint, new FrameLayout.LayoutParams(-1, -1));
        }

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        mainLayer.addView(content, new FrameLayout.LayoutParams(-1, -1));
        TerminalHeader header=new TerminalHeader(this,managedWorkspace());terminalHeader=header;
        title=header.title;
        if(header.back!=null)header.back.setOnClickListener(v->handleTerminalBack());
        title.setOnClickListener(v->showWindows());
        title.setOnLongClickListener(v->{
            if(!isDedicatedTerminal()&&displayedSession()!=null){LumaHapticsPrefs.performIfEnabled(v,HapticFeedbackConstants.LONG_PRESS);renameWindow(displayedSession());}
            return true;
        });
        header.newWindow.setOnClickListener(v->{
            if(isDedicatedTerminal()||service==null)return;
            if(!service.isBackendConnected()){showWindows();return;}
            TerminalSession created=service.createSession();
            if(created!=null)selectWindow(created);
        });
        header.setTabActions(new TerminalHeader.TabActions(){
            public void select(TerminalSession session){selectWindow(session);}
            public void reselect(TerminalSession session){windowActions(session);}
            public void manage(TerminalSession session){windowActions(session);}
        });
        header.setOfflineAction(v->showWindows());
        if(header.settings!=null)header.settings.setOnClickListener(v->settings());
        updateDomainControls();

        content.addView(header, new LinearLayout.LayoutParams(-1, dp(30)));

        terminal = createTerminalView();
        WindowSwipeLayout swipeArea = new WindowSwipeLayout(this);
        swipeArea.setListener(new WindowSwipeLayout.Listener() {
            public boolean canSwipe() {
                return !isDedicatedTerminal() && terminal != null && !terminal.isSelectingText()
                    && !terminal.isRawTouchActive()
                    && (linkOpener == null || !linkOpener.isShowing()) && swipeWindows().size() > 1;
            }
            public boolean hasNeighbor(int direction) { return neighborWindow(direction) != null; }
            public void swipe(int direction) {
                TerminalSession next = neighborWindow(direction);
                if (next != null) selectWindow(next);
            }
        });
        terminalArea = swipeArea;
        terminalArea.setPadding(0, 0, 0, 0);
        terminalArea.addView(terminal, new FrameLayout.LayoutParams(-1, -1));
        cursorTrail = new CursorTrailView(this);
        cursorTrail.setTargetFrameRate(terminalFrameRate);
        cursorTrail.setTrailEnabled(TerminalCursorTrailPrefs.isEnabled(this));
        cursorTrail.setActive(false);
        terminalArea.addView(cursorTrail, new FrameLayout.LayoutParams(-1, -1));
        terminal.setCursorTrailView(cursorTrail);
        content.addView(terminalArea, new LinearLayout.LayoutParams(-1, 0, 1f));

        keyBar = new TerminalKeyBar(this, mainLayer, isDedicatedTerminal(), new TerminalKeyBar.Host() {
            public TerminalView terminal() { return terminal; }
            public TerminalSession session() { return displayedSession(); }
            public boolean previewShowing() { return linkOpener != null && linkOpener.isShowing(); }
            public void showWindows() { MainActivity.this.showWindows(); }
            public void toggleKeyboard() { MainActivity.this.toggleKeyboard(); }
        });
        content.addView(keyBar.view(), keyBar.layoutParams());

        windowOverlay = new WindowGridOverlay(this, mainLayer, new WindowGridOverlay.Actions() {
            public void select(TerminalSession session) { selectWindow(session); }
            public void create() {
                if (service == null) return;
                if (!service.isBackendConnected()) { service.retryBackend(); return; }
                windowOverlay.hide(() -> {
                    TerminalSession created = service.createSession();
                    if (created != null) selectWindow(created);
                });
            }
            public void close(TerminalSession session) { confirmCloseWindow(session); }
            public void rename(TerminalSession session) { renameWindow(session); }
            public void reconnect(TerminalSession session) { reconnectWindow(session); }
            public void retryBackend() {
                if (service == null) return;
                Toast.makeText(MainActivity.this, com.termux.terminal.LumaLang.tr("正在重新连接 Ubuntu 后端…", "Reconnecting to Ubuntu backend…"), Toast.LENGTH_SHORT).show();
                service.retryBackend();
            }
        });
        windowOverlay.setOnClosed(() -> {
            if ((activeSheet == null || !activeSheet.dialog.isShowing()) && terminal != null) terminal.requestFocus();
        });
        root.addView(windowOverlay, new FrameLayout.LayoutParams(-1, -1));

        phoneChrome = new LumaUi.PhoneChrome(getWindow().getAttributes(), content, terminalHeader, keyBar.view(), keyBar::syncPreference);
        setContentView(root);
        syncSystemChrome();
        applyAppearance();
        loadWallpaper();
        root.post(() -> {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        });
        Intent intent = new Intent(this, ShellService.class);
        startService(intent);
        bound = bindService(intent, connection, BIND_AUTO_CREATE);
        terminal.requestFocus();
    }

    private TerminalView createTerminalView() {
        TerminalView view = new TerminalView(this, null);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setTerminalViewClient(new ViewClient(view));
        view.setTextSize(TerminalFontSize.pixels(fontSize, getResources().getDisplayMetrics().density));
        view.setTypeface(BundledTerminalFonts.typeface());
        view.setForceBlockCursor(true);
        view.setBackgroundColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 35) {
            view.setRequestedFrameRate(terminalFrameRate);
        }
        return view;
    }

    private TerminalSession displayedSession() {
        if(service==null)return null;
        TerminalSession current=terminal==null?null:terminal.getCurrentSession();
        return current!=null&&service.getSessions().contains(current)?current:null;
    }

    private void selectWindow(TerminalSession session) {
        if (service == null || session == null || (managedWorkspace()&&!service.allowsSelection(managedTerminalRequest,session))) return;
        if (hapticsEngine != null) hapticsEngine.cancel();
        pendingPaste.selectionChanged(session);
        if (keyBar != null) keyBar.onSessionChanged();
        if (terminal != null) {
            terminal.stopTextSelectionMode();
            terminal.setCursorTrailView(null);
            terminal.setTerminalCursorBlinkerState(false, true);
            terminal.setVisibility(View.GONE);
        }
        service.flushViewportScrollStates();
        service.selectSession(session);
        TerminalView selected = terminalViews.get(session);
        if (selected == null) {
            if (terminalViews.isEmpty() && terminal != null && terminal.getCurrentSession() == null) {
                selected = terminal;
            } else {
                selected = createTerminalView();
                terminalArea.addView(selected, new FrameLayout.LayoutParams(-1, -1));
                if (cursorTrail != null) cursorTrail.bringToFront();
            }
            terminalViews.put(session, selected);
        }
        terminal = selected;
        terminal.updateAccessibilityState();
        terminal.setVisibility(View.VISIBLE);
        terminal.setTextSize(effectiveFontPixels(session));
        terminal.attachSession(session);
        terminalBackdropColor = Integer.MIN_VALUE;
        terminal.setCursorTrailView(cursorTrail);
        terminal.setTerminalCursorBlinkerState(resumed, true);
        terminal.requestFocus();
        keyBar.resetModifiers();
        getSystemService(InputMethodManager.class).restartInput(terminal);
        updateTerminalBackdrop();
        updateTitle();
        syncClipboardForeground();
    }

    private static String formatWindowTitle(TerminalSession s) {
        if (s == null) return "";
        return s.mSessionName + (s.isRunning() ? "" : com.termux.terminal.LumaLang.tr(" · 已结束", " · Ended"));
    }

    private void dismissActiveSheet() {
        if (keyBar != null) keyBar.view().dismissOverlays();
        if (activeSheet != null) {
            activeSheet.dismiss();
            activeSheet = null;
        }
    }

    private void warmSessionsForPreview() {
        if (service == null || terminal == null) return;
        for (TerminalSession s : swipeWindows()) {
            terminal.warmSession(s);
        }
    }

    private void showWindows() {
        if (isDedicatedTerminal() || service == null || windowOverlay == null) return;
        dismissActiveSheet();
        if (terminal != null && terminal.getRootWindowInsets() != null && terminal.getRootWindowInsets().isVisible(WindowInsets.Type.ime())) {
            WindowInsetsController controller = getWindow() == null ? null : getWindow().getInsetsController();
            if (controller != null) controller.hide(WindowInsets.Type.ime());
        }
        warmSessionsForPreview();
        windowOverlay.show(swipeWindows(), displayedSession(), service.isBackendConnected());
    }

    private void reconnectWindow(TerminalSession window) {
        if (service == null || window == null) return;
        TerminalView oldView = terminalViews.remove(window);
        sessionScaleOverrides.remove(window);
        sessionScaleTargetCols.remove(window);
        if (oldView != null) {
            oldView.setCursorTrailView(null);
            oldView.setTerminalCursorBlinkerState(false, true);
            terminalArea.removeView(oldView);
        }
        service.selectSession(window);
        service.reconnectSession();
        selectWindow(service.session);
    }

    private void windowActions(TerminalSession window) {
        if (isDedicatedTerminal() || service == null || window == null || (managedWorkspace()&&!service.allowsSelection(null,window))) return;
        dismissActiveSheet();
        LumaUi.Sheet sheet = new LumaUi.Sheet(this, window.mSessionName, null);
        sheet.body.addView(LumaUi.menuRow(this, com.termux.terminal.LumaLang.tr("重命名", "Rename"), null, null, false, v -> {
            sheet.dismiss();
            renameWindow(window);
        }));
        if (!window.isRunning()) {
            sheet.body.addView(LumaUi.menuRow(this, com.termux.terminal.LumaLang.tr("重连", "Reconnect"), null, null, false, v -> {
                sheet.dismiss();
                reconnectWindow(window);
            }), LumaUi.vSpace(this, 8));
        }
        sheet.body.addView(LumaUi.menuRow(this, com.termux.terminal.LumaLang.tr("全部窗口", "All windows"), null,
            String.valueOf((managedWorkspace()?service.getOrdinarySessions():service.getSessions()).size()), false, v -> {
            sheet.dismiss();
            showWindows();
        }), LumaUi.vSpace(this, 8));
        TextView close = LumaUi.dangerButton(this, com.termux.terminal.LumaLang.tr("关闭窗口", "Close window"), v -> {
            sheet.dismiss();
            confirmCloseWindow(window);
        });
        sheet.body.addView(close, LumaUi.vSpace(this, 14));
        activeSheet = sheet;
        sheet.show();
    }

    private void renameWindow(TerminalSession target) {
        if (isDedicatedTerminal() || service == null || target == null || (managedWorkspace()&&!service.allowsSelection(null,target))) return;
        dismissActiveSheet();
        LumaUi.Sheet sheet = new LumaUi.Sheet(this, com.termux.terminal.LumaLang.tr("重命名窗口", "Rename window"),
            com.termux.terminal.LumaLang.isZh() ? ("为「" + target.mSessionName + "」设置便于识别的窗口名称") : ("Set a display name for \"" + target.mSessionName + "\""));
        EditText input = LumaUi.inputField(this, target.mSessionName, com.termux.terminal.LumaLang.tr("输入窗口名称", "Enter window name"));
        sheet.body.addView(input, LumaUi.vSpace(this, 2));

        TextView cancelBtn = LumaUi.secondaryButton(this, com.termux.terminal.LumaLang.tr("取消", "Cancel"), v -> sheet.dismiss());
        TextView saveBtn = LumaUi.primaryButton(this, com.termux.terminal.LumaLang.tr("保存", "Save"), v -> {
            String name = input.getText().toString().trim();
            if (!name.isEmpty()) {
                service.renameSession(target,name);
                updateTitle();
            }
            sheet.dismiss();
        });
        sheet.body.addView(LumaUi.buttonRow(this, cancelBtn, saveBtn), LumaUi.vSpace(this, 14));
        activeSheet = sheet;
        sheet.show();
    }

    private void confirmCloseWindow(TerminalSession closing) {
        if (isDedicatedTerminal() || service == null || closing == null || (managedWorkspace()&&!service.allowsSelection(null,closing))) return;
        dismissActiveSheet();
        boolean isLast = service.getSessions().size() == 1;
        boolean lastOrdinary=managedWorkspace()&&service.getOrdinarySessions().size()==1;
        String desc = (com.termux.terminal.LumaLang.isZh()
            ? ("关闭后，「" + closing.mSessionName + "」内的前台进程与终端会话将立即结束。")
            : ("Closing \"" + closing.mSessionName + "\" immediately terminates its foreground processes and terminal session."))
            + (managedWorkspace()&&lastOrdinary
                ? com.termux.terminal.LumaLang.tr("\n关闭后返回会话，其它会话和专属终端继续运行。", "\nReturns to session; other sessions and dedicated terminals keep running.")
                : (!managedWorkspace()&&isLast ? com.termux.terminal.LumaLang.tr("\n这是最后一个窗口，关闭后将一并退出 Luma Root。", "\nThis is the last window; closing it also exits Luma Root.") : ""));
        LumaUi.Sheet sheet = new LumaUi.Sheet(this,
            com.termux.terminal.LumaLang.isZh() ? ("关闭 " + closing.mSessionName + "？") : ("Close " + closing.mSessionName + "?"), desc);
        TextView cancelBtn = LumaUi.secondaryButton(this, com.termux.terminal.LumaLang.tr("保留窗口", "Keep window"), v -> sheet.dismiss());
        TextView closeBtn = LumaUi.dangerButton(this, managedWorkspace()&&lastOrdinary
            ? com.termux.terminal.LumaLang.tr("关闭并返回", "Close & return")
            : (!managedWorkspace()&&isLast ? com.termux.terminal.LumaLang.tr("关闭并退出", "Close & exit") : com.termux.terminal.LumaLang.tr("确认关闭", "Close")), v -> {
            sheet.dismiss();
            terminalClosing=managedWorkspace()&&lastOrdinary;
            service.closeSession(closing,()->{
                TerminalView view = terminalViews.remove(closing);
                sessionScaleOverrides.remove(closing);
                sessionScaleTargetCols.remove(closing);
                if (view != null) {
                    view.stopTextSelectionMode();
                    view.setCursorTrailView(null);
                    view.setTerminalCursorBlinkerState(false, true);
                    terminalArea.removeView(view);
                }
                if (service.session == null || lastOrdinary) {
                    service.unregisterListener(MainActivity.this);
                    if(!managedWorkspace())stopService(new Intent(this, ShellService.class));
                    if(managedWorkspace())leaveTerminal();else finish();
                } else {
                    selectWindow(service.session);
                }
            });
        });
        sheet.body.addView(LumaUi.buttonRow(this, cancelBtn, closeBtn), LumaUi.vSpace(this, 8));
        activeSheet = sheet;
        sheet.show();
    }

    private void scheduleStatusUpdate() {
        if (!resumed || statusPending || title == null) return;
        statusPending = true;
        title.postOnAnimation(() -> { statusPending = false; if (resumed) updateTitle(); });
    }

    private void updateTitle() {
        if (title == null) return;
        TerminalSession current = displayedSession();
        if (current == null) {
            title.setText("");
        } else {
            title.setText(formatWindowTitle(current));
        }
        if (terminalHeader != null) {
            terminalHeader.setBackendConnected(service == null || service.isBackendConnected());
            terminalHeader.showWindows(swipeWindows(), current);
        }
        if (windowOverlay != null && windowOverlay.isShowing()) {
            windowOverlay.update(swipeWindows(), current, service == null || service.isBackendConnected());
        }
    }

    private java.util.List<TerminalSession> swipeWindows() {
        if (service == null) return java.util.Collections.emptyList();
        return new ArrayList<>(managedWorkspace() ? service.getOrdinarySessions() : service.getSessions());
    }

    private TerminalSession neighborWindow(int direction) {
        java.util.List<TerminalSession> windows = swipeWindows();
        int index = windows.indexOf(displayedSession());
        if (index < 0) return null;
        int next = index + direction;
        return next >= 0 && next < windows.size() ? windows.get(next) : null;
    }

    private void updateTerminalBackdrop() {
        int color = displayedSession() == null
            ? Color.TRANSPARENT
            : TerminalBackdrop.color(displayedSession().getEmulator(), terminal.getTopRow());
        if (color != terminalBackdropColor) {
            terminalBackdropColor = color;
            terminalArea.setBackgroundColor(color);
            terminal.setBackgroundColor(color);
        }
    }

    private void scheduleBackdropUpdate() {
        if (backdropPending || !resumed) return;
        backdropPending = true;
        terminalArea.postOnAnimation(() -> {
            backdropPending = false;
            if (resumed) updateTerminalBackdrop();
        });
    }

    private void applyAppearance() {
        if(managedWorkspace()){applyFontSize();return;}
        int opacity = Math.max(0, Math.min(100, prefs.getInt("opacity", 60)));
        int blur = Math.max(0, Math.min(60, prefs.getInt("blur", 24)));
        boolean hasCustomWallpaper = wallpaper != null && wallpaperLoaded && new File(getFilesDir(), "wallpaper").isFile();
        if (tint != null) {
            tint.setBackgroundColor(hasCustomWallpaper ? Color.argb(opacity * 255 / 100, 11, 11, 11) : Color.TRANSPARENT);
        }
        if (wallpaper != null) {
            if (!hasCustomWallpaper || blur == 0) {
                wallpaper.setRenderEffect(null);
                if (wallpaper.getLayerType() != View.LAYER_TYPE_NONE) {
                    wallpaper.setLayerType(View.LAYER_TYPE_NONE, null);
                }
            } else {
                float radius = Math.max(0.01f, (float) dp(blur));
                wallpaper.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP));
                if (wallpaper.getLayerType() != View.LAYER_TYPE_HARDWARE) {
                    wallpaper.setLayerType(View.LAYER_TYPE_HARDWARE, null);
                }
            }
        }
        applyFontSize();
    }

    private void applyFontSize() {
        int pxSize = TerminalFontSize.pixels(fontSize, getResources().getDisplayMetrics().density);
        if (terminal != null) terminal.setTextSize(effectiveFontPixels(terminal.getCurrentSession()));
        for (Map.Entry<TerminalSession, TerminalView> entry : terminalViews.entrySet()) {
            Integer override = sessionScaleOverrides.get(entry.getKey());
            entry.getValue().setTextSize(override != null && override > 0 ? override : pxSize);
        }
    }

    private void loadWallpaper() { if(!managedWorkspace())queueWallpaper(null); }

    private void queueWallpaper(Uri source) {
        if(managedWorkspace())return;
        final int generation;
        synchronized (wallpaperLock) { generation = ++wallpaperGeneration; }
        final int width = getResources().getDisplayMetrics().widthPixels;
        final int height = getResources().getDisplayMetrics().heightPixels;
        wallpaperWorker.execute(() -> {
            File temporary = null;
            Bitmap decoded = null;
            try {
                File custom = new File(getFilesDir(), "wallpaper");
                File inputFile = custom;
                if (source != null) {
                    temporary = File.createTempFile("wallpaper-", ".tmp", getFilesDir());
                    try (InputStream in = getContentResolver().openInputStream(source);
                         OutputStream out = new FileOutputStream(temporary)) {
                        if (in == null) throw new IOException(com.termux.terminal.LumaLang.tr("无法读取图片", "Unable to read image"));
                        byte[] bytes = new byte[65536]; long total = 0; int count;
                        while ((count = in.read(bytes)) != -1) {
                            if (Thread.currentThread().isInterrupted() || generation != wallpaperGeneration) return;
                            total += count;
                            if (total > WallpaperImages.MAX_SOURCE_BYTES) throw new IOException(com.termux.terminal.LumaLang.tr("图片文件过大", "Image file is too large"));
                            out.write(bytes, 0, count);
                        }
                    }
                    inputFile = temporary;
                }
                if (inputFile.isFile()) decoded = WallpaperImages.decode(inputFile, width, height);
                synchronized (wallpaperLock) {
                    if (generation != wallpaperGeneration || Thread.currentThread().isInterrupted()) {
                        if (decoded != null) decoded.recycle();
                        return;
                    }
                    if (temporary != null && !temporary.renameTo(custom)) throw new IOException(com.termux.terminal.LumaLang.tr("无法保存图片", "Failed to save image"));
                }
                final Bitmap result = decoded;
                runOnUiThread(() -> {
                    if (isDestroyed() || generation != wallpaperGeneration) { if (result != null) result.recycle(); return; }
                    if (result != null) {
                        wallpaper.setImageBitmap(result);
                        wallpaperLoaded = true;
                    } else {
                        wallpaper.setImageDrawable(null);
                        wallpaperLoaded = false;
                    }
                    applyAppearance();
                });
            } catch (Exception | OutOfMemoryError e) {
                if (decoded != null) decoded.recycle();
                if (generation == wallpaperGeneration) runOnUiThread(() -> {
                    if (!isDestroyed()) Toast.makeText(this, com.termux.terminal.LumaLang.tr("无法加载图片，已保留原背景", "Failed to load image; previous background kept"), Toast.LENGTH_SHORT).show();
                });
            } finally { if (temporary != null) temporary.delete(); }
        });
    }

    private void resetWallpaper() {
        if(managedWorkspace())return;
        synchronized (wallpaperLock) {
            wallpaperGeneration++;
            File custom = new File(getFilesDir(), "wallpaper");
            if (custom.exists() && !custom.delete()) {
                Toast.makeText(this, com.termux.terminal.LumaLang.tr("无法删除背景图片", "Failed to delete background image"), Toast.LENGTH_SHORT).show(); return;
            }
        }
        loadWallpaper();
    }

    private void showKeyboard() {
        if (terminal == null) return;
        terminal.requestFocus();
        terminal.post(() -> {
            if (!resumed || !terminal.hasFocus()) return;
            boolean explicit = phoneChrome != null && phoneChrome.active();
            WindowInsetsController controller = getWindow().getInsetsController();
            if (explicit && controller != null) controller.show(WindowInsets.Type.ime());
            getSystemService(InputMethodManager.class).showSoftInput(terminal, explicit ? 0 : InputMethodManager.SHOW_IMPLICIT);
        });
    }

    private void hideKeyboard() {
        WindowInsetsController controller = getWindow() == null ? null : getWindow().getInsetsController();
        if (controller != null) controller.hide(WindowInsets.Type.ime());
        if (terminal != null && terminal.getWindowToken() != null) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(terminal.getWindowToken(), 0);
        }
    }

    private void toggleKeyboard() {
        if (terminal.getRootWindowInsets() != null && terminal.getRootWindowInsets().isVisible(WindowInsets.Type.ime())) {
            hideKeyboard();
        } else {
            showKeyboard();
        }
    }

    private void settings() {
        if(managedWorkspace())return;
        dismissActiveSheet();
        LumaUi.Sheet sheet = new LumaUi.Sheet(this, "Luma", null);
        sheet.body.addView(LumaUi.menuRow(this, com.termux.terminal.LumaLang.tr("外观设置", "Appearance"), null,
            Math.round(fontSize) + com.termux.terminal.LumaLang.tr("号", " pt"), false, v -> { sheet.dismiss(); appearance(); }));
        boolean compactKeys = keyBar.isCompact();
        sheet.body.addView(LumaUi.menuRow(this, com.termux.terminal.LumaLang.tr("快捷键栏", "Extra keys"), null,
            compactKeys ? com.termux.terminal.LumaLang.tr("紧凑 · 单栏", "Compact · 1 row") : com.termux.terminal.LumaLang.tr("宽松 · 双栏", "Loose · 2 rows"),
            false, v -> {
                keyBar.toggleCompact();
                sheet.dismiss();
                settings();
            }), LumaUi.vSpace(this, 8));
        activeSheet = sheet;
        sheet.show();
    }

    private void openWallpaperPicker() {
        if(managedWorkspace())return;
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("image/*");
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(intent, 20);
        } catch (ActivityNotFoundException e) {
            try {
                Intent fallback = new Intent(Intent.ACTION_PICK);
                fallback.setDataAndType(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*");
                startActivityForResult(fallback, 20);
            } catch (ActivityNotFoundException ignored) {
                Toast.makeText(this, com.termux.terminal.LumaLang.tr("未找到可用的相册或文件选择器", "No gallery or file picker found"), Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void appearance() {
        if(managedWorkspace())return;
        dismissActiveSheet();
        LumaUi.Sheet sheet = new LumaUi.Sheet(this, com.termux.terminal.LumaLang.tr("外观设置", "Appearance"), null);

        View opacitySlider = LumaUi.sliderCard(this, com.termux.terminal.LumaLang.tr("背景深浅", "Background tint"), "%", 25, 85, prefs.getInt("opacity", 60), v -> {
            prefs.edit().putInt("opacity", v).apply();
            applyAppearance();
        });
        sheet.body.addView(opacitySlider);

        View blurSlider = LumaUi.sliderCard(this, com.termux.terminal.LumaLang.tr("背景模糊", "Background blur"), " dp", 0, 60, Math.max(0, Math.min(60, prefs.getInt("blur", 24))), v -> {
            prefs.edit().putInt("blur", v).apply();
            applyAppearance();
        });
        sheet.body.addView(blurSlider, LumaUi.vSpace(this, 8));

        boolean trailOn = TerminalCursorTrailPrefs.isEnabled(this);
        View trailRow = LumaUi.menuRow(
            this,
            com.termux.terminal.LumaLang.tr("光标拖尾", "Cursor trail"),
            null,
            trailOn ? com.termux.terminal.LumaLang.tr("已开启", "On") : com.termux.terminal.LumaLang.tr("已关闭", "Off"),
            trailOn,
            v -> {
                boolean next = !TerminalCursorTrailPrefs.isEnabled(this);
                TerminalCursorTrailPrefs.setEnabled(this, next);
                if (cursorTrail != null) cursorTrail.setTrailEnabled(next);
                if (terminal != null) terminal.syncCursorTrail();
                sheet.dismiss();
                appearance();
            }
        );
        sheet.body.addView(trailRow, LumaUi.vSpace(this, 8));

        File customWallpaper = new File(getFilesDir(), "wallpaper");
        TextView changeWp = LumaUi.secondaryButton(this, com.termux.terminal.LumaLang.tr("更换壁纸", "Change wallpaper"), v -> {
            sheet.dismiss();
            openWallpaperPicker();
        });
        sheet.body.addView(changeWp, LumaUi.vSpace(this, 10));
        if (customWallpaper.isFile()) {
            TextView resetWp = LumaUi.secondaryButton(this, com.termux.terminal.LumaLang.tr("恢复默认纯黑背景", "Restore pure black background"), v -> {
                resetWallpaper();
                sheet.dismiss();
            });
            sheet.body.addView(resetWp, LumaUi.vSpace(this, 10));
        }

        TextView done = LumaUi.primaryButton(this, com.termux.terminal.LumaLang.tr("完成", "Done"), v -> sheet.dismiss());
        sheet.body.addView(done, LumaUi.vSpace(this, 12));

        activeSheet = sheet;
        sheet.show();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if(linkOpener!=null&&linkOpener.onActivityResult(request,result,data))return;
        super.onActivityResult(request, result, data);
        if (request == 20 && result == RESULT_OK && data != null && data.getData() != null) {
            queueWallpaper(data.getData());
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        hideKeyboard();
        syncForegroundTerminal();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        syncDisplayFrameRate();
        syncSystemChrome();
        if(managedWorkspace())openManagedTerminalIfReady();
        if (keyBar != null) keyBar.syncPreference();
        syncForegroundTerminal();
        syncClipboardForeground();
        if (terminalHeader != null) terminalHeader.setActivityActive(true);
        if (windowOverlay != null) windowOverlay.setActivityActive(true);
        updateTitle();
        if (cursorTrail != null) {
            cursorTrail.setTrailEnabled(TerminalCursorTrailPrefs.isEnabled(this));
            cursorTrail.setActive(true);
        }
        if (terminal != null) {
            terminal.updateAccessibilityState();
            terminal.setTerminalCursorBlinkerState(true, true);
            terminal.invalidate();
            terminal.syncCursorTrail();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (hapticsEngine != null) hapticsEngine.cancel();
        syncClipboardForeground();
        if (service != null) service.flushViewportScrollStates();
        if (cursorTrail != null) cursorTrail.setActive(false);
        if (terminalHeader != null) terminalHeader.setActivityActive(false);
        if (windowOverlay != null) windowOverlay.setActivityActive(false);
        if (keyBar != null) keyBar.view().cancelPendingPresses();
        if (terminal != null) terminal.setTerminalCursorBlinkerState(false, true);
        super.onPause();
    }

    @Override
    protected void onStop() {
        activityStarted = false;
        hideKeyboard();
        syncForegroundTerminal();
        super.onStop();
    }

    @Override public void onBackPressed(){handleTerminalBack();}
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (windowOverlay != null && windowOverlay.isActive() && !event.isSystem()) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event);
            return windowOverlay.dispatchKeyEvent(event);
        }
        return super.dispatchKeyEvent(event);
    }

    private void handleTerminalBack(){
        if(linkOpener!=null&&linkOpener.dismiss())return;
        if(activeSheet!=null&&activeSheet.dialog.isShowing()){dismissActiveSheet();return;}
        if(windowOverlay!=null&&windowOverlay.isShowing()){windowOverlay.hide(null);return;}
        if(keyBar!=null&&keyBar.view().dismissOverlays())return;
        if (terminal != null && terminal.isSelectingText()) { terminal.stopTextSelectionMode(); return; }
        if (phoneChrome != null && terminal != null && phoneChrome.handleKeyboardBack(
                terminal.getRootWindowInsets(), this::showKeyboard, this::hideKeyboard)) return;
        if(managedWorkspace())leaveTerminal();else moveTaskToBack(true);
    }
    private void leaveTerminal() {
        if (getRequestedOrientation() != android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        terminalClosing = true;
        foregroundHandler.removeCallbacks(foregroundHeartbeat);
        ForegroundTerminalTracker.clear(this, foregroundToken);
        if(isDedicatedTerminal()&&service!=null){
            service.closeDedicatedWindow(managedTerminalRequest.windowId);
        }
        if(isTaskRoot()){
            startActivity(new Intent().setClassName(getPackageName(),"io.github.modao7067.luma.gui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            overridePendingTransition(android.R.anim.slide_in_left,android.R.anim.slide_out_right);
        }else{
            finish();
        }
    }

    @Override
    protected void onDestroy() {
        if (hapticsEngine != null) hapticsEngine.cancel();
        foregroundHandler.removeCallbacks(foregroundHeartbeat);
        ForegroundTerminalTracker.clear(this, foregroundToken);
        if(Build.VERSION.SDK_INT>=33&&backCallback!=null)getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        pendingPaste.cancel();
        dismissActiveSheet();
        if (windowOverlay != null) windowOverlay.dismissImmediate();
        synchronized (wallpaperLock) { wallpaperGeneration++; }
        wallpaperWorker.shutdownNow();
        if (service != null) {
            service.unregisterListener(MainActivity.this);
        }
        if (cursorTrail != null) cursorTrail.setActive(false);
        for (TerminalView view : terminalViews.values()) {
            view.setCursorTrailView(null);
            view.setTerminalCursorBlinkerState(false, true);
        }
        if (bound) unbindService(connection);
        if(linkOpener!=null)linkOpener.close();
        super.onDestroy();
    }

    private final class ViewClient extends LogCallbacks implements TerminalViewClient {
        private final TerminalView view;
        ViewClient(TerminalView view) {
            this.view = view;
        }
        public float onScale(float factor) {
            TerminalSession s = view.getCurrentSession();
            if (s != null) {
                sessionScaleOverrides.remove(s);
                sessionScaleTargetCols.remove(s);
            }
            float density = getResources().getDisplayMetrics().density;
            int previousPixels = TerminalFontSize.pixels(fontSize, density);
            fontSize = TerminalFontSize.scale(fontSize, factor, density);
            if (TerminalFontSize.pixels(fontSize, density) != previousPixels) {
                prefs.edit().putFloat("font", fontSize).apply();
                applyFontSize();
            }
            return 1f;
        }
        public void onSingleTapUp(MotionEvent e) {
            if (displayedSession() == null || displayedSession().getEmulator() == null || !displayedSession().getEmulator().isMouseTrackingActive()) {
                showKeyboard();
            }
        }
        public boolean onLinkTap(String target){
            if(linkOpener==null)linkOpener=new TerminalLinkOpener(MainActivity.this,
                    (path,pid,destination,limit,highlight,columns)->TerminalLinkReader.copy(MainActivity.this,path,pid,destination,limit,highlight,columns));
            return linkOpener.open(target,view);
        }
        public boolean shouldBackButtonBeMappedToEscape() { return false; }
        public boolean shouldEnforceCharBasedInput() { return false; }
        public int getInputMode() { return 0; }
        public boolean shouldUseCtrlSpaceWorkaround() { return false; }
        public boolean isTerminalViewSelected() { return view == terminal; }
        public void copyModeChanged(boolean b) {}
        public boolean onKeyDown(int code, KeyEvent e, TerminalSession s) {
            if (keyBar != null) keyBar.onKeyInput(code, e != null && (e.isCtrlPressed() || e.isAltPressed()));
            return false;
        }
        public boolean onKeyUp(int code, KeyEvent e) { return false; }
        public boolean onLongPress(MotionEvent e) { return false; }
        public boolean readControlKey() { return keyBar != null && keyBar.readModifier(SpecialButton.CTRL); }
        public boolean readAltKey() { return keyBar != null && keyBar.readModifier(SpecialButton.ALT); }
        public boolean readShiftKey() { return keyBar != null && keyBar.readModifier(SpecialButton.SHIFT); }
        public boolean readFnKey() { return keyBar != null && keyBar.readModifier(SpecialButton.FN); }
        public boolean onCodePoint(int code, boolean ctrl, TerminalSession s) { if (keyBar != null) keyBar.onCodePointInput(code, ctrl); return false; }
        public boolean onPasteFromClipboard(CharSequence text) {
            if (keyBar != null) keyBar.onPaste();
            pendingPaste.begin(TerminalPaste.request(MainActivity.this, view.mTermSession, text,
                MainActivity.this::displayedSession));
            return true;
        }
        public void onEmulatorSet() {
            if (view == terminal) {
                updateTerminalBackdrop();
                warmSessionsForPreview();
            }
            view.setTerminalCursorBlinkerRate(600);
            view.setTerminalCursorBlinkerState(view == terminal && resumed, true);
        }
    }
}
