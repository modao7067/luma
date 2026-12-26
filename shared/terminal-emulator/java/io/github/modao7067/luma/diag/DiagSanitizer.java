package io.github.modao7067.luma.diag;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

public final class DiagSanitizer {
    private static final Set<String> MODULES = setOf("app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces");
    private static final Set<String> SOURCES = setOf("live", "replay", "startup");
    private static final Set<String> VISIBILITIES = setOf("full", "client_only");
    private static final Set<String> MODES = setOf("root", "noroot", "proot", "chroot", "standard", "deep", "normal", "unknown");
    private static final Set<String> PROTOCOLS = setOf(
        "cli-bridge", "codex-app-server", "opencode-http", "vtd", "vtd-v4", "vtd-v3", "legacy-json",
        "sse", "http", "pty", "diag-1", "diag", "claude-tui-pty-v1", "claude-stream-json",
        "antigravity-native", "antigravity-agy-acp", "antigravity-cli-stream-json", "antigravity-acp",
        "kimi-web-v1", "kimi-acp", "pi-native-sdk-v1", "pi-rpc", "grok-acp", "grok-private-leader-v1",
        "codebuddy-http-acp", "dsh-acp", "other", "unknown"
    );
    private static final Set<String> PHASES = setOf(
        "start", "begin", "end", "ready", "not_ready", "sent", "received", "queued", "acked", "rejected",
        "recovered", "pre", "post", "requested", "selected", "written", "mounted", "unmounted", "installed",
        "rollback", "rolled_back", "complete", "completed", "failed", "retry", "connect", "connected",
        "disconnect", "disconnected", "reconnect", "reconnected", "foreground", "background", "create",
        "created", "attach", "attached", "detach", "detached", "exit", "exited", "started", "stopped",
        "updated", "applied", "dropped", "suspected_freeze", "recovered_freeze", "suspend", "resume",
        "preflight", "verify", "extract", "move", "cleanup", "clear", "opened", "closed", "waiting",
        "pending", "skipped", "run", "finish", "health", "shutdown", "restart", "switch", "write", "read",
        "unknown"
    );
    private static final Set<String> RESULTS = setOf(
        "ok", "error", "fail", "failed", "success", "timeout", "cancelled", "denied", "allowed", "granted",
        "rejected", "ready", "not_ready", "running", "exited", "stopped", "started", "recovered", "dropped",
        "truncated", "empty", "connected", "disconnected", "reconnected", "attached", "detached", "created",
        "closed", "completed", "pending", "applied", "ignored", "skipped", "unknown", "other", "yes", "no",
        "partial", "changed", "unchanged", "written"
    );
    private static final Set<String> REASONS = setOf(
        "queue_full", "disk_full", "io_error", "write_failed", "too_large", "staging_fallback",
        "staging_recovered", "epoch_changed", "rotated", "date_rotated", "size_rotated", "retention", "budget",
        "cleared", "unmounted", "unavailable", "permission_denied", "timeout", "cancelled", "restart",
        "unclean_exit", "unclean_previous_run", "anr", "crash", "low_memory", "trim_memory", "oom", "debugger",
        "background", "foreground", "not_foreground", "overload", "dropped", "unsupported", "invalid",
        "missing", "exists", "conflict", "failed", "error", "ok", "success", "denied", "allowed", "user",
        "policy", "expired", "halted", "recovered", "applied", "ignored", "truncated", "unknown", "other",
        "resnapshot", "invalidate", "close", "stream_error", "seq_gap", "ui_backpressure", "input_rejected",
        "emulator_unavailable", "ready_failed", "decode_error", "compat_snapshot_failed",
        "width_changed_during_attach", "rotate_during_hydration", "history_dropped", "stage_rolled_back",
        "preflight_failed", "authorization_denied", "mount_failed", "extract_failed", "verify_failed",
        "move_failed", "marker_failed", "copy_failed", "task_exited", "probe_failed", "stopped_idle",
        "start_timeout", "connect_timeout", "port_in_use", "restarting", "unexpected_exit0", "killed",
        "user_stop", "app_task_removed", "spawn_error", "resnap", "disconnect"
    );
    private static final Set<String> SITES = setOf(
        "local", "bridge", "direct", "terminal", "runtime", "ui", "app", "main", "root", "cli", "network",
        "foreground", "background", "startup", "live", "replay", "http", "sse", "ws", "codex", "opencode",
        "other", "unknown"
    );
    private static final Set<String> SITE_OPERATIONS = setOf(
        "sessions.connect", "sessions.snapshot", "sessions.action.send", "sessions.action.answer",
        "sessions.disconnect", "sessions.health", "sessions.watch", "sessions.action", "sessions.error",
        "codex.connect", "codex.disconnect", "codex.request", "codex.notification", "codex.server.request",
        "codex.turn.start", "codex.turn.complete", "websocket", "websocket.connect", "websocket.disconnect",
        "item.commandExecution", "item.fileChange", "item.fileChange.patchUpdated", "item.agentMessage",
        "item.reasoning", "item.mcpToolCall", "turn.started", "turn.completed", "turn.diff.updated",
        "turn.plan.updated", "permission.request", "permission.response", "bridge.health", "bridge.start",
        "bridge.stop", "bridge.diagnostics", "terminal.attach", "terminal.detach", "terminal.create",
        "pty.create", "pty.attach", "pty.detach", "pty.exit", "runtime.install", "runtime.switch",
        "runtime.chown", "runtime.preflight", "runtime.mount", "runtime.rollback", "opencode.connect",
        "opencode.disconnect", "opencode.session.create", "opencode.session.prompt", "opencode.session.diff",
        "opencode.event", "task.start", "task.stop", "task.probe", "task.exit"
    );
    private static final Set<String> DECISIONS = setOf(
        "allowed", "denied", "approved", "rejected", "cancelled", "timeout", "selected", "auto", "user",
        "policy", "once", "always", "reject", "unknown", "other"
    );
    private static final Set<String> TOOLS = setOf(
        "Bash", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep", "WebFetch", "WebSearch", "Task",
        "TodoWrite", "ApplyPatch", "CommandExecution", "FileChange", "McpTool", "DynamicTool", "ImageView",
        "ImageGeneration", "NotebookEdit", "AskUserQuestion", "ListDir"
    );
    private static final Set<String> ERROR_TYPES = setOf(
        "IOException", "RuntimeException", "IllegalArgumentException", "IllegalStateException",
        "SecurityException", "InterruptedException", "TimeoutException", "OutOfMemoryError",
        "StackOverflowError", "Error", "Throwable", "Exception", "JSONException", "SocketTimeoutException",
        "UnknownHostException", "ConnectException", "FileNotFoundException", "EOFException",
        "CancellationException", "RejectedExecutionException", "ExecutionException",
        "UnsupportedOperationException", "NullPointerException", "IndexOutOfBoundsException",
        "ClassCastException", "NumberFormatException", "SQLiteException", "ActivityNotFoundException",
        "ForegroundServiceStartNotAllowedException", "DeadSystemException", "ProcessKilledException",
        "BindException", "SocketException", "ClosedChannelException", "NoSuchFileException",
        "FileSystemException", "ZipException", "GeneralSecurityException", "NoSuchAlgorithmException",
        "RpcRejected", "RpcTimeout", "RpcDisconnected", "ProtocolException", "ConnectTimeoutException"
    );
    private static final Set<String> METRIC_KEYS = setOf(
        "snapshotBytes", "messageCount", "maxMessageChars", "heapUsedBytes", "heapTotalBytes",
        "heapMaxBytes", "usedHeapBytes", "totalHeapBytes", "maxHeapBytes", "nativeHeapBytes", "gcCount",
        "gcTimeMs", "blockingGcCount", "blockingGcTimeMs", "queueDepth", "dropped", "bytes", "frames",
        "durationMs", "windowMs", "count", "rssKb", "pssKb", "threadCount", "processCount", "usedBytes",
        "faultBytes", "pendingFiles", "epoch", "retryCount", "attempt", "originSeq"
    );
    private static final Set<String> THREAD_LABELS = setOf(
        "main", "render", "binder", "watchdog", "diag_writer", "vtd", "bridge", "pool", "worker", "io",
        "other"
    );
    private static final Set<String> DEEP_COMMAND_TEMPLATES = setOf(
        "chown -hR 0:0 <ROOTFS> <WORKSPACE>",
        "chown -hR 0:0 <ROOTFS>",
        "chown -hR 0:0 <WORKSPACE>",
        "mount --bind <ROOTFS> <TARGET>",
        "mount -t proc <PROC> <TARGET>",
        "umount <TARGET>",
        "start <SERVICE>",
        "stop <SERVICE>",
        "restart <SERVICE>",
        "unshare <NAMESPACE> <COMMAND>",
        "proot <ROOTFS> <COMMAND>",
        "chroot <ROOTFS> <COMMAND>",
        "exec <LAUNCHER> <ARGS>"
    );
    private static final String[] FRAME_PREFIXES = {
        "io.github.modao7067.luma.", "com.termux.", "android.", "androidx.", "com.android.", "java.",
        "javax.", "kotlin.", "kotlinx.", "dalvik.", "libcore.", "org.json.", "sun.", "jdk.", "com.google.",
        "org.jetbrains."
    };
    private static final Set<String> SNAPSHOT_ENV_MODES = setOf("root", "noroot", "proot", "chroot", "unknown");
    private static final Set<String> SNAPSHOT_ENV_STATES = setOf("yes", "no", "partial", "unknown");

