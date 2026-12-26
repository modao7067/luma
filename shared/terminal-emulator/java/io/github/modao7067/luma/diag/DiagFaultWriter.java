package io.github.modao7067.luma.diag;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class DiagFaultWriter {
    private static final int MAX_FAULT_BYTES = 256 * 1024;
    private static final int MAX_SEEN_KEYS = 512;
    private static final Object EXIT_LOCK = new Object();
    private static final Set<String> FAULT_STATES = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        "suspected_freeze", "recovered", "crash", "uncaught_exception", "exit", "unknown"
    )));
    private static final Set<String> EXIT_REASONS = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        "REASON_ANR", "REASON_CRASH", "REASON_CRASH_NATIVE", "REASON_LOW_MEMORY", "REASON_SIGNALED",
        "REASON_EXIT_SELF", "REASON_USER_REQUESTED", "REASON_USER_STOPPED", "REASON_DEPENDENCY_DIED",
        "REASON_OTHER", "REASON_INITIALIZATION_FAILURE", "REASON_PERMISSION_CHANGE",
        "REASON_EXCESSIVE_RESOURCE_USAGE", "REASON_FREEZER", "REASON_PACKAGE_STATE_CHANGE",
        "REASON_PACKAGE_UPDATED", "REASON_UNKNOWN", "unclean_previous_run", "unknown"
    )));
    private static final Set<String> EXIT_STATUSES = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        "unknown", "ok", "error", "crash", "anr", "normal", "killed", "timeout", "other"
    )));
    private static final Set<String> EXIT_IMPORTANCES = Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(
        "unknown", "foreground", "foreground_service", "visible", "background", "service", "cached",
        "perceptible", "top_sleeping", "other"
    )));

    private DiagFaultWriter() {}

    public static File writeCrash(File primaryRoot, File stagingRoot, String buildId, String runId, String proc,
                                  String incident, DiagFaultPayload payload) {
        String run = safeRun(runId);
        String safeIncident = normalizeIncident(incident, 'c', run);
        long now = System.currentTimeMillis();
        Map<String, Object> map = buildFaultMap(payload, buildId, run, proc, safeIncident, "crash", now);
        return writeFaultFile(primaryRoot, stagingRoot, "crash/" + safeIncident + ".json", map);
    }

    public static File writeFreezeSample(File primaryRoot, File stagingRoot, String buildId, String runId,
                                         String proc, String incident, int sampleIndex, DiagFaultPayload payload) {
        String run = safeRun(runId);
        String safeIncident = normalizeIncident(incident, 'f', run);
        int sample = Math.max(1, Math.min(3, sampleIndex));
        String state = normalizeState(payload == null ? null : payload.state, "suspected_freeze");
        long now = System.currentTimeMillis();
        Map<String, Object> map = buildFaultMap(payload, buildId, run, proc, safeIncident, state, now);
        String index = String.format(Locale.ROOT, "%02d", sample);
        return writeFaultFile(primaryRoot, stagingRoot, "freeze/" + safeIncident + "." + index + ".json", map);
    }

    public static File writeFreezeRecovery(File primaryRoot, File stagingRoot, String buildId, String runId,
                                           String proc, String incident, long blockedMs, DiagFaultPayload payload) {
        String run = safeRun(runId);
        String safeIncident = normalizeIncident(incident, 'f', run);
        long now = System.currentTimeMillis();
        Map<String, Object> map = buildFaultMap(payload, buildId, run, proc, safeIncident, "recovered", now);
        if (blockedMs >= 0L) {
            map.put("blockedMs", Long.valueOf(blockedMs));
            Object existingDuration = map.get("durationMs");
            if (!(existingDuration instanceof Number) || ((Number) existingDuration).longValue() == 0L) {
                map.put("durationMs", Long.valueOf(blockedMs));
            }
        }
        return writeFaultFile(primaryRoot, stagingRoot, "freeze/" + safeIncident + ".recovered.json", map);
    }

    private static Map<String, Object> buildFaultMap(DiagFaultPayload payload, String buildId, String runId,
                                                     String proc, String incident, String state, long nowMs) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("schema", Integer.valueOf(1));
        out.put("capturedAt", Instant.ofEpochMilli(nowMs).toString());
        out.put("build", safeBuildId(payload != null && payload.buildId != null ? payload.buildId : buildId));
        out.put("run", safeRun(payload != null && payload.runId != null ? payload.runId : runId));
        out.put("proc", DiagConfig.normalizeProc(payload != null && payload.proc != null ? payload.proc : proc));
        out.put("incident", incident);
        out.put("state", normalizeState(state, "unknown"));
        if (payload == null) {
            out.put("blockedMs", Long.valueOf(0L));
            out.put("durationMs", Long.valueOf(0L));
            out.put("frames", Collections.emptyList());
            out.put("lastUiPhase", "unknown");
            out.put("lastUiRevision", "unknown");
            out.put("openOperations", Collections.emptyList());
            LinkedHashMap<String, Number> metrics = new LinkedHashMap<>(DiagRuntimeMetrics.sample());
            out.put("metrics", metrics);
            return out;
        }
        String errorType = payload.errorType != null ? payload.errorType
            : (payload.cause != null ? DiagSanitizer.errorType(payload.cause) : null);
        if (errorType != null) out.put("errorType", DiagSanitizer.normalizeErrorType(errorType));
        List<String> frames = DiagSanitizer.sanitizeFrames(payload.frames, 64);
        if (frames.isEmpty() && payload.cause != null) {
            frames = DiagSanitizer.sanitizeFrames(payload.cause.getStackTrace(), 64);
        }
        out.put("frames", frames);
        out.put("blockedMs", Long.valueOf(clampNonNegative(payload.blockedMs)));
        out.put("durationMs", Long.valueOf(clampNonNegative(payload.durationMs)));
        out.put("lastUiPhase", DiagSanitizer.normalizePhase(payload.lastUiPhase));
        String revision = DiagSanitizer.tokenValue(payload.lastUiRevision, "unknown");
        out.put("lastUiRevision", revision == null ? "unknown" : revision);
        out.put("openOperations", sanitizeOpenOperations(payload.openOperations));
        if (payload.queueDepth != null) {
            Long depth = DiagSanitizer.longValue(payload.queueDepth, 0L, 1_000_000L);
            if (depth != null) out.put("queueDepth", depth);
        }
        LinkedHashMap<String, Number> metrics = new LinkedHashMap<>(DiagRuntimeMetrics.sample());
        metrics.putAll(DiagSanitizer.sanitizeMetrics(payload.metrics));
        Map<String, Object> snapshot = payload.snapshot;
        Long snapshotBytes = DiagSanitizer.longValue(snapshot.get("snapshotBytes"), 0L, 1_000_000_000_000L);
        Long messageCount = DiagSanitizer.longValue(snapshot.get("messageCount"), 0L, 1_000_000_000L);
        Long maxMessageChars = DiagSanitizer.longValue(snapshot.get("maxMessageChars"), 0L, 1_000_000_000L);
        if (snapshotBytes != null) {
            out.put("snapshotBytes", snapshotBytes);
            metrics.putIfAbsent("snapshotBytes", snapshotBytes);
        }
        if (messageCount != null) {
            out.put("messageCount", messageCount);
            metrics.putIfAbsent("messageCount", messageCount);
        }
        if (maxMessageChars != null) {
            out.put("maxMessageChars", maxMessageChars);
            metrics.putIfAbsent("maxMessageChars", maxMessageChars);
        }
        out.put("metrics", metrics);
        List<Map<String, Object>> workers = DiagSanitizer.sanitizeWorkerStacks(payload.workerStacks);
        if (!workers.isEmpty()) out.put("workerStacks", workers);
        return out;
    }

    private static List<String> sanitizeOpenOperations(List<String> operations) {
        ArrayList<String> out = new ArrayList<>();
        if (operations == null) return out;
        for (String operation : operations) {
            if (out.size() >= 12) break;
            if (operation == null) continue;
            String value = operation.trim().toLowerCase(Locale.ROOT);
            if (value.matches("[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*){0,3}") && value.length() <= 64) out.add(value);
            else out.add("other");
        }
        return out;
    }

    private static File writeFaultFile(File primaryRoot, File stagingRoot, String relativePath,
                                       Map<String, Object> payload) {
        byte[] data = encodeBounded(payload);
        File primary = tryWrite(primaryRoot, relativePath, data);
        if (primary != null) return primary;
        return tryWrite(stagingRoot, relativePath, data);
    }

    private static byte[] encodeBounded(Map<String, Object> payload) {
        byte[] data = DiagJson.stringify(payload).getBytes(StandardCharsets.UTF_8);
        if (data.length <= MAX_FAULT_BYTES) return data;
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>(payload);
        copy.remove("workerStacks");
        Object frames = copy.get("frames");
        if (frames instanceof List<?>) {
            List<?> list = (List<?>) frames;
            copy.put("frames", new ArrayList<Object>(list.subList(0, Math.min(12, list.size()))));
        }
        data = DiagJson.stringify(copy).getBytes(StandardCharsets.UTF_8);
        if (data.length <= MAX_FAULT_BYTES) return data;
        copy.remove("frames");
        data = DiagJson.stringify(copy).getBytes(StandardCharsets.UTF_8);
        if (data.length <= MAX_FAULT_BYTES) return data;
        LinkedHashMap<String, Object> minimal = new LinkedHashMap<>();
        minimal.put("schema", Integer.valueOf(1));
        minimal.put("capturedAt", copy.get("capturedAt"));
        minimal.put("build", copy.get("build"));
        minimal.put("run", copy.get("run"));
        minimal.put("proc", copy.get("proc"));
        minimal.put("incident", copy.get("incident"));
        minimal.put("state", copy.get("state"));
        return DiagJson.stringify(minimal).getBytes(StandardCharsets.UTF_8);
    }

    private static File tryWrite(File root, String relativePath, byte[] data) {
        if (root == null || relativePath == null) return null;
        if (relativePath.startsWith("/") || relativePath.contains("..") || relativePath.indexOf('\\') >= 0) return null;
        try {
            if (java.nio.file.Files.isSymbolicLink(root.toPath())) return null;
            File target = new File(root, relativePath);
            if (!DiagFiles.isSafeChild(root, target)) return null;
            DiagFiles.atomicWrite(target, data);
            return target;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static List<String> extractTraceFrames(byte[] trace, int maxBytes, int maxFrames) {
        ArrayList<String> out = new ArrayList<>();
        if (trace == null || trace.length == 0) return out;
        int limitBytes = Math.max(1, Math.min(trace.length, maxBytes));
        int limitFrames = Math.max(1, Math.min(128, maxFrames));
        String text = new String(trace, 0, limitBytes, StandardCharsets.UTF_8);
        for (String raw : text.split("\\r?\\n")) {
            if (out.size() >= limitFrames) break;
            String line = raw.trim();
            if (line.isEmpty()) continue;
            if (line.matches("#[0-9]{1,4}\\s+pc\\b.*")) {
                String digits = line.substring(1, line.indexOf(' '));
                out.add("native#" + digits);
                continue;
            }
            if (line.startsWith("at ") || (line.indexOf('(') > 0 && line.endsWith(")"))) {
                String frame = DiagSanitizer.parseFrameString(line);
                if (frame != null) out.add(frame);
            }
        }
        return out;
    }

    public static File recordExitIfNew(File stateDir, File primaryRoot, File stagingRoot, String buildId,
                                       String runId, String proc, DiagExitRecord record) {
        if (stateDir == null || record == null) return null;
        String processKey = record.processName == null ? "" : record.processName;
        String key = DiagFiles.sha256Hex(record.pid + "|" + record.timestampMs + "|" + processKey);
        synchronized (EXIT_LOCK) {
            DiagLock lock = DiagLock.tryAcquire(new File(stateDir, "exit-seen.lock"));
            if (lock == null) return null;
            try {
                List<String> keys = readSeenKeys(stateDir);
                if (keys.contains(key)) return null;
                long now = System.currentTimeMillis();
                long timestamp = record.timestampMs > 0L ? record.timestampMs : now;
                String run = safeRun(runId);
                String safeProc = DiagConfig.normalizeProc(proc);
                String date = Instant.ofEpochMilli(timestamp).atOffset(ZoneOffset.UTC).toLocalDate().toString();
                String relative = uniqueExitRelative(primaryRoot, stagingRoot, date, safeProc, run);
                LinkedHashMap<String, Object> out = new LinkedHashMap<>();
                out.put("schema", Integer.valueOf(1));
                out.put("capturedAt", Instant.ofEpochMilli(now).toString());
                out.put("build", safeBuildId(buildId));
                out.put("run", run);
                out.put("proc", safeProc);
                out.put("pid", Integer.valueOf(record.pid));
                out.put("exitTimestamp", Instant.ofEpochMilli(timestamp).toString());
                out.put("reason", normalizeExitReason(record.reason));
                out.put("status", normalizeExitStatus(record.status));
                out.put("importance", normalizeExitImportance(record.importance));
                out.put("pssKb", Long.valueOf(clampNonNegative(record.pssKb)));
                out.put("rssKb", Long.valueOf(clampNonNegative(record.rssKb)));
                out.put("hasTrace", Boolean.valueOf(record.hasTrace));
                List<String> frames;
                if (record.frames instanceof byte[]) {
                    frames = extractTraceFrames((byte[]) record.frames, 65536, 128);
                } else {
                    frames = DiagSanitizer.sanitizeFrames(record.frames, 128);
                }
                out.put("frames", frames);
                File written = writeFaultFile(primaryRoot, stagingRoot, relative, out);
                if (written == null) return null;
                keys.add(key);
                if (keys.size() > MAX_SEEN_KEYS) {
                    keys = new ArrayList<>(keys.subList(keys.size() - MAX_SEEN_KEYS, keys.size()));
                }
                writeSeenKeys(stateDir, keys);
                return written;
            } finally {
                lock.close();
            }
        }
    }

    public static File writeUncleanPreviousRun(File stateDir, File primaryRoot, File stagingRoot, String buildId,
                                               String runId, String proc) {
        DiagExitRecord record = DiagExitRecord.builder()
            .pid(0)
            .timestampMs(System.currentTimeMillis())
            .processName(DiagConfig.normalizeProc(proc))
            .reason("unclean_previous_run")
            .status("unknown")
            .importance("unknown")
            .pssKb(0L)
            .rssKb(0L)
            .hasTrace(false)
            .frames(Collections.emptyList())
            .build();
        return recordExitIfNew(stateDir, primaryRoot, stagingRoot, buildId, runId, proc, record);
    }

    private static String uniqueExitRelative(File primaryRoot, File stagingRoot, String date, String proc, String run) {
        String base = "exit/" + date + "." + proc + "-" + run;
        for (int index = 1; index <= 99; index++) {
            String suffix = index == 1 ? "" : "-" + index;
            String relative = base + suffix + ".json";
            boolean exists = (primaryRoot != null && new File(primaryRoot, relative).exists())
                || (stagingRoot != null && new File(stagingRoot, relative).exists());
            if (!exists) return relative;
        }
        return base + "-99.json";
    }

    private static List<String> readSeenKeys(File stateDir) {
        ArrayList<String> keys = new ArrayList<>();
        byte[] data = DiagFiles.readBounded(new File(stateDir, "exit-seen.json"), 256 * 1024);
        if (data.length == 0) return keys;
        try {
            Object parsed = DiagJson.parse(new String(data, StandardCharsets.UTF_8));
            if (!(parsed instanceof Map<?, ?>)) return keys;
            Object rawKeys = ((Map<?, ?>) parsed).get("keys");
            if (!(rawKeys instanceof List<?>)) return keys;
            for (Object item : (List<?>) rawKeys) {
                if (item instanceof String && ((String) item).matches("[0-9a-f]{64}")) keys.add((String) item);
            }
        } catch (Exception ignored) {
            keys.clear();
        }
        return keys;
    }

    private static void writeSeenKeys(File stateDir, List<String> keys) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("schema", Integer.valueOf(1));
        out.put("keys", keys);
        try {
            if (!stateDir.isDirectory() && !stateDir.mkdirs() && !stateDir.isDirectory()) return;
            DiagFiles.atomicWrite(new File(stateDir, "exit-seen.json"),
                DiagJson.stringify(out).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        }
    }

    private static String normalizeIncident(String raw, char prefix, String run) {
        if (raw != null) {
            String value = raw.trim();
            if (value.matches("[" + prefix + "][a-z0-9]{1,16}-[0-9]{1,4}")) return value;
            if (value.matches("[fci][a-z0-9]{1,16}-[0-9]{1,4}") && value.charAt(0) != prefix) {
                return prefix + value.substring(1);
            }
        }
        return prefix + run + "-1";
    }

    private static String normalizeState(String raw, String fallback) {
        if (raw == null) return fallback;
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return FAULT_STATES.contains(value) ? value : fallback;
    }

    private static String safeRun(String raw) {
        if (raw != null) {
            String value = raw.trim().toLowerCase(Locale.ROOT);
            if (value.matches("[a-z0-9]{3,16}")) return value;
        }
        return "000000";
    }

    private static String safeBuildId(String raw) {
        if (raw != null) {
            String value = raw.trim();
            if (value.matches("[A-Za-z0-9._+-]{1,120}")) return value;
        }
        return "unknown";
    }

    private static long clampNonNegative(long value) {
        return value < 0L ? 0L : value;
    }

    private static String normalizeExitReason(Object raw) {
        if (raw == null) return "unknown";
        String value = String.valueOf(raw).trim();
        String lower = value.toLowerCase(Locale.ROOT);
        if ("unclean_previous_run".equals(lower)) return "unclean_previous_run";
        if ("anr".equals(lower)) value = "REASON_ANR";
        else if ("crash".equals(lower)) value = "REASON_CRASH";
        else if ("crash_native".equals(lower)) value = "REASON_CRASH_NATIVE";
        else if ("low_memory".equals(lower)) value = "REASON_LOW_MEMORY";
        else value = value.toUpperCase(Locale.ROOT);
        if (EXIT_REASONS.contains(value)) return value;
        if (value.matches("REASON_[A-Z0-9_]{1,40}")) return value;
        return "unknown";
    }

    private static String normalizeExitStatus(Object raw) {
        if (raw == null) return "unknown";
        String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return EXIT_STATUSES.contains(value) ? value : "unknown";
    }

    private static String normalizeExitImportance(Object raw) {
        if (raw == null) return "unknown";
        String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return EXIT_IMPORTANCES.contains(value) ? value : "unknown";
    }
}
