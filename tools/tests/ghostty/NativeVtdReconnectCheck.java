package io.github.modao7067.luma.root;

import android.content.*;
import android.content.pm.ApplicationInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.*;
import com.termux.terminal.*;
import io.github.modao7067.luma.ghostty.GhosttyNative;
import io.github.modao7067.luma.ghostty.GhosttyTerminalEmulator;
import java.io.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.json.*;

public final class NativeVtdReconnectCheck {
    static int checks;
    static int stage;
    static long deadline;
    static boolean done;
    static ShellService service;
    static VtdBackend vtdBackend;
    static FakeVtdServer server;
    static Handler main;
    static final String WIN_ID = "20000000000000000000000000000001";
    static final Map<String, Map<String, Object>> stored = new HashMap<>();
    static final List<String> errors = new ArrayList<>();
    static final AtomicInteger inputCount = new AtomicInteger();
    static final AtomicReference<String> lastInput = new AtomicReference<>("");
    static int snapCountBeforeFailure;
    static byte[] ghostsnpSample;
    static int ghostsnpReadyEnd;
    static int ghostsnpCancelsDone;
    static int backpressureAttachBaseline;
    static int exitedBackpressureBaseline;
    static int rejectAttachBaseline;
    static int lastPeakUiBytes;

    static Object get(Object o, String n) throws Exception {
        Field f = o.getClass().getDeclaredField(n);
        f.setAccessible(true);
        return f.get(o);
    }

    static void set(Object o, String n, Object v) throws Exception {
        Field f = o.getClass().getDeclaredField(n);
        f.setAccessible(true);
        f.set(o, v);
    }

    static void check(boolean ok, String m) {
        if (!ok) throw new AssertionError(m);
        checks++;
        System.out.println("PASS " + m);
    }

    static SharedPreferences prefs(String name) {
        Map<String, Object> d = stored.computeIfAbsent(name, k -> new HashMap<>());
        return (SharedPreferences) Proxy.newProxyInstance(
            NativeVtdReconnectCheck.class.getClassLoader(),
            new Class[]{SharedPreferences.class},
            (p, m, a) -> {
                String mn = m.getName();
                if ("getString".equals(mn)) return d.containsKey(a[0]) ? d.get(a[0]) : a[1];
                if ("getInt".equals(mn)) return d.containsKey(a[0]) ? d.get(a[0]) : a[1];
                if ("contains".equals(mn)) return d.containsKey(a[0]);
                if ("edit".equals(mn)) {
                    return Proxy.newProxyInstance(
                        NativeVtdReconnectCheck.class.getClassLoader(),
                        new Class[]{SharedPreferences.Editor.class},
                        (ep, em, ea) -> {
                            String en = em.getName();
                            if ("putString".equals(en) || "putInt".equals(en)) { d.put((String) ea[0], ea[1]); return ep; }
                            if ("remove".equals(en)) { d.remove(ea[0]); return ep; }
                            if ("apply".equals(en)) return null;
                            if ("commit".equals(en)) return true;
                            throw new AssertionError(en);
                        });
                }
                throw new AssertionError(mn);
            });
    }

    static void fail(Throwable t) {
        t.printStackTrace();
        done = true;
        if (vtdBackend != null) vtdBackend.close();
        if (server != null) server.close();
        System.exit(1);
    }

    static final class FakeVtdServer implements AutoCloseable {
        final LocalServerSocket listener;
        final String token;
        final AtomicBoolean closed = new AtomicBoolean();
        final AtomicInteger controlConnections = new AtomicInteger();
        final AtomicInteger attachConnections = new AtomicInteger();
        volatile LocalSocket activeControl;
        volatile OutputStream activeControlOut;
        volatile LocalSocket activeAttach;
        volatile OutputStream activeAttachOut;
        volatile int activeAttachGen;
        volatile long activeAttachSeq;
        volatile String nextSnapText = "VTD_SNAP_1";
        volatile boolean windowRunning = true;
        volatile int windowExitCode = 0;
        volatile boolean ghostsnpMode = false;
        volatile boolean advertiseMaxFrameIn = true;
        volatile boolean holdAfterReady = false;
        volatile CountDownLatch holdLatch = new CountDownLatch(0);

        FakeVtdServer(String socketName, String token) throws IOException {
            this.listener = new LocalServerSocket(socketName);
            this.token = token;
            Thread acceptThread = new Thread(this::acceptLoop, "FakeVtdAccept");
            acceptThread.setDaemon(true);
            acceptThread.start();
        }

        private void acceptLoop() {
            while (!closed.get()) {
                try {
                    LocalSocket client = listener.accept();
                    Thread worker = new Thread(() -> handleClient(client), "FakeVtdClient");
                    worker.setDaemon(true);
                    worker.start();
                } catch (IOException ignored) {
                    if (closed.get()) break;
                }
            }
        }

