package io.github.modao7067.luma.diag;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public final class DiagStatus {
    private final String runId;
    private final String proc;
    private final String buildId;
    private final String primaryPath;
    private final String stagingPath;
    private final String activePath;
    private final boolean stagingActive;
    private final boolean primaryAvailable;
    private final long lastSuccessAtMs;
    private final long lastFailureAtMs;
    private final String lastFailureReason;
    private final long droppedTotal;
    private final int queueDepth;
    private final long queueBytes;
    private final long epoch;
    private final long pendingClearEpoch;
    private final boolean deepMode;
    private final long deepRemainingMs;
    private final long usedBytes;
    private final long faultBytes;
    private final int stagingFiles;
    private final int activeChunks;

    DiagStatus(String runId, String proc, String buildId, String primaryPath, String stagingPath, String activePath,
               boolean stagingActive, boolean primaryAvailable, long lastSuccessAtMs, long lastFailureAtMs,
               String lastFailureReason, long droppedTotal, int queueDepth, long queueBytes, long epoch,
               long pendingClearEpoch, boolean deepMode, long deepRemainingMs, long usedBytes, long faultBytes,
               int stagingFiles, int activeChunks) {
        this.runId = runId;
        this.proc = proc;
        this.buildId = buildId;
        this.primaryPath = primaryPath;
        this.stagingPath = stagingPath;
        this.activePath = activePath;
        this.stagingActive = stagingActive;
        this.primaryAvailable = primaryAvailable;
        this.lastSuccessAtMs = lastSuccessAtMs;
        this.lastFailureAtMs = lastFailureAtMs;
        this.lastFailureReason = lastFailureReason;
        this.droppedTotal = droppedTotal;
        this.queueDepth = queueDepth;
        this.queueBytes = queueBytes;
        this.epoch = epoch;
        this.pendingClearEpoch = pendingClearEpoch;
        this.deepMode = deepMode;
        this.deepRemainingMs = deepRemainingMs;
        this.usedBytes = usedBytes;
        this.faultBytes = faultBytes;
        this.stagingFiles = stagingFiles;
        this.activeChunks = activeChunks;
    }

    public String runId() { return runId; }
    public String proc() { return proc; }
    public String buildId() { return buildId; }
    public String primaryPath() { return primaryPath; }
    public String stagingPath() { return stagingPath; }
    public String activePath() { return activePath; }
    public boolean stagingActive() { return stagingActive; }
    public boolean primaryAvailable() { return primaryAvailable; }
    public long lastSuccessAtMs() { return lastSuccessAtMs; }
    public long lastFailureAtMs() { return lastFailureAtMs; }
    public String lastFailureReason() { return lastFailureReason; }
    public long droppedTotal() { return droppedTotal; }
    public int queueDepth() { return queueDepth; }
    public long queueBytes() { return queueBytes; }
    public long epoch() { return epoch; }
    public long pendingClearEpoch() { return pendingClearEpoch; }
    public boolean deepMode() { return deepMode; }
    public long deepRemainingMs() { return deepRemainingMs; }
    public long usedBytes() { return usedBytes; }
    public long faultBytes() { return faultBytes; }
    public int stagingFiles() { return stagingFiles; }
    public int activeChunks() { return activeChunks; }

    public String lastSuccessAt() {
        return lastSuccessAtMs > 0L ? Instant.ofEpochMilli(lastSuccessAtMs).toString() : "unknown";
    }

    public String lastFailureAt() {
        return lastFailureAtMs > 0L ? Instant.ofEpochMilli(lastFailureAtMs).toString() : "unknown";
    }

    public Map<String, Object> toMap() {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("run", runId);
        out.put("proc", proc);
        out.put("build", buildId);
        out.put("primaryPath", primaryPath);
        out.put("stagingPath", stagingPath);
        out.put("activePath", activePath);
        out.put("stagingActive", Boolean.valueOf(stagingActive));
        out.put("primaryAvailable", Boolean.valueOf(primaryAvailable));
        out.put("lastSuccessAt", lastSuccessAt());
        out.put("lastSuccessAtMs", Long.valueOf(lastSuccessAtMs));
        out.put("lastFailureAt", lastFailureAt());
        out.put("lastFailureAtMs", Long.valueOf(lastFailureAtMs));
        out.put("lastFailureReason", lastFailureReason);
        out.put("dropped", Long.valueOf(droppedTotal));
        out.put("queueDepth", Integer.valueOf(queueDepth));
        out.put("queueBytes", Long.valueOf(queueBytes));
        out.put("epoch", Long.valueOf(epoch));
        out.put("pendingClearEpoch", Long.valueOf(pendingClearEpoch));
        out.put("deepMode", Boolean.valueOf(deepMode));
        out.put("deepRemainingMs", Long.valueOf(deepRemainingMs));
        out.put("usedBytes", Long.valueOf(usedBytes));
        out.put("faultBytes", Long.valueOf(faultBytes));
        out.put("stagingFiles", Integer.valueOf(stagingFiles));
        out.put("activeChunks", Integer.valueOf(activeChunks));
        return out;
    }

    public String toJson() {
        return DiagJson.stringify(toMap());
    }
}
