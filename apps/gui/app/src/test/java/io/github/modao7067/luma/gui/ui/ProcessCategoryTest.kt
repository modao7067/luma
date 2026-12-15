package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.session.ConversationItem
import org.junit.Assert.*
import org.junit.Test

class ProcessCategoryTest {
    private fun native(kind: String) = ConversationItem(kind, "tool", kind = kind, outcome = "succeeded")
    private fun named(name: String) = native("tool").copy(id = name, toolName = name)

    @Test fun categoriesCountNativeInvocationsAndSurfaceEdits() {
        val rows = listOf(native("commandExecution"), native("commandExecution").copy(id = "cat", text = "cat file", input = "cat file"),
            native("fileChange").copy(input = "a.kt\nb.kt")) + (1..3).map { named("read").copy(id = "read$it") } + native("reasoning")
        assertEquals("7 步 · 修改 1 处", processGroupCaption(rows, "pi"))
    }
    @Test fun codexKindsPreserveTheirNativeMeanings() {
        assertEquals(ProcessCategory.Terminal, processCategory(native("commandExecution")))
        assertEquals(ProcessCategory.Edit, processCategory(native("fileChange")))
        assertEquals(ProcessCategory.WebSearch, processCategory(native("webSearch")))
        assertEquals(ProcessCategory.Image, processCategory(native("imageView")))
        assertEquals(ProcessCategory.Tool, processCategory(native("mcpToolCall").copy(toolName = "read"), "pi"))
    }
    @Test fun acpCategoriesTakePrecedenceOverNamesAndHumanTitles() {
        val kinds = mapOf("execute" to ProcessCategory.Terminal, "read" to ProcessCategory.Read, "edit" to ProcessCategory.Edit,
            "delete" to ProcessCategory.Edit, "move" to ProcessCategory.Edit, "search" to ProcessCategory.Search, "fetch" to ProcessCategory.Browse)
        kinds.forEach { (kind, expected) -> assertEquals(expected, processCategory(named("write").copy(toolKind = kind, text = "read"), "DeepSeek Harness")) }
        listOf("think", "other", "switch_mode", "future_kind").forEach { kind ->
            assertEquals(ProcessCategory.Tool, processCategory(named("read").copy(toolKind = kind), "DeepSeek Harness"))
        }
    }
    @Test fun exactNamesAreScopedToTheActualCli() {
        assertEquals(ProcessCategory.Read, processCategory(named("ls"), "pi"))
        assertEquals(ProcessCategory.Tool, processCategory(named("ls"), "OpenCode"))
        assertEquals(ProcessCategory.Browse, processCategory(named("webfetch"), "OpenCode"))
        assertEquals(ProcessCategory.Tool, processCategory(named("read"), "unknown-cli"))
        assertEquals(ProcessCategory.Terminal, processCategory(named("shell"), "OpenCode"))
        assertEquals(ProcessCategory.Edit, processCategory(named("patch"), "OpenCode"))
        assertEquals(ProcessCategory.Image, processCategory(named("experimental_image_generate"), "OpenCode"))
        assertEquals(ProcessCategory.Tool, processCategory(named("bash"), "OpenCode"))
    }
    @Test fun kimiUsesAcpKindAndClaudeUsesExactNativeToolNames() {
        assertEquals(ProcessCategory.Terminal, processCategory(named("anything").copy(toolKind = "execute"), "Kimi Code"))
        assertEquals(ProcessCategory.Read, processCategory(named("anything").copy(toolKind = "read"), "Kimi Code"))
        mapOf("Bash" to ProcessCategory.Terminal, "Read" to ProcessCategory.Read, "Edit" to ProcessCategory.Edit,
            "Write" to ProcessCategory.Edit, "NotebookEdit" to ProcessCategory.Edit, "Grep" to ProcessCategory.Search,
            "Glob" to ProcessCategory.Search, "WebSearch" to ProcessCategory.WebSearch, "WebFetch" to ProcessCategory.Browse
        ).forEach { (name, expected) -> assertEquals(expected, processCategory(named(name), "Claude Code")) }
        listOf("mcp__server__Read", "mcp__server__Bash", "custom-Read", "read", "Skill", "Agent", "").forEach {
            assertEquals(ProcessCategory.Tool, processCategory(named(it), "Claude Code"))
        }
        assertEquals("shell", processInputCaption(named("Bash"), "Claude Code"))
    }
    @Test fun opaqueAndMissingNamesRemainTools() {
        listOf("mcp__server_read", "server_read", "custom-bash", "", "Read").forEach { name ->
            assertEquals(ProcessCategory.Tool, processCategory(named(name).copy(text = "read", input = "cat file"), "pi"))
        }
        assertEquals("执行过程", processGroupCaption(listOf(native("futureEvent"))))
    }
    @Test fun singleEntriesUseTheSameTruthfulSummary() {
        assertEquals("已思考", processGroupCaption(listOf(native("reasoning"))))
        assertEquals("1 步", processGroupCaption(listOf(native("commandExecution"))))
        assertEquals("正在思考…", processGroupCaption(listOf(native("reasoning").copy(outcome = "running"))))
    }
    @Test fun shellAndOutputLabelsDoNotRelabelNonShellParametersOrDiffs() {
        assertEquals("shell", processEntryLabel(native("commandExecution"), "Codex"))
        assertEquals("shell", processInputCaption(native("commandExecution"), "Codex"))
        assertEquals("shell", processInputCaption(named("bash"), "pi"))
        assertEquals("shell", processInputCaption(named("shell"), "OpenCode"))
        assertEquals("Parameters", processInputCaption(named("read"), "pi"))
        assertEquals("shell", processInputCaption(named("").copy(toolKind = "execute"), "DeepSeek Harness"))
        assertEquals("Diff", processOutputCaption(native("fileChange")))
        assertEquals("Output", processOutputCaption(native("commandExecution")))
        val failedCommand = native("commandExecution").copy(outcome = "failed")
        assertEquals("Output", processOutputCaption(failedCommand))
        assertEquals("output", processOutputLanguage(failedCommand))
    }

