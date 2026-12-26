package io.github.modao7067.luma.diag;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class DiagEvent {
    public final int v;
    public final String ts;
    public final long monoMs;
    public final String run;
    public final long seq;
    public final String module;
    public final String event;
    public final String phase;
    public final String session;
    public final String trace;
    public final String span;
    public final String parent;
    public final Integer attempt;
    public final String source;
    public final String mode;
    public final String protocol;
    public final String revision;
    public final String visibility;
    public final Long durationMs;
    public final Long windowMs;
    public final String result;
    public final String errorType;
    public final Integer exitCode;
    public final Integer httpStatus;
    public final Long bytes;
    public final String site;
    public final String tool;
    public final String decision;
    public final String incident;
    public final Long dropped;
    public final String reason;
    public final Map<String, Number> metrics;
    public final List<String> frames;
    public final Map<String, Object> deep;

    DiagEvent(int v, String ts, long monoMs, String run, long seq, String module, String event,
              String phase, String session, String trace, String span, String parent, Integer attempt,
              String source, String mode, String protocol, String revision, String visibility,
              Long durationMs, Long windowMs, String result, String errorType, Integer exitCode,
              Integer httpStatus, Long bytes, String site, String tool, String decision, String incident,
              Long dropped, String reason, Map<String, Number> metrics, List<String> frames,
              Map<String, Object> deep) {
        this.v = v;
        this.ts = ts;
        this.monoMs = monoMs;
        this.run = run;
        this.seq = seq;
        this.module = module;
        this.event = event;
        this.phase = phase;
        this.session = session;
        this.trace = trace;
        this.span = span;
        this.parent = parent;
        this.attempt = attempt;
        this.source = source;
        this.mode = mode;
        this.protocol = protocol;
        this.revision = revision;
        this.visibility = visibility;
        this.durationMs = durationMs;
        this.windowMs = windowMs;
        this.result = result;
        this.errorType = errorType;
        this.exitCode = exitCode;
        this.httpStatus = httpStatus;
        this.bytes = bytes;
        this.site = site;
        this.tool = tool;
        this.decision = decision;
        this.incident = incident;
        this.dropped = dropped;
        this.reason = reason;
        this.metrics = Collections.unmodifiableMap(new LinkedHashMap<>(metrics));
        this.frames = Collections.unmodifiableList(frames);
        this.deep = Collections.unmodifiableMap(new LinkedHashMap<>(deep));
    }

    public DiagEvent withSeq(long newSeq) {
        return new DiagEvent(v, ts, monoMs, run, newSeq, module, event, phase, session, trace, span, parent,
            attempt, source, mode, protocol, revision, visibility, durationMs, windowMs, result, errorType,
            exitCode, httpStatus, bytes, site, tool, decision, incident, dropped, reason, metrics, frames, deep);
    }

    public DiagEvent withSeqAndRun(long newSeq, String newRun) {
        return new DiagEvent(v, ts, monoMs, newRun, newSeq, module, event, phase, session, trace, span, parent,
            attempt, source, mode, protocol, revision, visibility, durationMs, windowMs, result, errorType,
            exitCode, httpStatus, bytes, site, tool, decision, incident, dropped, reason, metrics, frames, deep);
    }

    public Map<String, Object> toMap() {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("v", Integer.valueOf(v));
        if (ts != null) out.put("ts", ts);
        out.put("monoMs", Long.valueOf(monoMs));
        if (run != null) out.put("run", run);
        out.put("seq", Long.valueOf(seq));
        if (module != null) out.put("module", module);
        if (event != null) out.put("event", event);
        if (phase != null) out.put("phase", phase);
        if (session != null) out.put("session", session);
        if (trace != null) out.put("trace", trace);
        if (span != null) out.put("span", span);
        if (parent != null) out.put("parent", parent);
        if (attempt != null) out.put("attempt", attempt);
        if (source != null) out.put("source", source);
        if (mode != null) out.put("mode", mode);
        if (protocol != null) out.put("protocol", protocol);
        if (revision != null) out.put("revision", revision);
        if (visibility != null) out.put("visibility", visibility);
        if (durationMs != null) out.put("durationMs", durationMs);
        if (windowMs != null) out.put("windowMs", windowMs);
        if (result != null) out.put("result", result);
        if (errorType != null) out.put("errorType", errorType);
        if (exitCode != null) out.put("exitCode", exitCode);
        if (httpStatus != null) out.put("httpStatus", httpStatus);
        if (bytes != null) out.put("bytes", bytes);
        if (site != null) out.put("site", site);
        if (tool != null) out.put("tool", tool);
        if (decision != null) out.put("decision", decision);
        if (incident != null) out.put("incident", incident);
        if (dropped != null) out.put("dropped", dropped);
        if (reason != null) out.put("reason", reason);
        if (!metrics.isEmpty()) out.put("metrics", metrics);
        if (!frames.isEmpty()) out.put("frames", frames);
        if (!deep.isEmpty()) out.putAll(deep);
        return out;
    }

    public String toJson() {
        return DiagJson.stringify(toMap());
    }
}
