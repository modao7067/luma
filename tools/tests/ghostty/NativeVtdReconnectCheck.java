package io.github.modao7067.luma.root;

import android.content.*;
import android.content.pm.ApplicationInfo;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.*;
import com.termux.terminal.*;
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
        volatile LocalSocket activeAttach;
        volatile OutputStream activeAttachOut;
        volatile int activeAttachGen;
        volatile long activeAttachSeq;
        volatile String nextSnapText = "VTD_SNAP_1";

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
                .put("running", true)
                .put("exit", 0)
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
                    .put("abiId", "compat-test-abi")
                    .put("abiMatch", false)
                    .put("compatModes", new JSONArray().put("vt_formatter"))
                    .put("serverPid", 41000)
                    .put("windows", new JSONArray().put(windowJson()));
                byte[] okBytes = ok.toString().getBytes(StandardCharsets.UTF_8);
                VtdBackend.writeFrame(out, VtdBackend.FRAME_HELLO_OK, 0, okBytes, 0, okBytes.length);
                if ("control".equals(role)) {
                    activeControl = client;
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
                    while (!closed.get()) {
                        VtdBackend.Frame f = VtdBackend.readFrame(in);
                        if (f.type == VtdBackend.FRAME_INPUT && f.payload.length > 4) {
                            String text = new String(f.payload, 4, f.payload.length - 4, StandardCharsets.UTF_8);
                            lastInput.set(text);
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

        void sendResnapRequired() throws Exception {
            OutputStream out = activeAttachOut;
            if (out == null) throw new IllegalStateException("no active attach");
            byte[] body = new JSONObject().put("id", WIN_ID).put("attachGen", activeAttachGen).put("reason", "slow_client").toString().getBytes(StandardCharsets.UTF_8);
            synchronized (out) {
                VtdBackend.writeFrame(out, VtdBackend.FRAME_RESNAP_REQUIRED, 0, body, 0, body.length);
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

    public static void main(String[] args) throws Exception {
        Looper.prepareMainLooper();
        main = new Handler(Looper.getMainLooper());
        GhosttyTerminalEmulator.loadLibrary(args[0]);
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
                    done = true;
                    vtdBackend.close();
                    server.close();
                    System.out.println("NATIVE VTD RECONNECT OK checks=" + checks);
                    System.exit(0);
                    return;
            }
            main.postDelayed(NativeVtdReconnectCheck::poll, 30);
        } catch (Throwable t) {
            fail(t);
        }
    }
}
