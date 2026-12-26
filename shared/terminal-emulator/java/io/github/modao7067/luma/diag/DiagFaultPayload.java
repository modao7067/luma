package io.github.modao7067.luma.diag;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DiagFaultPayload {
    final String incident;
    final String state;
    final String buildId;
    final String runId;
    final String proc;
    final long blockedMs;
    final long durationMs;
    final Throwable cause;
    final String errorType;
    final Object frames;
    final String lastUiPhase;
    final String lastUiRevision;
    final List<String> openOperations;
    final Long queueDepth;
    final Map<String, Object> metrics;
    final Map<String, Object> snapshot;
    final List<Map<String, Object>> workerStacks;

    private DiagFaultPayload(Builder builder) {
        this.incident = builder.incident;
        this.state = builder.state;
        this.buildId = builder.buildId;
        this.runId = builder.runId;
        this.proc = builder.proc;
        this.blockedMs = builder.blockedMs;
        this.durationMs = builder.durationMs;
        this.cause = builder.cause;
        this.errorType = builder.errorType;
        this.frames = builder.frames != null ? builder.frames : (builder.cause != null ? builder.cause.getStackTrace() : null);
        this.lastUiPhase = builder.lastUiPhase;
        this.lastUiRevision = builder.lastUiRevision;
        this.openOperations = Collections.unmodifiableList(new ArrayList<>(builder.openOperations));
        this.queueDepth = builder.queueDepth;
        this.metrics = Collections.unmodifiableMap(new LinkedHashMap<>(builder.metrics));
        this.snapshot = Collections.unmodifiableMap(new LinkedHashMap<>(builder.snapshot));
        this.workerStacks = Collections.unmodifiableList(new ArrayList<>(builder.workerStacks));
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String incident;
        private String state = "suspected_freeze";
        private String buildId;
        private String runId;
        private String proc;
        private long blockedMs;
        private long durationMs;
        private Throwable cause;
        private String errorType;
        private Object frames;
        private String lastUiPhase;
        private String lastUiRevision;
        private final List<String> openOperations = new ArrayList<>();
        private Long queueDepth;
        private final Map<String, Object> metrics = new LinkedHashMap<>();
        private final Map<String, Object> snapshot = new LinkedHashMap<>();
        private final List<Map<String, Object>> workerStacks = new ArrayList<>();

        public Builder incident(String value) { this.incident = value; return this; }
        public Builder state(String value) { this.state = value; return this; }
        public Builder buildId(String value) { this.buildId = value; return this; }
        public Builder runId(String value) { this.runId = value; return this; }
        public Builder proc(String value) { this.proc = value; return this; }
        public Builder blockedMs(long value) { this.blockedMs = value; return this; }
        public Builder durationMs(long value) { this.durationMs = value; return this; }
        public Builder cause(Throwable value) { this.cause = value; if (value != null && this.errorType == null) this.errorType = DiagSanitizer.errorType(value); return this; }
        public Builder errorType(String value) { this.errorType = value; return this; }
        public Builder frames(Object value) { this.frames = value; return this; }
        public Builder lastUiPhase(String value) { this.lastUiPhase = value; return this; }
        public Builder lastUiRevision(String value) { this.lastUiRevision = value; return this; }
        public Builder openOperations(Collection<String> values) {
            this.openOperations.clear();
            if (values != null) this.openOperations.addAll(values);
            return this;
        }
        public Builder addOpenOperation(String value) {
            if (value != null) this.openOperations.add(value);
            return this;
        }
        public Builder queueDepth(long value) { this.queueDepth = Long.valueOf(value); return this; }
        public Builder metrics(Map<String, ?> values) {
            this.metrics.clear();
            if (values != null) this.metrics.putAll(values);
            return this;
        }
        public Builder metric(String key, Object value) {
            if (key != null) this.metrics.put(key, value);
            return this;
        }
        public Builder snapshot(long bytes, long messageCount, long maxMessageChars) {
            this.snapshot.clear();
            this.snapshot.put("snapshotBytes", Long.valueOf(bytes));
            this.snapshot.put("messageCount", Long.valueOf(messageCount));
            this.snapshot.put("maxMessageChars", Long.valueOf(maxMessageChars));
            return this;
        }
        public Builder snapshotMetrics(Map<String, ?> values) {
            this.snapshot.clear();
            if (values == null) return this;
            for (String key : new String[]{"snapshotBytes", "messageCount", "maxMessageChars"}) {
                if (values.containsKey(key) && values.get(key) != null) this.snapshot.put(key, values.get(key));
            }
            return this;
        }
        public Builder workerStack(String name, StackTraceElement[] stack) {
            LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            entry.put("frames", stack);
            this.workerStacks.add(entry);
            return this;
        }
        public Builder workerStacks(Collection<? extends Map<String, ?>> stacks) {
            this.workerStacks.clear();
            if (stacks != null) {
                for (Map<String, ?> stack : stacks) {
                    if (stack == null) continue;
                    this.workerStacks.add(new LinkedHashMap<String, Object>(stack));
                }
            }
            return this;
        }
        public DiagFaultPayload build() {
            return new DiagFaultPayload(this);
        }
    }
}
