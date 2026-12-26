package io.github.modao7067.luma.diag;

import org.junit.Test;
import java.io.File;
import java.io.FileOutputStream;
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
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class DiagCoreStorageJvmTest {
    private static final String CANARY = "storage-canary-91c2";

    private static final class TestClock extends Clock {
        volatile Instant current = Instant.parse("2026-01-01T23:59:59Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return current; }
    }

    private static DiagConfig.Builder builder(File root, String proc, TestClock clock) {
        return new DiagConfig.Builder()
            .logDir(new File(root, "log"))
            .stagingDir(new File(root, "staging"))
            .stateDir(new File(root, "state"))
            .proc(proc)
            .runId("abc123")
            .buildId("1.2.5-95-12345678-test")
            .versionName("1.2.5")
            .versionCode(95)
            .clock(clock)
            .monoMs(() -> 1000L)
            .flushIntervalMs(25L);
    }

    private static List<File> files(File root, String suffix) {
        ArrayList<File> out = new ArrayList<>();
        collect(root, suffix, out);
        return out;
    }

    private static void collect(File directory, String suffix, List<File> out) {
        File[] children = directory.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) collect(child, suffix, out);
            else if (suffix == null || child.getName().endsWith(suffix)) out.add(child);
        }
    }

    private static Map<String, Object> parse(File file) throws IOException {
        Object parsed = DiagJson.parse(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : ((Map<?, ?>) parsed).entrySet()) copy.put(String.valueOf(entry.getKey()), entry.getValue());
        return copy;
    }

    @Test public void rotatesByUtcDateAndChunkSize() throws Exception {
        File root = Files.createTempDirectory("diag-rotate-").toFile();
        TestClock clock = new TestClock();
        LumaDiagCore core = LumaDiagCore.open(builder(root, "main", clock).maxChunkBytes(256L).build());
        try {
            Object[] frames = new Object[]{
                "io.github.modao7067.luma.diag.DiagCoreStorageJvmTest.rotatesByUtcDateAndChunkSize(DiagCoreStorageJvmTest.java:10)",
                "io.github.modao7067.luma.diag.LumaDiagCore.flush(LumaDiagCore.java:1)",
                "io.github.modao7067.luma.diag.LumaDiagCore.emit(LumaDiagCore.java:2)"
            };
            for (int i = 0; i < 12; i++) {
                core.emit("terminal", "pty.attach", DiagFields.of("phase", "attached", "frames", frames, "bytes", i));
            }
            assertTrue(core.flush(2000L));
            List<File> sameDay = files(new File(root, "log/terminal"), ".jsonl");
            assertTrue(sameDay.size() >= 2);
            String firstName = null;
            for (File file : sameDay) {
                if (file.getName().endsWith(".001.jsonl")) firstName = file.getName();
            }
            assertNotNull(firstName);
            assertTrue(firstName.startsWith("2026-01-01.main-abc123."));
            clock.current = Instant.parse("2026-01-02T00:00:01Z");
            core.emitUrgent("terminal", "pty.detach", DiagFields.of("phase", "detach"));
            assertTrue(core.flush(2000L));
            List<File> both = files(new File(root, "log/terminal"), ".jsonl");
            boolean newDay = false;
            int maxSeq = 0;
            for (File file : both) {
                String name = file.getName();
                if (name.startsWith("2026-01-02.main-abc123.")) newDay = true;
                int dot = name.lastIndexOf('.');
                if (dot > 0) {
                    String seq = name.substring(dot - 3, dot);
                    if (seq.matches("[0-9]{3}")) maxSeq = Math.max(maxSeq, Integer.parseInt(seq));
                }
            }
            assertTrue(newDay);
            assertTrue(maxSeq > 1);
        } finally {
            core.close();
        }
    }

    @Test public void cleanupHonorsBudgetReserveAndRetention() throws Exception {
        File root = Files.createTempDirectory("diag-cleanup-").toFile();
        TestClock clock = new TestClock();
        LumaDiagCore core = LumaDiagCore.open(builder(root, "main", clock)
            .maxTotalBytes(3000L).faultReserveBytes(1000L).retentionMs(7L * 24L * 3600L * 1000L).build());
        try {
            assertTrue(core.flush(2000L));
            File cli = new File(root, "log/cli");
            assertTrue(cli.mkdirs());
            long base = 1_700_000_000_000L;
            for (int i = 1; i <= 4; i++) {
                File file = new File(cli, "2026-01-01.main-abc123." + String.format("%03d", i) + ".jsonl");
                byte[] data = new byte[1200];
                for (int j = 0; j < data.length; j++) data[j] = (byte) 'a';
                Files.write(file.toPath(), data);
                file.setLastModified(base + i * 1000L);
            }
            File crash = new File(root, "log/crash/cabc123-1.json");
            assertTrue(crash.getParentFile().mkdirs());
            Files.write(crash.toPath(), new byte[900]);
            clock.current = Instant.ofEpochMilli(base + 100_000L);
            core.runMaintenance();
            long ordinary = 0L;
            for (File file : files(cli, ".jsonl")) ordinary += file.length();
            assertTrue(ordinary <= 2000L);
            assertTrue(crash.isFile());
            assertEquals(900L, crash.length());
            File old = new File(cli, "2020-01-01.main-abc123.999.jsonl");
            Files.write(old.toPath(), new byte[10]);
            old.setLastModified(base - 8L * 24L * 3600L * 1000L);
            File fresh = new File(cli, "2026-01-01.main-abc123.900.jsonl");
            Files.write(fresh.toPath(), new byte[10]);
            fresh.setLastModified(base + 120_000L);
            clock.current = Instant.ofEpochMilli(base + 130_000L);
            core.runMaintenance();
            assertFalse(old.exists());
            assertTrue(fresh.isFile());
        } finally {
            core.close();
        }
    }

    @Test public void stagingFallbackRecoveryAndDedup() throws Exception {
        File root = Files.createTempDirectory("diag-staging-").toFile();
        TestClock clock = new TestClock();
        File blocker = new File(root, "blocker");
        Files.write(blocker.toPath(), new byte[]{1});
        DiagConfig fallbackConfig = builder(root, "main", clock).logDir(new File(blocker, "log")).build();
        LumaDiagCore fallback = LumaDiagCore.open(fallbackConfig);
        try {
            fallback.emitUrgent("terminal", "pty.attach", DiagFields.of("phase", "begin"));
            assertTrue(fallback.flush(2000L));
            List<File> staged = files(new File(root, "staging/terminal"), ".jsonl");
            assertTrue(staged.size() >= 1);
            assertEquals(1, staged.size());
            assertTrue(fallback.status().stagingActive());
            assertFalse(new File(root, "blocker/log/terminal").exists());
            assertTrue(blocker.delete());
            int recovered = fallback.recoverStaging();
            assertTrue(recovered >= 1);
            List<File> primary = files(new File(root, "blocker/log/terminal"), ".jsonl");
            assertEquals(1, primary.size());
            assertTrue(files(new File(root, "staging"), ".jsonl").isEmpty());
            fallback.emitUrgent("terminal", "pty.attach", DiagFields.of("phase", "end"));
            assertTrue(fallback.flush(2000L));
            List<File> after = files(new File(root, "blocker/log/terminal"), ".jsonl");
            assertTrue(after.size() >= 2);
            assertFalse(fallback.status().stagingActive());
        } finally {
            fallback.close();
        }
        File dedupRoot = Files.createTempDirectory("diag-dedup-").toFile();
        LumaDiagCore dedup = LumaDiagCore.open(builder(dedupRoot, "main", clock).build());
        try {
            assertTrue(dedup.flush(2000L));
            File stagingFile = new File(dedupRoot, "staging/app/2026-01-01.main-abc123.001.jsonl");
            File primaryFile = new File(dedupRoot, "log/app/2026-01-01.main-abc123.001.jsonl");
            assertTrue(stagingFile.getParentFile().mkdirs());
            assertTrue(primaryFile.getParentFile().mkdirs());
            Files.write(stagingFile.toPath(), "{\"line\":1}\n{\"line\":2}\n{\"partial\":".getBytes(StandardCharsets.UTF_8));
            Files.write(primaryFile.toPath(), "{\"line\":1}\n".getBytes(StandardCharsets.UTF_8));
            assertEquals(1, dedup.recoverStaging());
            List<String> lines = DiagFiles.completeLines(primaryFile, 8192);
            assertEquals(2, lines.size());
            assertTrue(lines.get(1).contains("\"line\":2"));
            assertFalse(stagingFile.exists());
        } finally {
            dedup.close();
        }
    }

    @Test public void clearIncrementsEpochAndRotatesChunkNumber() throws Exception {
        File root = Files.createTempDirectory("diag-clear-").toFile();
        TestClock clock = new TestClock();
        LumaDiagCore core = LumaDiagCore.open(builder(root, "main", clock).build());
        try {
            core.emitUrgent("terminal", "pty.attach", DiagFields.of("session", "old-session-marker", "phase", "begin"));
            assertTrue(core.flush(2000L));
            List<File> firstFiles = files(new File(root, "log/terminal"), ".jsonl");
            assertEquals(1, firstFiles.size());
            assertTrue(firstFiles.get(0).getName().endsWith(".001.jsonl"));
            assertTrue(core.clearLogs());
            assertEquals(1L, core.status().epoch());
            assertTrue(files(new File(root, "log"), ".jsonl").isEmpty());
            core.emitUrgent("terminal", "pty.attach", DiagFields.of("session", "new-session-marker", "phase", "begin"));
            assertTrue(core.flush(2000L));
            List<File> secondFiles = files(new File(root, "log/terminal"), ".jsonl");
            assertEquals(1, secondFiles.size());
            assertTrue(secondFiles.get(0).getName().endsWith(".002.jsonl"));
            String content = new String(Files.readAllBytes(secondFiles.get(0).toPath()), StandardCharsets.UTF_8);
            assertFalse(content.contains("old-session-marker"));
            assertTrue(content.contains("\"session\":\"s2\""));
            assertFalse(content.contains("s1"));
        } finally {
            core.close();
        }
    }

    @Test public void faultDirectWritesAndExitDeduplication() throws Exception {
        File root = Files.createTempDirectory("diag-fault-").toFile();
        TestClock clock = new TestClock();
        LumaDiagCore core = LumaDiagCore.open(builder(root, "main", clock).build());
        try {
            assertTrue(core.flush(2000L));
            String incident = core.newFreezeIncident();
            assertEquals("fabc123-1", incident);
            DiagFaultPayload payload = DiagFaultPayload.builder()
                .incident(incident)
                .state("suspected_freeze")
                .blockedMs(5123L)
                .cause(new IllegalStateException(CANARY))
                .lastUiPhase("foreground")
                .lastUiRevision("rev-1")
                .addOpenOperation("snapshot.apply")
                .addOpenOperation("/secret/" + CANARY)
                .queueDepth(9L)
                .metrics(DiagFields.of("gcCount", 12L, "heapUsedBytes", 1024L, "badMetric", CANARY))
                .snapshot(2048L, 17L, 512L)
                .workerStack("custom-thread-" + CANARY, new StackTraceElement[]{
                    new StackTraceElement("io.github.modao7067.luma.diag.Foo", "bar", "Foo.java", 12)})
                .build();
            File sample1 = core.writeFreezeSample(incident, 1, payload);
            assertNotNull(sample1);
            assertTrue(sample1.getName().equals("fabc123-1.01.json"));
            File sample2 = core.writeFreezeSample(incident, 2, payload);
            assertNotNull(sample2);
            assertEquals("fabc123-1.02.json", sample2.getName());
            File recovery = core.writeFreezeRecovery(incident, 5200L);
            assertNotNull(recovery);
            assertEquals("fabc123-1.recovered.json", recovery.getName());
            Map<String, Object> freeze = parse(sample1);
            assertEquals("suspected_freeze", freeze.get("state"));
            assertEquals(5123L, ((Number) freeze.get("blockedMs")).longValue());
            assertEquals(2048L, ((Number) freeze.get("snapshotBytes")).longValue());
            assertEquals(17L, ((Number) freeze.get("messageCount")).longValue());
            assertEquals(512L, ((Number) freeze.get("maxMessageChars")).longValue());
            assertFalse(DiagJson.stringify(freeze).contains(CANARY));
            assertFalse(DiagJson.stringify(freeze).contains("/secret/"));
            assertTrue(DiagJson.stringify(freeze).contains("other"));
            Map<String, Object> recovered = parse(recovery);
            assertEquals("recovered", recovered.get("state"));
            assertEquals(5200L, ((Number) recovered.get("blockedMs")).longValue());
            File crash = core.writeCrash(new IOException(CANARY));
            assertNotNull(crash);
            Map<String, Object> crashMap = parse(crash);
            assertEquals("crash", crashMap.get("state"));
            assertEquals("IOException", crashMap.get("errorType"));
            assertFalse(DiagJson.stringify(crashMap).contains(CANARY));
            DiagExitRecord exit = DiagExitRecord.builder()
                .pid(4242)
                .timestampMs(1_768_000_000_000L)
                .processName("io.github.modao7067.luma:root")
                .reason("REASON_ANR")
                .status("anr")
                .importance("foreground")
                .pssKb(100L)
                .rssKb(200L)
                .hasTrace(true)
                .frames(DiagFields.list("io.github.modao7067.luma.diag.Foo.bar(Foo.java:12)"))
                .build();
            File exitFile = core.recordExitIfNew(exit);
            assertNotNull(exitFile);
            assertNull(core.recordExitIfNew(exit));
            Map<String, Object> exitMap = parse(exitFile);
            assertEquals("REASON_ANR", exitMap.get("reason"));
            assertEquals("anr", exitMap.get("status"));
            assertEquals("foreground", exitMap.get("importance"));
            assertEquals(true, exitMap.get("hasTrace"));
            assertFalse(DiagJson.stringify(exitMap).contains("root\""));
            assertNotNull(core.writeUncleanPreviousRun());
            boolean uncleanFound = false;
            for (File file : files(new File(root, "log/exit"), ".json")) {
                Map<String, Object> map = parse(file);
                if ("unclean_previous_run".equals(map.get("reason"))) uncleanFound = true;
            }
            assertTrue(uncleanFound);
            File partial = new File(root, "partial.jsonl");
            Files.write(partial.toPath(), "{\"a\":1}\n{\"b\":2}\n{\"partial\":".getBytes(StandardCharsets.UTF_8));
            List<String> complete = DiagFiles.completeLines(partial, 8192);
            assertEquals(2, complete.size());
        } finally {
            core.close();
        }
    }
}