    private final DiagConfig config;
    private final DiagIdMapper ids;
    private final BooleanSupplier deepMode;
    private final Clock clock;
    private final LongSupplier mono;
    private final String runId;

    public DiagSanitizer(DiagConfig config, DiagIdMapper ids, BooleanSupplier deepMode) {
        this.config = config;
        this.ids = ids;
        this.deepMode = deepMode;
        this.clock = config.clock();
        this.mono = config.monoMs();
        this.runId = config.runId();
    }

    public DiagEvent sanitize(String module, String event, Map<String, ?> raw, long seq) {
        return sanitizeInternal(module, event, raw, seq, runId, false);
    }

    public DiagEvent sanitizeImported(String module, String event, Map<String, ?> raw, String originRun, long originSeq) {
        String safeRun = originRun != null && originRun.trim().matches("[A-Za-z0-9][A-Za-z0-9._-]{0,47}")
            ? originRun.trim() : "unknown";
        long safeSeq = originSeq < 0L ? 0L : Math.min(originSeq, 1_000_000_000_000L);
        return sanitizeInternal(module, event, raw, safeSeq, safeRun, true);
    }

    private DiagEvent sanitizeInternal(String module, String event, Map<String, ?> raw, long seq, String run, boolean preserveOpaqueIds) {
        Map<String, ?> fields = raw == null ? Collections.emptyMap() : raw;
        long nowMs = clock.millis();
        String ts = Instant.ofEpochMilli(nowMs).toString();
        long monoMs = mono.getAsLong();
        String normalizedModule = normalizeModule(module);
        String normalizedEvent = normalizeEvent(event);

        String phase = enumValue(fields.get("phase"), PHASES, "unknown", true);
        String session = preserveOpaqueIds ? importedId(fields.get("session")) : ids.session(fields.get("session"));
        String trace = preserveOpaqueIds ? importedId(fields.get("trace")) : ids.trace(fields.get("trace"));
        String span = preserveOpaqueIds ? importedId(fields.get("span")) : ids.span(fields.get("span"));
        String parent = preserveOpaqueIds ? importedId(fields.get("parent")) : ids.parent(fields.get("parent"));
        Integer attempt = intValue(fields.get("attempt"), 1, 999);
        String source = enumValue(fields.get("source"), SOURCES, null, true);
        String mode = enumValue(fields.get("mode"), MODES, "unknown", true);
        String protocol = enumValue(fields.get("protocol"), PROTOCOLS, "other", true);
        String revision = tokenValue(fields.get("revision"), "unknown");
        String visibility = enumValue(fields.get("visibility"), VISIBILITIES, null, true);
        Long durationMs = longValue(fields.get("durationMs"), 0L, 1_000_000_000_000L);
        Long windowMs = longValue(fields.get("windowMs"), 0L, 1_000_000_000_000L);
        String result = enumValue(fields.get("result"), RESULTS, "unknown", true);
        String errorType = fields.get("errorType") == null ? null : normalizeErrorType(fields.get("errorType"));
        Integer exitCode = intValue(fields.get("exitCode"), -1, 255);
        Integer httpStatus = intValue(fields.get("httpStatus"), 100, 599);
        Long bytes = longValue(fields.get("bytes"), 0L, 1_000_000_000_000L);
        String site = normalizeSite(fields.get("site"));
        String tool = fields.get("tool") == null ? null : normalizeTool(fields.get("tool"));
        String decision = enumValue(fields.get("decision"), DECISIONS, "other", true);
        String incident = preserveOpaqueIds ? importedIncident(fields.get("incident")) : normalizeIncidentValue(fields.get("incident"));
        Long dropped = longValue(fields.get("dropped"), 0L, 1_000_000_000_000L);
        String reason = enumValue(fields.get("reason"), REASONS, "other", true);
        Map<String, Number> metrics = sanitizeMetrics(fields.get("metrics"));
        List<String> frames = sanitizeFrames(fields.get("frames"), 64);
        Map<String, Object> deep = new LinkedHashMap<>();
        if (deepMode != null && deepMode.getAsBoolean()) {
            collectDeepFields(fields, deep);
        }

        return new DiagEvent(1, ts, monoMs, run, seq, normalizedModule, normalizedEvent, phase, session, trace,
            span, parent, attempt, source, mode, protocol, revision, visibility, durationMs, windowMs, result,
            errorType, exitCode, httpStatus, bytes, site, tool, decision, incident, dropped, reason, metrics,
            frames, deep);
    }

