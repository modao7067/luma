package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.agent.CodexProjection
import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.session.CommandAction
import io.github.modao7067.luma.gui.session.ConversationItem
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class ProcessToolDetailParsingTest {
    private fun toolItem(
        toolName: String = "",
        kind: String = "tool",
        toolKind: String = "",
        text: String = "",
        input: String = "",
        detail: String = "",
        outcome: String = "succeeded",
        commandActions: List<CommandAction> = emptyList(),
    ) = ConversationItem(
        id = "item-1",
        role = "tool",
        text = text,
        detail = detail,
        kind = kind,
        input = input,
        outcome = outcome,
        toolName = toolName,
        toolKind = toolKind,
        commandActions = commandActions,
    )

    @Test
    fun parseProcessToolArgumentsSortsKeysFiltersMetadataAndFormatsScalarsAndNestedJson() {
        val raw = """{
            "zebra": 42,
            "alpha": "plain text",
            "flag": true,
            "empty": "   ",
            "nil": null,
            "toolSummary": "Internal summary",
            "displaySummary": "Display summary",
            "WaitMsBeforeAsync": 5000,
            "IsDaemon": false,
            "run_in_background": false,
            "nestedObj": {"b": 2, "a": 1},
            "nestedArr": ["x", "y"]
        }"""
        val args = parseProcessToolArguments(raw)
        assertNotNull(args)
        val entries = args!!
        assertEquals(listOf("alpha", "flag", "nestedArr", "nestedObj", "zebra"), entries.map { it.key })
        assertEquals(
            listOf(
                ProcessToolArgument("alpha", "plain text", multiline = false),
                ProcessToolArgument("flag", "true", multiline = false),
                ProcessToolArgument("nestedArr", """["x","y"]""", multiline = false),
                ProcessToolArgument("nestedObj", """{"a":1,"b":2}""", multiline = false),
                ProcessToolArgument("zebra", "42", multiline = false),
            ),
            entries,
        )
    }

    @Test
    fun parseProcessToolArgumentsKeepsBackgroundTrueAndSwitchesLongOrNewlineValuesToMultiline() {
        val longToken = "a".repeat(420)
        val raw = """{
            "run_in_background": true,
            "longScalar": "$longToken",
            "multilineScalar": "line1\nline2",
            "longNested": {"payload": "$longToken"},
            "newlineNested": {"body": "first\nsecond"}
        }"""
        val entries = parseProcessToolArguments(raw)!!
        val byKey = entries.associateBy { it.key }
        assertEquals(ProcessToolArgument("run_in_background", "true", multiline = false), byKey["run_in_background"])
        assertTrue(byKey["longScalar"]!!.multiline)
        assertEquals(longToken, byKey["longScalar"]!!.value)
        assertTrue(byKey["multilineScalar"]!!.multiline)
        assertEquals("line1\nline2", byKey["multilineScalar"]!!.value)
        assertTrue(byKey["longNested"]!!.multiline)
        assertTrue(byKey["longNested"]!!.value.contains("\n  \"payload\": "))
        assertTrue(byKey["newlineNested"]!!.multiline)
        assertTrue(byKey["newlineNested"]!!.value.contains("\n  \"body\": "))
    }

    @Test
    fun parseProcessToolArgumentsDeduplicatesHeaderDetailAndRejectsNonObjects() {
        val raw = """{"url":"https://example.invalid/docs","prompt":"summarize API"}"""
        val deduped = parseProcessToolArguments(raw, headerDetail = "https://example.invalid/docs")!!
        assertEquals(listOf(ProcessToolArgument("prompt", "summarize API", multiline = false)), deduped)
        assertNull(parseProcessToolArguments("not json"))
        assertNull(parseProcessToolArguments("[1, 2, 3]"))
    }

    @Test
    fun parseProcessToolInputHandlesShellUnwrapExtraArgsArgumentsAndRawText() {
        val wrappedCmd = toolItem(
            kind = "commandExecution",
            input = "/bin/bash -lc 'git status --short'",
        )
        assertEquals(
            ProcessToolInputBlock.ShellCommand("git status --short"),
            parseProcessToolInput(wrappedCmd, "Codex"),
        )

        val jsonShell = toolItem(
            toolName = "Bash",
            input = """{"command":"./gradlew test","description":"Run unit tests","timeout":60,"run_in_background":false}""",
        )
        assertEquals(
            ProcessToolInputBlock.ShellCommand(
                command = "./gradlew test",
                extraArgs = listOf(ProcessToolArgument("timeout", "60", multiline = false)),
            ),
            parseProcessToolInput(jsonShell, "Claude Code", headerDetail = "Run unit tests"),
        )

        val searchTool = toolItem(
            toolName = "Grep",
            input = """{"pattern":"ProcessGroup","path":"apps/gui"}""",
        )
        assertEquals(
            ProcessToolInputBlock.Arguments(
                listOf(
                    ProcessToolArgument("path", "apps/gui"),
                    ProcessToolArgument("pattern", "ProcessGroup"),
                ),
            ),
            parseProcessToolInput(searchTool, "Claude Code"),
        )

        val rawTool = toolItem(toolName = "custom", input = "raw plain input")
        assertEquals(ProcessToolInputBlock.RawText("raw plain input"), parseProcessToolInput(rawTool, "OpenCode"))
    }

    @Test
    fun processItemViewableFileResolvesSingleFilesAndRangesAndRejectsDirsGlobsAndBadSchemes() {
        val readWithRange = toolItem(
            toolName = "read_file",
            toolKind = "read",
            input = """{"Path":"/project/src/App.kt","StartLine":28,"EndLine":60}""",
        )
        assertEquals(
            ProcessFileTarget("/project/src/App.kt", "App.kt", 28, 60),
            processItemViewableFile(readWithRange, "Antigravity"),
        )

        val readWithOffsetLimit = toolItem(
            toolName = "read",
            input = """{"path":"/project/src/Theme.kt","offset":10,"limit":15}""",
        )
        assertEquals(
            ProcessFileTarget("/project/src/Theme.kt", "Theme.kt", 10, 24),
            processItemViewableFile(readWithOffsetLimit, "OpenCode"),
        )

        val codexCmdRead = toolItem(
            kind = "commandExecution",
            input = "sed -n '28,30p' src/Message.kt",
            detail = "line 28\nline 29\nline 30\n",
            commandActions = listOf(CommandAction("read", "sed -n '28,30p' src/Message.kt", "src/Message.kt", "Message.kt")),
        )
        assertEquals(
            ProcessFileTarget("src/Message.kt", "Message.kt", 28, 30),
            processItemViewableFile(codexCmdRead, "Codex"),
        )

        assertNull(
            processItemViewableFile(
                toolItem(toolName = "read", input = """{"path":"/project/src/"}"""),
                "OpenCode",
            ),
        )
        assertNull(
            processItemViewableFile(
                toolItem(toolName = "list_dir", input = """{"Path":"/project/src"}"""),
                "Antigravity",
            ),
        )
        assertNull(
            processItemViewableFile(
                toolItem(toolName = "read", input = """{"path":"/project/src"}""", detail = "Read directory /project/src, entries 1-2"),
                "OpenCode",
            ),
        )
        assertNull(
            processItemViewableFile(
                toolItem(toolName = "Grep", input = """{"pattern":"foo","path":"apps/gui"}"""),
                "Claude Code",
            ),
        )
        assertEquals(
            ProcessFileTarget("apps/gui/App.kt", "App.kt"),
            processItemViewableFile(
                toolItem(toolName = "Grep", input = """{"pattern":"foo","path":"apps/gui/App.kt"}"""),
                "Claude Code",
            ),
        )
        assertNull(
            processItemViewableFile(
                toolItem(toolName = "read", input = """{"path":"apps/gui/*.kt"}"""),
                "OpenCode",
            ),
        )
        for (bad in listOf(
            "https://example.invalid/a.kt",
            "http://example.invalid/a.kt",
            "content://provider/doc/1",
            "android.resource://pkg/1",
            "data:text/plain;base64,QQ==",
            "javascript:alert(1)",
        )) {
            assertNull(
                processItemViewableFile(
                    toolItem(toolName = "read", input = """{"path":"$bad"}"""),
                    "OpenCode",
                ),
            )
        }
    }

    @Test
    fun computeProcessTextFoldBoundsLongMultilineAndSingleLineOutputsSafely() {
        val shortText = (1..16).joinToString("\n") { "line $it" }
        val shortFold = computeProcessTextFold(shortText)
        assertFalse(shortFold.truncated)
        assertFalse(shortFold.exceedsInlineLimit)
        assertEquals(16, shortFold.totalLines)
        assertEquals(shortText, shortFold.foldedText)

        val mediumText = (1..30).joinToString("\n") { "line $it" }
        val mediumFold = computeProcessTextFold(mediumText)
        assertTrue(mediumFold.truncated)
        assertFalse(mediumFold.exceedsInlineLimit)
        assertEquals(30, mediumFold.totalLines)
        assertEquals(16, mediumFold.foldedText.lines().size)

        val hugeLines = (1..240).joinToString("\n") { "row $it" }
        val hugeLineFold = computeProcessTextFold(hugeLines)
        assertTrue(hugeLineFold.truncated)
        assertTrue(hugeLineFold.exceedsInlineLimit)
        assertEquals(240, hugeLineFold.totalLines)

        val longSingleLine = "🙂".repeat(3000)
        val singleFold = computeProcessTextFold(longSingleLine)
        assertTrue(singleFold.truncated)
        assertFalse(singleFold.exceedsInlineLimit)
        assertEquals(1, singleFold.totalLines)
        assertTrue(singleFold.foldedText.endsWith("…"))
        val prefixWithoutEllipsis = singleFold.foldedText.dropLast(1)
        assertFalse(Character.isHighSurrogate(prefixWithoutEllipsis.last()))

        val overBytes = "x".repeat(PROCESS_INLINE_EXPAND_MAX_CHARS + 500)
        val overByteFold = computeProcessTextFold(overBytes)
        assertTrue(overByteFold.truncated)
        assertTrue(overByteFold.exceedsInlineLimit)
    }

    @Test
    fun processGroupSummaryCountsFailedStepsWithoutFailureSuffix() {
        val ok = toolItem(kind = "commandExecution", outcome = "succeeded")
        val failed = ok.copy(id = "item-2", outcome = "failed")
        val savedLocale = Locale.getDefault()
        val savedProp = System.getProperty("luma.lang")
        try {
            System.setProperty("luma.lang", "zh")
            LumaI18n.resetForTest()
            assertEquals("2 步", processGroupCaption(listOf(ok, failed)))
            val zhSummary = processGroupSummary(listOf(ok, failed))
            assertEquals(listOf("2 步"), zhSummary.map { it.text })
            assertEquals(listOf(false), zhSummary.map { it.emphasized })

            System.setProperty("luma.lang", "en")
            LumaI18n.resetForTest()
            assertEquals("2 steps", processGroupCaption(listOf(ok, failed)))
            val enSummary = processGroupSummary(listOf(ok, failed))
            assertEquals(listOf("2 steps"), enSummary.map { it.text })
            assertEquals(listOf(false), enSummary.map { it.emphasized })
        } finally {
            Locale.setDefault(savedLocale)
            if (savedProp == null) System.clearProperty("luma.lang") else System.setProperty("luma.lang", savedProp)
            LumaI18n.resetForTest()
        }
    }

    @Test
    fun codexKeepsEveryHunkWithItsFileInLiveAndOlderProjectedItems() {
        val firstPatch = "@@ -2 +2 @@\n-old second\n+new second\n@@ -5 +5 @@\n-old fifth\n+new fifth"
        val otherPatch = "@@ -2 +2 @@\n-old other\n+new other"
        val item = codexEdit(
            "edit-1",
            codexFile("lib/Alpha.kt", firstPatch),
            codexFile("test/Beta.kt", otherPatch),
        )

        for (source in listOf(item, item.copy(fileEdits = emptyList()))) {
            val merged = mergeConsecutiveProcessEdits(listOf(source), "Codex").single()
            assertEquals(listOf("edit-1"), merged.entries.map { it.id })
            assertEquals(3, merged.editCount)
            assertEquals("", merged.filePath)
            assertEquals(listOf("lib/Alpha.kt", "test/Beta.kt"), merged.files.map { it.preview.filePath })
            assertEquals(listOf(firstPatch, otherPatch), merged.files.map { it.preview.sourceDiff })
            val fullFile = mergeFullFileWithUnifiedDiff(
                "first\nnew second\nmiddle\nfourth\nnew fifth\nlast",
                merged.files.first().preview.sourceDiff.orEmpty(),
            )
            assertEquals(
                listOf("old second", "new second", "old fifth", "new fifth"),
                fullFile.filter { it.kind != FullFileDiffLineKind.CONTEXT }.map { it.text },
            )
            assertTrue(fullFile.any { it.kind == FullFileDiffLineKind.CONTEXT && it.text == "middle" })
        }
    }

    @Test
    fun consecutiveCodexEditsToTheSameFileRetainTheirWholePatch() {
        val first = "@@ -10 +10 @@\n-old top\n+new top"
        val second = "@@ -40 +40 @@\n-old bottom\n+new bottom"
        val items = listOf(
            codexEdit("edit-1", codexFile("lib/Alpha.kt", first)),
            codexEdit("edit-2", codexFile("lib/Alpha.kt", second)),
        )
        val merged = mergeConsecutiveProcessEdits(items, "Codex").single()
        assertEquals("lib/Alpha.kt", merged.filePath)
        assertEquals(2, merged.editCount)
        assertEquals("$first\n$second", buildMergedUnifiedDiff(merged))
    }

    @Test
    fun codexFullFileOverlayKeepsHunksPastTheInlineRowLimit() {
        val diff = buildString {
            appendLine("@@ -1 +1,${MAX_PROCESS_DIFF_LINES + 1} @@")
            appendLine("-old")
            repeat(MAX_PROCESS_DIFF_LINES + 1) { appendLine("+new $it") }
            append("@@ -50 +${MAX_PROCESS_DIFF_LINES + 51} @@\n-later old\n+later new")
        }
        val merged = mergeConsecutiveProcessEdits(listOf(codexEdit("large", codexFile("Large.kt", diff))), "Codex").single()
        assertEquals(MAX_PROCESS_DIFF_LINES, merged.hunks.sumOf { it.diffLines.size })
        assertEquals(diff, buildMergedUnifiedDiff(merged))
    }

    @Test
    fun codexAddedAndDeletedContentsBecomeDiffsAndMovesOpenTheDestination() {
        val added = codexFile("New.kt", "new tail\n", "add")
        val deleted = codexFile("Old.kt", "old first\n\n", "delete")
        val moved = codexFile("Before.kt", "@@ -3 +3 @@\n-old\n+new").apply {
            getJSONObject("kind").put("move_path", "After.kt")
        }
        val files = mergeConsecutiveProcessEdits(listOf(codexEdit("change", added, deleted, moved)), "Codex").single().files
        assertEquals(listOf("New.kt", "Old.kt", "After.kt"), files.map { it.preview.filePath })
        assertEquals("@@ -0,0 +1,1 @@\n+new tail\n", files[0].preview.sourceDiff)
        assertEquals("@@ -1,2 +0,0 @@\n-old first\n-\n", files[1].preview.sourceDiff)
    }

    private fun codexFile(path: String, diff: String, kind: String = "update"): JSONObject =
        JSONObject().put("path", path).put("diff", diff).put("kind", JSONObject().put("type", kind))

    private fun codexEdit(id: String, vararg files: JSONObject): ConversationItem =
        CodexProjection.item(JSONObject().put("id", id).put("type", "fileChange").put("status", "completed")
            .put("changes", JSONArray(files.toList())))

    @Test
    fun buildMergedUnifiedDiffReconstructsMultiHunkPatch() {
        val e1 = toolItem(
            toolName = "edit",
            input = """{"path":"/project/src/App.kt","oldString":"a","newString":"b"}""",
            detail = "@@ -10,2 +10,2 @@\n keep\n-a\n+b",
        )
        val e2 = toolItem(
            toolName = "edit",
            input = """{"path":"/project/src/App.kt","oldString":"c","newString":"d"}""",
            detail = "@@ -40,2 +40,2 @@\n-c\n+d\n end",
        ).copy(id = "item-2")
        val merged = mergeConsecutiveProcessEdits(listOf(e1, e2), "OpenCode").single()
        val diff = buildMergedUnifiedDiff(merged)
        assertTrue(diff.contains("--- a//project/src/App.kt"))
        assertTrue(diff.contains("+++ b//project/src/App.kt"))
        assertTrue(diff.contains("@@ -10,"))
        assertTrue(diff.contains("@@ -40,"))
        assertTrue(diff.contains("-a"))
        assertTrue(diff.contains("+b"))
        assertTrue(diff.contains("-c"))
        assertTrue(diff.contains("+d"))
    }
}
