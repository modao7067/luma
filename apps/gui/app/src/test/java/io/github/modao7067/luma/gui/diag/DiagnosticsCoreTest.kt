package io.github.modao7067.luma.gui.diag

import io.github.modao7067.luma.gui.session.DeliveryDiagnostics
import io.github.modao7067.luma.gui.session.StoredQueueDismissal
import io.github.modao7067.luma.gui.session.StoredSubmission
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipInputStream

class DiagnosticsCoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Before fun setUp() {
        LumaDiag.shutdownForTesting()
    }

    @After fun tearDown() {
        LumaDiag.shutdownForTesting()
    }

    @Test fun sanitizerDropsUnknownAndSensitiveFieldsAndWhitelistsTools() {
        val fields = mapOf(
            "site" to "NativeCliClient.call",
            "session" to "raw-session-identifier",
            "trace" to "t1",
            "submission" to "raw-submission",
            "url" to "https://secret.example/path",
            "message" to "user prompt",
            "error" to "Bearer SECRET_TOKEN",
            "reason" to "Bearer SECRET_TOKEN",
            "tool" to "CustomMcpServer",
            "result" to "ok",
            "durationMs" to 12L,
            "httpStatus" to 500,
            "bytes" to 99L,
            "source" to "live",
            "template" to "chown -hR 0:0 <ROOTFS> <WORKSPACE>",
            "pid" to 42,
        )
        val standard = DiagSanitizer.sanitizeFields("network", "http.call", fields, deep = false)!!
        assertFalse(standard.has("url"))
        assertFalse(standard.has("message"))
        assertFalse(standard.has("error"))
        assertFalse(standard.has("session"))
        assertFalse(standard.has("submission"))
        assertFalse(standard.has("template"))
        assertFalse(standard.has("pid"))
        assertEquals("other", standard.getString("reason"))
        assertEquals("other", standard.getString("tool"))
        assertEquals("t1", standard.getString("trace"))
        assertEquals(12L, standard.getLong("durationMs"))
        assertEquals(500, standard.getInt("httpStatus"))
        assertEquals(99L, standard.getLong("bytes"))
        val deep = DiagSanitizer.sanitizeFields("network", "http.call", fields + ("reason" to "timeout"), deep = true)!!
        assertEquals("chown -hR 0:0 <ROOTFS> <WORKSPACE>", deep.getString("template"))
        assertEquals(42, deep.getInt("pid"))
        assertEquals("timeout", deep.getString("reason"))
        assertFalse(deep.has("url"))
        assertFalse(deep.has("session"))
        val rejectedTemplate = DiagSanitizer.sanitizeFields("runtime", "runtime.install.phase", mapOf("template" to "rm -rf /secret"), deep = true)!!
        assertFalse(rejectedTemplate.has("template"))
    }

    @Test fun errorClassificationNeverKeepsRawText() {
        assertEquals("HTTP_503", DiagSanitizer.classifyError("request failed: HTTP 503 Bearer SECRET"))
        assertEquals("EACCES", DiagSanitizer.classifyError("EACCES /secret/private/file"))
        assertEquals("ETIMEDOUT", DiagSanitizer.classifyError("connection timed out to secret.example"))
        assertEquals("other", DiagSanitizer.classifyError("unexpected SECRET payload"))
        assertEquals("other", DiagSanitizer.classifyError(null))
    }

    @Test fun exporterTruncatesIncompleteLinesRejectsSymlinksAndUnknownFiles() {
        val root = temp.newFolder("log")
        File(root, "README.txt").writeText("diagnostics\n")
        val appDir = File(root, "app").apply { mkdirs() }
        val shard = File(appDir, "2026-01-01.main-abc123.001.jsonl")
        shard.writeText("{\"v\":1,\"event\":\"one\"}\n{\"v\":1,\"event\":\"two\"}\n{\"v\":1,\"event\":\"partial")
        File(root, "unknown.bin").writeBytes(byteArrayOf(1, 2, 3))
        File(root, "other").mkdirs()
        File(root, "other/escape.json").writeText("{}")
        val outside = temp.newFile("outside.json").apply { writeText("{\"secret\":true}\n") }
        val link = File(appDir, "link.json")
        val linked = runCatching { Files.createSymbolicLink(link.toPath(), outside.toPath()) }.isSuccess
        val output = ByteArrayOutputStream()
        val result = DiagZipCore.export(listOf("log" to root), output, "test-build", "abc123", listOf("queue-flush"), 1_700_000_000_000L)
        assertTrue(result.ok)
        val entries = LinkedHashMap<String, String>()
        ZipInputStream(output.toByteArray().inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries[entry.name] = zip.readBytes().toString(Charsets.UTF_8)
            }
        }
        assertTrue(entries.containsKey("README.txt"))
        assertTrue(entries.containsKey("export-meta.json"))
        val content = entries["app/${shard.name}"]
        assertNotNull(content)
        assertTrue(content!!.endsWith("}\n"))
        assertFalse(content.contains("partial"))
        assertNull(entries["app/${link.name}"])
        assertFalse(entries.containsKey("unknown.bin"))
        assertFalse(entries.containsKey("other/escape.json"))
        val meta = JSONObject(entries["export-meta.json"]!!)
        assertEquals("test-build", meta.getString("build"))
        assertEquals("abc123", meta.getString("run"))
        assertEquals("queue-flush", meta.getJSONArray("incompleteSources").getString(0))
        assertFalse(meta.toString().contains(root.absolutePath))
        assertFalse(linked && entries.containsKey("app/${link.name}"))
    }

    @Test fun exporterEntryRulesRejectTraversalAndUnknownExtensions() {
        assertTrue(DiagZipCore.isAllowedEntry("README.txt"))
        assertTrue(DiagZipCore.isAllowedEntry("device.json"))
        assertTrue(DiagZipCore.isAllowedEntry("app/2026-01-01.main-abc123.001.jsonl"))
        assertTrue(DiagZipCore.isAllowedEntry("freeze/fabc123-1.01.json"))
        assertFalse(DiagZipCore.isAllowedEntry("../escape.json"))
        assertFalse(DiagZipCore.isAllowedEntry("app/../escape.json"))
        assertFalse(DiagZipCore.isAllowedEntry("other/escape.json"))
        assertFalse(DiagZipCore.isAllowedEntry("app/shard.exe"))
        assertFalse(DiagZipCore.isAllowedEntry("app/link"))
        assertFalse(DiagZipCore.isAllowedEntry("unknown.json"))
    }

    @Test fun deliveryDiagnosticsWritesOnlySanitizedAsyncEventsAndNoLegacyFile() {
        val logRoot = File(temp.root, "log")
        val staging = File(temp.root, "staging")
        val stateDir = File(temp.root, "state")
        LumaDiag.initialize(
            externalRoot = { logRoot },
            stagingRoot = staging,
            stateDir = stateDir,
            proc = "main",
            runId = "diag01",
            buildId = "test-build",
        )
        val legacy = File(temp.root, "delivery-events.jsonl")
        val delivery = DeliveryDiagnostics(legacy, LumaDiag.protocolDiagnosticSink())
        val submission = StoredSubmission(id = "raw-submission-secret", text = "PRIVATE PROMPT TEXT", state = "accepted")
        val dismissal = StoredQueueDismissal(id = "raw-queue-secret", state = "waiting")
        delivery.observe("raw-session-secret", "HTTP 500 Bearer TOKEN_SECRET PRIVATE", listOf(submission), listOf(dismissal))
        delivery.observe("raw-session-secret", "HTTP 500 Bearer TOKEN_SECRET PRIVATE", listOf(submission), listOf(dismissal))
        assertFalse(legacy.exists())
        assertTrue(LumaDiag.flushForExport(2000L))
        val files = DiagFiles.walkManagedFiles(logRoot, 64)
        assertTrue(files.isNotEmpty())
        val all = files.joinToString("\n") { it.readText() }
        assertFalse(all.contains("raw-session-secret"))
        assertFalse(all.contains("raw-submission-secret"))
        assertFalse(all.contains("raw-queue-secret"))
        assertFalse(all.contains("TOKEN_SECRET"))
        assertFalse(all.contains("PRIVATE"))
        assertTrue(all.contains("\"event\":\"delivery.error\""))
        assertTrue(all.contains("\"errorType\":\"HTTP_500\""))
        assertTrue(all.contains("\"event\":\"submit.acked\""))
        assertTrue(all.contains("\"event\":\"delivery.queue_dismissal\""))
        assertTrue(all.contains("\"session\":\"s1\""))
        assertTrue(all.contains("\"trace\":\"t1\""))
        assertFalse(all.contains("\"submission\""))
        assertEquals(1, Regex("\"event\":\"submit.acked\"").findAll(all).count())
        assertEquals(1, Regex("\"event\":\"delivery.queue_dismissal\"").findAll(all).count())

        val second = StoredSubmission(id = "raw-submission-two", text = "PRIVATE TWO", state = "pending")
        delivery.observe("raw-session-secret", "HTTP 500 Bearer TOKEN_SECRET PRIVATE", listOf(submission, second), emptyList(), source = "replay")
        delivery.observe("raw-session-secret", null, listOf(submission, second), emptyList(), source = "live")
        assertTrue(LumaDiag.flushForExport(2000L))
        val updated = DiagFiles.walkManagedFiles(logRoot, 64).joinToString("\n") { it.readText() }
        assertTrue(updated.contains("\"event\":\"submit.sent\""))
        assertTrue(updated.contains("\"source\":\"replay\""))
        assertTrue(updated.contains("\"event\":\"submit.recovered\""))
        assertEquals(1, Regex("\"event\":\"submit.sent\"").findAll(updated).count())
        assertEquals(1, Regex("\"event\":\"submit.recovered\"").findAll(updated).count())
        assertFalse(legacy.exists())
        val state = LumaDiag.uiState.value
        assertTrue(state.loaded)
    }

}