        private JSONObject windowJson() throws JSONException {
            return new JSONObject()
                .put("id", WIN_ID)
                .put("name", "VtdWin")
                .put("pid", 41001)
                .put("running", windowRunning)
                .put("exit", windowExitCode)
                .put("cols", 80)
                .put("rows", 24)
                .put("cw", 12)
                .put("ch", 24)
                .put("scrollBack", 0)
                .put("title", "VtdWin");
        }

        private void handleClient(LocalSocket client) {
            try {
                InputStream in = client.getInputStream();
                OutputStream out = client.getOutputStream();
                VtdBackend.Frame hf = VtdBackend.readFrame(in);
                if (hf.type != VtdBackend.FRAME_HELLO) return;
                JSONObject hello = new JSONObject(new String(hf.payload, StandardCharsets.UTF_8));
                if (!token.equals(hello.optString("token"))) return;
                String role = hello.optString("role");
                JSONObject ok = new JSONObject()
                    .put("proto", 4)
                    .put("abiId", ghostsnpMode ? hello.optString("abiId") : "compat-test-abi")
                    .put("abiMatch", ghostsnpMode)
                    .put("compatModes", new JSONArray().put("vt_formatter"))
                    .put("serverPid", 41000)
                    .put("windows", new JSONArray().put(windowJson()));
                if (advertiseMaxFrameIn) ok.put("maxFrameIn", VtdBackend.MAX_FRAME_IN);
                byte[] okBytes = ok.toString().getBytes(StandardCharsets.UTF_8);
                VtdBackend.writeFrame(out, VtdBackend.FRAME_HELLO_OK, 0, okBytes, 0, okBytes.length);
                if ("control".equals(role)) {
                    activeControl = client;
                    activeControlOut = out;
                    controlConnections.incrementAndGet();
                    while (!closed.get()) {
                        VtdBackend.readFrame(in);
                    }
                } else if ("attach".equals(role)) {
                    VtdBackend.Frame af = VtdBackend.readFrame(in);
                    if (af.type != VtdBackend.FRAME_ATTACH) return;
                    JSONObject req = new JSONObject(new String(af.payload, StandardCharsets.UTF_8));
                    int gen = req.optInt("attachGen", 1);
                    long seq = 100L;
                    if (ghostsnpMode && ghostsnpSample != null) {
                        JSONObject meta = windowJson()
                            .put("attachGen", gen)
                            .put("snapshotNext", seq)
                            .put("snapMode", "ghostsnp");
                        byte[] metaBytes = meta.toString().getBytes(StandardCharsets.UTF_8);
                        CountDownLatch latch = holdLatch;
                        synchronized (out) {
                            VtdBackend.writeFrame(out, VtdBackend.FRAME_ATTACH_META, 0, metaBytes, 0, metaBytes.length);
                            VtdBackend.writeFrame(out, VtdBackend.FRAME_SNAP_CHUNK, 0, ghostsnpSample, 0, ghostsnpReadyEnd);
                        }
                        activeAttach = client;
                        activeAttachOut = out;
                        activeAttachGen = gen;
                        activeAttachSeq = seq;
                        attachConnections.incrementAndGet();
                        if (holdAfterReady) {
                            try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                            return;
                        }
                        int off = ghostsnpReadyEnd;
                        while (off < ghostsnpSample.length) {
                            int chunk = Math.min(16384, ghostsnpSample.length - off);
                            synchronized (out) {
                                VtdBackend.writeFrame(out, VtdBackend.FRAME_SNAP_CHUNK, 0, ghostsnpSample, off, chunk);
                            }
                            off += chunk;
                        }
                        synchronized (out) {
                            VtdBackend.writeFrame(out, VtdBackend.FRAME_SNAP_END, 0, new byte[0], 0, 0);
                        }
                    } else {
                        JSONObject meta = windowJson()
                            .put("attachGen", gen)
                            .put("snapshotNext", seq)
                            .put("snapMode", "vt_formatter");
                        byte[] metaBytes = meta.toString().getBytes(StandardCharsets.UTF_8);
                        byte[] vtBytes = (nextSnapText + "\r\n").getBytes(StandardCharsets.UTF_8);
                        synchronized (out) {
                            VtdBackend.writeFrame(out, VtdBackend.FRAME_ATTACH_META, 0, metaBytes, 0, metaBytes.length);
                            VtdBackend.writeFrame(out, VtdBackend.FRAME_SNAP_CHUNK, 0, vtBytes, 0, vtBytes.length);
                            VtdBackend.writeFrame(out, VtdBackend.FRAME_SNAP_END, 0, new byte[0], 0, 0);
                        }
                        activeAttach = client;
                        activeAttachOut = out;
                        activeAttachGen = gen;
                        activeAttachSeq = seq;
                        attachConnections.incrementAndGet();
                    }
                    while (!closed.get()) {
                        VtdBackend.Frame f = VtdBackend.readFrame(in);
                        if (f.type == VtdBackend.FRAME_INPUT && f.payload.length > 4) {
                            if (f.payload.length <= 1024) {
                                lastInput.set(new String(f.payload, 4, f.payload.length - 4, StandardCharsets.UTF_8));
                            } else {
                                lastInput.set("LEN:" + (f.payload.length - 4));
                            }
                            inputCount.incrementAndGet();
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                try { client.close(); } catch (IOException ignored) {}
            }
        }

        void dropControl() {
            LocalSocket c = activeControl;
            activeControl = null;
            activeControlOut = null;
            if (c != null) {
                try { c.shutdownInput(); } catch (IOException ignored) {}
                try { c.shutdownOutput(); } catch (IOException ignored) {}
                try { c.close(); } catch (IOException ignored) {}
            }
        }

        void dropAttach() {
            LocalSocket a = activeAttach;
            activeAttach = null;
            activeAttachOut = null;
            if (a != null) {
                try { a.shutdownInput(); } catch (IOException ignored) {}
                try { a.shutdownOutput(); } catch (IOException ignored) {}
                try { a.close(); } catch (IOException ignored) {}
            }
        }

        void sendControlExit(int exitCode) throws Exception {
            OutputStream out = activeControlOut;
            if (out == null) throw new IllegalStateException("no active control");
            byte[] body = new JSONObject().put("id", WIN_ID).put("exit", exitCode).toString().getBytes(StandardCharsets.UTF_8);
            synchronized (out) {
                VtdBackend.writeFrame(out, VtdBackend.FRAME_EXIT_EVT, 0, body, 0, body.length);
            }
        }

        void sendResnapRequired() throws Exception {
            OutputStream out = activeAttachOut;
            if (out == null) throw new IllegalStateException("no active attach");
            byte[] body = new JSONObject().put("id", WIN_ID).put("attachGen", activeAttachGen).put("reason", "slow_client").toString().getBytes(StandardCharsets.UTF_8);
            synchronized (out) {
                VtdBackend.writeFrame(out, VtdBackend.FRAME_RESNAP_REQUIRED, 0, body, 0, body.length);
            }
        }

        void sendInputRejected(String message) throws Exception {
            OutputStream out = activeAttachOut;
            if (out == null) throw new IllegalStateException("no active attach");
            byte[] body = new JSONObject()
                .put("id", WIN_ID)
                .put("code", "input_rejected")
                .put("message", message)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
            synchronized (out) {
                VtdBackend.writeFrame(out, VtdBackend.FRAME_ERROR, 0, body, 0, body.length);
            }
        }

        void sendResizeApplied(int cols, int rows, int cw, int ch) throws Exception {
            OutputStream out = activeAttachOut;
            if (out == null) throw new IllegalStateException("no active attach");
            byte[] body = new byte[21];
            int gen = activeAttachGen;
            long seq = activeAttachSeq;
            activeAttachSeq += 1;
            body[0] = (byte) (gen & 0xff);
            body[1] = (byte) ((gen >>> 8) & 0xff);
            body[2] = (byte) ((gen >>> 16) & 0xff);
            body[3] = (byte) ((gen >>> 24) & 0xff);
            for (int i = 0; i < 8; i++) body[4 + i] = (byte) ((seq >>> (i * 8)) & 0xff);
            body[12] = VtdBackend.EVT_RESIZE_APPLIED;
            body[13] = (byte) (cols & 0xff); body[14] = (byte) ((cols >>> 8) & 0xff);
            body[15] = (byte) (rows & 0xff); body[16] = (byte) ((rows >>> 8) & 0xff);
            body[17] = (byte) (cw & 0xff); body[18] = (byte) ((cw >>> 8) & 0xff);
            body[19] = (byte) (ch & 0xff); body[20] = (byte) ((ch >>> 8) & 0xff);
            synchronized (out) {
                VtdBackend.writeFrame(out, VtdBackend.FRAME_STREAM_EVT, 0, body, 0, body.length);
            }
        }

        void sendLiveBytes(String text) throws Exception {
            OutputStream out = activeAttachOut;
            if (out == null) throw new IllegalStateException("no active attach");
            byte[] data = text.getBytes(StandardCharsets.UTF_8);
            byte[] body = new byte[13 + data.length];
            int gen = activeAttachGen;
            long seq = activeAttachSeq;
            activeAttachSeq += data.length;
            body[0] = (byte) (gen & 0xff);
            body[1] = (byte) ((gen >>> 8) & 0xff);
            body[2] = (byte) ((gen >>> 16) & 0xff);
            body[3] = (byte) ((gen >>> 24) & 0xff);
            for (int i = 0; i < 8; i++) body[4 + i] = (byte) ((seq >>> (i * 8)) & 0xff);
            body[12] = VtdBackend.EVT_BYTES;
            System.arraycopy(data, 0, body, 13, data.length);
            synchronized (out) {
                VtdBackend.writeFrame(out, VtdBackend.FRAME_STREAM_EVT, 0, body, 0, body.length);
            }
        }

        @Override public void close() {
            if (!closed.compareAndSet(false, true)) return;
            dropControl();
            dropAttach();
            try { listener.close(); } catch (IOException ignored) {}
        }
    }

    static Object remoteWindow() throws Exception {
        return ((Map<?, ?>) get(service, "windows")).get(WIN_ID);
    }

    static boolean windowReady() throws Exception {
        Object w = remoteWindow();
        return w != null && (Boolean) get(w, "ready");
    }

    static VtdBackend.Attachment windowAttachment() throws Exception {
        Object w = remoteWindow();
        return w == null ? null : (VtdBackend.Attachment) get(w, "vtdAttachment");
    }

    static TerminalSession terminal() throws Exception {
        Object w = remoteWindow();
        return w == null ? null : (TerminalSession) get(w, "terminal");
    }

    static int findGhostsnpReadyEnd(byte[] snap) {
        if (snap == null || snap.length < 20) return -1;
        int pos = 10;
        while (pos + 10 <= snap.length) {
            int tag = (snap[pos] & 0xff) | ((snap[pos + 1] & 0xff) << 8);
            int plen = (snap[pos + 2] & 0xff)
                | ((snap[pos + 3] & 0xff) << 8)
                | ((snap[pos + 4] & 0xff) << 16)
                | ((snap[pos + 5] & 0xff) << 24);
            pos += 10 + plen;
            if (tag == 5) return pos;
        }
        return -1;
    }

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        main = new Handler(Looper.getMainLooper());
        GhosttyTerminalEmulator.loadLibrary(args[0]);
        File sampleFile = new File(args[1], "sample.ghostsnp");
        if (sampleFile.isFile()) {
            ghostsnpSample = Files.readAllBytes(sampleFile.toPath());
            ghostsnpReadyEnd = findGhostsnpReadyEnd(ghostsnpSample);
            if (ghostsnpReadyEnd <= 0 || ghostsnpReadyEnd >= ghostsnpSample.length) {
                throw new AssertionError("invalid sample.ghostsnp readyEnd=" + ghostsnpReadyEnd + " len=" + ghostsnpSample.length);
            }
        }
        File data = new File(args[1], "data");
        if (!data.mkdirs()) throw new AssertionError("fresh fixture dir");
        String token = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
        Files.writeString(new File(data, "root-backend.token").toPath(), token);
        Context ctx = new ContextWrapper(null) {
            public File getFilesDir() { return data; }
            public File getCacheDir() { return new File(data, "cache"); }
            public String getPackageName() { return "io.github.modao7067.luma.root"; }
            public SharedPreferences getSharedPreferences(String n, int f) { return prefs(n); }
            public ApplicationInfo getApplicationInfo() {
                ApplicationInfo i = new ApplicationInfo();
                i.uid = android.system.Os.getuid();
                return i;
            }
        };
        service = new ShellService();
        Method attachBase = ContextWrapper.class.getDeclaredMethod("attachBaseContext", Context.class);
        attachBase.setAccessible(true);
        attachBase.invoke(service, ctx);
        service.registerListener(service, new ShellService.Listener() {
            public void onScreenChanged(TerminalSession s) {}
            public void onColorsChanged(TerminalSession s) {}
            public void onCursorChanged() {}
            public void onSessionStateChanged(TerminalSession s) {}
            public void onBackendError(String m) { errors.add(m); }
            public void onWindowsChanged() {
                for (TerminalSession s : service.getSessions()) {
                    if (s.getEmulator() == null) s.updateSize(80, 24, 12, 24);
                }
            }
        });
        vtdBackend = new VtdBackend(ctx, new VtdBackend.Listener() {
            public void onControlFrame(String endpoint, boolean compat, int type, JSONObject body) {
                try {
                    Method m = ShellService.class.getDeclaredMethod("handleVtdControl", String.class, boolean.class, int.class, JSONObject.class);
                    m.setAccessible(true);
                    m.invoke(service, endpoint, compat, type, body);
                } catch (Throwable t) { fail(t); }
            }
            public void onDisconnected(String message) {
                try {
                    set(service, "vtdConnected", false);
                    Method inv = ShellService.class.getDeclaredMethod("invalidateVtdEndpoint", String.class);
                    inv.setAccessible(true);
                    inv.invoke(service, vtdBackend.primarySocket());
                    Method sync = ShellService.class.getDeclaredMethod("syncBackendConnected");
                    sync.setAccessible(true);
                    sync.invoke(service);
                    Method bd = ShellService.class.getDeclaredMethod("backendDisconnected", String.class);
                    bd.setAccessible(true);
                    bd.invoke(service, message);
                } catch (Throwable t) { fail(t); }
            }
            public void onUnavailable(String message) { fail(new AssertionError("unexpected unavailable: " + message)); }
        });
        set(service, "vtdBackend", vtdBackend);
        server = new FakeVtdServer(vtdBackend.primarySocket(), token);
        vtdBackend.start();
        deadline = SystemClock.uptimeMillis() + 25000;
        main.postDelayed(NativeVtdReconnectCheck::poll, 30);
        Looper.loop();
    }

    static void poll() {
        try {
            if (SystemClock.uptimeMillis() > deadline) {
                throw new AssertionError("timeout at stage=" + stage + " ready=" + windowReady() + " attaches=" + server.attachConnections.get() + " controls=" + server.controlConnections.get() + " errors=" + errors);
            }
            switch (stage) {
                case 0:
                    if (!windowReady() || server.attachConnections.get() < 1) break;
                    check(terminal().getEmulator().getViewportText(0).contains("VTD_SNAP_1"), "initial VTD compat attach renders snapshot");
                    terminal().write("ping");
                    stage = 1;
                    break;
                case 1:
                    if (inputCount.get() < 1) break;
                    check("ping".equals(lastInput.get()), "live input reaches VTD server");
                    server.nextSnapText = "VTD_SNAP_2";
                    server.dropControl();
                    stage = 2;
                    break;
                case 2:
                    if (service.isBackendConnected()) break;
                    check(!windowReady() && windowAttachment() == null, "control disconnect immediately invalidates window ready state and attachment");
                    server.dropAttach();
                    stage = 3;
                    break;
                case 3:
                    if (!service.isBackendConnected() || server.controlConnections.get() < 2 || server.attachConnections.get() < 2 || !windowReady()) break;
                    check(terminal().getEmulator().getViewportText(0).contains("VTD_SNAP_2"), "control reconnect after control-then-attach drop automatically reattaches window");
                    server.sendLiveBytes("LIVE_OK\r\n");
                    terminal().write("pong");
                    stage = 4;
                    break;
                case 4:
                    if (inputCount.get() < 2 || !terminal().getEmulator().getViewportText(0).contains("LIVE_OK")) break;
                    check("pong".equals(lastInput.get()), "reattached VTD window restores live bidirectional I/O");
                    server.nextSnapText = "VTD_SNAP_3";
                    server.sendResnapRequired();
                    stage = 5;
                    break;
                case 5:
                    if (server.attachConnections.get() < 3 || !windowReady() || !terminal().getEmulator().getViewportText(0).contains("VTD_SNAP_3")) break;
                    check(true, "FRAME_RESNAP_REQUIRED is delivered without being swallowed by Attachment finally close");
                    server.nextSnapText = "VTD_SNAP_4";
                    server.dropAttach();
                    stage = 6;
                    break;
                case 6:
                    if (server.attachConnections.get() < 4 || !windowReady() || !terminal().getEmulator().getViewportText(0).contains("VTD_SNAP_4")) break;
                    check(true, "attachment socket EOF delivers onError and triggers automatic resnapshot");
                    ((GhosttyTerminalEmulator) terminal().getEmulator()).dispose();
                    server.nextSnapText = "VTD_SNAP_FAIL";
                    snapCountBeforeFailure = server.attachConnections.get();
                    server.dropAttach();
                    stage = 7;
                    break;
                case 7:
                    if (server.attachConnections.get() < snapCountBeforeFailure + 1 || (Integer) get(remoteWindow(), "vtdResnapFailures") < 2) break;
                    int inputsNow = inputCount.get();
                    terminal().write("blocked-input");
                    check(!windowReady(), "failed applyVtCompatSnapshot does not mark window ready");
                    VtdBackend.Attachment att = windowAttachment();
                    check(att == null || !att.isAlive(), "failed applyVtCompatSnapshot does not leave live attachment bound");
                    check(inputCount.get() == inputsNow, "failed applyVtCompatSnapshot does not enable live input");
                    server.nextSnapText = "VTD_SNAP_RECOVERED";
                    set(terminal(), "mEmulator", null);
                    terminal().updateSize(80, 24, 12, 24);
                    service.reconnectSession();
                    stage = 8;
                    break;
                case 8:
                    if (!windowReady() || !terminal().getEmulator().getViewportText(0).contains("VTD_SNAP_RECOVERED")) break;
                    check(true, "manual reconnectSession recovers cleanly after compat snapshot failure");
                    server.sendLiveBytes("ORD_A\r\n");
                    server.sendResizeApplied(92, 26, 12, 24);
                    server.sendLiveBytes("ORD_B\r\n");
                    stage = 9;
                    break;
                case 9:
                    if (!terminal().getEmulator().getViewportText(0).contains("ORD_B")
                        || terminal().getEmulator().mColumns != 92 || terminal().getEmulator().mRows != 26) break;
                    check(terminal().getEmulator().getViewportText(0).contains("ORD_A"),
                        "bounded UI queue preserves FIFO order across bytes and resize events");
                    vtdBackend.maxUiQueueBytes = 65536;
                    server.nextSnapText = "VTD_SNAP_BACKPRESSURE_OK";
                    backpressureAttachBaseline = server.attachConnections.get();
                    VtdBackend.Attachment bpAtt = windowAttachment();
                    char[] burstChars = new char[32768];
                    Arrays.fill(burstChars, 'Q');
                    String burstChunk = new String(burstChars);
                    for (int i = 0; i < 6; i++) {
                        try { server.sendLiveBytes(burstChunk); } catch (Exception ignored) { break; }
                    }
                    Thread.sleep(60);
                    lastPeakUiBytes = bpAtt.peakUiQueuedBytes();
                    stage = 10;
                    break;
                case 10:
                    if (server.attachConnections.get() <= backpressureAttachBaseline
                        || !windowReady()
                        || !terminal().getEmulator().getViewportText(0).contains("VTD_SNAP_BACKPRESSURE_OK")) break;
                    check(lastPeakUiBytes <= 65536, "UI output queue stays bounded under high-speed flood (peak=" + lastPeakUiBytes + ")");
                    check(true, "UI backpressure overflow triggers controlled resnapshot and restores consistent screen");
                    vtdBackend.maxUiQueueBytes = VtdBackend.DEFAULT_MAX_UI_QUEUE_BYTES;
                    if (ghostsnpSample == null) {
                        done = true;
                        vtdBackend.close();
                        server.close();
                        System.out.println("NATIVE VTD RECONNECT OK checks=" + checks);
                        System.exit(0);
                        return;
                    }
                    deadline = SystemClock.uptimeMillis() + 60000;
                    Object rwReset = remoteWindow();
                    set(rwReset, "cols", 80);
                    set(rwReset, "rows", 24);
                    set(rwReset, "vtdCompat", false);
                    set(rwReset, "vtdResnapFailures", 0);
                    server.ghostsnpMode = true;
                    server.holdAfterReady = true;
                    server.holdLatch = new CountDownLatch(1);
                    ghostsnpCancelsDone = 0;
                    Method invStart = rwReset.getClass().getDeclaredMethod("invalidateVtdAttachment");
                    invStart.setAccessible(true);
                    invStart.invoke(rwReset);
                    Method attStart = rwReset.getClass().getDeclaredMethod("attachVtd");
                    attStart.setAccessible(true);
                    attStart.invoke(rwReset);
                    stage = 11;
                    break;
                case 11: {
                    TerminalEmulator emu = terminal().getEmulator();
                    if (!(emu instanceof GhosttyTerminalEmulator)) break;
                    GhosttyTerminalEmulator gEmu = (GhosttyTerminalEmulator) emu;
                    if (!windowReady() || !gEmu.isHydratingHistory()) break;
                    if (ghostsnpCancelsDone < 70) {
                        ghostsnpCancelsDone++;
                        server.holdLatch.countDown();
                        server.holdLatch = new CountDownLatch(1);
                        Object rw = remoteWindow();
                        if (ghostsnpCancelsDone == 70) {
                            Method inv = rw.getClass().getDeclaredMethod("invalidateVtdAttachment");
                            inv.setAccessible(true);
                            inv.invoke(rw);
                            server.holdAfterReady = false;
                            server.holdLatch.countDown();
                            int created = 0;
                            long waitBaseline = SystemClock.uptimeMillis() + 2000;
                            while (SystemClock.uptimeMillis() < waitBaseline) {
                                long[] probe = new long[64];
                                created = 0;
                                for (int i = 0; i < 64; i++) {
                                    probe[i] = GhosttyNative.snapStreamCreate();
                                    if (probe[i] > 0) created++;
                                }
                                for (int i = 0; i < 64; i++) {
                                    if (probe[i] > 0) GhosttyNative.snapStreamRelease(probe[i]);
                                }
                                if (created == 64) break;
                                Thread.sleep(10);
                            }
                            check(created == 64, "all 64 native snap pipe slots returned to baseline after 70 mid-hydration GHOSTSNP cancels (free=" + created + ")");
                            int preRaceHits = 0;
                            for (int r = 0; r < 70; r++) {
                                CountDownLatch reachedHook = new CountDownLatch(1);
                                CountDownLatch releaseHook = new CountDownLatch(1);
                                vtdBackend.nextBeforeSnapPipePublishHook = () -> {
                                    reachedHook.countDown();
                                    try { releaseHook.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                                };
                                Method attMPre = rw.getClass().getDeclaredMethod("attachVtd");
                                attMPre.setAccessible(true);
                                attMPre.invoke(rw);
                                if (reachedHook.await(5, TimeUnit.SECONDS)) preRaceHits++;
                                inv.invoke(rw);
                                releaseHook.countDown();
                            }
                            vtdBackend.nextBeforeSnapPipePublishHook = null;
                            check(preRaceHits == 70, "all 70 pre-READY publish-race hooks hit");
                            int preCreated = 0;
                            long waitPreBaseline = SystemClock.uptimeMillis() + 3000;
                            while (SystemClock.uptimeMillis() < waitPreBaseline) {
                                long[] probe = new long[64];
                                preCreated = 0;
                                for (int i = 0; i < 64; i++) {
                                    probe[i] = GhosttyNative.snapStreamCreate();
                                    if (probe[i] > 0) preCreated++;
                                }
                                for (int i = 0; i < 64; i++) {
                                    if (probe[i] > 0) GhosttyNative.snapStreamRelease(probe[i]);
                                }
                                if (preCreated == 64) break;
                                Thread.sleep(10);
                            }
                            check(preCreated == 64, "all 64 native snap pipe slots returned to baseline after 70 pre-READY publish-race cancels (free=" + preCreated + ")");
                            Method attM = rw.getClass().getDeclaredMethod("attachVtd");
                            attM.setAccessible(true);
                            attM.invoke(rw);
                            stage = 12;
                        } else if ((ghostsnpCancelsDone & 1) == 1) {
                            Method resize = rw.getClass().getDeclaredMethod("resize", int.class, int.class, int.class, int.class);
                            resize.setAccessible(true);
                            resize.invoke(rw, 81, 24, 12, 24);
                            set(rw, "cols", 80);
                        } else {
                            Method inv = rw.getClass().getDeclaredMethod("invalidateVtdAttachment");
                            inv.setAccessible(true);
                            inv.invoke(rw);
                            Method attM = rw.getClass().getDeclaredMethod("attachVtd");
                            attM.setAccessible(true);
                            attM.invoke(rw);
                        }
                    }
                    break;
                }
                case 12: {
                    TerminalEmulator emu = terminal().getEmulator();
                    if (!(emu instanceof GhosttyTerminalEmulator)) break;
                    GhosttyTerminalEmulator gEmu = (GhosttyTerminalEmulator) emu;
                    if (!windowReady() || gEmu.isHydratingHistory()) break;
                    String vp = gEmu.getViewportText(0);
                    if (!vp.contains("GHOSTSNP_MARKER_END")) break;
                    check(gEmu.adapter().historyRows() > 100, "71st real GHOSTSNP restores viewport and full scrollback history (rows=" + gEmu.adapter().historyRows() + ")");
                    VtdBackend.Attachment liveAtt = windowAttachment();
                    byte[] plainMax = new byte[262144];
                    Arrays.fill(plainMax, (byte) 'a');
                    byte[] bracketMax = new byte[262156];
                    Arrays.fill(bracketMax, (byte) 'b');
                    byte[] tooBig = new byte[VtdBackend.MAX_INPUT_PAYLOAD + 1];
                    int countBefore = inputCount.get();
                    check(liveAtt.sendInput(plainMax, 0, plainMax.length), "non-compat VTD accepts 262144B unbracketed paste");
                    long waitFirst = SystemClock.uptimeMillis() + 3000;
                    while (inputCount.get() < countBefore + 1 && SystemClock.uptimeMillis() < waitFirst) Thread.sleep(10);
                    check(inputCount.get() == countBefore + 1 && "LEN:262144".equals(lastInput.get()), "262144B unbracketed paste arrives intact over VTD attach stream");
                    check(liveAtt.sendInput(bracketMax, 0, bracketMax.length), "non-compat VTD accepts 262156B bracketed paste");
                    check(!liveAtt.sendInput(tooBig, 0, tooBig.length), "VTD rejects oversized input exceeding MAX_INPUT_PAYLOAD");
                    long waitSecond = SystemClock.uptimeMillis() + 3000;
                    while (inputCount.get() < countBefore + 2 && SystemClock.uptimeMillis() < waitSecond) Thread.sleep(10);
                    check(inputCount.get() >= countBefore + 2 && "LEN:262156".equals(lastInput.get()), "262156B bracketed paste arrives intact over VTD attach stream");
                    rejectAttachBaseline = server.attachConnections.get();
                    errors.clear();
                    server.sendInputRejected("Terminal input buffer full; input was not written");
                    stage = 13;
                    break;
                }
                case 13: {
                    if (errors.isEmpty()) break;
                    check(errors.get(errors.size() - 1).contains("input buffer full"), "PTY input_rejected surfaces explicit backend error without swallowing");
                    check(windowReady() && windowAttachment().isAlive() && server.attachConnections.get() == rejectAttachBaseline, "PTY input_rejected preserves live VTD attachment without resnapshot");
                    int beforeAfterReject = inputCount.get();
                    byte[] pingAfter = "OK_AFTER_REJECT".getBytes(StandardCharsets.UTF_8);
                    check(windowAttachment().sendInput(pingAfter, 0, pingAfter.length), "live input continues working immediately after input_rejected");
                    long waitPing = SystemClock.uptimeMillis() + 2000;
                    while (inputCount.get() < beforeAfterReject + 1 && SystemClock.uptimeMillis() < waitPing) Thread.sleep(10);
                    check("OK_AFTER_REJECT".equals(lastInput.get()), "post-reject live input reaches VTD server");
                    server.advertiseMaxFrameIn = false;
                    Object rwLegacy = remoteWindow();
                    Method invLegacy = rwLegacy.getClass().getDeclaredMethod("invalidateVtdAttachment");
                    invLegacy.setAccessible(true);
                    invLegacy.invoke(rwLegacy);
                    Method attLegacy = rwLegacy.getClass().getDeclaredMethod("attachVtd");
                    attLegacy.setAccessible(true);
                    attLegacy.invoke(rwLegacy);
                    stage = 14;
                    break;
                }
                case 14: {
                    TerminalEmulator emu = terminal().getEmulator();
                    if (!(emu instanceof GhosttyTerminalEmulator)) break;
                    GhosttyTerminalEmulator gEmu = (GhosttyTerminalEmulator) emu;
                    if (!windowReady() || gEmu.isHydratingHistory()) break;
                    VtdBackend.Attachment legacyAtt = windowAttachment();
                    if (legacyAtt == null || !legacyAtt.isAlive()) break;
                    check(legacyAtt.negotiatedMaxInputPayload() == VtdBackend.MAX_COMPAT_INPUT_PAYLOAD, "same-ABI legacy daemon without maxFrameIn falls back to 262140B limit");
                    byte[] legacyOk = new byte[VtdBackend.MAX_COMPAT_INPUT_PAYLOAD];
                    Arrays.fill(legacyOk, (byte) 'c');
                    byte[] legacyTooBig = new byte[262144];
                    Arrays.fill(legacyTooBig, (byte) 'd');
                    int countLegacyBefore = inputCount.get();
                    check(legacyAtt.sendInput(legacyOk, 0, legacyOk.length), "legacy daemon accepts 262140B payload");
                    check(!legacyAtt.sendInput(legacyTooBig, 0, legacyTooBig.length), "legacy daemon rejects 262144B payload client-side without disconnecting");
                    long waitLegacy = SystemClock.uptimeMillis() + 3000;
                    while (inputCount.get() < countLegacyBefore + 1 && SystemClock.uptimeMillis() < waitLegacy) Thread.sleep(10);
                    check("LEN:262140".equals(lastInput.get()) && legacyAtt.isAlive(), "legacy 262140B input delivered and attach remains alive");
                    server.advertiseMaxFrameIn = true;
                    server.ghostsnpMode = false;
                    server.nextSnapText = "VTD_EXITED_FINAL_MARKER";
                    server.windowRunning = false;
                    server.windowExitCode = 42;
                    vtdBackend.maxUiQueueBytes = 65536;
                    exitedBackpressureBaseline = server.attachConnections.get();
                    StringBuilder burst = new StringBuilder(16384);
                    for (int k = 0; k < 2048; k++) burst.append("EXITFLOOD");
                    String burstLine = burst.toString();
                    for (int k = 0; k < 12; k++) {
                        try { server.sendLiveBytes(burstLine); } catch (Exception ignored) { break; }
                    }
                    server.sendControlExit(42);
                    stage = 15;
                    break;
                }
                case 15: {
                    if (server.attachConnections.get() <= exitedBackpressureBaseline) break;
                    String vpFinal = terminal().getEmulator().getViewportText(0);
                    if (!vpFinal.contains("VTD_EXITED_FINAL_MARKER")) break;
                    check(terminal().getExitStatus() == 42, "backpressure followed by immediate exit recovers final output and exit status 42");
                    Thread.sleep(120);
                    check(server.attachConnections.get() == exitedBackpressureBaseline + 1, "exited ordinary window performs single final resnapshot without retry loop");
                    vtdBackend.maxUiQueueBytes = VtdBackend.DEFAULT_MAX_UI_QUEUE_BYTES;
                    done = true;
                    vtdBackend.close();
                    server.close();
                    System.out.println("NATIVE VTD RECONNECT OK checks=" + checks);
                    System.exit(0);
                    return;
                }
            }
            main.postDelayed(NativeVtdReconnectCheck::poll, 30);
        } catch (Throwable t) {
            fail(t);
        }
    }
}
