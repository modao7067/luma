package io.github.modao7067.luma.diag;

import org.junit.Test;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class DiagCoreSanitizerJvmTest {
    private static final String CANARY = "canary-secret-value-7f3a";

    private static final class TestClock extends Clock {
        volatile Instant current = Instant.parse("2026-01-01T10:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }

    private static DiagConfig config(File root, TestClock clock, AtomicLong mono) {
        File log = new File(root, "log");
        return new DiagConfig.Builder()
            .logDir(log)
            .stagingDir(new File(root, "staging"))
            .stateDir(new File(root, "state"))
            .proc("main")
            .runId("abc123")
            .buildId("1.2.5-95-12345678-test")
            .versionName("1.2.5")
            .versionCode(95)
            .clock(clock)
            .monoMs(mono::get)
            .flushIntervalMs(25L)
            .build();
    }

    private static List<Map<String, Object>> readAllEvents(File logDir) throws IOException {
        ArrayList<File> files = new ArrayList<>();
        collect(logDir, files);
        ArrayList<Map<String, Object>> events = new ArrayList<>();
        for (File file : files) {
            if (!file.getName().endsWith(".jsonl")) continue;
            for (String line : DiagFiles.completeLines(file, 8 * 1024 * 1024)) {
                Object parsed = DiagJson.parse(line);
                if (parsed instanceof Map<?, ?>) {
                    LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
                    for (Map.Entry<?, ?> entry : ((Map<?, ?>) parsed).entrySet()) {
                        copy.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                    events.add(copy);
                }
            }
        }
        return events;
    }

    private static void collect(File directory, List<File> out) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collect(child, out);
            else out.add(child);
        }
    }

    @Test public void privacyAndFixedFieldSanitization() throws Exception {
        File root = Files.createTempDirectory("diag-sanitize-").toFile();
        TestClock clock = new TestClock();
        AtomicLong mono = new AtomicLong(1000L);
        LumaDiagCore core = LumaDiagCore.open(config(root, clock, mono));
        try {
            String sessionRaw = "session-" + CANARY;
            String traceRaw = "submission-" + CANARY;
            String spanRaw = "tool-use-" + CANARY;
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("phase", "end");
            fields.put("session", sessionRaw);
            fields.put("trace", traceRaw);
            fields.put("span", spanRaw);
            fields.put("attempt", 2);
            fields.put("source", "live");
            fields.put("mode", "root");
            fields.put("protocol", "claude-tui-pty-v1");
            fields.put("revision", "cli-bridge-v132");
            fields.put("visibility", "full");
            fields.put("durationMs", 42);
            fields.put("result", "ok");
            fields.put("errorType", "RpcRejected");
            fields.put("exitCode", 1);
            fields.put("httpStatus", 500);
            fields.put("bytes", 1234);
            fields.put("site", "item.commandExecution");
            fields.put("tool", CANARY);
            fields.put("decision", "once");
            fields.put("reason", "/secret/" + CANARY);
            fields.put("unknownKey", CANARY);
            fields.put("commandTemplate", "chown -hR 0:0 <ROOTFS> <WORKSPACE>");
            fields.put("pid", 4321);
            fields.put("protocolEvent", "item.fileChange");
            fields.put("message", CANARY);
            fields.put("url", "https://example.invalid/" + CANARY);
            fields.put("metrics", DiagFields.of("snapshotBytes", 77L, "messageCount", 3L, "secretMetric", CANARY,
                "maxMessageChars", 120L));
            fields.put("frames", new Object[]{"at io.github.modao7067.luma.diag.DiagCoreSanitizerJvmTest.run(DiagCoreSanitizerJvmTest.java:10)",
                "at com.example.Secret." + CANARY + "(/secret/" + CANARY + ")", CANARY});
            core.emitUrgent("terminal", "pty.attach", fields);
            Map<String, Object> second = new LinkedHashMap<>();
            second.put("session", sessionRaw);
            second.put("trace", traceRaw);
            second.put("span", spanRaw);
            second.put("decision", "reject");
            second.put("protocol", "kimi-web-v1");
            second.put("site", "sessions.action.answer");
            assertTrue(core.flush(2000L));
            core.emitUrgent("terminal", "pty.attach", second);
            assertTrue(core.flush(2000L));
            List<Map<String, Object>> events = readAllEvents(new File(root, "log"));
            assertFalse(events.isEmpty());
            String dumped = DiagJson.stringify(events);
            assertFalse(dumped.contains(CANARY));
            assertFalse(dumped.contains("example.invalid"));
            Map<String, Object> first = events.get(0);
            assertEquals("s1", first.get("session"));
            assertEquals("t1", first.get("trace"));
            assertEquals("w1", first.get("span"));
            assertEquals("item.commandExecution", first.get("site"));
            assertEquals("claude-tui-pty-v1", first.get("protocol"));
            assertEquals("once", first.get("decision"));
            assertEquals("RpcRejected", first.get("errorType"));
            assertEquals("other", first.get("tool"));
            assertEquals("other", first.get("reason"));
            assertFalse(first.containsKey("commandTemplate"));
            assertFalse(first.containsKey("pid"));
            assertFalse(first.containsKey("protocolEvent"));
            assertFalse(first.containsKey("unknownKey"));
            assertFalse(first.containsKey("message"));
            assertFalse(first.containsKey("url"));
            @SuppressWarnings("unchecked")
            Map<String, Object> metrics = (Map<String, Object>) first.get("metrics");
            assertEquals(77L, ((Number) metrics.get("snapshotBytes")).longValue());
            assertFalse(metrics.containsKey("secretMetric"));
            @SuppressWarnings("unchecked")
            List<Object> frames = (List<Object>) first.get("frames");
            assertFalse(frames.isEmpty());
            assertFalse(frames.toString().contains(CANARY));
            Map<String, Object> secondEvent = events.get(events.size() - 1);
            assertEquals("reject", secondEvent.get("decision"));
            assertEquals("kimi-web-v1", secondEvent.get("protocol"));
            assertEquals("sessions.action.answer", secondEvent.get("site"));
            assertEquals("s1", secondEvent.get("session"));
        } finally {
            core.close();
        }
    }

    @Test public void deepModeControlsExtendedFieldsAndExpires() throws Exception {
        File root = Files.createTempDirectory("diag-deep-").toFile();
        TestClock clock = new TestClock();
        AtomicLong mono = new AtomicLong(5000L);
        LumaDiagCore core = LumaDiagCore.open(config(root, clock, mono));
        try {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("commandTemplate", "chown -hR 0:0 <ROOTFS> <WORKSPACE>");
            fields.put("timeoutMs", 1500);
            fields.put("pid", 2222);
            fields.put("queueDepth", 7);
            fields.put("protocolEvent", "item.fileChange");
            fields.put("workerFrames", new Object[]{"io.github.modao7067.luma.diag.DiagCoreSanitizerJvmTest.run(DiagCoreSanitizerJvmTest.java:1)"});
            fields.put("workerStacks", new Object[]{DiagFields.of("name", "custom-user-thread-" + CANARY,
                "frames", new Object[]{"io.github.modao7067.luma.diag.DiagCoreSanitizerJvmTest.run(DiagCoreSanitizerJvmTest.java:2)"})});
            assertFalse(core.isDeepMode());
            core.emitUrgent("runtime", "install", fields);
            assertTrue(core.flush(2000L));
            List<Map<String, Object>> standardEvents = readAllEvents(new File(root, "log"));
            assertFalse(standardEvents.isEmpty());
            Map<String, Object> standard = standardEvents.get(0);
            assertFalse(standard.containsKey("commandTemplate"));
            assertFalse(standard.containsKey("pid"));
            assertFalse(standard.containsKey("workerFrames"));
            assertFalse(DiagJson.stringify(standard).contains(CANARY));
            long expires = core.enableDeepMode(60_000L);
            assertTrue(expires > clock.millis());
            assertTrue(core.isDeepMode());
            core.emitUrgent("runtime", "install", fields);
            assertTrue(core.flush(2000L));
            List<Map<String, Object>> deepEvents = readAllEvents(new File(root, "log"));
            Map<String, Object> deep = deepEvents.get(deepEvents.size() - 1);
            assertEquals("chown -hR 0:0 <ROOTFS> <WORKSPACE>", deep.get("commandTemplate"));
            assertEquals(2222L, ((Number) deep.get("pid")).longValue());
            assertEquals("item.fileChange", deep.get("protocolEvent"));
            assertTrue(deep.containsKey("workerFrames"));
            assertNotNull(deep.get("workerStacks"));
            String deepDump = DiagJson.stringify(deep);
            assertFalse(deepDump.contains(CANARY));
            assertTrue(deepDump.contains("other"));
            clock.current = clock.current.plusSeconds(61);
            mono.addAndGet(61_000L);
            assertFalse(core.isDeepMode());
            assertEquals(0L, core.deepModeRemainingMs());
        } finally {
            core.close();
        }
    }

    @Test public void stackFramesStripMessagesAndCustomPackages() {
        IOException failure = new IOException(CANARY);
        String type = DiagSanitizer.errorType(failure);
        assertEquals("IOException", type);
        List<String> frames = DiagSanitizer.sanitizeFrames(failure, 16);
        assertFalse(frames.isEmpty());
        assertFalse(frames.toString().contains(CANARY));
        StackTraceElement fake = new StackTraceElement("com.secret." + CANARY, "run", "/secret/" + CANARY + ".java", 9);
        String sanitized = DiagSanitizer.sanitizeFrame(fake);
        assertEquals("other.unknown.run(SourceFile:9)", sanitized);
        List<String> parsed = DiagSanitizer.sanitizeFrames(
            new Object[]{"at io.github.modao7067.luma.diag.Foo.bar(Foo.java:12)", "arbitrary " + CANARY}, 8);
        assertEquals(1, parsed.size());
        assertEquals("io.github.modao7067.luma.diag.Foo.bar(Foo.java:12)", parsed.get(0));
        assertEquals("RpcRejected", DiagSanitizer.normalizeErrorType("RpcRejected"));
        assertEquals("ETIMEDOUT", DiagSanitizer.normalizeErrorType("ETIMEDOUT"));
        assertEquals("once", DiagSanitizer.enumValue("once", java.util.Arrays.asList("once").stream().collect(java.util.stream.Collectors.toSet()), "other", true));
    }

    @Test public void snapshotsAreAtomicAndCarryUnknownDefaults() throws Exception {
        File root = Files.createTempDirectory("diag-snapshot-").toFile();
        TestClock clock = new TestClock();
        AtomicLong mono = new AtomicLong(1L);
        LumaDiagCore core = LumaDiagCore.open(config(root, clock, mono));
        try {
            assertTrue(core.writeDeviceSnapshot("36", null, "Pixel 8", "arm64-v8a", 256));
            assertTrue(core.writeEnvironmentSnapshot("root", "yes", "unknown"));
            assertTrue(core.writeVersionSnapshot());
            Map<String, Object> device = (Map<String, Object>) DiagJson.parse(
                new String(Files.readAllBytes(new File(root, "log/device.json").toPath()), StandardCharsets.UTF_8));
            assertEquals("36", device.get("api"));
            assertEquals("unknown", device.get("os"));
            assertEquals("Pixel 8", device.get("model"));
            assertEquals("arm64-v8a", device.get("abi"));
            assertEquals("256", device.get("memoryClassMb"));
            assertEquals("abc123", device.get("run"));
            assertEquals("1.2.5-95-12345678-test", device.get("build"));
            assertNotNull(device.get("capturedAt"));
            Map<String, Object> environment = (Map<String, Object>) DiagJson.parse(
                new String(Files.readAllBytes(new File(root, "log/environment.json").toPath()), StandardCharsets.UTF_8));
            assertEquals("root", environment.get("mode"));
            assertEquals("yes", environment.get("installed"));
            assertEquals("unknown", environment.get("rootReachable"));
            assertNotNull(environment.get("sampledAt"));
            Map<String, Object> version = (Map<String, Object>) DiagJson.parse(
                new String(Files.readAllBytes(new File(root, "log/version.json").toPath()), StandardCharsets.UTF_8));
            assertEquals("1.2.5", version.get("versionName"));
            assertEquals("95", version.get("versionCode"));
            assertEquals("unknown", version.get("bridgeRevision"));
            assertTrue(new File(root, "log/README.txt").isFile());
        } finally {
            core.close();
        }
    }

    @Test public void importedBridgeEventsKeepOriginRunSeqAndOpaqueIds() throws Exception {
        File root = Files.createTempDirectory("diag-import-").toFile();
        TestClock clock = new TestClock();
        AtomicLong mono = new AtomicLong(100L);
        LumaDiagCore core = LumaDiagCore.open(config(root, clock, mono));
        try {
            assertTrue(core.recordImported("bridge", "tool.started",
                DiagFields.of("session", "s9", "trace", "t8", "span", "w7", "tool", "Bash", "site", "bridge.diagnostics",
                    "protocol", "claude-tui-pty-v1", "phase", "started"), "br-abc123", 42L));
            assertTrue(core.flush(2000L));
            List<Map<String, Object>> events = readAllEvents(new File(root, "log"));
            Map<String, Object> imported = null;
            Map<String, Object> received = null;
            for (Map<String, Object> event : events) {
                if ("tool.started".equals(event.get("event"))) imported = event;
                if ("bridge.received".equals(event.get("event"))) received = event;
            }
            assertNotNull(imported);
            assertNotNull(received);
            assertEquals("br-abc123", imported.get("run"));
            assertEquals(42L, ((Number) imported.get("seq")).longValue());
            assertEquals("s9", imported.get("session"));
            assertEquals("t8", imported.get("trace"));
            assertEquals("w7", imported.get("span"));
            assertEquals("Bash", imported.get("tool"));
            assertEquals("abc123", received.get("run"));
            assertEquals("br-abc123", received.get("revision"));
            @SuppressWarnings("unchecked")
            Map<String, Object> receivedMetrics = (Map<String, Object>) received.get("metrics");
            assertEquals(42L, ((Number) receivedMetrics.get("originSeq")).longValue());
            assertEquals("s9", received.get("session"));
        } finally {
            core.close();
        }
    }
}
