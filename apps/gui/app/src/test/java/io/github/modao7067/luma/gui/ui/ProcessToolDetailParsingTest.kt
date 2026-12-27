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

    private fun applyPatch(body: String) = toolItem(
        toolName = "apply_patch", toolKind = "edit",
        input = JSONObject().put("input", "*** Begin Patch\n$body\n*** End Patch").toString(),
        detail = "Success. Updated the following files:\nM /project/src/Main.kt",
    )

    @Test
    fun applyPatchDecodesArgumentsPreservingContextAndLiteralPrefixesWithoutInventingLocations() {
        val item = applyPatch("*** Update File: src/Main.kt\n@@ scope\n keep\n-old\n+new  \n@@\n--- literal\n+++ literal\n*** End of File")
        val cli = "DeepSeek Harness"
        assertEquals(ProcessCategory.Edit, processCategory(item.copy(toolKind = ""), cli))
        assertTrue(hasProcessEditPreview(item, cli))
        val preview = parseProcessEditPreview(item, cli)
        assertEquals("src/Main.kt", preview.filePath)
        assertEquals("Main.kt", preview.fileName)
        assertEquals(2, preview.addedCount)
        assertEquals(2, preview.removedCount)
        assertEquals(listOf(3, 2), preview.hunks.map { it.size })
        assertEquals(listOf("keep", "old", "new  ", "-- literal", "++ literal"), preview.diffLines.map { it.text })
        assertFalse(preview.hasRealLineNumbers)
        assertTrue(preview.diffLines.all { it.oldLine == null && it.newLine == null })
        val merged = mergeConsecutiveProcessEdits(listOf(item, item.copy(id = "second")), cli).single()
        assertEquals(4, merged.hunks.size)
        assertTrue(merged.hunks.none { it.headerLabel.startsWith("L") })
        assertEquals("", buildMergedUnifiedDiff(merged))
        val unified = item.copy(detail = "--- a/Main.kt\n+++ b/Main.kt\n@@ -17 +17 @@\n-old\n+new")
        assertEquals(17, parseProcessEditPreview(unified, cli).diffLines.last().newLine)
    }

    @Test
    fun applyPatchRetainsOperationOrderAndMoveDestinationAcrossWrappedAndRawInput() {
        val item = applyPatch("*** Update File: old.kt\n*** Move to: src/Main.kt\n-old\n+new\n" +
            "*** Delete File: unused.kt\n*** Add File: new file.txt\n+first\n+\n+last\n*** Add File: empty")
            .copy(detail = "Success. Updated the following files:\nA new file.txt\nA empty\nM src/Main.kt\nD unused.kt")
        val raw = JSONObject(item.input).getString("input").replace("\n", "\r\n")
        for (row in listOf(item, item.copy(input = raw))) {
            val merged = mergeConsecutiveProcessEdits(listOf(row), "DeepSeek Harness").single()
            val files = merged.files.map { it.preview }
            assertEquals(listOf("src/Main.kt", "unused.kt", "new file.txt", "empty"), files.map { it.filePath })
            assertEquals(4, merged.addedCount)
            assertEquals(1, merged.removedCount)
            assertEquals(EmptyEditReason.DELETED, files[1].emptyReason)
            assertTrue(files[1].diffLines.isEmpty())
            assertEquals(listOf(1, 2, 3), files[2].diffLines.map { it.newLine })
            assertEquals(EmptyEditReason.CREATED, files[3].emptyReason)
        }
    }

    @Test
    fun applyPatchKeepsUnconfirmedOrInvalidChangesOutOfEditCards() {
        val item = applyPatch("*** Update File: src/Main.kt\n@@\n-old\n+new\n*** Add File: pending.kt\n+next")
        val stopped = "Patch stopped after 1 of 2 operations.\nCompleted:\nM src/Main.kt\nFailed:\n- operation 2"
        val cli = "DeepSeek Harness"
        assertTrue(hasProcessEditPreview(item, cli))
        for (row in listOf(item.copy(outcome = "failed"), item.copy(outcome = "cancelled"),
            item.copy(outcome = "running"), item.copy(outcome = "unknown"), item.copy(detail = stopped),
            item.copy(input = item.input.substringBefore("*** End Patch")),
            applyPatch("*** Add File: invalid\n-not an addition"),
            applyPatch("*** Update File: broken.kt\n@@"),
            applyPatch("*** Add File: https://example.invalid/file\n+line"))) {
            assertFalse(hasProcessEditPreview(row, cli))
            assertTrue(mergeConsecutiveProcessEdits(listOf(row), cli).isEmpty())
        }
    }

    @Test
    fun applyPatchBoundsRetainedLinesAcrossFilesWithoutClippingTotals() {
        val item = applyPatch("*** Add File: a\n" + "+line\n".repeat(MAX_PROCESS_DIFF_LINES + 1) + "*** Add File: b\n+last")
        val merged = mergeConsecutiveProcessEdits(listOf(item), "DeepSeek Harness").single()
        assertEquals(MAX_PROCESS_DIFF_LINES + 2, merged.addedCount)
        assertEquals(MAX_PROCESS_DIFF_LINES, merged.files.sumOf { it.preview.diffLines.size })
        assertEquals(EmptyEditReason.TRUNCATED, merged.files.last().preview.emptyReason)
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
