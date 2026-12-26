package io.github.modao7067.luma.diag;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

public final class DiagExitRecord {
    final int pid;
    final long timestampMs;
    final String processName;
    final String reason;
    final String status;
    final String importance;
    final long pssKb;
    final long rssKb;
    final boolean hasTrace;
    final Object frames;

    private DiagExitRecord(Builder builder) {
        this.pid = builder.pid;
        this.timestampMs = builder.timestampMs;
        this.processName = builder.processName;
        this.reason = builder.reason;
        this.status = builder.status;
        this.importance = builder.importance;
        this.pssKb = builder.pssKb;
        this.rssKb = builder.rssKb;
        this.hasTrace = builder.hasTrace;
        this.frames = builder.frames;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int pid;
        private long timestampMs;
        private String processName;
        private String reason = "unknown";
        private String status = "unknown";
        private String importance = "unknown";
        private long pssKb;
        private long rssKb;
        private boolean hasTrace;
        private Object frames;

        public Builder pid(int value) { this.pid = Math.max(0, value); return this; }
        public Builder timestampMs(long value) { this.timestampMs = Math.max(0L, value); return this; }
        public Builder processName(String value) { this.processName = value; return this; }
        public Builder reason(String value) { this.reason = value; return this; }
        public Builder status(String value) { this.status = value; return this; }
        public Builder importance(String value) { this.importance = value; return this; }
        public Builder pssKb(long value) { this.pssKb = Math.max(0L, value); return this; }
        public Builder rssKb(long value) { this.rssKb = Math.max(0L, value); return this; }
        public Builder hasTrace(boolean value) { this.hasTrace = value; return this; }
        public Builder frames(Object value) { this.frames = value; return this; }
        public Builder frames(Collection<String> values) {
            this.frames = values == null ? null : new ArrayList<>(values);
            return this;
        }
        public DiagExitRecord build() {
            return new DiagExitRecord(this);
        }
    }

    static List<String> emptyFrames() {
        return Collections.emptyList();
    }
}
