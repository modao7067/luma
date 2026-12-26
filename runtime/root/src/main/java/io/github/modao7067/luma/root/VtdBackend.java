package io.github.modao7067.luma.root;

import android.content.Context;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.system.Os;
import io.github.modao7067.luma.diag.DiagFields;
import io.github.modao7067.luma.diag.LumaDiagCore;
import io.github.modao7067.luma.ghostty.GhosttyNative;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

final class VtdBackend implements AutoCloseable {
    static final int FRAME_HELLO = 0x01;
    static final int FRAME_HELLO_OK = 0x02;
    static final int FRAME_CREATE = 0x03;
    static final int FRAME_ATTACH = 0x04;
    static final int FRAME_ATTACH_META = 0x05;
    static final int FRAME_SNAP_CHUNK = 0x06;
    static final int FRAME_SNAP_END = 0x07;
    static final int FRAME_STREAM_EVT = 0x08;
    static final int FRAME_INPUT = 0x09;
    static final int FRAME_RESIZE_REQ = 0x0A;
    static final int FRAME_APPEARANCE_REQ = 0x0B;
    static final int FRAME_RESNAP_REQUIRED = 0x0C;
    static final int FRAME_SCROLL_REQ = 0x0D;
    static final int FRAME_CREATED = 0x0F;
    static final int FRAME_ERROR = 0x10;
    static final int FRAME_RENAME = 0x11;
    static final int FRAME_INSPECT = 0x12;
    static final int FRAME_INFO = 0x13;
    static final int FRAME_CLOSE = 0x14;
    static final int FRAME_CLOSED = 0x15;
    static final int FRAME_EXIT_EVT = 0x16;
    static final int FRAME_STATE_EVT = 0x17;

    static final int EVT_BYTES = 1;
    static final int EVT_RESIZE_APPLIED = 2;
    static final int EVT_APPEARANCE_APPLIED = 3;
    static final int EVT_EXIT = 4;

    private static final int MAX_INBOUND_FRAME = 32 * 1024 * 1024;
    static final int LEGACY_MAX_FRAME_IN = 256 * 1024;
    static final int MAX_FRAME_IN = 256 * 1024 + 64;
    static final int MAX_INPUT_PAYLOAD = MAX_FRAME_IN - 4;
    static final int MAX_COMPAT_INPUT_PAYLOAD = LEGACY_MAX_FRAME_IN - 4;
    static final int MAX_PENDING_INPUT_BYTES = 512 * 1024;
    static final int DEFAULT_MAX_UI_QUEUE_BYTES = 4 * 1024 * 1024;
    private static final int UI_DRAIN_SLICE_BYTES = 512 * 1024;
    private static final long UI_DRAIN_SLICE_NS = 8_000_000L;
    private static final long UI_FLOW_CONTROL_WAIT_NS = 2_000_000_000L;
    volatile int maxUiQueueBytes = DEFAULT_MAX_UI_QUEUE_BYTES;
    volatile Runnable nextBeforeSnapPipePublishHook;

    interface Listener {
        void onControlFrame(String endpointSocket, boolean compatEndpoint, int type, JSONObject body);
        void onDisconnected(String message);
        void onUnavailable(String message);
        default void onCompatDisconnected(String endpointSocket) {}
    }

    interface AttachListener {
        void onSnapshotReady(JSONObject meta, long snapPipe, Attachment attachment);
        void onSnapshotChunk();
        void onSnapshotEnd(int attachGen);
        void onCompatVtSnapshot(JSONObject meta, byte[] vtBytes, Attachment attachment);
        void onBytes(int attachGen, byte[] data);
        void onResizeApplied(int attachGen, int cols, int rows, int cw, int ch);
        void onAppearanceApplied(int attachGen, int fg, int bg, boolean dark);
        void onExit(int attachGen, int exitCode);
        void onResnapshotNeeded(int attachGen, String reason);
        default void onInputRejected(int attachGen, String message) {}
        void onError(int attachGen, String message);
    }

    static final class Frame {
        final int type;
        final int flags;
        final byte[] payload;
        Frame(int type, int flags, byte[] payload) {
            this.type = type;
            this.flags = flags;
            this.payload = payload;
        }
    }

