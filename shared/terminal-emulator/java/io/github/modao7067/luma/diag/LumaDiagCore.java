package io.github.modao7067.luma.diag;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

public final class LumaDiagCore {
    private static final int MAX_EVENT_BYTES = 128 * 1024;
    private static final long PERIODIC_MAINTENANCE_MS = 10_000L;
    private static final String README_NAME = "README.txt";
    private static final String VERSION_NAME = "version.json";
    private static final String DEEP_MODE_FILE = "deep-mode.json";
    private static final String[] FAULT_DIRS = {"crash", "freeze", "exit"};
    private static final String README_TEXT =
        "Luma local diagnostics\n"
        + "All JSON and JSON Lines files are UTF-8. Timestamps use UTC ISO-8601 (for example 2026-01-01T00:00:00.000Z).\n"
        + "Each JSONL line is one complete JSON object. Ignore an incomplete final line when reading a file while it is active.\n"
        + "The build identifier is recorded in version.json and in each event's run/build fields.\n"
        + "Use Settings > Diagnostics & logs to export a ZIP, or copy this folder while the app can access it.\n"
        + "Shared-directory mirrors are optional copies chosen by the user and may remain after uninstall.\n";

    private static final Object INIT_LOCK = new Object();
    private static volatile LumaDiagCore INSTANCE;

    private final DiagConfig config;
    private final DiagIdMapper ids = new DiagIdMapper();
    private final DiagSanitizer sanitizer;
    private final DiagThrottle throttle;
    private final AtomicLong seq = new AtomicLong(0L);
    private final AtomicLong seenEpoch;
    private final Object queueLock = new Object();
    private final ArrayDeque<Queued> queue = new ArrayDeque<>();
    private long queuedBytes;
    private boolean urgentPending;
    private boolean flushRequested;
    private long flushGeneration;
    private final Object flushMonitor = new Object();
    private final ReentrantLock writeLock = new ReentrantLock();
    private final Map<String, CategoryWriter> writers = new LinkedHashMap<>();
    private final Map<String, Integer> nextSeqByCategory = new HashMap<>();
    private final Thread writerThread;
    private volatile boolean closed;
    private volatile boolean initDone;
    private volatile boolean primaryAvailable;
    private volatile File activeLogDir;
    private volatile String activeBuildId;
    private volatile String activeProc;
    private volatile long lastSuccessAt;
    private volatile long lastFailureAt;
    private volatile String lastFailureReason = "unknown";
    private volatile long droppedTotal;
    private long droppedPendingQueue;
    private long droppedPendingTooLarge;
    private long dropWindowStartMs;
    private volatile boolean deepActive;
    private volatile long deepExpiresWallMs;
    private volatile long deepExpiresMonoMs;
    private final AtomicInteger freezeIncidentCounter = new AtomicInteger(0);
    private final AtomicInteger crashIncidentCounter = new AtomicInteger(0);
    private volatile long lastMaintenanceMs;
    private volatile boolean maintenanceRequested = true;

    public LumaDiagCore(DiagConfig config) {
        if (config == null) throw new IllegalArgumentException("config is required");
        this.config = config;
        this.activeLogDir = config.logDir();
        this.activeBuildId = config.buildId();
        this.activeProc = config.proc();
        this.sanitizer = new DiagSanitizer(config, ids, this::isDeepMode);
        this.throttle = new DiagThrottle(config.monoMs());
        this.seenEpoch = new AtomicLong(DiagEpoch.read(config.stateDir()));
        this.primaryAvailable = config.logDir() != null;
        this.writerThread = new Thread(this::writerLoop, "LumaDiagWriter");
        this.writerThread.setDaemon(true);
        this.writerThread.start();
    }

    public static LumaDiagCore initialize(DiagConfig config) {
        if (config == null) throw new IllegalArgumentException("config is required");
        synchronized (INIT_LOCK) {
            LumaDiagCore existing = INSTANCE;
            if (existing != null && !existing.closed) {
                existing.adoptConfig(config);
                return existing;
            }
            LumaDiagCore created = new LumaDiagCore(config);
            INSTANCE = created;
            return created;
        }
    }

    public static LumaDiagCore open(DiagConfig config) {
        return new LumaDiagCore(config);
    }

    public static LumaDiagCore get() {
        LumaDiagCore current = INSTANCE;
        return current != null && !current.closed ? current : null;
    }

    public static void shutdown() {
        synchronized (INIT_LOCK) {
            LumaDiagCore current = INSTANCE;
            INSTANCE = null;
            if (current != null) current.close();
        }
    }

    private void adoptConfig(DiagConfig fresh) {
        if (fresh == null) return;
        boolean procChanged = !fresh.proc().equals(activeProc);
        if (procChanged) {
            writeLock.lock();
            try {
                closeAllWritersInternal();
                activeProc = fresh.proc();
            } finally {
                writeLock.unlock();
            }
        }
        if ("unknown".equals(activeBuildId) && !"unknown".equals(fresh.buildId())) {
            activeBuildId = fresh.buildId();
        }
        if (activeLogDir == null && fresh.logDir() != null) {
            activeLogDir = fresh.logDir();
            primaryAvailable = DiagFiles.probeWritable(activeLogDir);
            maintenanceRequested = true;
        }
    }

    public DiagConfig config() { return config; }
    public String runId() { return config.runId(); }
    public String proc() { return activeProc; }
    public String buildId() { return activeBuildId; }
    public DiagIdMapper idMapper() { return ids; }
    public DiagSanitizer sanitizer() { return sanitizer; }
    public DiagThrottle throttle() { return throttle; }
    public boolean allowSample(String key, long windowMs) { return throttle.allow(key, windowMs); }
    public Map<String, Number> runtimeMetrics() { return DiagRuntimeMetrics.sample(); }

    public DiagEvent sanitize(String module, String event, Map<String, ?> fields) {
        return sanitizer.sanitize(module, event, fields, 0L);
    }

