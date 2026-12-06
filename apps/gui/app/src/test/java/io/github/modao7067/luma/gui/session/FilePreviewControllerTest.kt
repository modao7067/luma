package io.github.modao7067.luma.gui.session

import io.github.modao7067.luma.gui.runtime.AgentRuntime
import io.github.modao7067.luma.gui.runtime.MediaSourcePolicy
import io.github.modao7067.luma.gui.ui.CurrentSessionActions
import io.github.modao7067.luma.gui.ui.previewActions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.Base64

class FilePreviewControllerTest {
    private class PreviewHarness(
        var selectedSessionId: String? = "s1",
        val maxPreviewBytes: Int = MAX_FILE_PREVIEW_BYTES,
        var inspectHandler: suspend (String, MediaResource) -> MediaResource = { _, resource -> resource },
        var readTextPreviewHandler: suspend (String, String, MediaResource, Int, Int?, Int?) -> BoundedTextPreview =
            { _, _, resource, maxBytes, focusLine, focusEndLine ->
                val file = File(resource.source)
                if (file.isDirectory) {
                    BoundedTextPreview.Directory
                } else {
                    val sample = file.inputStream().use { input ->
                        readBoundedPreviewStream(
                            input = input,
                            maxBytes = maxBytes,
                            focusLine = focusLine,
                            focusEndLine = focusEndLine,
                            totalBytesHint = file.length().coerceAtLeast(0L),
                        )
                    }
                    val baseMime = resource.mimeType.ifBlank { MediaSourcePolicy.mime(file.name) }
                    val mime = MediaSourcePolicy.sniff(sample.headerBytes, baseMime)
                    BoundedTextPreview.Loaded(file.name, mime, sample.result)
                }
            },
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var preview: FilePreview? = null
        val openedDirectories = mutableListOf<String>()
        val coordinator: FilePreviewCoordinator = FilePreviewCoordinator(
            currentPreview = { preview },
            setPreview = { preview = it },
            currentSessionId = { selectedSessionId },
            launch = { block -> scope.launch { block() } },
            inspectMedia = { env, resource -> inspectHandler(env, resource) },
            readTextPreview = { env, sid, resource, maxBytes, focusLine, focusEndLine ->
                readTextPreviewHandler(env, sid, resource, maxBytes, focusLine, focusEndLine)
            },
            onOpenDirectory = { path ->
                openedDirectories += path
                coordinator.clear()
            },
            maxPreviewBytes = maxPreviewBytes,
        )

        override fun close() {
            scope.cancel()
        }
    }

    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("luma-preview-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun previewAsyncPopulatesStructuredErrorWithoutPollutingTextAndRecoversOnRetryWithoutPushingStack() = PreviewHarness().use { h ->
        h.coordinator.previewTextContent("s1", "/workspace", "base.kt", "src/base.kt", "val base = 1", "kotlin")
        assertEquals("base.kt", h.preview?.path)
        assertEquals(0, h.coordinator.stackSize)

        var attempts = 0
        h.coordinator.previewAsync(
            sessionId = "s1",
            title = "Main.kt",
            cwd = "/workspace",
            displayPath = "src/Main.kt",
            kind = FilePreviewKind.TEXT,
            snapshot = { raw -> MediaResource("data:text/plain;base64,$raw", "Main.kt", "text/plain", "s1", "/workspace") },
        ) {
            attempts++
            if (attempts == 1) throw IOException("disk busy")
            "fun main() = Unit"
        }

        val failed = h.preview!!
        assertFalse(failed.loading)
        assertEquals("", failed.text)
        assertNotNull(failed.error)
        assertTrue(failed.error!!.contains("disk busy"))
        assertNull(failed.sourceResource)
        assertEquals("src/Main.kt", failed.displayPath)
        assertEquals(1, h.coordinator.stackSize)

        h.coordinator.retryPreview()
        val recovered = h.preview!!
        assertEquals(2, attempts)
        assertFalse(recovered.loading)
        assertNull(recovered.error)
        assertEquals("fun main() = Unit", recovered.text)
        assertNotNull(recovered.sourceResource)
        assertEquals(1, h.coordinator.stackSize)

        h.coordinator.closePreview()
        assertEquals("base.kt", h.preview?.path)
        assertEquals("val base = 1", h.preview?.text)
        assertEquals(0, h.coordinator.stackSize)
    }

