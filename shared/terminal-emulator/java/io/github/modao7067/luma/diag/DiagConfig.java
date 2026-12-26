package io.github.modao7067.luma.diag;

import java.io.File;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

public final class DiagConfig {
    static final long DEFAULT_MAX_TOTAL_BYTES = 30L * 1024L * 1024L;
    static final long DEFAULT_FAULT_RESERVE_BYTES = 5L * 1024L * 1024L;
    static final long DEFAULT_MAX_CHUNK_BYTES = 1024L * 1024L;
    static final long DEFAULT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L;
    static final int DEFAULT_QUEUE_CAPACITY = 512;
    static final long DEFAULT_QUEUE_MAX_BYTES = 1024L * 1024L;
    static final long DEFAULT_FLUSH_INTERVAL_MS = 1000L;
    static final int DEFAULT_FLUSH_BYTES = 32 * 1024;
    static final long DEFAULT_DEEP_MODE_DURATION_MS = 15L * 60L * 1000L;

    static final Set<String> VERSION_INFO_KEYS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        "bridgeRevision", "bridgeProtocol", "diagProtocol", "vtdRevision", "vtProtocol",
        "packagedBridgeRevision", "handshakeBridgeRevision", "knownCliVersions", "defaultEnvironment", "profile", "buildType", "abi", "protocol"
    )));

    final File logDir;
    final File stagingDir;
    final File stateDir;
    final String proc;
    final String runId;
    final String buildId;
    final String versionName;
    final int versionCode;
    final Map<String, String> versionInfo;
    final Clock clock;
    final LongSupplier monoMs;
    final long maxTotalBytes;
    final long faultReserveBytes;
    final long maxChunkBytes;
    final long retentionMs;
    final int queueCapacity;
    final long queueMaxBytes;
    final long flushIntervalMs;
    final int flushBytes;
    final long deepModeDurationMs;

    private DiagConfig(Builder builder) {
        this.logDir = builder.logDir;
        this.stagingDir = builder.stagingDir;
        this.stateDir = builder.stateDir;
        this.proc = normalizeProc(builder.proc);
        this.runId = normalizeRunId(builder.runId);
        this.buildId = normalizeBuildId(builder.buildId);
        this.versionName = sanitizeVersionValue(builder.versionName, "unknown");
        this.versionCode = builder.versionCode;
        this.versionInfo = Collections.unmodifiableMap(new LinkedHashMap<>(builder.versionInfo));
        this.clock = builder.clock == null ? Clock.systemUTC() : builder.clock;
        this.monoMs = builder.monoMs == null ? () -> System.nanoTime() / 1_000_000L : builder.monoMs;
        this.maxTotalBytes = Math.max(0L, builder.maxTotalBytes);
        this.faultReserveBytes = Math.max(0L, builder.faultReserveBytes);
        this.maxChunkBytes = Math.max(1L, builder.maxChunkBytes);
        this.retentionMs = Math.max(0L, builder.retentionMs);
        this.queueCapacity = Math.max(1, builder.queueCapacity);
        this.queueMaxBytes = Math.max(1L, builder.queueMaxBytes);
        this.flushIntervalMs = Math.max(1L, builder.flushIntervalMs);
        this.flushBytes = Math.max(1, builder.flushBytes);
        this.deepModeDurationMs = Math.max(1L, builder.deepModeDurationMs);
    }

    public File logDir() { return logDir; }
    public File stagingDir() { return stagingDir; }
    public File stateDir() { return stateDir; }
    public String proc() { return proc; }
    public String runId() { return runId; }
    public String buildId() { return buildId; }
    public String versionName() { return versionName; }
    public int versionCode() { return versionCode; }
    public Map<String, String> versionInfo() { return versionInfo; }
    public Clock clock() { return clock; }
    public LongSupplier monoMs() { return monoMs; }
    public long maxTotalBytes() { return maxTotalBytes; }
    public long faultReserveBytes() { return faultReserveBytes; }
    public long maxChunkBytes() { return maxChunkBytes; }
    public long retentionMs() { return retentionMs; }
    public int queueCapacity() { return queueCapacity; }
    public long queueMaxBytes() { return queueMaxBytes; }
    public long flushIntervalMs() { return flushIntervalMs; }
    public int flushBytes() { return flushBytes; }
    public long deepModeDurationMs() { return deepModeDurationMs; }

    public long ordinaryBudgetBytes() {
        return Math.max(0L, maxTotalBytes - faultReserveBytes);
    }

    static String normalizeProc(String raw) {
        if (raw == null) return "main";
        String value = raw.trim();
        if ("main".equals(value) || "root".equals(value) || "bridge".equals(value)) return value;
        return "main";
    }

    public static String processKind(String processName, String packageName) {
        if (processName == null) return "main";
        String value = processName.trim();
        if (value.endsWith(":root")) return "root";
        if (value.endsWith(":bridge")) return "bridge";
        if (packageName != null && value.equals(packageName + ":bridge")) return "bridge";
        return "main";
    }

    private static String normalizeRunId(String raw) {
        if (raw != null) {
            String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
            if (value.matches("[a-z0-9]{3,16}")) return value;
        }
        String alphabet = "abcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom random = new SecureRandom();
        StringBuilder out = new StringBuilder(6);
        for (int i = 0; i < 6; i++) out.append(alphabet.charAt(random.nextInt(alphabet.length())));
        return out.toString();
    }

    private static String normalizeBuildId(String raw) {
        if (raw == null) return "unknown";
        String value = raw.trim();
        if (value.matches("[A-Za-z0-9._+-]{1,120}")) return value;
        return "unknown";
    }

    static String sanitizeVersionValue(String raw, String fallback) {
        if (raw == null) return fallback;
        String value = raw.trim();
        if (value.isEmpty() || value.length() > 120) return fallback;
        if (value.contains("://") || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0) return fallback;
        if (!value.matches("[A-Za-z0-9._+:=\\-, ]{1,120}")) return fallback;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) return fallback;
        }
        return value;
    }

    public static final class Builder {
        private File logDir;
        private File stagingDir;
        private File stateDir;
        private String proc = "main";
        private String runId;
        private String buildId = "unknown";
        private String versionName = "unknown";
        private int versionCode;
        private final Map<String, String> versionInfo = new LinkedHashMap<>();
        private Clock clock = Clock.systemUTC();
        private LongSupplier monoMs = () -> System.nanoTime() / 1_000_000L;
        private long maxTotalBytes = DEFAULT_MAX_TOTAL_BYTES;
        private long faultReserveBytes = DEFAULT_FAULT_RESERVE_BYTES;
        private long maxChunkBytes = DEFAULT_MAX_CHUNK_BYTES;
        private long retentionMs = DEFAULT_RETENTION_MS;
        private int queueCapacity = DEFAULT_QUEUE_CAPACITY;
        private long queueMaxBytes = DEFAULT_QUEUE_MAX_BYTES;
        private long flushIntervalMs = DEFAULT_FLUSH_INTERVAL_MS;
        private int flushBytes = DEFAULT_FLUSH_BYTES;
        private long deepModeDurationMs = DEFAULT_DEEP_MODE_DURATION_MS;

        public Builder logDir(File value) { this.logDir = value; return this; }
        public Builder stagingDir(File value) { this.stagingDir = value; return this; }
        public Builder stateDir(File value) { this.stateDir = value; return this; }
        public Builder proc(String value) { this.proc = value; return this; }
        public Builder runId(String value) { this.runId = value; return this; }
        public Builder buildId(String value) { this.buildId = value; return this; }
        public Builder versionName(String value) { this.versionName = value; return this; }
        public Builder versionCode(int value) { this.versionCode = value; return this; }
        public Builder clock(Clock value) { this.clock = value; return this; }
        public Builder monoMs(LongSupplier value) { this.monoMs = value; return this; }
        public Builder maxTotalBytes(long value) { this.maxTotalBytes = value; return this; }
        public Builder faultReserveBytes(long value) { this.faultReserveBytes = value; return this; }
        public Builder maxChunkBytes(long value) { this.maxChunkBytes = value; return this; }
        public Builder retentionMs(long value) { this.retentionMs = value; return this; }
        public Builder queueCapacity(int value) { this.queueCapacity = value; return this; }
        public Builder queueMaxBytes(long value) { this.queueMaxBytes = value; return this; }
        public Builder flushIntervalMs(long value) { this.flushIntervalMs = value; return this; }
        public Builder flushBytes(int value) { this.flushBytes = value; return this; }
        public Builder deepModeDurationMs(long value) { this.deepModeDurationMs = value; return this; }

        public Builder versionInfo(Map<String, String> values) {
            this.versionInfo.clear();
            if (values == null) return this;
            for (Map.Entry<String, String> entry : values.entrySet()) {
                String key = entry.getKey();
                if (key == null || !VERSION_INFO_KEYS.contains(key)) continue;
                String value = sanitizeVersionValue(entry.getValue(), "unknown");
                this.versionInfo.put(key, value);
            }
            return this;
        }

        public Builder versionInfo(String key, String value) {
            if (key == null || !VERSION_INFO_KEYS.contains(key)) return this;
            this.versionInfo.put(key, sanitizeVersionValue(value, "unknown"));
            return this;
        }

        public DiagConfig build() {
            if (stagingDir == null) throw new IllegalArgumentException("stagingDir is required");
            if (stateDir == null) throw new IllegalArgumentException("stateDir is required");
            return new DiagConfig(this);
        }
    }
}