    @Test fun terminalInputsExtractOnlyPureCommandsAndExactShellWrappers() {
        val command = "/bin/bash -lc 'printf \"%s\\n\" \"\$HOME\" | head'"
        val wrapped = native("commandExecution").copy(input = command, text = command)
        assertEquals(ProcessInputPresentation("printf \"%s\\n\" \"\$HOME\" | head", "shell", "bash"), processInputPresentation(wrapped, "Codex"))
        assertEquals("printf \"%s\\n\" \"\$HOME\" | head", processEntryContext(wrapped, "Codex"))
        val searchWrapped = native("commandExecution").copy(
            input = "/bin/bash -lc 'rg -n foo apps/gui'",
            text = "/bin/bash -lc 'rg -n foo apps/gui'",
            commandActions = listOf(io.github.modao7067.luma.gui.session.CommandAction(type = "search", command = "rg -n foo apps/gui")),
        )
        assertEquals("rg -n foo apps/gui", processEntryContext(searchWrapped, "Codex"))
        assertEquals(ProcessInputPresentation("git status", "shell", "zsh"),
            processInputPresentation(named("Bash").copy(input = """{"command":"/usr/bin/zsh -lc 'git status'","description":"status","timeout":null,"cwd":""}"""), "Claude Code"))
        assertEquals(ProcessInputPresentation("git status", "shell", "shell"), processInputPresentation(named("bash").copy(input = "git status"), "pi"))
        assertEquals(ProcessInputPresentation("echo hi; git status", "shell", "shell"),
            processInputPresentation(named("shell").copy(input = "echo hi; git status"), "OpenCode"))
        assertEquals(ProcessInputPresentation("bash -c 'echo hi' extra", "shell", "shell"),
            processInputPresentation(named("bash").copy(input = "bash -c 'echo hi' extra"), "pi"))

        listOf("""{"command":"git status","timeout":30}""", """{"command":"git status","cwd":"/tmp"}""",
            """{"command":"git status","env":{}}""", """{"command":"git status","dangerouslyDisableSandbox":true}""").forEach { input ->
            assertEquals(ProcessInputPresentation(input, "json", "Parameters"), processInputPresentation(named("Bash").copy(input = input), "Claude Code"))
        }
        val longInput = """{"command":"${"x".repeat(LIBRARY_HIGHLIGHT_LIMIT)}"}"""
        assertEquals(ProcessInputPresentation(longInput, "json", "Parameters"),
            processInputPresentation(named("bash").copy(input = longInput), "pi"))
        val read = named("read").copy(input = """{"command":"git status"}""")
        assertEquals(ProcessInputPresentation(read.input, io.github.modao7067.luma.gui.i18n.tr("参数", "params"), "Parameters"), processInputPresentation(read, "pi"))
    }

