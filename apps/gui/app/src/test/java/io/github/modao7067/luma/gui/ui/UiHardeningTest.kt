package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.session.ConversationItem
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class UiHardeningTest {
    @Test fun uniqueProcessRenderKeysHandleEmptyDuplicatesAndCollisions() {
        val keys = uniqueProcessRenderKeys(listOf("", "a", "a", "a#2", "", "b"))
        assertEquals(keys.size, keys.toSet().size)
        assertTrue(keys.all { it.isNotBlank() })
        assertEquals("a", keys[1])
        assertEquals("b", keys[5])
    }

    @Test fun plainBulletListsAreNotMisclassifiedAsEditDiffs() {
        val bullets = ConversationItem(
            id = "p1",
            role = "tool",
            kind = "tool",
            toolName = "notes",
            detail = "- first bullet\n- second bullet\n- third bullet",
        )
        assertFalse(hasProcessEditPreview(bullets))

        val unifiedWithIndentedDeletion = ConversationItem(
            id = "p2",
            role = "tool",
            kind = "fileChange",
            detail = "--- a/App.kt\n+++ b/App.kt\n-    val old = 1\n+    val next = 2",
        )
        assertTrue(hasProcessEditPreview(unifiedWithIndentedDeletion))
    }

    @Test fun readPreviewEndLineDoesNotOverflowInt() {
        val item = ConversationItem(
            id = "r1",
            role = "tool",
            kind = "tool",
            toolName = "read_file",
            toolKind = "read",
            input = """{"Path":"/project/Demo.kt","StartLine":2147483640,"limit":100}""",
            detail = "val x = 1",
        )
        val preview = parseProcessReadPreview(item, "Codex")
        assertEquals(2147483640, preview.startLine)
        assertEquals(Int.MAX_VALUE, preview.endLine)
    }

    @Test fun typesetAssignsCharMetricsViaBatchAdvancesInsteadOfQuadraticPrefixes() {
        var batchCalls = 0
        var prefixWidthCalls = 0
        val measurer = object : TypesetMeasurer {
            override fun measureWidth(text: String, start: Int, end: Int, styleId: Int): Float {
                if (end - start > 1) prefixWidthCalls++
                return (end - start) * 10f
            }

            override fun measureCharAdvances(text: String, start: Int, end: Int, styleId: Int, outAdvances: FloatArray) {
                batchCalls++
                for (i in 0 until (end - start)) {
                    outAdvances[i] = 10f
                }
            }

            override fun measureSpaceWidth(styleId: Int): Float = 5f
            override fun measureHyphenWidth(styleId: Int): Float = 6f
            override fun measureEmWidth(styleId: Int): Float = 16f
            override fun measurePunctuationTrim(ch: Char, styleId: Int): PunctuationTrim = PunctuationTrim()
            override fun baseLineMetrics(): TypesetLineMetrics = TypesetLineMetrics(24f, 18f, 18f, 6f)
        }
        val text = "0123456789".repeat(5)
        val layout = TypesetEngine.layout(
            text = text,
            runs = listOf(TypesetRunInput(0, text.length, 0, TypesetSpanKind.NORMAL)),
            maxWidthPx = 800f,
            mode = TypesetMode.BALANCED_LEFT,
            measurer = measurer,
        )
        assertTrue(batchCalls > 0)
        assertTrue(prefixWidthCalls <= 4)
        assertEquals(0f, layout.charLeft[0], 0.01f)
        assertEquals(text.length * 10f, layout.charRight[text.lastIndex], 0.01f)
    }

    @Test fun formulaBitmapByteBudgetDoesNotOverflow() {
        assertEquals(2048 * 1024 * 4, formulaBitmapSizeBytes(2048, 1024))
        assertEquals(Int.MAX_VALUE, formulaBitmapSizeBytes(100_000, 100_000))
        assertEquals(1, formulaBitmapSizeBytes(0, 0))
    }

    @Test fun markdownCoordinatorPublishesMultipleSessionsConcurrently() = runBlocking {
        val coordinator = MarkdownParseCoordinator()
        try {
            val s1 = coordinator.session("s1", "")
            val s2 = coordinator.session("s2", "")
            s1.submit(MarkdownParseTarget("# First\n\nParagraph one", complete = true))
            s2.submit(MarkdownParseTarget("# Second\n\nParagraph two", complete = true))
            repeat(100) {
                if (s1.snapshot.value != null && s2.snapshot.value != null) return@repeat
                delay(10)
            }
            assertEquals("# First\n\nParagraph one", s1.snapshot.value?.source)
            assertEquals("# Second\n\nParagraph two", s2.snapshot.value?.source)
            s1.close()
            s2.close()
        } finally {
            coordinator.close()
        }
    }

    @Test fun pluginAuthUrlAllowsVerifiedCatalogHostAndRejectsUntrustedOrMalformedUrls() {
        val valid = "https://accounts.google.com/o/oauth2/v2/auth?client_id=test"
        val resolved = resolvePluginAuthUrl(
            listOf("https://evil.example/oauth", valid),
            "gdrive",
        )
        assertEquals(valid to "accounts.google.com", resolved)

        assertNull(resolvePluginAuthUrl(listOf("http://accounts.google.com/o/oauth2/v2/auth"), "gdrive"))
        assertNull(resolvePluginAuthUrl(listOf("https://user@accounts.google.com/o/oauth2/v2/auth"), "gdrive"))
        assertNull(resolvePluginAuthUrl(listOf("https://accounts.google.com:8443/o/oauth2/v2/auth"), "gdrive"))
        assertNull(resolvePluginAuthUrl(listOf("https://accounts.google.com/ServiceLogin"), "gdrive"))
        assertNull(resolvePluginAuthUrl(listOf("https://evil.example/o/oauth2/v2/auth"), "gdrive"))
        assertNull(resolvePluginAuthUrl(listOf(valid), "unknown-plugin"))
    }

    @Test fun multilineJsonFormatterAndApprovalParserStayBoundedOnPathologicalInputs() {
        val deepJson = "{\"a\":".repeat(60) + "\"line1\\nline2\"" + "}".repeat(60)
        assertNull(formatMultilineJsonParameters(deepJson))

        val adversarialFenced = "lead" + "\n".repeat(20_000) + "```sh\necho ok"
        val (_, adversarialParsed) = parseStructuredApprovalBody("Tool", adversarialFenced)
        assertTrue(adversarialParsed.markdownFallback.isNotEmpty() || adversarialParsed.leadText.isNotEmpty())

        val (_, validLeadParsed) = parseStructuredApprovalBody("Run", "Run script\n\n```sh\necho ok\n```")
        assertEquals("Run script", validLeadParsed.leadText)
        assertEquals("echo ok", validLeadParsed.codeBlock)

        val (_, bareFenceParsed) = parseStructuredApprovalBody("Run", "```sh\necho ok\n```")
        assertEquals("", bareFenceParsed.leadText)
        assertEquals("echo ok", bareFenceParsed.codeBlock)
    }

    @Test fun svgReaderEnforcesSizeLimitAndRejectsGzipMagic() {
        val validSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()
        assertArrayEquals(validSvg, readBoundedSvgBytes(ByteArrayInputStream(validSvg), 1024L))

        val gzipHeader = byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00)
        try {
            readBoundedSvgBytes(ByteArrayInputStream(gzipHeader), 1024L)
            fail("expected IOException for gzip stream")
        } catch (_: IOException) {
        }

        val oversized = ByteArray(128) { 'a'.code.toByte() }
        try {
            readBoundedSvgBytes(ByteArrayInputStream(oversized), 64L)
            fail("expected IOException for oversized svg")
        } catch (_: IOException) {
        }
    }

    @Test fun codeTokensBoundedLookaheadAndRustSuffixBoundary() {
        val rustIndex = codeTokenIndex("let x = 1isize + 2usize + 3isiz;", "rust")
        assertTrue(rustIndex.tokenCount > 0)

        val shellInput = ("echo " + "arg ".repeat(200) + "\n").repeat(20)
        val shellIndex = codeTokenIndex(shellInput, "sh")
        assertTrue(shellIndex.tokenCount > 0)

        val markupInput = "<div>".repeat(400) + "x".repeat(4000)
        val markupIndex = codeTokenIndex(markupInput, "html")
        assertTrue(markupIndex.tokenCount > 0)

        val jsRegexProbe = "/[".repeat(1500)
        val jsGenericProbe = "a<".repeat(1500)
        codeTokenIndex(jsRegexProbe, "ts")
        codeTokenIndex(jsGenericProbe, "ts")
        clearCodeHighlightCaches()
    }

    @Test fun typesetGraphemeEndRespectsLimitAndLongTokenSplitIsSubLinear() {
        val emoji = "\uD83D\uDE00"
        assertEquals(1, TypesetEngine.graphemeEnd(emoji, 0, 1))
        assertEquals(2, TypesetEngine.graphemeEnd(emoji, 0, 2))

        var measureCalls = 0
        var totalMeasuredChars = 0
        val measurer = object : TypesetMeasurer {
            override fun measureWidth(text: String, start: Int, end: Int, styleId: Int): Float {
                measureCalls++
                totalMeasuredChars += (end - start).coerceAtLeast(0)
                return (end - start) * 10f
            }

            override fun measureCharAdvances(text: String, start: Int, end: Int, styleId: Int, outAdvances: FloatArray) {
                for (i in 0 until (end - start)) {
                    outAdvances[i] = 10f
                }
            }

            override fun measureSpaceWidth(styleId: Int): Float = 5f
            override fun measureHyphenWidth(styleId: Int): Float = 6f
            override fun measureEmWidth(styleId: Int): Float = 16f
            override fun measurePunctuationTrim(ch: Char, styleId: Int): PunctuationTrim = PunctuationTrim()
            override fun baseLineMetrics(): TypesetLineMetrics = TypesetLineMetrics(24f, 18f, 18f, 6f)
        }
        val longToken = "a".repeat(2000)
        val layout = TypesetEngine.layout(
            text = longToken,
            runs = listOf(TypesetRunInput(0, longToken.length, 0, TypesetSpanKind.NORMAL)),
            maxWidthPx = 2000f,
            mode = TypesetMode.BALANCED_LEFT,
            measurer = measurer,
        )
        assertTrue(layout.lines.size >= 10)
        assertTrue("expected sub-linear measureCalls, got $measureCalls", measureCalls < 450)
        assertTrue("expected bounded measured chars, got $totalMeasuredChars", totalMeasuredChars < 45_000)
    }

    @Test fun editPreviewCapsLargeFallbackDiffAndClearsCache() {
        val oldBig = (1..2500).joinToString("\n") { "old-$it" }
        val newBig = (1..2500).joinToString("\n") { "new-$it" }
        val singleEditInput = JSONObject()
            .put("file_path", "/project/Big.kt")
            .put("old_string", oldBig)
            .put("new_string", newBig)
            .toString()
        val singleItem = ConversationItem(
            id = "e-big-1",
            role = "tool",
            kind = "fileChange",
            toolName = "edit_file",
            toolKind = "edit",
            input = singleEditInput,
        )
        val singlePreview = parseProcessEditPreview(singleItem, "Codex")
        assertTrue(singlePreview.diffLines.isNotEmpty())
        assertTrue(singlePreview.diffLines.size <= 2000)

        val oldHuge = (1..5500).joinToString("\n") { "old-huge-$it" }
        val newHuge = (1..5500).joinToString("\n") { "new-huge-$it" }
        val fallbackItem = ConversationItem(
            id = "e-big-fallback",
            role = "tool",
            kind = "fileChange",
            toolName = "edit_file",
            toolKind = "edit",
            input = JSONObject()
                .put("file_path", "/project/Huge.kt")
                .put("old_string", oldHuge)
                .put("new_string", newHuge)
                .toString(),
        )
        val fallbackPreview = parseProcessEditPreview(fallbackItem, "Codex")
        assertTrue(fallbackPreview.diffLines.isNotEmpty())
        assertTrue(fallbackPreview.diffLines.size <= 2000)

        val editsArr = JSONArray()
        repeat(3) { idx ->
            editsArr.put(
                JSONObject()
                    .put("old_string", (1..900).joinToString("\n") { "a-$idx-$it" })
                    .put("new_string", (1..900).joinToString("\n") { "b-$idx-$it" }),
            )
        }
        val multiEditInput = JSONObject()
            .put("file_path", "/project/Multi.kt")
            .put("edits", editsArr)
            .toString()
        val multiItem = ConversationItem(
            id = "e-big-2",
            role = "tool",
            kind = "fileChange",
            toolName = "edit_file",
            toolKind = "edit",
            input = multiEditInput,
        )
        val multiPreview = parseProcessEditPreview(multiItem, "Codex")
        assertTrue(multiPreview.diffLines.isNotEmpty())
        assertTrue(multiPreview.diffLines.size <= 2000)
        clearEditPreviewCache()
    }

    @Test fun markdownFenceNormalizationHandlesUnclosedAlternatingFences() {
        val alternating = buildString {
            repeat(1000) {
                appendLine("```a")
                appendLine("```b")
                appendLine("```")
            }
        }
        val parsed = MarkdownDocumentParser().parse(alternating, complete = true)
        assertTrue(parsed.blocks.isNotEmpty())
    }
}