    private final Context app;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File tokenFile;
    private final String token;
    private final int uid;
    private final String abiId;
    private final String abiTag;
    private final String socketName;
    private final Object outputLock = new Object();
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(256), r -> { Thread t = new Thread(r, "LumaVtdWrite"); t.setDaemon(true); return t; });
    private final Map<String, CompatControl> compatControls = new ConcurrentHashMap<>();
    private volatile LocalSocket socket;
    private volatile OutputStream output;
    private volatile boolean closed;
    private volatile boolean bootstrapAllowed = true;
    private volatile CountDownLatch compatProbeLatch = new CountDownLatch(0);

    VtdBackend(Context context, Listener listener) throws IOException {
        this.app = context;
        this.listener = listener;
        this.uid = context.getApplicationInfo().uid;
        GhosttyNative.loadLibrary();
        String nativeAbi = GhosttyNative.abiId();
        this.abiId = (nativeAbi == null || nativeAbi.isEmpty()) ? "58deb5fb9250-dev" : nativeAbi;
        int dash = this.abiId.lastIndexOf('-');
        String tail = (dash >= 0 && dash + 1 < this.abiId.length()) ? this.abiId.substring(dash + 1) : this.abiId;
        this.abiTag = tail.length() > 8 ? tail.substring(0, 8) : tail;
        this.tokenFile = new File(context.getFilesDir(), "root-backend.token");
        if (!tokenFile.isFile()) {
            String value = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "");
            File temp = File.createTempFile("root-token-", ".tmp", context.getFilesDir());
            try {
                Files.write(temp.toPath(), value.getBytes(StandardCharsets.UTF_8));
                try { Os.chmod(temp.getAbsolutePath(), 0600); } catch (Exception e) { throw new IOException(e); }
                if (!temp.renameTo(tokenFile)) throw new IOException(com.termux.terminal.LumaLang.tr("无法保存后端认证文件", "Failed to save backend auth token"));
            } finally { temp.delete(); }
        }
        this.token = new String(Files.readAllBytes(tokenFile.toPath()), StandardCharsets.UTF_8).trim();
        if (!token.matches("[a-f0-9]{64}")) throw new IOException(com.termux.terminal.LumaLang.tr("后端认证文件无效", "Invalid backend auth token"));
        this.socketName = "luma.root.vtd." + abiTag + "." + uid + "." + token.substring(0, 12);
    }

    private static void diagEmit(String event,Object... fields){
        LumaDiagCore core=LumaDiagCore.get();
        if(core!=null)core.emit("terminal",event,DiagFields.of(fields));
    }
    private static void diagUrgent(String event,Object... fields){
        LumaDiagCore core=LumaDiagCore.get();
        if(core!=null)core.emitUrgent("terminal",event,DiagFields.of(fields));
    }
    String primarySocket() { return socketName; }
    String abiId() { return abiId; }
    boolean isCompatConnected(String endpointSocket) { return endpointSocket != null && compatControls.containsKey(endpointSocket); }
    void retireCompatEndpoint(String endpointSocket) {
        if (endpointSocket == null || endpointSocket.equals(socketName)) return;
        CompatControl compat = compatControls.remove(endpointSocket);
        if (compat != null) {
            compat.close();
            removeEndpointAndStaleBinary(endpointSocket, compat.tag);
        }
    }

    boolean isBinaryPackaged() {
        File bin = packagedBinary();
        return bin != null && bin.isFile() && bin.canRead();
    }

    private File packagedBinary() {
        String dir = app.getApplicationInfo().nativeLibraryDir;
        if (dir == null || dir.isEmpty()) return null;
        return new File(dir, "libluma_vtd.so");
    }

    void start() {
        Map<String, String> known = readEndpoints();
        List<Map.Entry<String, String>> others = new ArrayList<>();
        for (Map.Entry<String, String> entry : known.entrySet()) {
            if (!entry.getKey().equals(socketName)) others.add(entry);
        }
        CountDownLatch latch = new CountDownLatch(others.size());
        compatProbeLatch = latch;
        for (Map.Entry<String, String> entry : others) {
            new CompatControl(entry.getKey(), entry.getValue(), latch).start();
        }
        Thread thread = new Thread(this::connectLoop, "LumaVtdControl");
        thread.setDaemon(true);
        thread.start();
    }

    void retryStartup() {
        bootstrapAllowed = true;
        disconnectSocket();
    }

    void sendControl(String endpointSocket, int type, JSONObject body) {
        if (closed) return;
        if(type==FRAME_CREATE && body!=null)diagEmit("pty.create", "phase","requested","session",body.optString("id",""),"protocol","vtd","site","pty.create");
        byte[] payload = body == null ? new byte[0] : body.toString().getBytes(StandardCharsets.UTF_8);
        if (endpointSocket != null && !endpointSocket.equals(socketName)) {
            CompatControl compat = compatControls.get(endpointSocket);
            if (compat != null) compat.send(type, payload);
            return;
        }
        try {
            writer.execute(() -> {
                try {
                    synchronized (outputLock) {
                        OutputStream current = output;
                        if (current == null) throw new IOException("VTD backend not connected");
                        writeFrame(current, type, 0, payload, 0, payload.length);
                    }
                } catch (IOException e) {
                    disconnectSocket();
                }
            });
        } catch (RejectedExecutionException ignored) {
            disconnectSocket();
        }
    }

    private LocalSocket connectSocket(String target) throws IOException {
        LocalSocket current = new LocalSocket();
        try {
            current.connect(new LocalSocketAddress(target, LocalSocketAddress.Namespace.ABSTRACT));
            if (current.getPeerCredentials().getUid() != 0)
                throw new IOException(com.termux.terminal.LumaLang.tr("后端连接身份不是 Root", "Backend peer UID is not root"));
            return current;
        } catch (IOException e) {
            try { current.close(); } catch (IOException ignored) {}
            throw e;
        }
    }

    static void writeFrame(OutputStream out, int type, int flags, byte[] data, int off, int len) throws IOException {
        byte[] hdr = new byte[6];
        hdr[0] = (byte) (type & 0xff);
        hdr[1] = (byte) (flags & 0xff);
        hdr[2] = (byte) (len & 0xff);
        hdr[3] = (byte) ((len >>> 8) & 0xff);
        hdr[4] = (byte) ((len >>> 16) & 0xff);
        hdr[5] = (byte) ((len >>> 24) & 0xff);
        out.write(hdr);
        if (len > 0) out.write(data, off, len);
        out.flush();
    }

    static Frame readFrame(InputStream in) throws IOException {
        byte[] hdr = new byte[6];
        readFully(in, hdr, 0, 6);
        int type = hdr[0] & 0xff;
        int flags = hdr[1] & 0xff;
        int len = (hdr[2] & 0xff)
            | ((hdr[3] & 0xff) << 8)
            | ((hdr[4] & 0xff) << 16)
            | ((hdr[5] & 0xff) << 24);
        if (len < 0 || len > MAX_INBOUND_FRAME) throw new IOException("VTD frame length invalid: " + len);
        byte[] payload = len == 0 ? new byte[0] : new byte[len];
        if (len > 0) readFully(in, payload, 0, len);
        return new Frame(type, flags, payload);
    }

    private static void readFully(InputStream in, byte[] dst, int off, int len) throws IOException {
        int pos = 0;
        while (pos < len) {
            int n = in.read(dst, off + pos, len - pos);
            if (n < 0) throw new EOFException("VTD stream closed");
            pos += n;
        }
    }

    private static int readU16LE(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8);
    }

    private static int readI32LE(byte[] b, int off) {
        return (b[off] & 0xff)
            | ((b[off + 1] & 0xff) << 8)
            | ((b[off + 2] & 0xff) << 16)
            | ((b[off + 3] & 0xff) << 24);
    }

    private static long readU64LE(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) v |= ((long) (b[off + i] & 0xff)) << (i * 8);
        return v;
    }

    private static void putU16LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
    }

    private static void putU32LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xff);
        b[off + 1] = (byte) ((v >>> 8) & 0xff);
        b[off + 2] = (byte) ((v >>> 16) & 0xff);
        b[off + 3] = (byte) ((v >>> 24) & 0xff);
    }

    private static byte[] sha256File(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) digest.update(buf, 0, n);
        }
        return digest.digest();
    }

    private File keeperDir() throws IOException {
        File runtimeDir = new File(app.getFilesDir(), "runtime");
        if (!runtimeDir.isDirectory() && !runtimeDir.mkdirs() && !runtimeDir.isDirectory())
            throw new IOException("Failed to create runtime directory");
        File dir = new File(runtimeDir, "root-keeper-v4");
        if (!dir.isDirectory() && !dir.mkdirs() && !dir.isDirectory())
            throw new IOException("Failed to create root-keeper-v4 directory");
        try { Os.chmod(dir.getAbsolutePath(), 0700); } catch (Exception ignored) {}
        return dir;
    }

    private synchronized File stageBinary() throws Exception {
        File source = packagedBinary();
        if (source == null || !source.isFile())
            throw new IOException("libluma_vtd.so missing from APK native libraries");
        File dir = keeperDir();
        File target = new File(dir, "luma-vtd-" + abiTag);
        byte[] expectedHash = sha256File(source);
        boolean matches = target.isFile() && !Files.isSymbolicLink(target.toPath()) && target.length() == source.length();
        if (matches) {
            try { matches = MessageDigest.isEqual(expectedHash, sha256File(target)); }
            catch (Exception ignored) { matches = false; }
        }
        if (!matches) {
            File temp = File.createTempFile("luma-vtd-", ".tmp", dir);
            try {
                try (InputStream in = new FileInputStream(source); FileOutputStream out = new FileOutputStream(temp)) {
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    out.getFD().sync();
                }
                Os.chmod(temp.getAbsolutePath(), 0700);
                if (!temp.renameTo(target)) {
                    Files.deleteIfExists(target.toPath());
                    if (!temp.renameTo(target)) throw new IOException("Failed to publish luma-vtd binary");
                }
            } finally { temp.delete(); }
        } else {
            try { Os.chmod(target.getAbsolutePath(), 0700); } catch (Exception ignored) {}
        }
        recordEndpoint(dir, socketName, abiTag);
        return target;
    }

    private synchronized void recordEndpoint(File dir, String sock, String tag) {
        File file = new File(dir, "endpoints.json");
        JSONObject root = new JSONObject();
        if (file.isFile()) {
            try { root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8)); }
            catch (Exception ignored) { root = new JSONObject(); }
        }
        try {
            root.put(sock, tag);
            File temp = File.createTempFile("endpoints-", ".tmp", dir);
            try {
                Files.write(temp.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
                Os.chmod(temp.getAbsolutePath(), 0600);
                if (!temp.renameTo(file)) { Files.deleteIfExists(file.toPath()); temp.renameTo(file); }
            } finally { temp.delete(); }
        } catch (Exception ignored) {}
    }

    private synchronized Map<String, String> readEndpoints() {
        Map<String, String> map = new LinkedHashMap<>();
        try {
            File file = new File(keeperDir(), "endpoints.json");
            if (!file.isFile()) return map;
            JSONObject root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            Iterator<String> keys = root.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                map.put(k, root.optString(k, ""));
            }
        } catch (Exception ignored) {}
        return map;
    }

    private synchronized void removeEndpointAndStaleBinary(String sock, String tag) {
        try {
            File dir = keeperDir();
            File file = new File(dir, "endpoints.json");
            if (file.isFile()) {
                JSONObject root = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
                root.remove(sock);
                Files.write(file.toPath(), root.toString().getBytes(StandardCharsets.UTF_8));
            }
            if (tag != null && !tag.isEmpty() && !tag.equals(abiTag)) {
                File oldBin = new File(dir, "luma-vtd-" + tag);
                if (oldBin.isFile()) oldBin.delete();
            }
        } catch (Exception ignored) {}
    }

    private void launch() throws Exception {
        File staged = stageBinary();
        boolean builtin = RootEntry.usesBuiltinChroot(app);
        String entry = RootEntry.launcher(app);
        String binPath = builtin ? ("/opt/luma/root-keeper-v4/" + staged.getName())
            : ("/proc/1/root" + staged.getAbsolutePath());
        String command = "exec " + (builtin ? RootEntry.quote(entry) : entry)
            + " /usr/bin/env LUMA_LANG=" + RootEntry.quote(com.termux.terminal.LumaLang.code())
            + " " + RootEntry.quote(binPath)
            + " --daemonize --socket " + RootEntry.quote(socketName)
            + " --uid " + uid
            + " --token-file " + RootEntry.quote("/proc/1/root" + tokenFile.getAbsolutePath());
        Process process;
        try {
            process = new ProcessBuilder(RootEntry.suExecutable(), "-c", command).redirectErrorStream(true).start();
        } catch (IOException startError) {
            if (builtin)
                throw new IOException(com.termux.terminal.LumaLang.tr("没拿到 Root 权限。用临时 Root 的话，重新激活后再试", "Root permission denied. If using temporary Root, re-activate it and try again"), startError);
            throw startError;
        }
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        Thread drain = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] data = new byte[1024];
                int n;
                while ((n = in.read(data)) != -1)
                    if (errors.size() < 8192) errors.write(data, 0, Math.min(n, 8192 - errors.size()));
            } catch (IOException ignored) {}
        }, "LumaVtdBootstrap");
        drain.setDaemon(true);
        drain.start();
        if (!process.waitFor(15, TimeUnit.SECONDS)) {
            process.destroy();
            throw new IOException(com.termux.terminal.LumaLang.tr("Root 后端启动超时", "Root backend startup timed out"));
        }
        drain.join(500);
        if (process.exitValue() != 0) {
            String detail = errors.toString("UTF-8").trim();
            throw new IOException(detail.isEmpty()
                ? com.termux.terminal.LumaLang.tr("Ubuntu Root 后端启动失败，请确认 Root 授权与 " + entry + " 可用", "Failed to start Ubuntu Root backend; check Root access and " + entry)
                : detail);
        }
    }

    private void connectLoop() {
        String lastError = null;
        while (!closed) {
            boolean established=false;
            try {
                LocalSocket current;
                try {
                    current = connectSocket(socketName);
                } catch (IOException first) {
                    if (!isBinaryPackaged()) {
                        main.post(() -> { if (!closed) listener.onUnavailable("libluma_vtd.so unavailable"); });
                        return;
                    }
                    if (!bootstrapAllowed)
                        throw new IOException(com.termux.terminal.LumaLang.tr("Ubuntu 后端未连接，请在窗口列表中重试后端连接", "Ubuntu backend not connected; retry connection from the windows list"));
                    bootstrapAllowed = false;
                    launch();
                    current = connectSocket(socketName);
                }
                synchronized (outputLock) {
                    if (closed) {
                        try { current.close(); } catch (IOException ignored) {}
                        return;
                    }
                    socket = current;
                    output = current.getOutputStream();
                    JSONObject hello = new JSONObject()
                        .put("token", token)
                        .put("proto", 4)
                        .put("abiId", abiId)
                        .put("role", "control")
                        .put("lang", com.termux.terminal.LumaLang.code());
                    byte[] payload = hello.toString().getBytes(StandardCharsets.UTF_8);
                    writeFrame(output, FRAME_HELLO, 0, payload, 0, payload.length);
                }
                lastError = null;
                InputStream in = current.getInputStream();
                while (!closed) {
                    Frame f = readFrame(in);
                    JSONObject obj = f.payload.length == 0 ? new JSONObject()
                        : new JSONObject(new String(f.payload, StandardCharsets.UTF_8));
                    int ft = f.type;
                    if (ft == FRAME_HELLO_OK) {
                        if(!established){
                            established=true;
                            diagEmit("vtd.connected", "phase","connected","result","ok","protocol","vtd","site","terminal");
                        }
                        try { compatProbeLatch.await(300, TimeUnit.MILLISECONDS); }
                        catch (InterruptedException ie) { Thread.currentThread().interrupt(); return; }
                    }
                    main.post(() -> { if (!closed) listener.onControlFrame(socketName, false, ft, obj); });
                }
            } catch (Exception e) {
                String message = e.getMessage() == null
                    ? com.termux.terminal.LumaLang.tr("后端连接失败", "Backend connection failed")
                    : e.getMessage();
                if (!closed && !message.equals(lastError)) {
                    lastError = message;
                    main.post(() -> { if (!closed) listener.onDisconnected(message); });
                }
            } finally {
                if(established && !closed)diagEmit("vtd.disconnected", "phase","disconnected","reason","disconnected","protocol","vtd","site","terminal");
                disconnectSocket();
            }
            if (!closed) {
                try { Thread.sleep(2000); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
            }
        }
    }

    private final class CompatControl {
        final String sock;
        final String tag;
        final CountDownLatch latch;
        final AtomicBoolean latchReleased = new AtomicBoolean();
        final Object lock = new Object();
        volatile LocalSocket ls;
        volatile OutputStream out;

        CompatControl(String sock, String tag, CountDownLatch latch) {
            this.sock = sock;
            this.tag = tag;
            this.latch = latch;
        }

        private void releaseLatch() {
            if (latch != null && latchReleased.compareAndSet(false, true)) latch.countDown();
        }

        void start() {
            Thread t = new Thread(() -> {
                try {
                    LocalSocket current = connectSocket(sock);
                    synchronized (lock) {
                        if (closed) { current.close(); return; }
                        ls = current;
                        out = current.getOutputStream();
                        compatControls.put(sock, this);
                        JSONObject hello = new JSONObject()
                            .put("token", token)
                            .put("proto", 4)
                            .put("abiId", abiId)
                            .put("role", "control")
                            .put("lang", com.termux.terminal.LumaLang.code());
                        byte[] payload = hello.toString().getBytes(StandardCharsets.UTF_8);
                        writeFrame(out, FRAME_HELLO, 0, payload, 0, payload.length);
                    }
                    InputStream in = current.getInputStream();
                    while (!closed) {
                        Frame f = readFrame(in);
                        JSONObject obj = f.payload.length == 0 ? new JSONObject()
                            : new JSONObject(new String(f.payload, StandardCharsets.UTF_8));
                        if (f.type == FRAME_HELLO_OK && obj.optJSONArray("windows") != null && obj.optJSONArray("windows").length() == 0) {
                            removeEndpointAndStaleBinary(sock, tag);
                            releaseLatch();
                            break;
                        }
                        int ft = f.type;
                        main.post(() -> { if (!closed) listener.onControlFrame(sock, true, ft, obj); });
                        if (ft == FRAME_HELLO_OK) releaseLatch();
                    }
                } catch (Exception ignored) {
                    removeEndpointAndStaleBinary(sock, tag);
                } finally {
                    releaseLatch();
                    boolean had = compatControls.remove(sock, this);
                    close();
                    if (had && !closed) main.post(() -> { if (!closed) listener.onCompatDisconnected(sock); });
                }
            }, "LumaVtdCompat-" + tag);
            t.setDaemon(true);
            t.start();
        }

        void send(int type, byte[] payload) {
            Thread t = new Thread(() -> {
                synchronized (lock) {
                    try {
                        if (out != null) writeFrame(out, type, 0, payload, 0, payload.length);
                    } catch (IOException ignored) {
                        close();
                    }
                }
            }, "LumaVtdCompatWrite");
            t.setDaemon(true);
            t.start();
        }

        void close() {
            synchronized (lock) {
                LocalSocket c = ls;
                ls = null;
                out = null;
                closeSocketQuietly(c);
            }
        }
    }

    Attachment openAttachment(String endpointSocket, boolean compatMode, String windowId, int attachGen,
                              int cols, int rows, int cw, int ch, int pixelWidth, JSONObject appearance, AttachListener target) {
        String targetSock = (endpointSocket == null || endpointSocket.isEmpty()) ? socketName : endpointSocket;
        diagEmit("pty.attach", "phase","begin","session",windowId,"protocol","vtd","site","pty.attach");
        Attachment att = new Attachment(targetSock, compatMode, windowId, attachGen, cols, rows, cw, ch, pixelWidth, appearance, target);
        att.start();
        return att;
    }

    final class Attachment implements AutoCloseable {
        final String endpointSocket;
        final boolean compatMode;
        final String windowId;
        final int attachGen;
        private final int reqCols, reqRows, reqCw, reqCh, reqPixelWidth;
        private final JSONObject reqAppearance;
        private final AttachListener target;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private final AtomicBoolean transportClosed = new AtomicBoolean();
        private final Object writeLock = new Object();
        private final ThreadPoolExecutor outExec = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), r -> { Thread t = new Thread(r, "LumaVtdIn"); t.setDaemon(true); return t; });
        private volatile LocalSocket sock;
        private volatile OutputStream out;
        private volatile boolean liveInputEnabled;
        private volatile int negotiatedMaxInputPayload = MAX_COMPAT_INPUT_PAYLOAD;
        private final Object pipeLock = new Object();
        private long activeSnapPipe;
        private boolean readerOwnsPipe;
        private boolean uiOwnsPipe;
        private boolean uiPipeClosed;
        volatile Runnable beforeSnapPipePublishHook;
        private final java.util.concurrent.atomic.AtomicInteger pendingInputBytes = new java.util.concurrent.atomic.AtomicInteger(0);
        private final Object uiQueueLock = new Object();
        private final ArrayDeque<UiEvent> uiQueue = new ArrayDeque<>();
        private int uiQueuedBytes;
        private boolean uiFlowControl;
        private int peakUiQueuedBytes;
        private boolean uiDrainScheduled;

        private static final class UiEvent {
            final int kind;
            final byte[] data;
            final int a;
            final int b;
            final int c;
            final int d;
            final boolean flag;

            UiEvent(byte[] data) {
                this.kind = EVT_BYTES;
                this.data = data;
                this.a = 0; this.b = 0; this.c = 0; this.d = 0; this.flag = false;
            }

            UiEvent(int kind, int a, int b, int c, int d, boolean flag) {
                this.kind = kind;
                this.data = null;
                this.a = a; this.b = b; this.c = c; this.d = d; this.flag = flag;
            }
        }

        Attachment(String endpointSocket, boolean compatMode, String windowId, int attachGen,
                   int cols, int rows, int cw, int ch, int pixelWidth, JSONObject appearance, AttachListener target) {
            this.endpointSocket = endpointSocket;
            this.compatMode = compatMode;
            this.windowId = windowId;
            this.attachGen = attachGen;
            this.reqCols = cols;
            this.reqRows = rows;
            this.reqCw = cw;
            this.reqCh = ch;
            this.reqPixelWidth = pixelWidth;
            this.reqAppearance = appearance;
            this.target = target;
            this.beforeSnapPipePublishHook = nextBeforeSnapPipePublishHook;
        }

        void enableLiveInput() { liveInputEnabled = true; }
        boolean isAlive() { return !cancelled.get() && !transportClosed.get(); }
        int negotiatedMaxInputPayload() { return negotiatedMaxInputPayload; }

        void releaseUiPipe() {
            long toRelease = 0;
            synchronized (pipeLock) {
                uiPipeClosed = true;
                if (uiOwnsPipe) {
                    uiOwnsPipe = false;
                    if (!readerOwnsPipe && activeSnapPipe != 0) {
                        toRelease = activeSnapPipe;
                        activeSnapPipe = 0;
                    }
                }
            }
            if (toRelease != 0) GhosttyNative.snapStreamRelease(toRelease);
        }

        private void releaseReaderPipe() {
            long toRelease = 0;
            synchronized (pipeLock) {
                if (readerOwnsPipe) {
                    readerOwnsPipe = false;
                    if (!uiOwnsPipe && activeSnapPipe != 0) {
                        toRelease = activeSnapPipe;
                        activeSnapPipe = 0;
                    }
                }
            }
            if (toRelease != 0) GhosttyNative.snapStreamRelease(toRelease);
        }

        boolean sendInput(byte[] data, int off, int len) {
            if (!isAlive() || !liveInputEnabled || data == null || len <= 0) return false;
            if (off < 0 || off > data.length || len > data.length - off) return false;
            int framePayloadLimit = negotiatedMaxInputPayload;
            if (len > framePayloadLimit) return false;
            while (true) {
                int current = pendingInputBytes.get();
                if (current > MAX_PENDING_INPUT_BYTES - len) return false;
                if (pendingInputBytes.compareAndSet(current, current + len)) break;
            }
            byte[] payload = new byte[4 + len];
            putU32LE(payload, 0, attachGen);
            System.arraycopy(data, off, payload, 4, len);
            try {
                outExec.execute(() -> {
                    try {
                        writeRaw(FRAME_INPUT, payload);
                    } finally {
                        pendingInputBytes.addAndGet(-len);
                    }
                });
                return true;
            } catch (RejectedExecutionException full) {
                pendingInputBytes.addAndGet(-len);
                return false;
            }
        }

        int uiQueuedBytes() {
            synchronized (uiQueueLock) { return uiQueuedBytes; }
        }

        int peakUiQueuedBytes() {
            synchronized (uiQueueLock) { return peakUiQueuedBytes; }
        }

        private void clearUiQueue() {
            synchronized (uiQueueLock) {
                uiQueue.clear();
                uiQueuedBytes = 0;
                uiQueueLock.notifyAll();
            }
        }

        private boolean enqueueUiEvent(UiEvent event) {
            boolean schedule = false;
            int cap = Math.max(65536, maxUiQueueBytes);
            synchronized (uiQueueLock) {
                if (cancelled.get()) return true;
                if (event.data != null) {
                    if (uiFlowControl && event.data.length <= cap && event.data.length > cap - uiQueuedBytes) {
                        long waitDeadline = System.nanoTime() + UI_FLOW_CONTROL_WAIT_NS;
                        while (event.data.length > cap - uiQueuedBytes) {
                            if (cancelled.get() || transportClosed.get()) return true;
                            long remNs = waitDeadline - System.nanoTime();
                            if (remNs <= 0L) break;
                            long waitMs = Math.min(250L, Math.max(1L, (remNs + 999_999L) / 1_000_000L));
                            try { uiQueueLock.wait(waitMs); }
                            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
                        }
                    }
                    if (cancelled.get()) return true;
                    if (event.data.length > cap - uiQueuedBytes) {
                        uiQueue.clear();
                        uiQueuedBytes = 0;
                        return false;
                    }
                    uiQueuedBytes += event.data.length;
                    if (uiQueuedBytes > peakUiQueuedBytes) peakUiQueuedBytes = uiQueuedBytes;
                }
                uiQueue.addLast(event);
                if (!uiDrainScheduled) {
                    uiDrainScheduled = true;
                    schedule = true;
                }
            }
            if (schedule) main.post(this::drainUiQueue);
            return true;
        }

        private void drainUiQueue() {
            long deadline = System.nanoTime() + UI_DRAIN_SLICE_NS;
            int processedBytes = 0;
            while (true) {
                UiEvent event;
                synchronized (uiQueueLock) {
                    if (cancelled.get()) {
                        uiQueue.clear();
                        uiQueuedBytes = 0;
                        uiDrainScheduled = false;
                        return;
                    }
                    event = uiQueue.pollFirst();
                    if (event == null) {
                        uiDrainScheduled = false;
                        return;
                    }
                    if (event.data != null) {
                        uiQueuedBytes = Math.max(0, uiQueuedBytes - event.data.length);
                        uiQueueLock.notifyAll();
                    }
                }
                if (event.kind == EVT_BYTES) {
                    target.onBytes(attachGen, event.data);
                    processedBytes += event.data.length;
                } else if (event.kind == EVT_RESIZE_APPLIED) {
                    target.onResizeApplied(attachGen, event.a, event.b, event.c, event.d);
                } else if (event.kind == EVT_APPEARANCE_APPLIED) {
                    target.onAppearanceApplied(attachGen, event.a, event.b, event.flag);
                } else if (event.kind == EVT_EXIT) {
                    diagUrgent("pty.exit", "phase","exit","result","exited","exitCode",event.a,"session",windowId,"protocol","vtd","site","pty.exit");
                    target.onExit(attachGen, event.a);
                }
                if (processedBytes >= UI_DRAIN_SLICE_BYTES || System.nanoTime() >= deadline) {
                    boolean more;
                    synchronized (uiQueueLock) {
                        if (cancelled.get()) {
                            uiQueue.clear();
                            uiQueuedBytes = 0;
                            uiDrainScheduled = false;
                            return;
                        }
                        more = !uiQueue.isEmpty();
                        if (!more) uiDrainScheduled = false;
                    }
                    if (more) main.post(this::drainUiQueue);
                    return;
                }
            }
        }

        void sendResize(int cols, int rows, int cw, int ch, int pixelWidth) {
            if (!isAlive()) return;
            boolean fractional = pixelWidth > 0 && pixelWidth != cols * cw;
            byte[] payload = new byte[fractional ? 14 : 12];
            putU32LE(payload, 0, attachGen);
            putU16LE(payload, 4, cols);
            putU16LE(payload, 6, rows);
            putU16LE(payload, 8, cw);
            putU16LE(payload, 10, ch);
            if (fractional) putU16LE(payload, 12, pixelWidth);
            try { outExec.execute(() -> writeRaw(FRAME_RESIZE_REQ, payload)); }
            catch (RejectedExecutionException ignored) {}
        }

        void sendAppearance(JSONObject appearance) {
            if (!isAlive() || appearance == null) return;
            byte[] payload = appearance.toString().getBytes(StandardCharsets.UTF_8);
            try { outExec.execute(() -> writeRaw(FRAME_APPEARANCE_REQ, payload)); }
            catch (RejectedExecutionException ignored) {}
        }

        void sendScroll(int scrollBack) {
            if (!isAlive() || !liveInputEnabled) return;
            byte[] payload = new byte[8];
            putU32LE(payload, 0, attachGen);
            putU32LE(payload, 4, Math.max(0, scrollBack));
            try { outExec.execute(() -> writeRaw(FRAME_SCROLL_REQ, payload)); }
            catch (RejectedExecutionException ignored) {}
        }

        private void writeRaw(int type, byte[] payload) {
            synchronized (writeLock) {
                OutputStream current = out;
                if (current == null || !isAlive()) return;
                try { writeFrame(current, type, 0, payload, 0, payload.length); }
                catch (IOException ignored) { closeTransport(); }
            }
        }

        void start() {
            Thread reader = new Thread(this::runLoop, "LumaVtdAttach-" + windowId.substring(0, Math.min(6, windowId.length())));
            reader.setDaemon(true);
            reader.start();
        }

        private void runLoop() {
            long snapPipe = 0;
            try {
                LocalSocket current = connectSocket(endpointSocket);
                current.setSoTimeout(15000);
                synchronized (writeLock) {
                    if (!isAlive()) { current.close(); return; }
                    sock = current;
                    out = current.getOutputStream();
                }
                JSONObject hello = new JSONObject()
                    .put("token", token)
                    .put("proto", 4)
                    .put("abiId", abiId)
                    .put("role", "attach")
                    .put("lang", com.termux.terminal.LumaLang.code());
                byte[] hp = hello.toString().getBytes(StandardCharsets.UTF_8);
                writeRaw(FRAME_HELLO, hp);
                InputStream in = current.getInputStream();
                Frame hf = readFrame(in);
                if (hf.type != FRAME_HELLO_OK) throw new IOException("Unexpected VTD hello response");
                JSONObject hobj = new JSONObject(new String(hf.payload, StandardCharsets.UTF_8));
                boolean useCompat = compatMode || !hobj.optBoolean("abiMatch", false);
                int serverMaxFrameIn = hobj.optInt("maxFrameIn", LEGACY_MAX_FRAME_IN);
                if (serverMaxFrameIn < 64) serverMaxFrameIn = LEGACY_MAX_FRAME_IN;
                if (serverMaxFrameIn > MAX_FRAME_IN) serverMaxFrameIn = MAX_FRAME_IN;
                negotiatedMaxInputPayload = Math.max(0, serverMaxFrameIn - 4);

                JSONObject req = new JSONObject()
                    .put("id", windowId)
                    .put("attachGen", attachGen)
                    .put("cols", reqCols)
                    .put("rows", reqRows)
                    .put("cw", reqCw)
                    .put("ch", reqCh)
                    .put("pixelWidth", reqPixelWidth)
                    .put("uiAck", 1);
                if (reqAppearance != null) req.put("appearance", reqAppearance);
                if (useCompat) req.put("compatMode", "vt_formatter");
                writeRaw(FRAME_ATTACH, req.toString().getBytes(StandardCharsets.UTF_8));

                Frame mf = readFrame(in);
                if (mf.type == FRAME_ERROR) {
                    JSONObject err = new JSONObject(new String(mf.payload, StandardCharsets.UTF_8));
                    throw new IOException(err.optString("message", "VTD attach rejected"));
                }
                if (mf.type != FRAME_ATTACH_META) throw new IOException("Expected ATTACH_META");
                JSONObject meta = new JSONObject(new String(mf.payload, StandardCharsets.UTF_8));
                uiFlowControl = meta.optInt("uiAck") == 1;
                long expectedNext = meta.getLong("snapshotNext");
                String snapMode = meta.optString("snapMode", "ghostsnp");

                if ("ghostsnp".equals(snapMode)) {
                    synchronized (pipeLock) {
                        if (cancelled.get() || transportClosed.get() || uiPipeClosed) return;
                    }
                    long created = GhosttyNative.snapStreamCreate();
                    if (created == 0) throw new IOException("Failed to create snapshot stream");
                    Runnable hook = beforeSnapPipePublishHook;
                    if (hook != null) hook.run();
                    long aborted = 0;
                    synchronized (pipeLock) {
                        if (cancelled.get() || transportClosed.get() || uiPipeClosed) {
                            aborted = created;
                        } else {
                            activeSnapPipe = created;
                            readerOwnsPipe = true;
                            snapPipe = created;
                        }
                    }
                    if (aborted != 0) {
                        GhosttyNative.snapStreamRelease(aborted);
                        return;
                    }
                    boolean readyDispatched = false;
                    try {
                        while (isAlive()) {
                            Frame sf = readFrame(in);
                            if (sf.type == FRAME_SNAP_CHUNK) {
                                int pushFlags = GhosttyNative.snapStreamPush(snapPipe, sf.payload, 0, sf.payload.length);
                                if (pushFlags < 0) throw new IOException("Malformed GHOSTSNP stream: " + pushFlags);
                                if ((pushFlags & 1) != 0 && !readyDispatched) {
                                    boolean handoff = false;
                                    synchronized (pipeLock) {
                                        if (!cancelled.get() && !transportClosed.get() && !uiPipeClosed && activeSnapPipe == snapPipe) {
                                            uiOwnsPipe = true;
                                            handoff = true;
                                        }
                                    }
                                    if (handoff) {
                                        readyDispatched = true;
                                        final long p = snapPipe;
                                        main.post(() -> {
                                            if (cancelled.get()) releaseUiPipe();
                                            else target.onSnapshotReady(meta, p, this);
                                        });
                                    } else {
                                        break;
                                    }
                                } else if (readyDispatched) {
                                    main.post(() -> { if (!cancelled.get()) target.onSnapshotChunk(); });
                                }
                            } else if (sf.type == FRAME_SNAP_END) {
                                if (!readyDispatched) throw new IOException("Snapshot ended before READY marker");
                                main.post(() -> { if (!cancelled.get()) target.onSnapshotEnd(attachGen); });
                                break;
                            } else if (sf.type == FRAME_ERROR) {
                                JSONObject err = new JSONObject(new String(sf.payload, StandardCharsets.UTF_8));
                                throw new IOException(err.optString("message", "Snapshot error"));
                            } else {
                                throw new IOException("Unexpected frame during snapshot: " + sf.type);
                            }
                        }
                    } finally {
                        releaseReaderPipe();
                        snapPipe = 0;
                    }
                } else {
                    ByteArrayOutputStream vtBuf = new ByteArrayOutputStream();
                    while (isAlive()) {
                        Frame sf = readFrame(in);
                        if (sf.type == FRAME_SNAP_CHUNK) {
                            if (vtBuf.size() + sf.payload.length > MAX_INBOUND_FRAME)
                                throw new IOException("Compat snapshot too large");
                            vtBuf.write(sf.payload);
                        } else if (sf.type == FRAME_SNAP_END) {
                            byte[] bytes = vtBuf.toByteArray();
                            main.post(() -> { if (!cancelled.get()) target.onCompatVtSnapshot(meta, bytes, this); });
                            break;
                        } else if (sf.type == FRAME_ERROR) {
                            JSONObject err = new JSONObject(new String(sf.payload, StandardCharsets.UTF_8));
                            throw new IOException(err.optString("message", "Compat snapshot error"));
                        }
                    }
                }

                current.setSoTimeout(0);
                while (isAlive()) {
                    Frame ef = readFrame(in);
                    if (ef.type == FRAME_STREAM_EVT) {
                        if (ef.payload.length < 13) throw new IOException("Truncated STREAM_EVT");
                        int evtGen = readI32LE(ef.payload, 0);
                        if (evtGen != attachGen) continue;
                        long startSeq = readU64LE(ef.payload, 4);
                        int kind = ef.payload[12] & 0xff;
                        if (startSeq != expectedNext) {
                            clearUiQueue();
                            main.post(() -> { if (!cancelled.get()) target.onResnapshotNeeded(attachGen, "seq_gap"); });
                            return;
                        }
                        if (kind == EVT_BYTES) {
                            int bodyLen = ef.payload.length - 13;
                            expectedNext += bodyLen;
                            if (bodyLen > 0) {
                                byte[] data = Arrays.copyOfRange(ef.payload, 13, ef.payload.length);
                                if (!enqueueUiEvent(new UiEvent(data))) {
                                    main.post(() -> { if (!cancelled.get()) target.onResnapshotNeeded(attachGen, "ui_backpressure"); });
                                    return;
                                }
                            }
                        } else if (kind == EVT_RESIZE_APPLIED && ef.payload.length >= 21) {
                            expectedNext += 1;
                            int c = readU16LE(ef.payload, 13);
                            int r = readU16LE(ef.payload, 15);
                            int cw = readU16LE(ef.payload, 17);
                            int ch = readU16LE(ef.payload, 19);
                            enqueueUiEvent(new UiEvent(EVT_RESIZE_APPLIED, c, r, cw, ch, false));
                        } else if (kind == EVT_APPEARANCE_APPLIED && ef.payload.length >= 22) {
                            expectedNext += 1;
                            int fg = readI32LE(ef.payload, 13);
                            int bg = readI32LE(ef.payload, 17);
                            boolean dark = ef.payload[21] != 0;
                            enqueueUiEvent(new UiEvent(EVT_APPEARANCE_APPLIED, fg, bg, 0, 0, dark));
                        } else if (kind == EVT_EXIT && ef.payload.length >= 17) {
                            expectedNext += 1;
                            int code = readI32LE(ef.payload, 13);
                            enqueueUiEvent(new UiEvent(EVT_EXIT, code, 0, 0, 0, false));
                        }
                    } else if (ef.type == FRAME_RESNAP_REQUIRED) {
                        clearUiQueue();
                        JSONObject obj = new JSONObject(new String(ef.payload, StandardCharsets.UTF_8));
                        String reason = obj.optString("reason", "resnap");
                        main.post(() -> { if (!cancelled.get()) target.onResnapshotNeeded(attachGen, reason); });
                        return;
                    } else if (ef.type == FRAME_ERROR) {
                        JSONObject obj = new JSONObject(new String(ef.payload, StandardCharsets.UTF_8));
                        String code = obj.optString("code", "");
                        String msg = obj.optString("message", "VTD stream error");
                        if ("input_rejected".equals(code)) {
                            main.post(() -> { if (!cancelled.get()) target.onInputRejected(attachGen, msg); });
                            continue;
                        }
                        clearUiQueue();
                        main.post(() -> { if (!cancelled.get()) target.onError(attachGen, msg); });
                        return;
                    }
                }
            } catch (Exception e) {
                if (!cancelled.get()) {
                    diagEmit("pty.reconnect", "phase","reconnect","reason","stream_error","session",windowId,"protocol","vtd","site","pty.attach");
                    String msg = e.getMessage() == null ? "VTD connection closed" : e.getMessage();
                    main.post(() -> { if (!cancelled.get()) target.onError(attachGen, msg); });
                }
            } finally {
                releaseReaderPipe();
                closeTransport();
            }
        }

        private void closeTransport() {
            if (!transportClosed.compareAndSet(false, true)) return;
            diagEmit("pty.detach", "phase","detach","reason","close","session",windowId,"protocol","vtd","site","pty.detach");
            liveInputEnabled = false;
            synchronized (writeLock) {
                LocalSocket c = sock;
                sock = null;
                out = null;
                closeSocketQuietly(c);
            }
            outExec.shutdownNow();
        }

        @Override public void close() {
            cancelled.set(true);
            clearUiQueue();
            closeTransport();
        }
    }

    private static void closeSocketQuietly(LocalSocket s) {
        if (s == null) return;
        try { s.shutdownInput(); } catch (IOException ignored) {}
        try { s.shutdownOutput(); } catch (IOException ignored) {}
        try { s.close(); } catch (IOException ignored) {}
    }

    private void disconnectSocket() {
        LocalSocket current;
        synchronized (outputLock) {
            current = socket;
            socket = null;
            output = null;
        }
        writer.getQueue().clear();
        closeSocketQuietly(current);
    }

    @Override public void close() {
        closed = true;
        disconnectSocket();
        for (CompatControl c : new ArrayList<>(compatControls.values())) c.close();
        compatControls.clear();
        writer.shutdownNow();
    }
}