    @Test fun readAndEditPreviewsParseStructuredFileContentAndUnifiedDiffs() {
        val readItem = named("read_file").copy(
            toolKind = "read",
            input = """{"Path":"/workspace/project/apps/gui/src/ui/NativeMarkdown.kt","StartLine":180,"EndLine":182}""",
            detail = "Created At: 2026-11-08T16:20:00+08:00\nCompleted At: 2026-11-08T16:20:01+08:00\nShowing lines 180-182 of 674\n180: val a = 1\n181: val b = 2\n182: val c = 3",
        )
        val readPreview = parseProcessReadPreview(readItem, "Antigravity")
        assertEquals("NativeMarkdown.kt", readPreview.fileName)
        assertEquals("src/ui/", readPreview.parentDir)
        assertEquals("kt", readPreview.language)
        assertEquals("L180-182", readPreview.rangeLabel)
        assertEquals("val a = 1\nval b = 2\nval c = 3", readPreview.cleanText)
        assertEquals(listOf(180, 181, 182), readPreview.lines.map { it.lineNumber })

        val editItem = named("edit_file").copy(
            toolKind = "edit",
            input = """{"Path":"/workspace/project/apps/gui/src/ui/NativeMarkdown.kt","Target":"val a = 1\nval b = 2","Replacement":"val a = 1\nval b = 42\nval c = 3"}""",
            detail = "{}",
        )
        val editPreview = parseProcessEditPreview(editItem, "Antigravity")
        assertEquals("NativeMarkdown.kt", editPreview.fileName)
        assertEquals(2, editPreview.addedCount)
        assertEquals(1, editPreview.removedCount)
        assertTrue(editPreview.diffLines.any { it.kind == DiffLineKind.DELETION && it.text == "val b = 2" })
        assertTrue(editPreview.diffLines.any { it.kind == DiffLineKind.ADDITION && it.text == "val b = 42" })

        val emptyDetailReadItem = readItem.copy(detail = "")
        val emptyPreview = parseProcessReadPreview(emptyDetailReadItem, "Antigravity")
        assertEquals("", emptyPreview.cleanText)
        assertEquals(180, emptyPreview.startLine)
        assertEquals(182, emptyPreview.endLine)
        val rawFileText = (1..200).joinToString("\n") { "line $it" }
        val populated = populateReadPreviewFromText(emptyPreview, rawFileText)
        assertEquals("line 180\nline 181\nline 182", populated.cleanText)
        assertEquals(listOf(180, 181, 182), populated.lines.map { it.lineNumber })
    }

    @Test fun openCodeReadEditPreviewsAndReasoningInterleavedGrouping() {
        val openCodeRead1 = named("read").copy(
            id = "r1",
            input = """{"path":"/workspace/project/SessionDetail.kt","offset":220,"limit":3}""",
            detail = "Read file /workspace/project/SessionDetail.kt, lines 220-222\n\n220: val x = 1\n221: val y = 2\n222: val z = 3",
        )
        val rp = parseProcessReadPreview(openCodeRead1, "OpenCode")
        assertEquals("SessionDetail.kt", rp.fileName)
        assertEquals("L220-222", rp.rangeLabel)
        assertEquals("val x = 1\nval y = 2\nval z = 3", rp.cleanText)
        assertEquals(listOf(220, 221, 222), rp.lines.map { it.lineNumber })

        val openCodeDirRead = named("read").copy(
            id = "r2",
            input = """{"path":"/workspace/project"}""",
            detail = "Read directory /workspace/project, entries 1-2\n1: apps/\n2: tools/",
        )
        val dp = parseProcessReadPreview(openCodeDirRead, "OpenCode")
        assertEquals("L1-2", dp.rangeLabel)
        assertEquals("apps/\ntools/", dp.cleanText)

        val openCodeEditRunning = named("edit").copy(
            id = "e1",
            outcome = "running",
            input = """{"path":"/workspace/project/A.kt","oldString":"val a = 1","newString":"val a = 2\nval b = 3"}""",
            detail = "",
        )
        assertTrue(hasProcessEditPreview(openCodeEditRunning))
        val runningEditPreview = parseProcessEditPreview(openCodeEditRunning, "OpenCode")
        assertEquals("A.kt", runningEditPreview.fileName)
        assertEquals(2, runningEditPreview.addedCount)
        assertEquals(1, runningEditPreview.removedCount)

        val openCodeEditCompleted = named("edit").copy(
            id = "e2",
            outcome = "succeeded",
            input = """{"path":"/workspace/project/B.kt","oldString":"old","newString":"new"}""",
            detail = "Index: project/B.kt\n===================================================================\n--- project/B.kt\toriginal\n+++ project/B.kt\tmodified\n@@ -1251,2 +1251,3 @@\n keep\n-old\n+new\n+extra",
        )
        val completedEditPreview = parseProcessEditPreview(openCodeEditCompleted, "OpenCode")
        assertEquals("B.kt", completedEditPreview.fileName)
        assertEquals(1251, completedEditPreview.diffLines.first().oldLine)
        assertEquals(2, completedEditPreview.addedCount)
        assertEquals(1, completedEditPreview.removedCount)

        val rThink1 = native("reasoning").copy(id = "th1")
        val rThink2 = native("reasoning").copy(id = "th2")
        val rThink3 = native("reasoning").copy(id = "th3")
        val rThink4 = native("reasoning").copy(id = "th4")
        val rThinkTail = native("reasoning").copy(id = "th5")
        val shellCall = named("shell").copy(id = "sh1")
        val interleaved = listOf(rThink1, openCodeRead1, rThink2, openCodeDirRead, rThink3, openCodeEditRunning, rThink4, openCodeEditCompleted, rThinkTail, shellCall)
        val slices = groupProcessRunSlices(interleaved, "OpenCode", null)
        assertEquals(
            listOf(
                ProcessRunSlice.Single(rThink1),
                ProcessRunSlice.Single(rThink2),
                ProcessRunSlice.ReadBatch(listOf(openCodeRead1, openCodeDirRead)),
                ProcessRunSlice.Single(rThink3),
                ProcessRunSlice.Single(rThink4),
                ProcessRunSlice.EditGroup(listOf(openCodeEditRunning, openCodeEditCompleted)),
                ProcessRunSlice.Single(rThinkTail),
                ProcessRunSlice.Single(shellCall),
            ),
            slices,
        )
        val openCodeTruncatedRead = named("read").copy(
            id = "r-trunc",
            input = """{"path":"/workspace/project/ProcessTimeline.kt","offset":1170,"limit":160}""",
            detail = "Read file /workspace/project/ProcessTimeline.kt, lines 1170-1172\n1170: val hScroll = rememberScrollState()\n1171: val borderColor = colors.outlineVariant\n1172: }\n[Output truncated. Continue reading with offset: 1173]",
        )
        val tp = parseProcessReadPreview(openCodeTruncatedRead, "OpenCode")
        assertEquals("ProcessTimeline.kt", tp.fileName)
        assertEquals("L1170-1172", tp.rangeLabel)
        assertEquals("val hScroll = rememberScrollState()\nval borderColor = colors.outlineVariant\n}", tp.cleanText)
        assertEquals(listOf(1170, 1171, 1172), tp.lines.map { it.lineNumber })
        assertFalse(tp.cleanText.contains("1170:"))
        assertFalse(tp.cleanText.contains("[Output truncated"))
    }