    private static String importedId(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence)) return null;
        String value = String.valueOf(raw).trim();
        if (value.matches("[stwci][0-9]{1,12}")) return value;
        return null;
    }

    private static String importedIncident(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence)) return null;
        String value = String.valueOf(raw).trim();
        if (value.matches("i[0-9]{1,12}")) return value;
        if (value.matches("[fci][a-z0-9]{1,16}-[0-9]{1,4}")) return value;
        return null;
    }

    private void collectDeepFields(Map<String, ?> fields, Map<String, Object> deep) {
        if (fields.containsKey("commandTemplate")) {
            String template = normalizeCommandTemplate(fields.get("commandTemplate"));
            if (template != null) deep.put("commandTemplate", template);
        }
        Long timeoutMs = longValue(fields.get("timeoutMs"), 0L, 86_400_000L);
        if (timeoutMs != null) deep.put("timeoutMs", timeoutMs);
        Integer pid = intValue(fields.get("pid"), 0, 4_194_304);
        if (pid != null) deep.put("pid", pid);
        Integer queueDepth = intValue(fields.get("queueDepth"), 0, 1_000_000);
        if (queueDepth != null) deep.put("queueDepth", queueDepth);
        if (fields.containsKey("protocolEvent")) {
            String protocolEvent = normalizeProtocolEvent(fields.get("protocolEvent"));
            if (protocolEvent != null) deep.put("protocolEvent", protocolEvent);
        }
        if (fields.containsKey("workerFrames")) {
            List<String> workerFrames = sanitizeFrames(fields.get("workerFrames"), 64);
            if (!workerFrames.isEmpty()) deep.put("workerFrames", workerFrames);
        }
        if (fields.containsKey("workerStacks")) {
            List<Map<String, Object>> stacks = sanitizeWorkerStacks(fields.get("workerStacks"));
            if (!stacks.isEmpty()) deep.put("workerStacks", stacks);
        }
    }

    public static String normalizeModule(String raw) {
        if (raw == null) return "app";
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if ("trace".equals(value)) value = "traces";
        return MODULES.contains(value) ? value : "app";
    }

    public static String normalizeEvent(String raw) {
        if (raw == null) return "unknown.event";
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.matches("[a-z][a-z0-9_-]{0,63}(\\.[a-z][a-z0-9_-]{0,63}){0,4}")) return value;
        return "unknown.event";
    }

    public static String normalizePhase(Object raw) {
        return enumValue(raw, PHASES, "unknown", true);
    }

    public static String normalizeReason(Object raw) {
        return enumValue(raw, REASONS, "other", true);
    }

    public static String normalizeResult(Object raw) {
        return enumValue(raw, RESULTS, "unknown", true);
    }

    public static String normalizeSite(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence) && !(raw instanceof Number)) return "other";
        String value = String.valueOf(raw).trim();
        if (value.isEmpty()) return "other";
        if (SITE_OPERATIONS.contains(value)) return value;
        String lower = value.toLowerCase(Locale.ROOT);
        if (SITES.contains(lower)) return lower;
        return "other";
    }

    public static String normalizeDecision(Object raw) {
        return enumValue(raw, DECISIONS, "other", true);
    }

    public static String enumValue(Object raw, Set<String> allowed, String fallback, boolean lower) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence) && !(raw instanceof Number) && !(raw instanceof Enum<?>)) return fallback;
        String value = String.valueOf(raw).trim();
        if (lower) value = value.toLowerCase(Locale.ROOT);
        if (value.isEmpty()) return fallback;
        return allowed.contains(value) ? value : fallback;
    }

    public static String tokenValue(Object raw, String fallback) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence) && !(raw instanceof Number)) return fallback;
        String value = String.valueOf(raw).trim();
        if (value.isEmpty()) return fallback;
        if (!value.matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,47}")) return fallback;
        return value;
    }

    public static String normalizeTool(Object raw) {
        if (raw == null) return null;
        String value = String.valueOf(raw).trim();
        return TOOLS.contains(value) ? value : "other";
    }

    public static String normalizeErrorType(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Throwable) return errorType((Throwable) raw);
        if (!(raw instanceof CharSequence)) return "other";
        String value = String.valueOf(raw).trim();
        if (value.isEmpty()) return "other";
        if (ERROR_TYPES.contains(value)) return value;
        if (value.matches("E[A-Z0-9]{2,16}")) return value;
        if (value.matches("HTTP_[1-5][0-9]{2}")) return value;
        if (value.matches("SIG[A-Z0-9]{1,12}")) return value;
        if (value.matches("ERR_[A-Z0-9_]{1,32}")) return value;
        return "other";
    }

    public static String errorType(Throwable throwable) {
        if (throwable == null) return "unknown";
        String simple = throwable.getClass().getSimpleName();
        String normalized = normalizeErrorType(simple);
        return normalized == null ? "other" : normalized;
    }

    public static String sanitizeSnapshotString(Object raw) {
        if (raw == null) return "unknown";
        if (!(raw instanceof CharSequence) && !(raw instanceof Number)) return "unknown";
        String value = String.valueOf(raw).trim();
        if (value.isEmpty() || value.length() > 120) return "unknown";
        if (value.contains("://") || value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.indexOf('@') >= 0) {
            return "unknown";
        }
        if (!value.matches("[A-Za-z0-9._+:()=, -]{1,120}")) return "unknown";
        return value;
    }

    public static String snapshotMode(Object raw) {
        if (raw == null) return "unknown";
        String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return SNAPSHOT_ENV_MODES.contains(value) ? value : "unknown";
    }

    public static String snapshotState(Object raw) {
        if (raw == null) return "unknown";
        String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        return SNAPSHOT_ENV_STATES.contains(value) ? value : "unknown";
    }

    public static String normalizeIncident(Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof CharSequence)) return null;
        String value = String.valueOf(raw).trim();
        if (value.matches("[fci][a-z0-9]{1,16}-[0-9]{1,4}")) return value;
        if (value.matches("i[0-9]{1,12}")) return value;
        return null;
    }

    private String normalizeIncidentValue(Object raw) {
        String direct = normalizeIncident(raw);
        if (direct != null) return direct;
        return ids.incident(raw);
    }

    private static String normalizeCommandTemplate(Object raw) {
        if (raw == null || !(raw instanceof CharSequence)) return "other";
        String value = String.valueOf(raw).trim();
        return DEEP_COMMAND_TEMPLATES.contains(value) ? value : "other";
    }

    private static String normalizeProtocolEvent(Object raw) {
        if (raw == null || !(raw instanceof CharSequence)) return "other";
        String value = String.valueOf(raw).trim();
        if (value.length() > 64) return "other";
        return value.matches("[a-zA-Z][a-zA-Z0-9_./-]{0,63}") ? value : "other";
    }

    private static String normalizeIncidentOrNull(Object raw) {
        if (raw == null) return null;
        String direct = normalizeIncident(raw);
        return direct != null ? direct : null;
    }

    public static Integer intValue(Object raw, int min, int max) {
        Long value = longValue(raw, min, max);
        return value == null ? null : Integer.valueOf(value.intValue());
    }

    public static Long longValue(Object raw, long min, long max) {
        if (raw == null) return null;
        long parsed;
        if (raw instanceof Number) {
            Number number = (Number) raw;
            if (number instanceof Double || number instanceof Float) {
                double d = number.doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d != Math.rint(d)) return null;
                if (d < -9.0e15 || d > 9.0e15) return null;
                parsed = (long) d;
            } else {
                parsed = number.longValue();
            }
        } else if (raw instanceof CharSequence) {
            String text = String.valueOf(raw).trim();
            if (!text.matches("-?[0-9]{1,18}")) return null;
            try {
                parsed = Long.parseLong(text);
            } catch (NumberFormatException failure) {
                return null;
            }
        } else {
            return null;
        }
        if (parsed < min || parsed > max) return null;
        return Long.valueOf(parsed);
    }

    public static Map<String, Number> sanitizeMetrics(Object raw) {
        LinkedHashMap<String, Number> out = new LinkedHashMap<>();
        if (!(raw instanceof Map<?, ?>)) return out;
        int count = 0;
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) raw).entrySet()) {
            if (count >= 32) break;
            if (!(entry.getKey() instanceof CharSequence)) continue;
            String key = String.valueOf(entry.getKey());
            if (!METRIC_KEYS.contains(key)) continue;
            Number value = metricNumber(entry.getValue());
            if (value == null) continue;
            out.put(key, value);
            count++;
        }
        return out;
    }

    private static Number metricNumber(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number) {
            Number number = (Number) raw;
            if (number instanceof Double || number instanceof Float) {
                double d = number.doubleValue();
                if (Double.isNaN(d) || Double.isInfinite(d) || d < 0.0) return null;
                if (d == Math.rint(d) && d <= 9.0e15) return Long.valueOf((long) d);
                return Double.valueOf(d);
            }
            long value = number.longValue();
            return value < 0L ? null : Long.valueOf(value);
        }
        if (raw instanceof CharSequence) {
            String text = String.valueOf(raw).trim();
            if (!text.matches("[0-9]{1,18}")) return null;
            try {
                return Long.valueOf(Long.parseLong(text));
            } catch (NumberFormatException failure) {
                return null;
            }
        }
        return null;
    }

    public static List<String> sanitizeFrames(Object raw, int max) {
        ArrayList<String> out = new ArrayList<>();
        int limit = Math.max(1, Math.min(128, max));
        if (raw == null) return out;
        if (raw instanceof Throwable) {
            appendFrames(out, ((Throwable) raw).getStackTrace(), limit);
            return out;
        }
        if (raw instanceof StackTraceElement[]) {
            appendFrames(out, (StackTraceElement[]) raw, limit);
            return out;
        }
        if (raw instanceof StackTraceElement) {
            String frame = sanitizeFrame((StackTraceElement) raw);
            if (frame != null) out.add(frame);
            return out;
        }
        if (raw instanceof CharSequence) {
            String frame = parseFrameString(String.valueOf(raw));
            if (frame != null) out.add(frame);
            return out;
        }
        if (raw instanceof Iterable<?>) {
            for (Object item : (Iterable<?>) raw) {
                if (out.size() >= limit) break;
                appendFrameItem(out, item, limit);
            }
            return out;
        }
        if (raw.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(raw);
            for (int i = 0; i < length && out.size() < limit; i++) {
                appendFrameItem(out, java.lang.reflect.Array.get(raw, i), limit);
            }
        }
        return out;
    }

    private static void appendFrameItem(List<String> out, Object item, int limit) {
        if (item == null || out.size() >= limit) return;
        String frame = null;
        if (item instanceof StackTraceElement) frame = sanitizeFrame((StackTraceElement) item);
        else if (item instanceof CharSequence) frame = parseFrameString(String.valueOf(item));
        if (frame != null) out.add(frame);
    }

    private static void appendFrames(List<String> out, StackTraceElement[] frames, int limit) {
        if (frames == null) return;
        for (StackTraceElement frame : frames) {
            if (out.size() >= limit) break;
            String sanitized = sanitizeFrame(frame);
            if (sanitized != null) out.add(sanitized);
        }
    }

    public static String sanitizeFrame(StackTraceElement element) {
        if (element == null) return null;
        String className = element.getClassName();
        String methodName = element.getMethodName();
        if (className == null || methodName == null) return "other.unknown(SourceFile)";
        String safeClass = className.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")
            && allowedFrameClass(className) ? className : "other.unknown";
        String safeMethod = methodName.matches("[A-Za-z0-9_$<>]{1,80}") ? methodName : "unknown";
        String fileName = sanitizeFileName(element.getFileName());
        int line = element.getLineNumber();
        String location = (line >= 0 && line <= 2_000_000) ? fileName + ":" + line : fileName;
        return safeClass + "." + safeMethod + "(" + location + ")";
    }

    private static boolean allowedFrameClass(String className) {
        for (String prefix : FRAME_PREFIXES) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String sanitizeFileName(String fileName) {
        if (fileName == null) return "SourceFile";
        if ("SourceFile".equals(fileName) || "Native Method".equals(fileName)) return fileName;
        if (fileName.matches("[A-Za-z0-9_$-]{1,80}\\.(java|kt)")) return fileName;
        return "SourceFile";
    }

    public static String parseFrameString(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.startsWith("at ")) text = text.substring(3).trim();
        if (text.length() > 512) return null;
        int open = text.indexOf('(');
        int close = text.lastIndexOf(')');
        if (open <= 0 || close != text.length() - 1) return null;
        String qualified = text.substring(0, open);
        String location = text.substring(open + 1, close);
        int dot = qualified.lastIndexOf('.');
        if (dot <= 0 || dot + 1 >= qualified.length()) return null;
        String className = qualified.substring(0, dot);
        String methodName = qualified.substring(dot + 1);
        if (!className.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*")) return "other.unknown(SourceFile)";
        String safeClass = allowedFrameClass(className) ? className : "other.unknown";
        String safeMethod = methodName.matches("[A-Za-z0-9_$<>]{1,80}") ? methodName : "unknown";
        int line = -1;
        String file = location;
        int colon = location.lastIndexOf(':');
        if (colon > 0) {
            String maybeLine = location.substring(colon + 1);
            if (maybeLine.matches("[0-9]{1,7}")) {
                line = Integer.parseInt(maybeLine);
                file = location.substring(0, colon);
            }
        }
        if ("Native Method".equals(file)) {
            line = -1;
        } else {
            file = sanitizeFileName(file);
        }
        String suffix = line >= 0 ? file + ":" + line : file;
        return safeClass + "." + safeMethod + "(" + suffix + ")";
    }

    public static List<Map<String, Object>> sanitizeWorkerStacks(Object raw) {
        ArrayList<Map<String, Object>> out = new ArrayList<>();
        if (raw == null) return out;
        Iterable<?> items;
        if (raw instanceof Iterable<?>) items = (Iterable<?>) raw;
        else if (raw.getClass().isArray()) {
            ArrayList<Object> temp = new ArrayList<>();
            int length = java.lang.reflect.Array.getLength(raw);
            for (int i = 0; i < length; i++) temp.add(java.lang.reflect.Array.get(raw, i));
            items = temp;
        } else {
            return out;
        }
        for (Object item : items) {
            if (out.size() >= 8) break;
            if (!(item instanceof Map<?, ?>)) continue;
            Map<?, ?> map = (Map<?, ?>) item;
            Object nameValue = map.get("name");
            if (nameValue == null) nameValue = map.get("thread");
            String label = normalizeThreadLabel(nameValue);
            List<String> frames = sanitizeFrames(map.get("frames"), 24);
            if (frames.isEmpty()) continue;
            LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", label);
            entry.put("frames", frames);
            out.add(entry);
        }
        return out;
    }

    public static String normalizeThreadLabel(Object raw) {
        if (raw == null) return "other";
        String value = String.valueOf(raw).trim().toLowerCase(Locale.ROOT);
        if (THREAD_LABELS.contains(value)) return value;
        if (value.startsWith("main")) return "main";
        if (value.startsWith("renderthread")) return "render";
        if (value.startsWith("binder:")) return "binder";
        if (value.startsWith("lumadiagwriter")) return "diag_writer";
        if (value.startsWith("lumavtd")) return "vtd";
        if (value.contains("watchdog")) return "watchdog";
        if (value.contains("bridge")) return "bridge";
        if (value.contains("pool") || value.startsWith("pool-")) return "pool";
        if (value.startsWith("thread-")) return "worker";
        if (value.contains("io")) return "io";
        return "other";
    }

    private static Set<String> setOf(String... values) {
        return Collections.unmodifiableSet(new LinkedHashSet<>(Arrays.asList(values)));
    }
}