    @Test
    fun textResourceOver512KiBTruncatesBoundedUtf8WithTotalBytesAndPreservesSourceResource() = withTempDir { dir ->
        val docsDir = File(dir, "docs").apply { mkdirs() }
        val largeFile = File(docsDir, "large.md")
        val line = "中文文档内容验证边界截断ABC1234567890\n"
        largeFile.outputStream().use { out ->
            val chunk = line.toByteArray(Charsets.UTF_8)
            var written = 0L
            while (written <= MAX_FILE_PREVIEW_BYTES + 32_768L) {
                out.write(chunk)
                written += chunk.size
            }
        }
        assertTrue(largeFile.length() > MAX_FILE_PREVIEW_BYTES)

        val original = MediaResource(largeFile.absolutePath, "large.md", "text/markdown", "s1", dir.absolutePath)
        PreviewHarness().use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = original,
            )
            val preview = h.preview!!
            assertFalse(preview.loading)
            assertNull(preview.error)
            assertEquals(FilePreviewKind.MARKDOWN, preview.kind)
            assertEquals("docs/large.md", preview.displayPath)
            assertTrue(preview.truncated)
            assertEquals(largeFile.length(), preview.totalBytes)
            assertEquals(1, preview.startLineNumber)
            assertEquals(original, preview.sourceResource)
            val encodedBytes = preview.text.toByteArray(Charsets.UTF_8)
            assertTrue(encodedBytes.size <= MAX_FILE_PREVIEW_BYTES)
            assertTrue(encodedBytes.size >= MAX_FILE_PREVIEW_BYTES - 4)
            assertFalse(preview.text.contains('\uFFFD'))
        }
    }

    @Test
    fun focusLineAndEndLinePassthroughWithinPrefixAndWindowedBeyond512KiB() = withTempDir { dir ->
        val srcDir = File(dir, "src").apply { mkdirs() }
        val bigCode = File(srcDir, "Big.kt")
        val totalLines = 12_000
        bigCode.bufferedWriter(Charsets.UTF_8).use { writer ->
            for (lineNum in 1..totalLines) {
                writer.write(String.format(java.util.Locale.ROOT, "line %05d val entry_%05d = \"payload-padding-for-size-check-12345\"\n", lineNum, lineNum))
            }
        }
        assertTrue(bigCode.length() > MAX_FILE_PREVIEW_BYTES)
        val resource = MediaResource(bigCode.absolutePath, "Big.kt", "text/plain", "s1", dir.absolutePath)

        PreviewHarness().use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = resource,
                focusLine = 25,
                focusEndLine = 32,
            )
            val prefixPreview = h.preview!!
            assertEquals(FilePreviewKind.TEXT, prefixPreview.kind)
            assertEquals("src/Big.kt", prefixPreview.displayPath)
            assertEquals(25, prefixPreview.focusLine)
            assertEquals(32, prefixPreview.focusEndLine)
            assertEquals(1, prefixPreview.startLineNumber)
            assertTrue(prefixPreview.truncated)
            assertEquals(bigCode.length(), prefixPreview.totalBytes)
            assertTrue(prefixPreview.text.lines()[24].startsWith("line 00025 "))

            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = resource,
                focusLine = 10_500,
                focusEndLine = 10_512,
            )
            val windowed = h.preview!!
            assertFalse(windowed.loading)
            assertNull(windowed.error)
            assertEquals(10_500, windowed.focusLine)
            assertEquals(10_512, windowed.focusEndLine)
            assertTrue(windowed.startLineNumber > 1)
            assertTrue(windowed.startLineNumber <= 10_500)
            assertTrue(windowed.truncated)
            assertEquals(bigCode.length(), windowed.totalBytes)
            assertTrue(windowed.text.toByteArray(Charsets.UTF_8).size <= MAX_FILE_PREVIEW_BYTES)
            val windowLines = windowed.text.lines()
            assertTrue(windowLines[10_500 - windowed.startLineNumber].startsWith("line 10500 "))
            assertTrue(windowLines[10_512 - windowed.startLineNumber].startsWith("line 10512 "))
        }

        assertEquals(40 to 40, normalizePreviewFocusRange(40, 10))
        assertEquals(null to null, normalizePreviewFocusRange(0, 5))
        assertEquals(15 to null, normalizePreviewFocusRange(15, null))
    }

    @Test
    fun nulByteAndInvalidUtf8DegradeTextPreviewToMediaExternalOpenState() = withTempDir { dir ->
        val nulFile = File(dir, "report.txt").apply {
            writeBytes("header\n".toByteArray(Charsets.UTF_8) + byteArrayOf(0, 1, 2) + "tail".toByteArray(Charsets.UTF_8))
        }
        val badUtf8File = File(dir, "broken.log").apply {
            writeBytes(byteArrayOf(0x41, 0x42, 0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()))
        }
        val lateNulFile = File(dir, "late-binary.txt").apply {
            outputStream().use { out ->
                val line = "normal-line-padding-0123456789abcdef0123456789abcdef\n".toByteArray(Charsets.UTF_8)
                repeat(12_000) { out.write(line) }
                out.write(0)
                out.write("after-nul\n".toByteArray(Charsets.UTF_8))
            }
        }
        assertTrue(lateNulFile.length() > MAX_FILE_PREVIEW_BYTES)

        PreviewHarness().use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = MediaResource(nulFile.absolutePath, "report.txt", "text/plain", "s1", dir.absolutePath),
            )
            val nulPreview = h.preview!!
            assertEquals(FilePreviewKind.MEDIA, nulPreview.kind)
            assertEquals("", nulPreview.text)
            assertNull(nulPreview.error)
            assertNotNull(nulPreview.media)
            assertEquals("application/octet-stream", nulPreview.media!!.mimeType)
            assertEquals(nulFile.length(), nulPreview.media!!.sizeBytes)
            assertEquals(nulFile.length(), nulPreview.totalBytes)

            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = MediaResource(badUtf8File.absolutePath, "broken.log", "text/plain", "s1", dir.absolutePath),
            )
            val badUtf8Preview = h.preview!!
            assertEquals(FilePreviewKind.MEDIA, badUtf8Preview.kind)
            assertEquals("", badUtf8Preview.text)
            assertNull(badUtf8Preview.error)
            assertNotNull(badUtf8Preview.media)
            assertEquals("application/octet-stream", badUtf8Preview.media!!.mimeType)
            assertEquals(badUtf8File.length(), badUtf8Preview.totalBytes)

            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = MediaResource(lateNulFile.absolutePath, "late-binary.txt", "text/plain", "s1", dir.absolutePath),
                focusLine = 12_001,
            )
            val lateNulPreview = h.preview!!
            assertEquals(FilePreviewKind.MEDIA, lateNulPreview.kind)
            assertNotNull(lateNulPreview.media)
            assertEquals("", lateNulPreview.text)
            assertEquals(lateNulFile.length(), lateNulPreview.totalBytes)
        }
    }

    @Test
    fun diffPreviewAndDiffContentSetDiffKindAndTextContentMapsLanguageHint() = PreviewHarness().use { h ->
        val source = MediaResource("/workspace/src/App.kt", "App.kt", "text/plain", "s1", "/workspace")
        val patch = "diff --git a/src/App.kt b/src/App.kt\n@@ -1,1 +1,1 @@\n-old\n+new\n"

        h.coordinator.previewDiffContent(
            sessionId = "s1",
            cwd = "/workspace",
            title = "App.kt",
            displayPath = "src/App.kt",
            rawDiff = patch,
            sourceResource = source,
        )
        val diffContent = h.preview!!
        assertEquals(FilePreviewKind.DIFF, diffContent.kind)
        assertEquals("App.kt", diffContent.path)
        assertEquals("src/App.kt", diffContent.displayPath)
        assertEquals(patch, diffContent.text)
        assertEquals(source, diffContent.sourceResource)
        assertFalse(diffContent.loading)
        assertNull(diffContent.error)

        h.coordinator.previewAsync(
            sessionId = "s1",
            title = "工作区 Diff",
            cwd = "/workspace",
            displayPath = "/workspace",
            kind = FilePreviewKind.DIFF,
        ) { patch }
        val workspaceDiff = h.preview!!
        assertEquals(FilePreviewKind.DIFF, workspaceDiff.kind)
        assertEquals("/workspace", workspaceDiff.displayPath)
        assertEquals(patch, workspaceDiff.text)

        h.coordinator.previewTextContent("s1", "/workspace", "Shell", "git status", "On branch main", languageHint = "bash")
        val textPreview = h.preview!!
        assertEquals(FilePreviewKind.TEXT, textPreview.kind)
        assertEquals("Shell", textPreview.path)
        assertEquals("git status", textPreview.displayPath)
        assertEquals("On branch main", textPreview.text)
        assertEquals("bash", textPreview.languageHint)

        h.coordinator.previewTextContent("s1", "/workspace", "Notes", "summary", "# Heading", languageHint = "markdown")
        assertEquals(FilePreviewKind.MARKDOWN, h.preview!!.kind)

        h.coordinator.previewTextContent("s1", "/workspace", "Patch", "edit", patch, languageHint = "diff")
        assertEquals(FilePreviewKind.DIFF, h.preview!!.kind)

        h.coordinator.previewTextContent("s1", "/workspace", "README.md", "raw output", "# literal", languageHint = "")
        assertEquals(FilePreviewKind.TEXT, h.preview!!.kind)
    }

    @Test
    fun previewStackPushesPopsCapsAtEightAndClearsOnSessionSwitchOrFileBrowser() = PreviewHarness().use { h ->
        for (index in 1..10) {
            h.coordinator.previewTextContent("s1", "/workspace", "doc-$index.txt", "docs/doc-$index.txt", "body-$index")
        }
        assertEquals(MAX_PREVIEW_STACK_DEPTH, h.coordinator.stackSize)
        assertEquals("doc-10.txt", h.preview?.path)

        val popped = mutableListOf<String>()
        repeat(MAX_PREVIEW_STACK_DEPTH) {
            h.coordinator.closePreview()
            popped += h.preview!!.path
        }
        assertEquals((9 downTo 2).map { "doc-$it.txt" }, popped)
        assertEquals(0, h.coordinator.stackSize)

        h.coordinator.closePreview()
        assertNull(h.preview)
        assertEquals(0, h.coordinator.stackSize)

        h.coordinator.previewTextContent("s1", "/workspace", "first.kt", "first.kt", "1")
        h.coordinator.previewTextContent("s1", "/workspace", "second.kt", "second.kt", "2")
        assertEquals(1, h.coordinator.stackSize)

        h.selectedSessionId = "s2"
        h.coordinator.clear()
        assertNull(h.preview)
        assertEquals(0, h.coordinator.stackSize)
        h.coordinator.closePreview()
        assertNull(h.preview)

        h.selectedSessionId = "s2"
        h.coordinator.previewTextContent("s2", "/workspace", "a.kt", "a.kt", "a")
        h.coordinator.previewTextContent("s2", "/workspace", "b.kt", "b.kt", "b")
        assertEquals(1, h.coordinator.stackSize)
        h.coordinator.previewResource(
            sessionId = "s2",
            environment = "noroot",
            workspaceCwd = "/workspace",
            captured = MediaResource("/workspace/dir", "dir", "inode/directory", "s2", "/workspace"),
        )
        assertEquals(listOf("/workspace/dir"), h.openedDirectories)
        assertNull(h.preview)
        assertEquals(0, h.coordinator.stackSize)
    }

    @Test
    fun poppingBackToInterruptedLoadingPreviewRetriesInsteadOfStallingOnSpinner() = runBlocking {
        PreviewHarness().use { h ->
            val firstGate = CompletableDeferred<String>()
            var loads = 0
            h.coordinator.previewAsync(
                sessionId = "s1",
                title = "slow.kt",
                cwd = "/workspace",
                displayPath = "src/slow.kt",
            ) {
                loads++
                if (loads == 1) firstGate.await() else "loaded on pop"
            }
            assertTrue(h.preview!!.loading)

            h.coordinator.previewTextContent("s1", "/workspace", "fast.kt", "src/fast.kt", "fast")
            assertEquals("fast.kt", h.preview!!.path)
            assertEquals(1, h.coordinator.stackSize)

            firstGate.complete("stale result")
            assertEquals("fast.kt", h.preview!!.path)

            h.coordinator.closePreview()
            val restored = h.preview!!
            assertEquals("slow.kt", restored.path)
            assertFalse(restored.loading)
            assertEquals("loaded on pop", restored.text)
            assertEquals(2, loads)
        }
    }

    @Test
    fun workspaceRelativeDisplayPathAndCurrentSessionActionsGuard() {
        assertEquals("apps/gui/Main.kt", computePreviewDisplayPath("/workspace/project/apps/gui/Main.kt", "/workspace/project"))
        assertEquals("README.md", computePreviewDisplayPath("../README.md", "/workspace/project", "/workspace/project/docs"))
        assertEquals("docs/plan.md", computePreviewDisplayPath("file:///workspace/project/docs/plan.md", "/workspace/project"))
        assertEquals("build.gradle", computePreviewDisplayPath("sandbox:/workspace/project/build.gradle", "/workspace/project"))
        assertEquals("/workspace/project-other/Main.kt", computePreviewDisplayPath("/workspace/project-other/Main.kt", "/workspace/project"))
        assertEquals("/etc/hosts", computePreviewDisplayPath("/etc/hosts", "/workspace/project"))
        assertEquals("", computePreviewDisplayPath("data:text/plain;base64,QQ==", "/workspace/project"))
        assertEquals("", computePreviewDisplayPath("content://provider/item", "/workspace/project"))
        assertEquals("https://example.com/a/b.md", computePreviewDisplayPath("https://example.com/a/b.md", "/workspace/project"))

        fun java.lang.reflect.Method.signature() = name + parameterTypes.joinToString { it.name }
        val guarded = CurrentSessionActions::class.java.declaredMethods.map { it.signature() }.toSet()
        val missing = CockpitActions::class.java.methods
            .filterNot { Modifier.isStatic(it.modifiers) }
            .filterNot { it.signature() in guarded }
        assertTrue("Missing CurrentSessionActions overrides: ${missing.map { it.name }}", missing.isEmpty())

        var active = true
        val calls = mutableListOf<String>()
        val target = object : CockpitActions by previewActions {
            override fun previewFile(path: String) { calls += "file:$path" }
            override fun previewFile(path: String, focusLine: Int?, focusEndLine: Int?, diffOverlay: String?) {
                calls += "focus:$path:$focusLine:$focusEndLine:${diffOverlay ?: ""}"
            }
            override fun previewDiffContent(title: String, displayPath: String, rawDiff: String, sourceResource: MediaResource?) {
                calls += "diff:$title:$displayPath:${rawDiff.length}"
            }
            override fun previewTextContent(title: String, subtitle: String, text: String, languageHint: String) {
                calls += "text:$title:$subtitle:$languageHint"
            }
            override fun retryPreview() { calls += "retry" }
        }
        val actions = CurrentSessionActions(target) { active }
        actions.previewFile("a.kt")
        actions.previewFile("b.kt", 12, 24)
        actions.previewFile("b.kt", 12, 24, "@@ -12,1 +12,1 @@\n-old\n+new")
        actions.previewDiffContent("b.kt", "src/b.kt", "@@")
        actions.previewTextContent("out", "cmd", "hello", "bash")
        actions.retryPreview()
        assertEquals(
            listOf(
                "file:a.kt",
                "focus:b.kt:12:24:",
                "focus:b.kt:12:24:@@ -12,1 +12,1 @@\n-old\n+new",
                "diff:b.kt:src/b.kt:2",
                "text:out:cmd:bash",
                "retry",
            ),
            calls,
        )
        active = false
        actions.previewFile("c.kt", 1, 2, "@@")
        actions.previewDiffContent("c.kt", "src/c.kt", "@@")
        actions.previewTextContent("out", "cmd", "hello", "bash")
        actions.retryPreview()
        assertEquals(6, calls.size)
    }

    @Test
    fun diffOverlayPropagatesToFilePreviewAndSurvivesRetryAndPreviewStack() = withTempDir { dir ->
        val srcDir = File(dir, "src").apply { mkdirs() }
        val targetFile = File(srcDir, "Engine.kt").apply {
            writeText("fun run() {\n    println(\"v2\")\n}\n")
        }
        val overlayPatch = """
            --- a/src/Engine.kt
            +++ b/src/Engine.kt
            @@ -1,3 +1,3 @@
             fun run() {
            -    println("v1")
            +    println("v2")
             }
        """.trimIndent()
        val resource = MediaResource(targetFile.absolutePath, "Engine.kt", "text/x-kotlin", "s1", dir.absolutePath)

        var attempts = 0
        PreviewHarness(
            readTextPreviewHandler = { _, _, res, maxBytes, focusLine, focusEndLine ->
                attempts++
                if (attempts == 1) throw IOException("temporary read error")
                val f = File(res.source)
                val sample = f.inputStream().use { input ->
                    readBoundedPreviewStream(
                        input = input,
                        maxBytes = maxBytes,
                        focusLine = focusLine,
                        focusEndLine = focusEndLine,
                        totalBytesHint = f.length().coerceAtLeast(0L),
                    )
                }
                BoundedTextPreview.Loaded(f.name, res.mimeType, sample.result)
            },
        ).use { h ->
            h.coordinator.previewTextContent("s1", dir.absolutePath, "Base.kt", "src/Base.kt", "val base = 1", "kotlin")

            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = resource,
                focusLine = 2,
                focusEndLine = 2,
                diffOverlay = overlayPatch,
            )
            val failed = h.preview!!
            assertFalse(failed.loading)
            assertNotNull(failed.error)
            assertEquals(overlayPatch, failed.diffOverlay)
            assertEquals(2, failed.focusLine)
            assertEquals(1, h.coordinator.stackSize)

            h.coordinator.retryPreview()
            val recovered = h.preview!!
            assertEquals(2, attempts)
            assertFalse(recovered.loading)
            assertNull(recovered.error)
            assertEquals("fun run() {\n    println(\"v2\")\n}\n", recovered.text)
            assertEquals(overlayPatch, recovered.diffOverlay)
            assertEquals(2, recovered.focusLine)
            assertEquals(1, h.coordinator.stackSize)

            h.coordinator.previewTextContent("s1", dir.absolutePath, "Other.kt", "src/Other.kt", "val other = 2", "kotlin")
            assertNull(h.preview!!.diffOverlay)
            assertEquals(2, h.coordinator.stackSize)

            h.coordinator.closePreview()
            val poppedOverlay = h.preview!!
            assertEquals("Engine.kt", poppedOverlay.path)
            assertEquals(overlayPatch, poppedOverlay.diffOverlay)
            assertEquals("fun run() {\n    println(\"v2\")\n}\n", poppedOverlay.text)
            assertEquals(1, h.coordinator.stackSize)

            h.coordinator.closePreview()
            assertEquals("Base.kt", h.preview!!.path)
            assertNull(h.preview!!.diffOverlay)
            assertEquals(0, h.coordinator.stackSize)
        }
    }

    @Test
    fun zeroByteTextAndMarkdownFilesOpenCleanEmptyStateWithoutError() = withTempDir { dir ->
        val emptyTxt = File(dir, "empty.txt").apply { writeBytes(ByteArray(0)) }
        val emptyMd = File(dir, "empty.md").apply { writeBytes(ByteArray(0)) }
        assertEquals(0L, emptyTxt.length())
        assertEquals(0L, emptyMd.length())

        val txtResource = MediaResource(emptyTxt.absolutePath, "empty.txt", "text/plain", "s1", dir.absolutePath)
        val mdResource = MediaResource(emptyMd.absolutePath, "empty.md", "text/markdown", "s1", dir.absolutePath)

        PreviewHarness().use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = txtResource,
            )
            val txtPreview = h.preview!!
            assertFalse(txtPreview.loading)
            assertNull(txtPreview.error)
            assertEquals("", txtPreview.text)
            assertFalse(txtPreview.truncated)
            assertEquals(0L, txtPreview.totalBytes)
            assertEquals(1, txtPreview.startLineNumber)
            assertEquals(FilePreviewKind.TEXT, txtPreview.kind)
            assertEquals(txtResource, txtPreview.sourceResource)

            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = mdResource,
            )
            val mdPreview = h.preview!!
            assertFalse(mdPreview.loading)
            assertNull(mdPreview.error)
            assertEquals("", mdPreview.text)
            assertFalse(mdPreview.truncated)
            assertEquals(0L, mdPreview.totalBytes)
            assertEquals(FilePreviewKind.MARKDOWN, mdPreview.kind)
            assertEquals(mdResource, mdPreview.sourceResource)
        }
    }

    @Test
    fun textFileOver64MiBPreviewsBoundedFirst512KiBAndPreservesSourceResource() = withTempDir { dir ->
        val hugeSize = 65L * 1024 * 1024
        val hugeFile = File(dir, "huge.log")
        val line = "中文日志验证超大文件有界预览0123456789abcdef\n".toByteArray(Charsets.UTF_8)
        RandomAccessFile(hugeFile, "rw").use { raf ->
            raf.setLength(hugeSize)
            raf.seek(0L)
            var written = 0
            while (written < MAX_FILE_PREVIEW_BYTES + 65_536) {
                raf.write(line)
                written += line.size
            }
        }
        assertEquals(hugeSize, hugeFile.length())

        val resource = MediaResource(hugeFile.absolutePath, "huge.log", "text/plain", "s1", dir.absolutePath)
        PreviewHarness().use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = dir.absolutePath,
                captured = resource,
            )
            val preview = h.preview!!
            assertFalse(preview.loading)
            assertNull(preview.error)
            assertEquals(FilePreviewKind.TEXT, preview.kind)
            assertTrue(preview.truncated)
            assertEquals(hugeSize, preview.totalBytes)
            assertEquals(1, preview.startLineNumber)
            assertEquals(resource, preview.sourceResource)
            val encoded = preview.text.toByteArray(Charsets.UTF_8)
            assertTrue(encoded.size <= MAX_FILE_PREVIEW_BYTES)
            assertTrue(encoded.size >= MAX_FILE_PREVIEW_BYTES - 4)
            assertFalse(preview.text.contains('\uFFFD'))
            assertTrue(preview.text.startsWith("中文日志验证超大文件有界预览0123456789abcdef\n"))
        }
    }

    @Test
    fun streamingFocusLinePast64MiBLandsOnTargetWindowWithAccurateStartLineNumber() {
        val totalLines = 1_100_000
        val lineTemplate = "L%07d payload-padding-for-64mib-stream-window-test-012345678\n"
        val lineLength = String.format(java.util.Locale.ROOT, lineTemplate, 1).toByteArray(Charsets.US_ASCII).size
        val virtualTotalBytes = totalLines.toLong() * lineLength.toLong()
        assertTrue(virtualTotalBytes > 64L * 1024 * 1024)

        class SyntheticLinesStream : InputStream() {
            private var currentLine = 1
            private var currentBytes = ByteArray(0)
            private var offset = 0

            private fun ensureLine(): Boolean {
                if (offset < currentBytes.size) return true
                if (currentLine > totalLines) return false
                val text = String.format(java.util.Locale.ROOT, lineTemplate, currentLine++)
                currentBytes = text.toByteArray(Charsets.US_ASCII)
                offset = 0
                return true
            }

            override fun read(): Int {
                if (!ensureLine()) return -1
                return currentBytes[offset++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                var written = 0
                while (written < len) {
                    if (!ensureLine()) return if (written == 0) -1 else written
                    val copy = minOf(len - written, currentBytes.size - offset)
                    System.arraycopy(currentBytes, offset, b, off + written, copy)
                    offset += copy
                    written += copy
                }
                return written
            }
        }

        val targetFocus = 1_050_000
        val targetEnd = 1_050_005
        val resource = MediaResource("/workspace/stream.log", "stream.log", "text/plain", "s1", "/workspace")
        PreviewHarness(
            readTextPreviewHandler = { _, _, res, maxBytes, focusLine, focusEndLine ->
                val sample = SyntheticLinesStream().use { input ->
                    readBoundedPreviewStream(
                        input = input,
                        maxBytes = maxBytes,
                        focusLine = focusLine,
                        focusEndLine = focusEndLine,
                        totalBytesHint = virtualTotalBytes,
                    )
                }
                BoundedTextPreview.Loaded(res.name, res.mimeType, sample.result)
            },
        ).use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = "/workspace",
                captured = resource,
                focusLine = targetFocus,
                focusEndLine = targetEnd,
            )
            val preview = h.preview!!
            assertFalse(preview.loading)
            assertNull(preview.error)
            assertTrue(preview.truncated)
            assertFalse(preview.focusLineUnloaded)
            assertEquals(virtualTotalBytes, preview.totalBytes)
            assertEquals(targetFocus - 64, preview.startLineNumber)
            assertEquals(targetFocus, preview.focusLine)
            assertEquals(targetEnd, preview.focusEndLine)
            assertTrue(preview.text.toByteArray(Charsets.UTF_8).size <= MAX_FILE_PREVIEW_BYTES)
            val lines = preview.text.lines()
            assertTrue(lines[targetFocus - preview.startLineNumber].startsWith("L1050000 "))
            assertTrue(lines[targetEnd - preview.startLineNumber].startsWith("L1050005 "))
        }
    }

    @Test
    fun guestBoundedPreviewPayloadParserHandlesEmptyLargeBinaryAndDirectory() {
        val emptyPayload = JSONObject()
            .put("kind", "text")
            .put("size", 0L)
            .put("startLine", 1)
            .put("truncated", false)
            .put("mime", "text/plain")
            .put("headerB64", "")
            .put("dataB64", "")
        val emptyParsed = AgentRuntime.parseGuestBoundedTextPreview(emptyPayload, "empty.txt", "text/plain") as BoundedTextPreview.Loaded
        val emptyResult = emptyParsed.result as PreviewFileReadResult.Text
        assertEquals("", emptyResult.text)
        assertFalse(emptyResult.truncated)
        assertEquals(0L, emptyResult.totalBytes)
        assertEquals(1, emptyResult.startLineNumber)

        val windowBody = "line 10500 focused\n"
        val largePayload = JSONObject()
            .put("kind", "text")
            .put("size", 68_157_440L)
            .put("startLine", 10_436)
            .put("truncated", true)
            .put("mime", "text/plain")
            .put("headerB64", Base64.getEncoder().encodeToString("header\n".toByteArray(Charsets.UTF_8)))
            .put("dataB64", Base64.getEncoder().encodeToString(windowBody.toByteArray(Charsets.UTF_8)))
        val largeParsed = AgentRuntime.parseGuestBoundedTextPreview(largePayload, "huge.log", "text/plain") as BoundedTextPreview.Loaded
        val largeResult = largeParsed.result as PreviewFileReadResult.Text
        assertEquals(windowBody, largeResult.text)
        assertTrue(largeResult.truncated)
        assertEquals(68_157_440L, largeResult.totalBytes)
        assertEquals(10_436, largeResult.startLineNumber)

        val pngHeader = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13)
        val binaryPayload = JSONObject()
            .put("kind", "binary")
            .put("size", 2048L)
            .put("mime", "text/plain")
            .put("headerB64", Base64.getEncoder().encodeToString(pngHeader))
        val binaryParsed = AgentRuntime.parseGuestBoundedTextPreview(binaryPayload, "fake.txt", "text/plain") as BoundedTextPreview.Loaded
        assertEquals("image/png", binaryParsed.mimeType)
        assertEquals(2048L, (binaryParsed.result as PreviewFileReadResult.Binary).totalBytes)

        val dirParsed = AgentRuntime.parseGuestBoundedTextPreview(JSONObject().put("kind", "dir"), "docs", "text/plain")
        assertSame(BoundedTextPreview.Directory, dirParsed)
    }

    @Test
    fun scanBudgetExhaustedPropagatesFocusLineUnloadedAndClearsFocusRange() {
        val lineTemplate = "L%07d payload-line-padding-0123456789abcdef\n"
        val lineLength = String.format(java.util.Locale.ROOT, lineTemplate, 1).toByteArray(Charsets.US_ASCII).size
        val totalLines = 1_600_000
        val virtualTotalBytes = totalLines.toLong() * lineLength.toLong()
        assertTrue(virtualTotalBytes > 64L * 1024 * 1024)

        class CountingLinesStream : InputStream() {
            var bytesRead = 0L
                private set
            private var currentLine = 1
            private var currentBytes = ByteArray(0)
            private var offset = 0

            private fun ensureLine(): Boolean {
                if (offset < currentBytes.size) return true
                if (currentLine > totalLines) return false
                val text = String.format(java.util.Locale.ROOT, lineTemplate, currentLine++)
                currentBytes = text.toByteArray(Charsets.US_ASCII)
                offset = 0
                return true
            }

            override fun read(): Int {
                if (!ensureLine()) return -1
                bytesRead++
                return currentBytes[offset++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len <= 0) return 0
                var written = 0
                while (written < len) {
                    if (!ensureLine()) return if (written == 0) -1 else written
                    val copy = minOf(len - written, currentBytes.size - offset)
                    System.arraycopy(currentBytes, offset, b, off + written, copy)
                    offset += copy
                    written += copy
                }
                bytesRead += written
                return written
            }
        }

        val scanBudget = 64L * 1024
        var lastBytesRead = 0L
        var currentTotalHint: Long? = virtualTotalBytes
        val resource = MediaResource("https://example.test/stream.log", "stream.log", "text/plain", "s1", "/workspace")
        PreviewHarness(
            maxPreviewBytes = 4096,
            readTextPreviewHandler = { _, _, res, maxBytes, focusLine, focusEndLine ->
                val stream = CountingLinesStream()
                val sample = stream.use { input ->
                    readBoundedPreviewStream(
                        input = input,
                        maxBytes = maxBytes,
                        focusLine = focusLine,
                        focusEndLine = focusEndLine,
                        totalBytesHint = currentTotalHint,
                        maxScanBytes = scanBudget,
                    )
                }
                lastBytesRead = stream.bytesRead
                BoundedTextPreview.Loaded(res.name, res.mimeType, sample.result)
            },
        ).use { h ->
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = "/workspace",
                captured = resource,
                focusLine = 1_050_000,
                focusEndLine = 1_050_005,
            )
            val unloaded = h.preview!!
            assertFalse(unloaded.loading)
            assertNull(unloaded.error)
            assertTrue(unloaded.truncated)
            assertTrue(unloaded.focusLineUnloaded)
            assertEquals(1, unloaded.startLineNumber)
            assertNull(unloaded.focusLine)
            assertNull(unloaded.focusEndLine)
            assertEquals(virtualTotalBytes, unloaded.totalBytes)
            assertTrue(unloaded.text.startsWith("L0000001 "))
            assertEquals(scanBudget, lastBytesRead)

            currentTotalHint = null
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = "/workspace",
                captured = resource,
                focusLine = 1_050_000,
                focusEndLine = 1_050_005,
            )
            val chunkedUnloaded = h.preview!!
            assertTrue(chunkedUnloaded.truncated)
            assertTrue(chunkedUnloaded.focusLineUnloaded)
            assertEquals(1, chunkedUnloaded.startLineNumber)
            assertNull(chunkedUnloaded.focusLine)
            assertNull(chunkedUnloaded.focusEndLine)
            assertNull(chunkedUnloaded.totalBytes)
            assertEquals(scanBudget, lastBytesRead)

            currentTotalHint = virtualTotalBytes
            h.coordinator.previewResource(
                sessionId = "s1",
                environment = "noroot",
                workspaceCwd = "/workspace",
                captured = resource,
                focusLine = 500,
                focusEndLine = 505,
            )
            val inBudget = h.preview!!
            assertTrue(inBudget.truncated)
            assertFalse(inBudget.focusLineUnloaded)
            assertEquals(500, inBudget.focusLine)
            assertEquals(505, inBudget.focusEndLine)
            assertTrue(inBudget.startLineNumber > 1)
            assertTrue(inBudget.startLineNumber <= 500)
            val lines = inBudget.text.lines()
            assertTrue(lines[500 - inBudget.startLineNumber].startsWith("L0000500 "))
            assertTrue(lines[505 - inBudget.startLineNumber].startsWith("L0000505 "))
        }
    }
}