    @Test fun consecutiveReadsAndEditsAggregateByFileAndPreserveMultiHunkBoundaries() {
        val reads = listOf(
            named("read").copy(id = "r1", input = """{"path":"/w/base.py","offset":1,"limit":50}"""),
            named("read").copy(id = "r2", input = """{"path":"/w/base.py","offset":51,"limit":50}"""),
            named("read").copy(id = "r3", input = """{"path":"/w/base.py","offset":101,"limit":50}"""),
            named("read").copy(id = "r4", input = """{"path":"/w/grok.py","offset":1,"limit":50}"""),
        )
        assertEquals("base.py ×3, grok.py", formatProcessReadBatchSummary(reads, "OpenCode"))

        val e1 = named("edit").copy(
            id = "e1",
            input = """{"path":"/w/cli_bridge/luma_cli/base.py","oldString":"a","newString":"b"}""",
            detail = "--- a/base.py\n+++ b/base.py\n@@ -60,2 +60,3 @@\n keep\n-a\n+b\n+c",
        )
        val e2 = named("edit").copy(
            id = "e2",
            input = """{"path":"/w/cli_bridge/luma_cli/base.py","oldString":"x","newString":"y"}""",
            detail = "--- a/base.py\n+++ b/base.py\n@@ -402,2 +403,2 @@\n-x\n+y\n end",
        )
        val e3MultiHunk = named("edit").copy(
            id = "e3",
            input = """{"path":"/w/gui/session/NativeCliSession.kt"}""",
            detail = "--- a/NativeCliSession.kt\n+++ b/NativeCliSession.kt\n@@ -248,1 +248,2 @@\n+guard\n keep\n@@ -321,2 +322,2 @@\n-oldAction\n+newAction\n tail",
        )
        val merged = mergeConsecutiveProcessEdits(listOf(e1, e2, e3MultiHunk), "OpenCode")
        assertEquals(2, merged.size)

        val first = merged[0]
        assertEquals("e1", first.id)
        assertEquals("base.py", first.fileName)
        assertEquals(2, first.editCount)
        assertEquals(3, first.addedCount)
        assertEquals(2, first.removedCount)
        assertEquals(2, first.hunks.size)
        assertEquals("L403–404 · 第 2/2 处", first.hunks[1].headerLabel)

        val second = merged[1]
        assertEquals("NativeCliSession.kt", second.fileName)
        assertEquals(2, second.editCount)
        assertEquals(2, second.hunks.size)
        assertEquals("L322–323 · 第 2/2 处", second.hunks[1].headerLabel)

        val piRunningEdit = named("edit").copy(
            id = "pi-edit-1",
            outcome = "running",
            input = """{"path":"/w/pi/App.kt","edits":[{"oldText":"val x = 1","newText":"val x = 2"},{"oldText":"val y = 3","newText":"val y = 4\nval z = 5"}]}""",
            detail = "",
        )
        assertTrue(hasProcessEditPreview(piRunningEdit))
        val piEditPreview = parseProcessEditPreview(piRunningEdit, "pi")
        assertEquals("App.kt", piEditPreview.fileName)
        assertEquals(3, piEditPreview.addedCount)
        assertEquals(2, piEditPreview.removedCount)
        assertEquals(2, piEditPreview.hunks.size)

        val piTruncatedRead = named("read").copy(
            id = "pi-read-1",
            input = """{"path":"/w/pi/Large.kt","offset":null,"limit":null}""",
            detail = "line one\nline two\n\n[Showing lines 1-2 of 57 (50.0KB limit). Use offset=3 to continue.]",
        )
        val piReadPreview = parseProcessReadPreview(piTruncatedRead, "pi")
        assertEquals("L1-2", piReadPreview.rangeLabel)
        assertEquals("line one\nline two", piReadPreview.cleanText)

        val piMoreLinesRead = named("read").copy(
            id = "pi-read-2",
            input = """{"path":"/w/pi/More.kt","offset":10,"limit":2}""",
            detail = "alpha\nbeta\n\n[45 more lines in file. Use offset=12 to continue.]",
        )
        assertEquals("alpha\nbeta", parseProcessReadPreview(piMoreLinesRead, "pi").cleanText)

        val vertexThought = ConversationItem(
            "pi-think", "tool", text = "思考",
            detail = "Thinking Process:\n\n1. **Analyze the Request:**\n\n**Assessing the pi setup objectively**\n\nI gathered a complete view.",
            kind = "reasoning", outcome = "succeeded",
        )
        assertEquals("Assessing the pi setup objectively", processEntryContext(vertexThought, "pi"))
    }

