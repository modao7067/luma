package io.github.modao7067.luma;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.graphics.*;
import android.os.*;
import android.view.*;
import android.view.inputmethod.InputMethodManager;
import android.widget.*;
import com.termux.terminal.*;
import com.termux.view.*;
import io.github.modao7067.luma.keys.*;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

public final class MainActivity extends Activity {
    private TerminalView terminal;
    private CursorTrailView cursorTrail;
    private TerminalLinkOpener linkOpener;
    private final LinkedHashMap<TerminalSession, TerminalView> terminalViews = new LinkedHashMap<>();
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

    private android.window.OnBackInvokedCallback backCallback;
    private boolean resumed;
    private ShellService service;
    private boolean bound;
    private FrameLayout terminalArea;
    private WindowGridOverlay windowOverlay;
    private int terminalBackdropColor = Color.TRANSPARENT;
    private TextView title;
    private boolean statusPending;
    private TerminalKeyBar keyBar;
    private SharedPreferences prefs;
    private float fontSize;
    private boolean storageWasGranted;
    private boolean backdropPending;
    private LumaUi.Sheet activeSheet;
    private final TerminalPaste.Pending pendingPaste = new TerminalPaste.Pending();
    private float terminalFrameRate = 60f;
    private ManagedTerminalRequest managedTerminalRequest;
    private boolean legacyLaunchApplied;
    private boolean programStarted;
    private final String foregroundToken = java.util.UUID.randomUUID().toString();
    private boolean activityStarted;
    private final Handler foregroundHandler = new Handler(Looper.getMainLooper());
    private final Runnable foregroundHeartbeat = new Runnable() {
        public void run() {
            if (activityStarted && isSessionTerminal() && !isFinishing()) {
                ForegroundTerminalTracker.record(MainActivity.this, foregroundToken, managedTerminalRequest);
                foregroundHandler.postDelayed(this, 60_000L);
            }
        }
    };
    private void syncForegroundTerminal() {
        foregroundHandler.removeCallbacks(foregroundHeartbeat);
        if (activityStarted && isSessionTerminal() && !isFinishing()) {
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

    private final ServiceConnection connection = new ServiceConnection() {
        public void onServiceConnected(ComponentName n, IBinder b) {
            service = ((ShellService.LocalBinder) b).get();
            if (service.isClosing()) {
                Toast.makeText(MainActivity.this,com.termux.terminal.LumaLang.tr("正在关闭，请稍后重新打开","Closing; please reopen shortly"),Toast.LENGTH_SHORT).show();
                finish(); return;
            }
            if (!service.hasAudioController()) service.ensureAudioController(new LumaAudioEngine());
            service.registerListener(MainActivity.this, new ShellService.Listener() {
                public void onEnvironmentReady(){openTerminalIfReady();}
                public void onTerminalError(String message){
                    if (service != null && !service.environmentReady && title != null) title.setText(com.termux.terminal.LumaLang.tr("环境准备失败", "Environment setup failed"));
                    Toast.makeText(MainActivity.this,message,Toast.LENGTH_LONG).show();
                }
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
                    if (isProgramTerminal() && session == displayedSession() && !session.isRunning() && !isFinishing()) {
                        leaveTerminal();
                        return;
                    }
                    scheduleStatusUpdate();
                }
            });
            if (service.environmentReady) openTerminalIfReady();
            else if (service.preparationError != null) {
                title.setText(com.termux.terminal.LumaLang.tr("环境准备失败", "Environment setup failed"));
                Toast.makeText(MainActivity.this, com.termux.terminal.LumaLang.tr("环境准备失败：", "Environment setup failed: ") + service.preparationError, Toast.LENGTH_LONG).show();
            } else title.setText(com.termux.terminal.LumaLang.tr("准备环境…", "Preparing environment…"));
            syncClipboardForeground();
        }
        public void onServiceDisconnected(ComponentName n) {
            service = null;
        }
    };

    private boolean isSessionTerminal(){
        return managedTerminalRequest!=null&&managedTerminalRequest.isSessionTerminal();
    }
    private boolean isProgramTerminal(){
        return managedTerminalRequest!=null&&managedTerminalRequest.isProgramTerminal();
    }
    private boolean isDedicatedTerminal(){
        return managedTerminalRequest!=null&&managedTerminalRequest.isDedicatedTerminal();
    }
    private void updateDomainControls(){
        if(terminalHeader!=null)terminalHeader.setSessionLocked(isDedicatedTerminal());
        if(keyBar!=null)keyBar.setWindowsLocked(isDedicatedTerminal());
    }
    private void takeManagedTerminalRequest(Intent intent){
        try {ManagedTerminalRequest request=ManagedTerminalRequest.take(this,intent,"noroot");if(request!=null)managedTerminalRequest=request;}
        catch(java.io.IOException error){Toast.makeText(this,error.getMessage(),Toast.LENGTH_LONG).show();finish();}
    }
    private void openTerminalIfReady(){
        if(service==null||!service.environmentReady||isFinishing())return;
        TerminalSession displayed=displayedSession();
        if(displayed!=null&&service.allowsSelection(managedTerminalRequest,displayed)&&terminal.getVisibility()==View.VISIBLE)return;
        try {
            if(isProgramTerminal()&&programStarted){
                TerminalSession existing=null;
                for(TerminalSession candidate:service.getSessions()){
                    if(service.allowsSelection(managedTerminalRequest,candidate)){existing=candidate;break;}
                }
                if(existing==null||!existing.isRunning()){leaveTerminal();return;}
                selectWindow(existing);
                syncForegroundTerminal();
                return;
            }
            boolean legacy=managedTerminalRequest!=null&&"legacy".equals(managedTerminalRequest.terminalMode);
            TerminalSession opened=managedTerminalRequest==null||(legacy&&legacyLaunchApplied)
                ?service.openOrdinarySession(null):service.openManagedSession(managedTerminalRequest);
            if(isProgramTerminal()&&opened!=null){
                programStarted=true;
                if(!opened.isRunning()){leaveTerminal();return;}
            }
            selectWindow(opened);
            if(opened!=null)legacyLaunchApplied=true;
            syncForegroundTerminal();
        }catch(IllegalStateException error){Toast.makeText(this,error.getMessage(),Toast.LENGTH_LONG).show();finish();}
    }
    @Override protected void onSaveInstanceState(Bundle state){
        if(managedTerminalRequest!=null)state.putString("lumaManagedTerminal",managedTerminalRequest.save());
        state.putBoolean("lumaLegacyLaunchApplied",legacyLaunchApplied);
        state.putBoolean("lumaProgramStarted",programStarted);
        super.onSaveInstanceState(state);
    }
    @Override protected void onNewIntent(Intent intent){
        super.onNewIntent(intent);setIntent(intent);
        dismissActiveSheet();
        if(windowOverlay!=null)windowOverlay.dismissImmediate();
        if(linkOpener!=null)linkOpener.dismiss();
        pendingPaste.cancel();
        managedTerminalRequest=null;
        legacyLaunchApplied=false;
        programStarted=false;
        takeManagedTerminalRequest(intent);
        updateDomainControls();
        if(terminal!=null)terminal.setVisibility(View.GONE);
        syncForegroundTerminal();
        openTerminalIfReady();
    }

    private int dp(float n) {
        return LumaUi.dp(this, n);
    }

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        if (!LinuxEnvironment.ready(this)) {
            Intent setup=new Intent(this,SetupActivity.class);
            String ticket=getIntent().getStringExtra(ManagedTerminalRequest.EXTRA_TICKET);
            if(ticket!=null)setup.putExtra(ManagedTerminalRequest.EXTRA_TICKET,ticket);
            startActivity(setup);
            finish();
            return;
        }
        if(state!=null)try{
            managedTerminalRequest=ManagedTerminalRequest.restore(state.getString("lumaManagedTerminal"),"noroot");
            legacyLaunchApplied=state.getBoolean("lumaLegacyLaunchApplied",false);
            programStarted=state.getBoolean("lumaProgramStarted",false);
        }catch(java.io.IOException error){Toast.makeText(this,error.getMessage(),Toast.LENGTH_LONG).show();finish();return;}
        takeManagedTerminalRequest(getIntent());
        if(isFinishing())return;
        hapticsEngine = new LumaHapticsEngine(this);
        storageWasGranted = LinuxEnvironment.storageGranted();
        BundledTerminalFonts.initialize(getAssets());
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarContrastEnforced(false);
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        syncDisplayFrameRate();
        prefs = getSharedPreferences("appearance", MODE_PRIVATE);
        fontSize = TerminalFontSize.clamp(prefs.getFloat("font", TerminalFontSize.DEFAULT),
                getResources().getDisplayMetrics().density);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(LumaUi.BG_BASE);
        FrameLayout mainLayer = new FrameLayout(this);
        root.addView(mainLayer, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        mainLayer.addView(content, new FrameLayout.LayoutParams(-1, -1));
        TerminalHeader header = new TerminalHeader(this, true);
        terminalHeader = header;
        title = header.title;
        header.back.setOnClickListener(v -> handleTerminalBack());
        title.setOnClickListener(v -> showWindows());
        title.setOnLongClickListener(v -> {
            if (!isDedicatedTerminal() && displayedSession() != null) {
                LumaHapticsPrefs.performIfEnabled(v, HapticFeedbackConstants.LONG_PRESS);
                renameWindow(displayedSession());
            }
            return true;
        });
        header.newWindow.setOnClickListener(v -> createWindow());
        header.setTabActions(new TerminalHeader.TabActions() {
            public void select(TerminalSession session) { selectWindow(session); }
            public void reselect(TerminalSession session) { windowActions(session); }
            public void manage(TerminalSession session) { windowActions(session); }
        });
        header.setSessionLocked(isDedicatedTerminal());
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
            public void create() { windowOverlay.hide(MainActivity.this::createWindow); }
            public void close(TerminalSession session) { confirmCloseWindow(session); }
            public void rename(TerminalSession session) { renameWindow(session); }
            public void reconnect(TerminalSession session) { reconnectWindow(session); }
            public void retryBackend() {}
        });
        windowOverlay.setOnClosed(() -> {
            if ((activeSheet == null || !activeSheet.dialog.isShowing()) && terminal != null) terminal.requestFocus();
        });
        root.addView(windowOverlay, new FrameLayout.LayoutParams(-1, -1));