    public boolean emit(String module, String event) {
        return emit(module, event, Collections.emptyMap());
    }

    public boolean emit(String module, String event, Map<String, ?> fields) {
        if (closed) return false;
        long next = seq.incrementAndGet();
        DiagEvent sanitized = sanitizer.sanitize(module, event, fields, next);
        return enqueue(sanitized, false);
    }

    public boolean emitUrgent(String module, String event) {
        return emitUrgent(module, event, Collections.emptyMap());
    }

    public boolean emitUrgent(String module, String event, Map<String, ?> fields) {
        if (closed) return false;
        long next = seq.incrementAndGet();
        DiagEvent sanitized = sanitizer.sanitize(module, event, fields, next);
        return enqueue(sanitized, true);
    }

    public boolean record(DiagEvent event) {
        if (closed || event == null) return false;
        long next = seq.incrementAndGet();
        DiagEvent copy = event.withSeqAndRun(next, config.runId());
        return enqueue(copy, false);
    }

    public boolean recordImported(String module, String event, Map<String, ?> fields, String originRun, long originSeq) {
        if (closed) return false;
        String safeRun = originRun != null && originRun.trim().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,47}")
            ? originRun.trim() : "unknown";
        long safeSeq = originSeq < 0L ? 0L : Math.min(originSeq, 1_000_000_000_000L);
        DiagEvent imported = sanitizer.sanitizeImported(module, event, fields, safeRun, safeSeq);
        boolean queued = enqueue(imported, false);
        LinkedHashMap<String, Object> receivedFields = new LinkedHashMap<>();
        if (fields != null) {
            for (String key : new String[]{"session", "trace", "span", "parent", "protocol", "visibility", "source"}) {
                if (fields.containsKey(key) && fields.get(key) != null) receivedFields.put(key, fields.get(key));
            }
        }
        receivedFields.put("phase", "received");
        receivedFields.put("result", "ok");
        receivedFields.put("revision", safeRun);
        receivedFields.put("site", "bridge.diagnostics");
        receivedFields.put("metrics", DiagFields.of("originSeq", Long.valueOf(safeSeq)));
        long localSeq = seq.incrementAndGet();
        DiagEvent received = sanitizer.sanitizeImported("bridge", "bridge.received", receivedFields, config.runId(), localSeq);
        enqueue(received, false);
        return queued;
    }

    private boolean enqueue(DiagEvent event, boolean urgent) {
        if (event == null) return false;
        long nowMs = config.clock().millis();
        String json = event.toJson();
        byte[] payload = (json + "\n").getBytes(StandardCharsets.UTF_8);
        if (payload.length > MAX_EVENT_BYTES) {
            synchronized (queueLock) {
                addDropLocked(1L, true, nowMs);
                queueLock.notifyAll();
            }
            return false;
        }
        long epochTag = seenEpoch.get();
        synchronized (queueLock) {
            if (closed) return false;
            while (queue.size() >= config.queueCapacity() || queuedBytes + payload.length > config.queueMaxBytes()) {
                if (!urgent) break;
                Queued victim = null;
                for (Queued candidate : queue) {
                    if (!candidate.urgent) {
                        victim = candidate;
                        break;
                    }
                }
                if (victim == null) break;
                queue.remove(victim);
                queuedBytes -= victim.line.length;
                droppedTotal++;
                addDropLocked(1L, false, nowMs);
            }
            if (queue.size() >= config.queueCapacity() || queuedBytes + payload.length > config.queueMaxBytes()) {
                droppedTotal++;
                addDropLocked(1L, false, nowMs);
                queueLock.notifyAll();
                return false;
            }
            queue.addLast(new Queued(event.module, payload, epochTag, urgent));
            queuedBytes += payload.length;
            if (urgent || queuedBytes >= config.flushBytes()) {
                urgentPending = urgentPending || urgent;
                queueLock.notifyAll();
            }
            return true;
        }
    }

    private void addDropLocked(long count, boolean tooLarge, long nowMs) {
        if (dropWindowStartMs == 0L) dropWindowStartMs = nowMs;
        if (tooLarge) droppedPendingTooLarge += count;
        else droppedPendingQueue += count;
    }

    private static final class Queued {
        final String module;
        final byte[] line;
        final long epoch;
        final boolean urgent;

        Queued(String module, byte[] line, long epoch, boolean urgent) {
            this.module = module;
            this.line = line;
            this.epoch = epoch;
            this.urgent = urgent;
        }
    }

    private static final class CategoryWriter {
        final File root;
        final String module;
        final String date;
        final int seq;
        final File file;
        final FileOutputStream fileOut;
        final BufferedOutputStream out;
        long bytes;

        CategoryWriter(File root, String module, String date, int seq, File file, FileOutputStream fileOut, long bytes) {
            this.root = root;
            this.module = module;
            this.date = date;
            this.seq = seq;
            this.file = file;
            this.fileOut = fileOut;
            this.out = new BufferedOutputStream(fileOut, 32 * 1024);
            this.bytes = bytes;
        }
    }

    private void writerLoop() {
        try {
            writerStartup();
        } catch (Exception failure) {
            recordFailure("io_error");
        }
        while (true) {
            try {
                checkEpochAdvance();
                if (!primaryAvailable && activeLogDir != null && !closed) {
                    if (DiagFiles.probeWritable(activeLogDir)) {
                        recoverStaging();
                    }
                }
            } catch (Exception ignored) {
            }
            List<Queued> batch = null;
            boolean anyUrgent = false;
            boolean flushOnly = false;
            synchronized (queueLock) {
                if (!closed && queue.isEmpty() && !flushRequested) {
                    try {
                        queueLock.wait(config.flushIntervalMs());
                    } catch (InterruptedException interrupted) {
                        if (closed) Thread.currentThread().interrupt();
                    }
                }
                if (!queue.isEmpty()) {
                    batch = new ArrayList<>(queue);
                    queue.clear();
                    queuedBytes = 0L;
                    anyUrgent = urgentPending;
                    urgentPending = false;
                }
                if (flushRequested) {
                    flushRequested = false;
                    flushOnly = true;
                }
            }
            boolean didWork = false;
            if (batch != null) {
                writeLock.lock();
                try {
                    writeBatchInternal(batch, anyUrgent);
                } finally {
                    writeLock.unlock();
                }
                didWork = true;
            }
            if (flushOnly) {
                writeLock.lock();
                try {
                    flushStreams(false);
                } catch (Exception failure) {
                    recordFailure("io_error");
                } finally {
                    writeLock.unlock();
                }
                didWork = true;
            }
            if (didWork) {
                synchronized (flushMonitor) {
                    flushGeneration++;
                    flushMonitor.notifyAll();
                }
                synchronized (queueLock) {
                    if (queue.isEmpty()) queueLock.notifyAll();
                }
            }
            try {
                long now = config.clock().millis();
                if (maintenanceRequested || now - lastMaintenanceMs >= PERIODIC_MAINTENANCE_MS) {
                    if (!closed) runMaintenance();
                }
            } catch (Exception ignored) {
            }
            if (closed) {
                boolean empty;
                synchronized (queueLock) {
                    empty = queue.isEmpty() && !flushRequested;
                }
                if (empty) break;
            }
        }
        writeLock.lock();
        try {
            closeAllWritersInternal();
        } finally {
            writeLock.unlock();
        }
    }

    private void writerStartup() {
        try {
            if (!config.stateDir().isDirectory()) config.stateDir().mkdirs();
            File staleDeep = new File(config.stateDir(), DEEP_MODE_FILE);
            if (staleDeep.isFile()) staleDeep.delete();
        } catch (Exception ignored) {
        }
        writeLock.lock();
        try {
            primaryAvailable = activeLogDir != null && DiagFiles.probeWritable(activeLogDir);
            if (primaryAvailable) {
                applyPendingClearInternal();
                if (hasStagingFiles()) recoverStagingInternal();
            }
            writeBaseFileInternal(README_NAME, README_TEXT.getBytes(StandardCharsets.UTF_8));
            writeVersionSnapshotInternal();
            lastMaintenanceMs = config.clock().millis();
            cleanupInternal();
            maintenanceRequested = false;
            initDone = true;
        } finally {
            writeLock.unlock();
        }
    }

    private void checkEpochAdvance() {
        long disk = DiagEpoch.read(config.stateDir());
        long seen = seenEpoch.get();
        if (disk <= seen) return;
        seenEpoch.set(disk);
        writeLock.lock();
        try {
            closeAllWritersInternal();
        } finally {
            writeLock.unlock();
        }
        synchronized (queueLock) {
            if (!queue.isEmpty()) {
                ArrayDeque<Queued> kept = new ArrayDeque<>();
                long keptBytes = 0L;
                for (Queued item : queue) {
                    if (item.epoch >= disk) {
                        kept.addLast(item);
                        keptBytes += item.line.length;
                    }
                }
                queue.clear();
                queue.addAll(kept);
                queuedBytes = keptBytes;
            }
            queueLock.notifyAll();
        }
        maintenanceRequested = true;
    }

    private void writeBatchInternal(List<Queued> batch, boolean anyUrgent) {
        File root = activeRoot();
        long written = 0L;
        for (Queued item : batch) {
            if (item.epoch < seenEpoch.get()) continue;
            try {
                writeLineInternal(root, item.module, item.line);
                written++;
            } catch (IOException primaryFailure) {
                recordFailure("io_error");
                closeAllWritersInternal();
                boolean wasPrimary = activeLogDir != null && sameFile(root, activeLogDir);
                if (wasPrimary) {
                    primaryAvailable = false;
                    root = config.stagingDir();
                    try {
                        writeLineInternal(root, item.module, item.line);
                        written++;
                    } catch (IOException ignored) {
                        recordWriterDrop();
                    }
                } else {
                    recordWriterDrop();
                }
            }
        }
        boolean summaryWritten = writeDropSummariesInternal(root);
        try {
            flushStreams(anyUrgent);
            if (written > 0L || summaryWritten) lastSuccessAt = config.clock().millis();
        } catch (IOException flushFailure) {
            recordFailure("io_error");
            closeAllWritersInternal();
            if (activeLogDir != null && sameFile(root, activeLogDir)) primaryAvailable = false;
        }
    }

    private boolean sameFile(File left, File right) {
        if (left == null || right == null) return false;
        try {
            return left.getCanonicalFile().equals(right.getCanonicalFile());
        } catch (Exception ignored) {
            return left.getAbsolutePath().equals(right.getAbsolutePath());
        }
    }

    private boolean hasDroppedPending() {
        synchronized (queueLock) {
            return droppedPendingQueue > 0L || droppedPendingTooLarge > 0L;
        }
    }

    private void recordWriterDrop() {
        synchronized (queueLock) {
            droppedTotal++;
            addDropLocked(1L, false, config.clock().millis());
        }
    }

    private boolean writeDropSummariesInternal(File root) {
        long queueDropped;
        long largeDropped;
        long window;
        synchronized (queueLock) {
            queueDropped = droppedPendingQueue;
            largeDropped = droppedPendingTooLarge;
            droppedPendingQueue = 0L;
            droppedPendingTooLarge = 0L;
            long start = dropWindowStartMs;
            dropWindowStartMs = 0L;
            window = start == 0L ? 0L : Math.max(0L, config.clock().millis() - start);
        }
        boolean wrote = false;
        if (queueDropped > 0L) wrote |= writeSummaryLine(root, queueDropped, "queue_full", window);
        if (largeDropped > 0L) wrote |= writeSummaryLine(root, largeDropped, "too_large", window);
        return wrote;
    }

    private boolean writeSummaryLine(File root, long dropped, String reason, long windowMs) {
        long next = seq.incrementAndGet();
        DiagEvent summary = sanitizer.sanitize("app", "write.dropped",
            DiagFields.of("dropped", Long.valueOf(dropped), "reason", reason, "windowMs", Long.valueOf(windowMs)), next);
        byte[] line = (summary.toJson() + "\n").getBytes(StandardCharsets.UTF_8);
        try {
            writeLineInternal(root, "app", line);
            return true;
        } catch (IOException ignored) {
            return false;
        }
    }

    private void writeLineInternal(File root, String module, byte[] line) throws IOException {
        String safeModule = DiagSanitizer.normalizeModule(module);
        long now = config.clock().millis();
        String date = Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC).toLocalDate().toString();
        CategoryWriter current = writers.get(safeModule);
        if (current != null) {
            boolean rootChanged = !sameFile(current.root, root);
            boolean dateChanged = !current.date.equals(date);
            boolean sizeFull = current.bytes > 0L && current.bytes + line.length > config.maxChunkBytes();
            if (rootChanged || dateChanged || sizeFull) {
                writers.remove(safeModule);
                try {
                    closeWriter(current, true);
                } finally {
                    maintenanceRequested = true;
                }
                current = null;
            }
        }
        if (current == null) {
            current = openWriter(root, safeModule, date);
            writers.put(safeModule, current);
        }
        current.out.write(line);
        current.bytes += line.length;
    }

    private CategoryWriter openWriter(File root, String module, String date) throws IOException {
        if (root == null) throw new IOException("No active diagnostics root");
        if (Files.isSymbolicLink(root.toPath())) throw new IOException("Diagnostics root is a symbolic link");
        File directory = new File(root, module);
        if (Files.isSymbolicLink(directory.toPath())) throw new IOException("Category directory is a symbolic link");
        if (!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory()) {
            throw new IOException("Cannot create category directory");
        }
        int seqValue = nextSeqByCategory.containsKey(module) ? nextSeqByCategory.get(module).intValue() : 1;
        File file = chunkFile(root, module, date, seqValue);
        int guard = 0;
        while (file.exists() && guard++ < 1024) {
            seqValue++;
            file = chunkFile(root, module, date, seqValue);
        }
        if (file.exists() || Files.isSymbolicLink(file.toPath())) throw new IOException("Chunk path unavailable");
        if (!DiagFiles.isSafeChild(root, file)) throw new IOException("Chunk path escaped root");
        FileOutputStream fos = new FileOutputStream(file, true);
        long existing = file.length();
        nextSeqByCategory.put(module, Integer.valueOf(seqValue + 1));
        return new CategoryWriter(root, module, date, seqValue, file, fos, existing);
    }

    private File chunkFile(File root, String module, String date, int seqValue) {
        String name = date + "." + activeProc + "-" + config.runId() + "."
            + String.format(Locale.ROOT, "%03d", Integer.valueOf(seqValue)) + ".jsonl";
        return new File(new File(root, module), name);
    }

    private void closeWriter(CategoryWriter writer, boolean sync) throws IOException {
        if (writer == null) return;
        IOException failure = null;
        try {
            writer.out.flush();
            if (sync) writer.fileOut.getFD().sync();
        } catch (IOException error) {
            failure = error;
        }
        try {
            writer.out.close();
        } catch (IOException error) {
            if (failure == null) failure = error;
        }
        if (failure != null) throw failure;
    }

    private void closeAllWritersInternal() {
        for (CategoryWriter writer : new ArrayList<>(writers.values())) {
            try {
                closeWriter(writer, false);
            } catch (Exception ignored) {
            }
        }
        writers.clear();
    }

    private void flushStreams(boolean sync) throws IOException {
        for (CategoryWriter writer : writers.values()) {
            writer.out.flush();
            if (sync) writer.fileOut.getFD().sync();
        }
    }

    private File activeRoot() {
        if (primaryAvailable && activeLogDir != null) return activeLogDir;
        return config.stagingDir();
    }

    private String activeRootPath() {
        File root = activeRoot();
        return root == null ? "unknown" : root.getAbsolutePath();
    }

    private void recordFailure(String reason) {
        lastFailureAt = config.clock().millis();
        lastFailureReason = reason == null ? "unknown" : reason;
    }

    public boolean flush() {
        return flush(1000L);
    }

    public boolean flush(long timeoutMs) {
        long bounded = Math.max(1L, timeoutMs);
        long target;
        synchronized (flushMonitor) {
            target = flushGeneration + 1L;
        }
        synchronized (queueLock) {
            if (closed && queue.isEmpty()) return true;
            flushRequested = true;
            queueLock.notifyAll();
        }
        long deadline = System.nanoTime() + bounded * 1_000_000L;
        synchronized (flushMonitor) {
            while (flushGeneration < target) {
                long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
                if (remainingMs <= 0L) break;
                try {
                    flushMonitor.wait(remainingMs);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return flushGeneration >= target;
        }
    }

    public boolean flushForExport() {
        return flushForExport(500L);
    }

    public boolean flushForExport(long timeoutMs) {
        long bounded = timeoutMs <= 0L ? 500L : Math.min(500L, timeoutMs);
        return flush(bounded);
    }

    public boolean clearLogs() {
        long next = DiagEpoch.increment(config.stateDir());
        if (next <= 0L) next = seenEpoch.get() + 1L;
        seenEpoch.set(next);
        synchronized (queueLock) {
            queue.clear();
            queuedBytes = 0L;
            urgentPending = false;
            droppedPendingQueue = 0L;
            droppedPendingTooLarge = 0L;
            dropWindowStartMs = 0L;
            queueLock.notifyAll();
        }
        writeLock.lock();
        try {
            closeAllWritersInternal();
            DiagFiles.deleteContents(config.stagingDir());
            boolean primaryOk = activeLogDir != null && DiagFiles.probeWritable(activeLogDir);
            primaryAvailable = primaryOk;
            if (primaryOk) {
                DiagFiles.deleteContents(activeLogDir);
                DiagEpoch.clearPendingClear(config.stateDir());
            } else {
                DiagEpoch.writePendingClear(config.stateDir(), next);
            }
            maintenanceRequested = false;
            lastMaintenanceMs = config.clock().millis();
            return true;
        } catch (Exception failure) {
            recordFailure("io_error");
            return false;
        } finally {
            writeLock.unlock();
        }
    }

    public int recoverStaging() {
        writeLock.lock();
        try {
            if (activeLogDir == null) return 0;
            if (!DiagFiles.probeWritable(activeLogDir)) {
                primaryAvailable = false;
                return 0;
            }
            primaryAvailable = true;
            closeAllWritersInternal();
            applyPendingClearInternal();
            return recoverStagingInternal();
        } catch (Exception failure) {
            recordFailure("io_error");
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    private void applyPendingClearInternal() {
        if (!primaryAvailable || activeLogDir == null) return;
        long pending = DiagEpoch.readPendingClear(config.stateDir());
        if (pending <= 0L) return;
        DiagFiles.deleteContents(activeLogDir);
        DiagEpoch.clearPendingClear(config.stateDir());
        if (pending > seenEpoch.get()) seenEpoch.set(pending);
    }

    private boolean hasStagingFiles() {
        return stagingFilesCount() > 0;
    }

    private int recoverStagingInternal() {
        File staging = config.stagingDir();
        if (activeLogDir == null || staging == null || !DiagFiles.isDirectory(staging)) return 0;
        DiagLock lock = DiagLock.tryAcquire(new File(config.stateDir(), "maintenance.lock"));
        if (lock == null) return 0;
        int recovered = 0;
        try {
            List<File> files = new ArrayList<>();
            collectFiles(staging, files);
            for (File source : files) {
                try {
                    if (Files.isSymbolicLink(source.toPath())) continue;
                    String relative = relativePath(staging, source);
                    if (relative == null) continue;
                    File target = new File(activeLogDir, relative);
                    if (!DiagFiles.isSafeChild(activeLogDir, target)) continue;
                    boolean ok;
                    if (relative.endsWith(".jsonl")) ok = recoverJsonl(source, target);
                    else ok = recoverPlain(source, target);
                    if (ok && source.delete()) recovered++;
                } catch (Exception ignored) {
                }
            }
            removeEmptyDirectories(staging);
            if (recovered > 0) lastSuccessAt = config.clock().millis();
        } finally {
            lock.close();
        }
        return recovered;
    }

    private boolean recoverJsonl(File source, File target) {
        if (Files.isSymbolicLink(target.toPath())) return false;
        if (!target.exists()) return DiagFiles.copyAtomic(source, target);
        List<String> existingLines = DiagFiles.completeLines(target, 8 * 1024 * 1024);
        Set<String> existing = new HashSet<>(existingLines);
        List<String> sourceLines = DiagFiles.completeLines(source, 8 * 1024 * 1024);
        List<String> missing = new ArrayList<>();
        for (String line : sourceLines) {
            if (existing.add(line)) missing.add(line);
        }
        if (missing.isEmpty()) return true;
        try (FileOutputStream out = new FileOutputStream(target, true)) {
            for (String line : missing) {
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.write('\n');
            }
            out.flush();
            out.getFD().sync();
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean recoverPlain(File source, File target) {
        if (Files.isSymbolicLink(target.toPath())) return false;
        if (!target.exists() || source.lastModified() > target.lastModified()) {
            return DiagFiles.copyAtomic(source, target);
        }
        return true;
    }

    private String relativePath(File root, File file) {
        try {
            String rootPath = root.getCanonicalPath();
            String filePath = file.getCanonicalPath();
            if (!filePath.startsWith(rootPath + File.separator)) return null;
            String relative = filePath.substring(rootPath.length() + 1);
            if (relative.startsWith("/") || relative.contains("..") || relative.indexOf('\\') >= 0) return null;
            return relative.replace(File.separatorChar, '/');
        } catch (Exception ignored) {
            return null;
        }
    }

    private void collectFiles(File directory, List<File> out) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            try {
                if (Files.isSymbolicLink(child.toPath())) continue;
            } catch (Exception ignored) {
                continue;
            }
            if (child.isDirectory()) collectFiles(child, out);
            else if (child.isFile()) out.add(child);
        }
    }

    private void removeEmptyDirectories(File directory) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            try {
                if (Files.isSymbolicLink(child.toPath())) continue;
            } catch (Exception ignored) {
                continue;
            }
            if (child.isDirectory()) removeEmptyDirectories(child);
        }
        if (directory != null) {
            String[] remaining = directory.list();
            if (remaining != null && remaining.length == 0 && !directory.equals(config.stagingDir())) directory.delete();
        }
    }

    public int runMaintenance() {
        writeLock.lock();
        try {
            if (activeLogDir != null && DiagFiles.probeWritable(activeLogDir)) {
                primaryAvailable = true;
                applyPendingClearInternal();
                if (hasStagingFiles()) recoverStagingInternal();
            } else if (activeLogDir != null) {
                primaryAvailable = false;
            }
            int deleted = cleanupInternal();
            lastMaintenanceMs = config.clock().millis();
            maintenanceRequested = false;
            return deleted;
        } catch (Exception failure) {
            recordFailure("io_error");
            return 0;
        } finally {
            writeLock.unlock();
        }
    }

    private int cleanupInternal() {
        int deleted = 0;
        Set<String> activePaths = new HashSet<>();
        for (CategoryWriter writer : writers.values()) {
            try {
                activePaths.add(writer.file.getCanonicalPath());
            } catch (Exception ignored) {
            }
        }
        if (primaryAvailable && activeLogDir != null) deleted += cleanupRoot(activeLogDir, activePaths);
        if (!primaryAvailable) deleted += cleanupRoot(config.stagingDir(), activePaths);
        return deleted;
    }

    private int cleanupRoot(File root, Set<String> activePaths) {
        if (root == null || !DiagFiles.isDirectory(root)) return 0;
        DiagLock lock = DiagLock.tryAcquire(new File(config.stateDir(), "maintenance.lock"));
        if (lock == null) return 0;
        int deleted = 0;
        try {
            long now = config.clock().millis();
            List<File> ordinary = new ArrayList<>();
            List<File> faults = new ArrayList<>();
            collectFiles(root, ordinary);
            List<File> all = new ArrayList<>(ordinary);
            ordinary.clear();
            for (File file : all) {
                String relative = relativePath(root, file);
                if (relative == null) continue;
                String canonical;
                try {
                    canonical = file.getCanonicalPath();
                } catch (Exception ignored) {
                    continue;
                }
                if (activePaths.contains(canonical)) continue;
                if (isFaultPath(relative)) faults.add(file);
                else if (relative.endsWith(".jsonl")) ordinary.add(file);
            }
            long ordinaryTotal = sumLengths(ordinary);
            long ordinaryBudget = Math.max(0L, config.maxTotalBytes() - config.faultReserveBytes());
            Collections.sort(ordinary, FILE_AGE_ORDER);
            for (File file : ordinary) {
                boolean expired = file.lastModified() < now - config.retentionMs();
                if (!expired && ordinaryTotal <= ordinaryBudget) continue;
                long length = file.length();
                if (file.delete()) {
                    ordinaryTotal -= length;
                    deleted++;
                }
            }
            List<File> faultFiles = new ArrayList<>(faults);
            long faultTotal = sumLengths(faultFiles);
            Collections.sort(faultFiles, FILE_AGE_ORDER);
            for (int i = 0; i < faultFiles.size() && faultTotal > config.faultReserveBytes() && faultFiles.size() > 1; i++) {
                File file = faultFiles.get(i);
                if (i == faultFiles.size() - 1) break;
                long length = file.length();
                if (file.delete()) {
                    faultTotal -= length;
                    deleted++;
                }
            }
        } finally {
            lock.close();
        }
        return deleted;
    }

    private static final Comparator<File> FILE_AGE_ORDER = new Comparator<File>() {
        @Override
        public int compare(File left, File right) {
            int byTime = Long.compare(left.lastModified(), right.lastModified());
            if (byTime != 0) return byTime;
            return left.getAbsolutePath().compareTo(right.getAbsolutePath());
        }
    };

    private static long sumLengths(List<File> files) {
        long total = 0L;
        for (File file : files) total += Math.max(0L, file.length());
        return total;
    }

    private static boolean isFaultPath(String relative) {
        for (String directory : FAULT_DIRS) {
            if (relative.startsWith(directory + "/")) return true;
        }
        return false;
    }

    public boolean writeDeviceSnapshot(String api, String os, String model, String abi, int memoryClassMb) {
        LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
        fields.put("api", api);
        fields.put("os", os);
        fields.put("model", model);
        fields.put("abi", abi);
        fields.put("memoryClassMb", memoryClassMb >= 0 ? String.valueOf(memoryClassMb) : null);
        return writeSnapshot("device", fields);
    }

    public boolean writeEnvironmentSnapshot(String mode, String installed, String rootReachable) {
        LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
        fields.put("mode", mode);
        fields.put("installed", installed);
        fields.put("rootReachable", rootReachable);
        return writeSnapshot("environment", fields);
    }

    public boolean writeVersionSnapshot() {
        writeLock.lock();
        try {
            return writeVersionSnapshotInternal();
        } finally {
            writeLock.unlock();
        }
    }

    public boolean writeReadme() {
        writeLock.lock();
        try {
            return writeBaseFileInternal(README_NAME, README_TEXT.getBytes(StandardCharsets.UTF_8));
        } finally {
            writeLock.unlock();
        }
    }

    public boolean writeSnapshot(String name, Map<String, ?> fields) {
        if (name == null) return false;
        LinkedHashMap<String, Object> map;
        if ("device".equals(name)) {
            map = buildDeviceSnapshotMap(fields == null ? Collections.emptyMap() : fields);
        } else if ("environment".equals(name)) {
            map = buildEnvironmentSnapshotMap(fields == null ? Collections.emptyMap() : fields);
        } else if ("version".equals(name)) {
            map = buildVersionSnapshotMap(fields == null ? Collections.emptyMap() : fields);
        } else {
            return false;
        }
        writeLock.lock();
        try {
            return writeSnapshotInternal(name + ".json", map);
        } finally {
            writeLock.unlock();
        }
    }

    private LinkedHashMap<String, Object> snapshotEnvelope() {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("schema", Integer.valueOf(1));
        out.put("capturedAt", Instant.ofEpochMilli(config.clock().millis()).toString());
        out.put("run", config.runId());
        out.put("build", activeBuildId);
        return out;
    }

    private LinkedHashMap<String, Object> buildDeviceSnapshotMap(Map<String, ?> fields) {
        LinkedHashMap<String, Object> out = snapshotEnvelope();
        out.put("api", DiagSanitizer.sanitizeSnapshotString(firstValue(fields, "api", "apiLevel", "sdk")));
        out.put("os", DiagSanitizer.sanitizeSnapshotString(firstValue(fields, "os", "release", "osVersion")));
        out.put("model", DiagSanitizer.sanitizeSnapshotString(firstValue(fields, "model", "device")));
        out.put("abi", DiagSanitizer.sanitizeSnapshotString(firstValue(fields, "abi", "supportedAbis")));
        Long memory = DiagSanitizer.longValue(firstValue(fields, "memoryClassMb", "memoryClass"), 0L, 1_000_000L);
        out.put("memoryClassMb", memory == null ? "unknown" : String.valueOf(memory));
        return out;
    }

    private LinkedHashMap<String, Object> buildEnvironmentSnapshotMap(Map<String, ?> fields) {
        LinkedHashMap<String, Object> out = snapshotEnvelope();
        out.put("mode", DiagSanitizer.snapshotMode(firstValue(fields, "mode", "environment", "runtime")));
        out.put("installed", DiagSanitizer.snapshotState(firstValue(fields, "installed", "installState")));
        out.put("rootReachable", DiagSanitizer.snapshotState(firstValue(fields, "rootReachable", "root")));
        out.put("sampledAt", out.get("capturedAt"));
        return out;
    }

    private LinkedHashMap<String, Object> buildVersionSnapshotMap(Map<String, ?> fields) {
        LinkedHashMap<String, Object> out = snapshotEnvelope();
        out.put("versionName", DiagConfig.sanitizeVersionValue(config.versionName(), "unknown"));
        out.put("versionCode", String.valueOf(config.versionCode()));
        out.put("diagBuildId", activeBuildId);
        String[] keys = {"bridgeRevision", "bridgeProtocol", "diagProtocol", "vtdRevision", "vtProtocol",
            "packagedBridgeRevision", "handshakeBridgeRevision", "knownCliVersions", "defaultEnvironment", "profile", "buildType", "abi", "protocol"};
        for (String key : keys) {
            Object fromFields = fields == null ? null : fields.get(key);
            String value = fromFields != null ? String.valueOf(fromFields) : config.versionInfo().get(key);
            out.put(key, DiagConfig.sanitizeVersionValue(value, "unknown"));
        }
        return out;
    }

    private Object firstValue(Map<String, ?> fields, String... keys) {
        if (fields == null) return null;
        for (String key : keys) {
            if (fields.containsKey(key) && fields.get(key) != null) return fields.get(key);
        }
        return null;
    }

    private boolean writeVersionSnapshotInternal() {
        return writeSnapshotInternal(VERSION_NAME, buildVersionSnapshotMap(Collections.emptyMap()));
    }

    private boolean writeSnapshotInternal(String relative, Map<String, Object> map) {
        byte[] data = DiagJson.stringify(map).getBytes(StandardCharsets.UTF_8);
        return writeFileToActiveInternal(relative, data);
    }

    private boolean writeBaseFileInternal(String relative, byte[] data) {
        return writeFileToActiveInternal(relative, data);
    }

    private boolean writeFileToActiveInternal(String relative, byte[] data) {
        if (closed) return false;
        File root = activeRoot();
        if (tryAtomicWrite(root, relative, data)) {
            lastSuccessAt = config.clock().millis();
            return true;
        }
        recordFailure("io_error");
        if (activeLogDir != null && sameFile(root, activeLogDir)) {
            primaryAvailable = false;
            closeAllWritersInternal();
            if (tryAtomicWrite(config.stagingDir(), relative, data)) {
                lastSuccessAt = config.clock().millis();
                return true;
            }
        }
        return false;
    }

    private boolean tryAtomicWrite(File root, String relative, byte[] data) {
        if (root == null || relative == null) return false;
        try {
            if (relative.startsWith("/") || relative.contains("..") || relative.indexOf('\\') >= 0) return false;
            if (Files.isSymbolicLink(root.toPath())) return false;
            File target = new File(root, relative);
            if (!DiagFiles.isSafeChild(root, target)) return false;
            DiagFiles.atomicWrite(target, data);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public long enableDeepMode() {
        return enableDeepMode(config.deepModeDurationMs());
    }

    public long enableDeepMode(long durationMs) {
        long bounded = durationMs <= 0L ? config.deepModeDurationMs() : Math.min(durationMs, 24L * 60L * 60L * 1000L);
        long nowWall = config.clock().millis();
        long nowMono = config.monoMs().getAsLong();
        deepExpiresWallMs = nowWall + bounded;
        deepExpiresMonoMs = nowMono + bounded;
        deepActive = true;
        persistDeepMode();
        return deepExpiresWallMs;
    }

    public void disableDeepMode() {
        deepActive = false;
        deepExpiresWallMs = 0L;
        deepExpiresMonoMs = 0L;
        try {
            new File(config.stateDir(), DEEP_MODE_FILE).delete();
        } catch (Exception ignored) {
        }
    }

    public boolean isDeepMode() {
        if (!deepActive) return false;
        long nowWall = config.clock().millis();
        long nowMono = config.monoMs().getAsLong();
        if (nowWall >= deepExpiresWallMs || nowMono >= deepExpiresMonoMs) {
            disableDeepMode();
            return false;
        }
        return true;
    }

    public long deepModeRemainingMs() {
        if (!isDeepMode()) return 0L;
        long wallRemaining = deepExpiresWallMs - config.clock().millis();
        long monoRemaining = deepExpiresMonoMs - config.monoMs().getAsLong();
        return Math.max(0L, Math.min(wallRemaining, monoRemaining));
    }

    public long deepModeExpiresAtMs() {
        return isDeepMode() ? deepExpiresWallMs : 0L;
    }

    private void persistDeepMode() {
        try {
            if (!config.stateDir().isDirectory()) config.stateDir().mkdirs();
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("run", config.runId());
            out.put("expiresWall", Long.valueOf(deepExpiresWallMs));
            out.put("expiresMono", Long.valueOf(deepExpiresMonoMs));
            DiagFiles.atomicWrite(new File(config.stateDir(), DEEP_MODE_FILE),
                DiagJson.stringify(out).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    public String newFreezeIncident() {
        int number = freezeIncidentCounter.incrementAndGet();
        return "f" + config.runId() + "-" + number;
    }

    public String newCrashIncident() {
        int number = crashIncidentCounter.incrementAndGet();
        return "c" + config.runId() + "-" + number;
    }

    public File writeCrash(Throwable throwable) {
        return writeCrash(throwable, null);
    }

    public File writeCrash(Throwable throwable, Map<String, ?> metrics) {
        DiagFaultPayload.Builder builder = DiagFaultPayload.builder()
            .incident(newCrashIncident())
            .state("crash")
            .buildId(activeBuildId)
            .runId(config.runId())
            .proc(activeProc)
            .cause(throwable);
        if (metrics != null) builder.metrics(metrics);
        return writeCrash(builder.build());
    }

    public File writeCrash(DiagFaultPayload payload) {
        if (payload == null) return null;
        DiagFaultPayload effective = payload;
        if (effective.incident == null) {
            DiagFaultPayload.Builder builder = DiagFaultPayload.builder()
                .incident(newCrashIncident())
                .state(effective.state)
                .buildId(effective.buildId != null ? effective.buildId : activeBuildId)
                .runId(effective.runId != null ? effective.runId : config.runId())
                .proc(effective.proc != null ? effective.proc : activeProc)
                .blockedMs(effective.blockedMs)
                .durationMs(effective.durationMs)
                .cause(effective.cause)
                .errorType(effective.errorType)
                .frames(effective.frames)
                .lastUiPhase(effective.lastUiPhase)
                .lastUiRevision(effective.lastUiRevision)
                .openOperations(effective.openOperations)
                .metrics(effective.metrics)
                .snapshotMetrics(effective.snapshot)
                .workerStacks(effective.workerStacks);
            if (effective.queueDepth != null) builder.queueDepth(effective.queueDepth.longValue());
            effective = builder.build();
        }
        File file = DiagFaultWriter.writeCrash(activePrimaryForFault(), config.stagingDir(), activeBuildId,
            config.runId(), activeProc, effective.incident, effective);
        recordFaultResult(file);
        return file;
    }

    public File writeFreezeSample(String incident, int sampleIndex, DiagFaultPayload payload) {
        File file = DiagFaultWriter.writeFreezeSample(activePrimaryForFault(), config.stagingDir(), activeBuildId,
            config.runId(), activeProc, incident, sampleIndex, payload);
        recordFaultResult(file);
        return file;
    }

    public File writeFreezeRecovery(String incident, long blockedMs) {
        return writeFreezeRecovery(incident, blockedMs, null);
    }

    public File writeFreezeRecovery(String incident, long blockedMs, DiagFaultPayload payload) {
        File file = DiagFaultWriter.writeFreezeRecovery(activePrimaryForFault(), config.stagingDir(), activeBuildId,
            config.runId(), activeProc, incident, blockedMs, payload);
        recordFaultResult(file);
        return file;
    }

    public File recordExitIfNew(DiagExitRecord record) {
        File file = DiagFaultWriter.recordExitIfNew(config.stateDir(), activePrimaryForFault(), config.stagingDir(),
            activeBuildId, config.runId(), activeProc, record);
        if (file != null) recordFaultResult(file);
        return file;
    }

    public File writeUncleanPreviousRun() {
        File file = DiagFaultWriter.writeUncleanPreviousRun(config.stateDir(), activePrimaryForFault(),
            config.stagingDir(), activeBuildId, config.runId(), activeProc);
        if (file != null) recordFaultResult(file);
        return file;
    }

    private File activePrimaryForFault() {
        return primaryAvailable ? activeLogDir : null;
    }

    private void recordFaultResult(File file) {
        if (file != null) lastSuccessAt = config.clock().millis();
        else recordFailure("write_failed");
    }

    public DiagStatus status() {
        int depth;
        long bytes;
        synchronized (queueLock) {
            depth = queue.size();
            bytes = queuedBytes;
        }
        long epoch = seenEpoch.get();
        long pending = DiagEpoch.readPendingClear(config.stateDir());
        long used;
        long fault;
        int stagingFiles;
        int activeChunks = 0;
        writeLock.lock();
        try {
            activeChunks = writers.size();
            File root = activeRoot();
            used = directoryBytes(root);
            fault = faultBytes(root);
            stagingFiles = stagingFilesCount();
        } finally {
            writeLock.unlock();
        }
        boolean deep = isDeepMode();
        return new DiagStatus(config.runId(), activeProc, activeBuildId,
            activeLogDir == null ? "unknown" : activeLogDir.getAbsolutePath(),
            config.stagingDir() == null ? "unknown" : config.stagingDir().getAbsolutePath(),
            activeRootPath(), !primaryAvailable, primaryAvailable, lastSuccessAt, lastFailureAt,
            lastFailureReason, droppedTotal, depth, bytes, epoch, pending, deep,
            deep ? deepModeRemainingMs() : 0L, used, fault, stagingFiles, activeChunks);
    }

    public DiagStatus getStatus() {
        return status();
    }

    public boolean isStagingActive() {
        return !primaryAvailable;
    }

    public File activeRootDir() {
        return activeRoot();
    }

    public boolean isClosed() {
        return closed;
    }

    private long directoryBytes(File root) {
        if (root == null || !DiagFiles.isDirectory(root)) return 0L;
        List<File> files = new ArrayList<>();
        collectFiles(root, files);
        return sumLengths(files);
    }

    private long faultBytes(File root) {
        if (root == null || !DiagFiles.isDirectory(root)) return 0L;
        List<File> files = new ArrayList<>();
        collectFiles(root, files);
        long total = 0L;
        for (File file : files) {
            String relative = relativePath(root, file);
            if (relative != null && isFaultPath(relative)) total += Math.max(0L, file.length());
        }
        return total;
    }

    private int stagingFilesCount() {
        File staging = config.stagingDir();
        if (staging == null || !DiagFiles.isDirectory(staging)) return 0;
        List<File> files = new ArrayList<>();
        collectFiles(staging, files);
        return files.size();
    }

    public void close() {
        if (closed) return;
        closed = true;
        synchronized (queueLock) {
            flushRequested = true;
            queueLock.notifyAll();
        }
        try {
            writerThread.join(2000L);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        writeLock.lock();
        try {
            closeAllWritersInternal();
        } finally {
            writeLock.unlock();
        }
    }
}