    @Test fun largeEditFileUsesPatienceAnchorsSplitsHunksAndExtractsStartLine() {
        val oldLines = (1..520).map { idx -> "val item$idx = $idx" }
        val newLines = oldLines.mapIndexed { idx, line ->
            when (idx) {
                19 -> "val item20 = 2000\nval extra20 = true"
                489 -> "val item490 = 4900"
                else -> line
            }
        }
        val inputJson = org.json.JSONObject()
            .put("Path", "/w/gui/ui/GlobalUsageScreen.kt")
            .put("Target", oldLines.joinToString("\n"))
            .put("Replacement", newLines.joinToString("\n"))
            .toString()
        val editItem = named("edit_file").copy(
            id = "agy-large-edit",
            input = inputJson,
            detail = "Made 1 replacement in /w/gui/ui/GlobalUsageScreen.kt starting at line 100 (+3/-2 lines).",
        )
        val preview = parseProcessEditPreview(editItem, "Antigravity")
        assertTrue(preview.hasRealLineNumbers)
        assertEquals(3, preview.addedCount)
        assertEquals(2, preview.removedCount)
        assertEquals(2, preview.hunks.size)
        val firstDel = preview.hunks[0].first { it.kind == DiffLineKind.DELETION }
        assertEquals(119, firstDel.oldLine)
    }