        phoneChrome = new LumaUi.PhoneChrome(getWindow().getAttributes(), content, terminalHeader, keyBar.view(), keyBar::syncPreference);
        setContentView(root);
        syncSystemChrome();
        if(Build.VERSION.SDK_INT>=33) {
            backCallback=this::handleTerminalBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,backCallback);
        }
        applyFontSize();
        root.post(() -> {
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsAppearance(0, WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
            }
        });
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 10);
        }
        Intent intent = new Intent(this, ShellService.class);
        startForegroundService(intent);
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
        if (service == null || !service.allowsSelection(managedTerminalRequest,session)) return;
        if (hapticsEngine != null) hapticsEngine.cancel();
        if(terminal!=null&&terminal.getCurrentSession()==session){
            service.selectSession(session);terminal.setVisibility(View.VISIBLE);terminal.setCursorTrailView(cursorTrail);updateTitle();syncClipboardForeground();return;
        }
        for(java.util.Iterator<java.util.Map.Entry<TerminalSession,TerminalView>> entries=terminalViews.entrySet().iterator();entries.hasNext();){
            java.util.Map.Entry<TerminalSession,TerminalView> entry=entries.next();
            if(service.getSessions().contains(entry.getKey()))continue;
            entry.getValue().setCursorTrailView(null);
            entry.getValue().setTerminalCursorBlinkerState(false,true);
            terminalArea.removeView(entry.getValue());
            sessionScaleOverrides.remove(entry.getKey());
            sessionScaleTargetCols.remove(entry.getKey());
            entries.remove();
        }
        pendingPaste.selectionChanged(session);
        if (keyBar != null) keyBar.onSessionChanged();
        if (terminal != null) {
            terminal.stopTextSelectionMode();
            terminal.setCursorTrailView(null);
            terminal.setTerminalCursorBlinkerState(false, true);
            terminal.setVisibility(View.GONE);
        }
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

    private void createWindow() {
        if (isDedicatedTerminal() || service == null || !service.environmentReady) return;
        service.createSession();
        selectWindow(service.session);
    }

    private void showWindows() {
        if (isDedicatedTerminal() || service == null || !service.environmentReady || windowOverlay == null) return;
        dismissActiveSheet();
        if (terminal != null && terminal.getRootWindowInsets() != null && terminal.getRootWindowInsets().isVisible(WindowInsets.Type.ime())) {
            WindowInsetsController controller = getWindow() == null ? null : getWindow().getInsetsController();
            if (controller != null) controller.hide(WindowInsets.Type.ime());
        }
        warmSessionsForPreview();
        windowOverlay.show(swipeWindows(), displayedSession(), true);
    }

    private void reconnectWindow(TerminalSession window) {
        if (isDedicatedTerminal() || service == null || window == null || !service.allowsSelection(null,window)) return;
        TerminalView oldView = terminalViews.remove(window);
        sessionScaleOverrides.remove(window);
        sessionScaleTargetCols.remove(window);
        if (oldView != null) {
            oldView.setCursorTrailView(null);
            oldView.setTerminalCursorBlinkerState(false, true);
            terminalArea.removeView(oldView);
        }
        selectWindow(service.reconnectSession(window));
    }

    private void windowActions(TerminalSession window) {
        if (isDedicatedTerminal() || service == null || window == null || !service.allowsSelection(null,window)) return;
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
            String.valueOf(swipeWindows().size()), false, v -> {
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
        if (isDedicatedTerminal() || service == null || !service.allowsSelection(null,target)) return;
        dismissActiveSheet();
        LumaUi.Sheet sheet = new LumaUi.Sheet(this, com.termux.terminal.LumaLang.tr("重命名窗口", "Rename window"),
            com.termux.terminal.LumaLang.isZh() ? ("为「" + target.mSessionName + "」设置便于识别的窗口名称") : ("Set a display name for \"" + target.mSessionName + "\""));
        EditText input = LumaUi.inputField(this, target.mSessionName, com.termux.terminal.LumaLang.tr("输入窗口名称", "Enter window name"));
        sheet.body.addView(input, LumaUi.vSpace(this, 2));

        TextView cancelBtn = LumaUi.secondaryButton(this, com.termux.terminal.LumaLang.tr("取消", "Cancel"), v -> sheet.dismiss());
        TextView saveBtn = LumaUi.primaryButton(this, com.termux.terminal.LumaLang.tr("保存", "Save"), v -> {
            String name = input.getText().toString().trim();
            if (!name.isEmpty()) {
                target.mSessionName = name;
                updateTitle();
            }
            sheet.dismiss();
        });
        sheet.body.addView(LumaUi.buttonRow(this, cancelBtn, saveBtn), LumaUi.vSpace(this, 14));
        activeSheet = sheet;
        sheet.show();
    }

    private void confirmCloseWindow(TerminalSession closing) {
        if (isDedicatedTerminal() || service == null || !service.allowsSelection(null,closing)) return;
        dismissActiveSheet();
        boolean isLast = service.getOrdinarySessions().size() == 1;
        boolean guiEntry = managedTerminalRequest != null;
        String desc = (com.termux.terminal.LumaLang.isZh()
            ? ("关闭后，「" + closing.mSessionName + "」内的前台进程与终端会话将立即结束。")
            : ("Closing \"" + closing.mSessionName + "\" immediately terminates its foreground processes and terminal session."))
            + (isLast ? (guiEntry
                ? com.termux.terminal.LumaLang.tr("\n这是最后一个普通窗口，关闭后返回会话。", "\nThis is the last regular window; closing it returns to the session.")
                : com.termux.terminal.LumaLang.tr("\n这是最后一个普通窗口，关闭后退出终端。", "\nThis is the last regular window; closing it exits the terminal.")) : "");
        LumaUi.Sheet sheet = new LumaUi.Sheet(this,
            com.termux.terminal.LumaLang.isZh() ? ("关闭 " + closing.mSessionName + "？") : ("Close " + closing.mSessionName + "?"), desc);
        TextView cancelBtn = LumaUi.secondaryButton(this, com.termux.terminal.LumaLang.tr("保留窗口", "Keep window"), v -> sheet.dismiss());
        TextView closeBtn = LumaUi.dangerButton(this, isLast
            ? (guiEntry ? com.termux.terminal.LumaLang.tr("关闭并返回", "Close & return") : com.termux.terminal.LumaLang.tr("关闭并退出", "Close & exit"))
            : com.termux.terminal.LumaLang.tr("确认关闭", "Close"), v -> {
            sheet.dismiss();
            TerminalView view = terminalViews.remove(closing);
            sessionScaleOverrides.remove(closing);
            sessionScaleTargetCols.remove(closing);
            if (view != null) {
                view.stopTextSelectionMode();
                view.setCursorTrailView(null);
                view.setTerminalCursorBlinkerState(false, true);
                terminalArea.removeView(view);
            }
            service.closeSession(closing);
            if (service.session == null) {
                if(service.stopAfterLastWindow(managedTerminalRequest)) {
                    service.unregisterListener(MainActivity.this);
                    stopService(new Intent(this, ShellService.class));
                }
                leaveTerminal();
            } else {
                selectWindow(service.session);
            }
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
        if (terminalHeader != null) terminalHeader.showWindows(swipeWindows(), current);
        if (windowOverlay != null && windowOverlay.isShowing()) windowOverlay.update(swipeWindows(), current, true);
    }

    private java.util.List<TerminalSession> swipeWindows() {
        if (service == null) return java.util.Collections.emptyList();
        return new ArrayList<>(service.getOrdinarySessions());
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

    private void applyFontSize() {
        int pxSize = TerminalFontSize.pixels(fontSize, getResources().getDisplayMetrics().density);
        if (terminal != null) terminal.setTextSize(effectiveFontPixels(terminal.getCurrentSession()));
        for (Map.Entry<TerminalSession, TerminalView> entry : terminalViews.entrySet()) {
            Integer override = sessionScaleOverrides.get(entry.getKey());
            entry.getValue().setTextSize(override != null && override > 0 ? override : pxSize);
        }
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

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if(linkOpener!=null&&linkOpener.onActivityResult(request,result,data))return;
        super.onActivityResult(request, result, data);
    }

    @Override
    protected void onStart() {
        super.onStart();
        activityStarted = true;
        syncForegroundTerminal();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        syncDisplayFrameRate();
        syncSystemChrome();
        openTerminalIfReady();
        syncForegroundTerminal();
        syncClipboardForeground();
        if (keyBar != null) keyBar.syncPreference();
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
        boolean granted = LinuxEnvironment.storageGranted();
        if (granted != storageWasGranted) {
            storageWasGranted = granted;
            Toast.makeText(this, com.termux.terminal.LumaLang.tr("文件授权已更改，请新建窗口以更新 /sdcard 映射", "File access permission changed; open a new window to update /sdcard mount"), Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (hapticsEngine != null) hapticsEngine.cancel();
        syncClipboardForeground();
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
        syncForegroundTerminal();
        super.onStop();
    }

    private void leaveTerminal() {
        if (getRequestedOrientation() != android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
            setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
        foregroundHandler.removeCallbacks(foregroundHeartbeat);
        ForegroundTerminalTracker.clear(this, foregroundToken);
        if(isDedicatedTerminal()&&service!=null) {
            service.closeDedicatedWindow(managedTerminalRequest.windowId);
        }
        if(managedTerminalRequest!=null && isTaskRoot()) {
            startActivity(new Intent().setClassName(getPackageName(),"io.github.modao7067.luma.gui.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.slide_out_right);
            return;
        }
        finish();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (windowOverlay != null && windowOverlay.isActive() && !event.isSystem()) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event);
            return windowOverlay.dispatchKeyEvent(event);
        }
        return super.dispatchKeyEvent(event);
    }

    private void handleTerminalBack() {
        if(linkOpener!=null&&linkOpener.dismiss())return;
        if(activeSheet!=null&&activeSheet.dialog.isShowing()){dismissActiveSheet();return;}
        if(windowOverlay!=null&&windowOverlay.isShowing()){windowOverlay.hide(null);return;}
        if(keyBar!=null&&keyBar.view().dismissOverlays())return;
        if (terminal != null && terminal.isSelectingText()) { terminal.stopTextSelectionMode(); return; }
        if (phoneChrome != null && terminal != null && phoneChrome.handleKeyboardBack(
                terminal.getRootWindowInsets(), this::showKeyboard, this::hideKeyboard)) return;
        if(managedTerminalRequest!=null) {
            leaveTerminal();
        } else {
            moveTaskToBack(true);
        }
    }

    @Override public void onBackPressed() { handleTerminalBack(); }

    @Override
    protected void onDestroy() {
        if (hapticsEngine != null) hapticsEngine.cancel();
        foregroundHandler.removeCallbacks(foregroundHeartbeat);
        ForegroundTerminalTracker.clear(this, foregroundToken);
        if(Build.VERSION.SDK_INT>=33&&backCallback!=null)getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
        pendingPaste.cancel();
        dismissActiveSheet();
        if (windowOverlay != null) windowOverlay.dismissImmediate();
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