    @Test fun pathologicalDiffAndBoundedReadPreviewStaySafeWithoutBreakingNormalEdits() {
        val hugeOld = (1..5200).map { idx -> "val line$idx = $idx" }
        val hugeNew = hugeOld.toMutableList().apply {
            this[2600] = "val line2601 = -1"
            add(2601, "val extraLine = true")
        }
        val hugeInput = org.json.JSONObject()
            .put("Path", "/w/gui/ui/HugeFile.kt")
            .put("Target", hugeOld.joinToString("\n"))
            .put("Replacement", hugeNew.joinToString("\n"))
            .toString()
        val hugePreview = parseProcessEditPreview(
            named("edit_file").copy(id = "huge-edit", input = hugeInput, detail = "Made 1 replacement starting at line 10."),
            "Antigravity",
        )
        assertEquals(2, hugePreview.addedCount)
        assertEquals(1, hugePreview.removedCount)
        assertEquals(1, hugePreview.hunks.size)
        assertEquals(2610, hugePreview.hunks[0].first { it.kind == DiffLineKind.DELETION }.oldLine)

        val hugeUnified = buildString {
            appendLine("--- a/HugeUnified.kt")
            appendLine("+++ b/HugeUnified.kt")
            appendLine("@@ -1,6000 +1,6005 @@")
            repeat(5500) { idx -> appendLine("+added_$idx") }
            repeat(500) { idx -> appendLine("-removed_$idx") }
        }
        val unifiedPreview = parseProcessEditPreview(
            named("edit").copy(id = "huge-unified", detail = hugeUnified),
            "OpenCode",
        )
        assertEquals(5500, unifiedPreview.addedCount)
        assertEquals(500, unifiedPreview.removedCount)
        assertTrue(unifiedPreview.diffLines.size <= MAX_PROCESS_DIFF_LINES)

        assertFalse(isAllowedReadPreviewSource("content://media/external/file/1"))
        assertFalse(isAllowedReadPreviewSource("android.resource://io.github.modao7067.luma.gui/raw/x"))
        assertFalse(isAllowedReadPreviewSource("https://example.com/a.txt"))
        assertFalse(isAllowedReadPreviewSource("data:text/plain;base64,QQ=="))
        assertTrue(isAllowedReadPreviewSource("/workspace/app/Main.kt"))
        assertTrue(isAllowedReadPreviewSource("/etc/os-release"))
        assertTrue(isAllowedReadPreviewSource("file:///tmp/notes.txt"))

        val dir = java.nio.file.Files.createTempDirectory("luma-read-preview-test").toFile()
        try {
            val utf8File = java.io.File(dir, "utf8.txt")
            val prefix = "a".repeat(510)
            utf8File.writeBytes((prefix + "中文测试").toByteArray(Charsets.UTF_8))
            val truncated = readBoundedUtf8Text(utf8File, maxBytes = 512)
            assertEquals(prefix, truncated)

            val binFile = java.io.File(dir, "bin.dat")
            binFile.writeBytes(byteArrayOf(65, 66, 0, 67))
            assertNull(readBoundedUtf8Text(binFile, maxBytes = 512))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun cliToolUnwrappingCategoriesMultilineParametersAndCrlfSanitizationWorkAcrossClis() {
        assertEquals(ProcessCategory.Terminal, processCategory(named("run_command"), "Antigravity"))
        assertEquals(ProcessCategory.Search, processCategory(named("grep_search"), "Antigravity"))
        assertEquals(ProcessCategory.Read, processCategory(named("list_dir"), "Antigravity"))
        assertEquals(ProcessCategory.Browse, processCategory(named("read_url_content"), "Antigravity"))
        assertEquals(ProcessCategory.Terminal, processCategory(named("Shell"), "Kimi Code"))
        assertEquals(ProcessCategory.Terminal, processCategory(named("bash"), "DeepSeek Harness"))
        assertEquals(ProcessCategory.Edit, processCategory(named("edit_file"), "Grok Build"))
        assertEquals(ProcessCategory.Edit, processCategory(named("MultiEdit"), "CodeBuddy Code"))
        assertEquals(ProcessCategory.Search, processCategory(named("grep"), "Qoder CLI"))

        val agyRun = named("run_command").copy(
            input = """{"CommandLine":"echo line1\necho line2","WaitMsBeforeAsync":5000,"IsDaemon":false,"toolSummary":"Run echo"}""",
        )
        assertEquals(
            ProcessInputPresentation("echo line1\necho line2", "shell", "shell"),
            processInputPresentation(agyRun, "Antigravity"),
        )

        val multilineParams = named("Bash").copy(
            input = """{"command":"echo a\necho b","timeout":30}""",
        )
        val presented = processInputPresentation(multilineParams, "Claude Code")
        assertEquals("Parameters", presented.caption)
        assertEquals("config", presented.language)
        assertTrue(presented.code.contains("echo a\n  echo b"))
        assertFalse(presented.code.contains("\\n"))

        val multilineWrite = named("write_file").copy(
            input = """{"Path":"/tmp/a.c","Content":"printf(\"a\\nb\");\nreturn 0;"}""",
        )
        val presentedWrite = processInputPresentation(multilineWrite, "Antigravity")
        assertEquals("config", presentedWrite.language)
        assertTrue(presentedWrite.code.contains("printf(\"a\\nb\");\n  return 0;"))

        val hugeMultiline = """{"Content":"${"a\n".repeat(LIBRARY_HIGHLIGHT_LIMIT)}"}"""
        val hugePresented = processInputPresentation(named("write_file").copy(input = hugeMultiline), "Antigravity")
        assertEquals(hugeMultiline, hugePresented.code)

        val crlfDetail = "Created At: 2026-11-19T11:00:00+08:00\r\nCompleted At: 2026-11-19T11:00:01+08:00\r\nCommand exited with code 0.\r\n\r\nCommand output:\r\nfirst\r\nsecond\r\n"
        assertEquals("first\nsecond", sanitizeProcessToolDetail(crlfDetail))

        val multiEditItem = named("MultiEdit").copy(
            input = """{"file_path":"/w/App.kt","edits":[{"old_string":"val x = 1","new_string":"val x = 2"},{"old_str":"val y = 3","new_str":"val y = 4"}]}""",
        )
        val multiEditPreview = parseProcessEditPreview(multiEditItem, "Claude Code")
        assertEquals(2, multiEditPreview.addedCount)
        assertEquals(2, multiEditPreview.removedCount)
        assertSame(multiEditPreview, parseProcessEditPreview(multiEditItem, "Claude Code"))
    }

    @Test fun terminalToolSummariesDriveRowContextAndShellPresentation() {
        val piBash = named("bash").copy(
            text = "bash · CANDIDATES=(",
            input = """{"command":"CANDIDATES=(\n  node-a\n)\necho done","displaySummary":"复测多个节点确认可用性稳定性"}""",
        )
        assertEquals("复测多个节点确认可用性稳定性", processEntryContext(piBash, "pi"))
        assertEquals(
            ProcessInputPresentation("CANDIDATES=(\n  node-a\n)\necho done", "shell", "shell"),
            processInputPresentation(piBash, "pi"),
        )

        val piBashWithTimeout = named("bash").copy(
            text = "bash · sleep 5",
            input = """{"command":"sleep 5","timeout":30,"displaySummary":"\u001b[32m等待服务\n就绪\u001b[0m"}""",
        )
        assertEquals("等待服务 就绪", processEntryContext(piBashWithTimeout, "pi"))
        assertEquals("Parameters", processInputPresentation(piBashWithTimeout, "pi").caption)

        val piBashNoSummary = named("bash").copy(
            text = "bash · git status",
            input = """{"command":"git status"}""",
        )
        assertEquals("git status", processEntryContext(piBashNoSummary, "pi"))

        val piBashRedundantSummary = named("bash").copy(
            text = "bash · git status",
            input = """{"command":"git status","displaySummary":"bash"}""",
        )
        assertEquals("git status", processEntryContext(piBashRedundantSummary, "pi"))

        val claudeBash = named("Bash").copy(
            text = "Bash",
            input = """{"command":"./gradlew test","description":"Run unit tests"}""",
        )
        assertEquals("Run unit tests", processEntryContext(claudeBash, "Claude Code"))

        val claudeBashNoDescription = named("Bash").copy(
            text = "Bash",
            input = """{"command":"/usr/bin/zsh -lc 'git status\ngit diff'"}""",
        )
        assertEquals("git status", processEntryContext(claudeBashNoDescription, "Claude Code"))

        val openCodeShell = named("shell").copy(
            text = "shell",
            input = """{"command":"ls -la","description":"List workspace entries"}""",
        )
        assertEquals("List workspace entries", processEntryContext(openCodeShell, "OpenCode"))

        val agyRun = named("run_command").copy(
            text = "run_command",
            input = """{"CommandLine":"echo hi","toolSummary":"Print greeting","WaitMsBeforeAsync":5000}""",
        )
        assertEquals("Print greeting", processEntryContext(agyRun, "Antigravity"))

        val mcpCustom = named("custom_search").copy(
            text = "Run custom_search",
            input = """{"query":"foo","toolSummary":"Search workspace"}""",
        )
        assertEquals("Search workspace", processEntryContext(mcpCustom, "Antigravity"))

        val nonTerminalExplicit = named("custom_search").copy(
            text = "Explicit label",
            input = """{"query":"foo","toolSummary":"Should not override"}""",
        )
        assertEquals("Explicit label", processEntryContext(nonTerminalExplicit, "Antigravity"))

        assertEquals(ProcessCategory.Terminal, processCategory(named("PowerShell"), "Claude Code"))
        val claudePowerShell = named("PowerShell").copy(
            text = "PowerShell",
            input = """{"command":"Get-ChildItem","description":"List directory entries","run_in_background":false}""",
        )
        assertEquals("List directory entries", processEntryContext(claudePowerShell, "Claude Code"))
        assertEquals(
            ProcessInputPresentation("Get-ChildItem", "shell", "shell"),
            processInputPresentation(claudePowerShell, "Claude Code"),
        )

        val claudeBgTrue = named("Bash").copy(
            text = "Bash",
            input = """{"command":"npm run dev","description":"Start dev server","run_in_background":true}""",
        )
        assertEquals("Start dev server", processEntryContext(claudeBgTrue, "Claude Code"))
        assertEquals("Parameters", processInputPresentation(claudeBgTrue, "Claude Code").caption)

        val dshForeground = named("bash").copy(
            text = "bash",
            input = """{"command":"git log -1","description":"Show latest commit","background":false}""",
        )
        assertEquals(
            ProcessInputPresentation("git log -1", "shell", "shell"),
            processInputPresentation(dshForeground, "DeepSeek Harness"),
        )

        val grokForeground = named("bash").copy(
            text = "bash",
            input = """{"command":"ls","is_background":false}""",
        )
        assertEquals(
            ProcessInputPresentation("ls", "shell", "shell"),
            processInputPresentation(grokForeground, "Grok Build"),
        )

        val claudeGrep = named("Grep").copy(
            text = "Grep",
            input = """{"pattern":"processEntryContext","path":"apps/gui"}""",
        )
        assertEquals("processEntryContext (apps/gui)", processEntryContext(claudeGrep, "Claude Code"))

        val agyGrep = named("grep_search").copy(
            text = "grep_search",
            input = """{"Query":"terminalJsonInput","SearchPath":"apps/gui"}""",
        )
        assertEquals("terminalJsonInput (apps/gui)", processEntryContext(agyGrep, "Antigravity"))

        val openCodeWebSearch = named("websearch").copy(
            text = "websearch",
            input = """{"query":"Compose remember keys"}""",
        )
        assertEquals("Compose remember keys", processEntryContext(openCodeWebSearch, "OpenCode"))

        val claudeWebFetch = named("WebFetch").copy(
            text = "WebFetch",
            input = """{"url":"https://example.invalid/docs"}""",
        )
        assertEquals("https://example.invalid/docs", processEntryContext(claudeWebFetch, "Claude Code"))

        val openCodeRead = named("read").copy(
            text = "read",
            input = """{"file_path":"src/Main.kt"}""",
        )
        assertEquals("src/Main.kt", processEntryContext(openCodeRead, "OpenCode"))
    }

    @Test fun lightweightReadTabHeadersMatchFullReadPreviewLabels() {
        val cases = listOf(
            named("read_file").copy(
                id = "t1",
                toolKind = "read",
                input = """{"Path":"/w/src/Foo.kt","StartLine":10,"EndLine":12}""",
                detail = "Showing lines 10-12 of 50\n10: a\n11: b\n12: c",
            ) to "Antigravity",
            named("read").copy(
                id = "t2",
                input = """{"path":"/w/src/Bar.py","offset":null,"limit":null}""",
                detail = "line one\nline two\n\n[Showing lines 1-2 of 57 (50.0KB limit). Use offset=3 to continue.]",
            ) to "pi",
            named("read").copy(
                id = "t3",
                input = """{"path":"/w/src/Baz.kt"}""",
                detail = "5: val a = 1\n6: val b = 2\n7: val c = 3",
            ) to "OpenCode",
            native("commandExecution").copy(
                id = "t4",
                input = "nl -ba /w/src/Main.kt",
                text = "nl -ba /w/src/Main.kt",
                detail = "     4\tpackage demo\n     5\tfun main() {}\n",
            ) to "Codex",
        )
        cases.forEach { (item, cli) ->
            val header = parseProcessReadTabHeader(item, cli)
            val full = parseProcessReadPreview(item, cli)
            assertEquals("fileName mismatch for ${item.id}", full.fileName, header.fileName)
            assertEquals("rangeLabel mismatch for ${item.id}", full.rangeLabel, header.rangeLabel)
        }
    }

    @Test fun failedProcessEntriesKeepTheirCategoryOrEntrySymbol() {
        val cases = listOf(
            Triple(native("tool"), "", MenuSymbol.TOOLBOX),
            Triple(native("commandExecution"), "Codex", MenuSymbol.TERMINAL),
            Triple(native("fileChange"), "Codex", MenuSymbol.EDIT_DOCUMENT),
            Triple(named("read"), "pi", MenuSymbol.FILE),
            Triple(named("grep"), "pi", MenuSymbol.SEARCH),
            Triple(native("webSearch"), "Codex", MenuSymbol.BROWSER),
            Triple(named("webfetch"), "OpenCode", MenuSymbol.BROWSER),
            Triple(native("imageView"), "Codex", MenuSymbol.IMAGE),
            Triple(native("reasoning"), "Codex", MenuSymbol.LIGHTBULB),
            Triple(native("compaction"), "Codex", MenuSymbol.COMPRESS),
        )
        cases.forEach { (item, cli, expected) ->
            val failed = item.copy(outcome = "failed")
            val succeededCategory = processCategory(item, cli)
            val failedCategory = processCategory(failed, cli)
            assertEquals(expected, processEntrySymbol(item, succeededCategory))
            assertEquals(expected, processEntrySymbol(failed, failedCategory))
            assertNotEquals(MenuSymbol.WARNING, processEntrySymbol(failed, failedCategory))
        }
    }

    @Test fun reasoningRowsNeverUseToolErrorOutputStyling() {
        val failedReasoning = native("reasoning").copy(outcome = "failed")
        val failedTool = native("tool").copy(outcome = "failed")
        val failedCommand = native("commandExecution").copy(outcome = "failed")
        assertFalse(failedReasoning.hasToolErrorOutput)
        assertTrue(failedTool.hasToolErrorOutput)
        assertFalse(failedCommand.hasToolErrorOutput)
    }

    @Test fun grokAndOpenCodeMediaGenerationToolsUseImageCategory() {
        listOf("image_gen", "image_edit", "video_gen", "image_to_video", "reference_to_video", "ImageGen", "ImageEdit", "VideoGen", "ImageToVideo", "ReferenceToVideo").forEach { name ->
            assertEquals(ProcessCategory.Image, processCategory(named(name), "Grok Build"))
            assertEquals(ProcessCategory.Image, processCategory(named(name).copy(toolKind = "other"), "Grok Build"))
        }
        listOf("image_gen", "image_edit", "video_gen", "image_to_video", "reference_to_video").forEach { kind ->
            assertEquals(ProcessCategory.Image, processCategory(named("custom").copy(toolKind = kind), "Grok Build"))
        }
        assertEquals(ProcessCategory.Image, processCategory(named("generate_image"), "OpenCode"))
        assertEquals(ProcessCategory.Image, processCategory(named("generate_video"), "OpenCode"))
        assertEquals(ProcessCategory.Tool, processCategory(named("read").copy(toolKind = "other"), "DeepSeek Harness"))
    }
}
