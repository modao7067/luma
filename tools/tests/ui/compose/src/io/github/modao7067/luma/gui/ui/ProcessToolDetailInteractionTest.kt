package io.github.modao7067.luma.gui.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.agent.CodexProjection
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.TaskPlan
import io.github.modao7067.luma.gui.session.TaskPlanEntry
import io.github.modao7067.luma.gui.session.TaskPlanEntryStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h852dp", shadows = [SelectionMagnifierShadow::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ProcessToolDetailInteractionTest {
    @get:Rule val rule = createComposeRule()

    private data class RecordedFilePreview(
        val path: String,
        val focusLine: Int?,
        val focusEndLine: Int?,
        val diffOverlay: String?,
    )

    private class RecordingViewerActions : ProcessViewerActions {
        val openedFiles = mutableListOf<RecordedFilePreview>()
        val openedDiffs = mutableListOf<Triple<String, String, String>>()
        val openedTexts = mutableListOf<Triple<String, String, String>>()

        override fun previewFile(path: String, focusLine: Int?, focusEndLine: Int?, diffOverlay: String?) {
            openedFiles += RecordedFilePreview(path, focusLine, focusEndLine, diffOverlay)
        }

        override fun previewDiffContent(title: String, displayPath: String, rawDiff: String, sourceResource: MediaResource?) {
            openedDiffs += Triple(title, displayPath, rawDiff)
        }

        override fun previewTextContent(title: String, subtitle: String, text: String, languageHint: String) {
            openedTexts += Triple(title, subtitle, text)
        }
    }

    @Test
    fun headerBodyDeduplicationHidesFittedCommandWhenOutputExists() {
        val shortItem = ConversationItem(
            id = "short-cmd",
            role = "tool",
            text = "git status",
            input = "git status",
            detail = "On branch main",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(340.dp)) {
                    ProcessGroup(
                        listOf(shortItem),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = shortItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithTag("process-tool-input", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true).assertTextEquals("On branch main")
        rule.onAllNodesWithContentDescription("复制").assertCountEquals(0)
    }

    @Test
    fun headerBodyDeduplicationKeepsCommandWhenTruncatedInNarrowHeader() {
        val longCommand = "python3 tools/verify.py --offline " + "--target=module_name ".repeat(14)
        val longItem = ConversationItem(
            id = "long-cmd",
            role = "tool",
            text = longCommand,
            input = longCommand,
            detail = "verified ok",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(180.dp)) {
                    ProcessGroup(
                        listOf(longItem),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = longItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-input", useUnmergedTree = true)
            .assertExists()
            .assertTextEquals(longCommand)
        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
            .assertExists()
            .assertTextEquals("verified ok")
    }

    @Test
    fun headerBodyDeduplicationKeepsInputWhenOutputIsEmpty() {
        val emptyOutItem = ConversationItem(
            id = "empty-out-cmd",
            role = "tool",
            text = "true",
            input = "true",
            detail = "",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(340.dp)) {
                    ProcessGroup(
                        listOf(emptyOutItem),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = emptyOutItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-input", useUnmergedTree = true)
            .assertIsDisplayed()
            .assertTextEquals("true")
    }

    @Test
    fun structuredKvArgumentsDeduplicateFittedHeaderAndAvoidJsonNoise() {
        val item = ConversationItem(
            id = "fetch-1",
            role = "tool",
            text = "https://example.invalid/docs",
            input = """{"url":"https://example.invalid/docs","prompt":"extract API","toolSummary":"Fetch docs"}""",
            detail = "200 OK",
            kind = "tool",
            toolName = "WebFetch",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    ProcessGroup(
                        listOf(item),
                        cli = "Claude Code",
                        initiallyExpanded = true,
                        initiallyOpenItem = item.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("Parameters", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("toolSummary", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("url", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("prompt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("extract API", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true).assertTextEquals("200 OK")
    }

    @Test
    fun sixteenLineFoldTogglesInlineWithoutNestedVerticalScroll() {
        val mediumOutput = (1..30).joinToString("\n") { "medium_line_$it" }
        val mediumItem = ConversationItem(
            id = "medium-out",
            role = "tool",
            text = "echo medium",
            input = "echo medium",
            detail = mediumOutput,
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(mediumItem),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = mediumItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange), useUnmergedTree = true)
            .assertCountEquals(0)
        rule.onNodeWithText("medium_line_1", substring = true, useUnmergedTree = true).assertExists()
        rule.onAllNodesWithText("medium_line_30", substring = true, useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("显示全部 30 行", useUnmergedTree = true).assertIsDisplayed().performClick()
        rule.onNodeWithText("medium_line_30", substring = true, useUnmergedTree = true).assertExists()
        rule.onNodeWithText("收起", useUnmergedTree = true).performClick()
        rule.onAllNodesWithText("medium_line_30", substring = true, useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun overLimitOutputJumpsToViewerInsteadOfExpandingInline() {
        val viewer = RecordingViewerActions()
        val hugeOutput = (1..240).joinToString("\n") { "huge_line_$it" }
        val hugeItem = ConversationItem(
            id = "huge-out",
            role = "tool",
            text = "echo huge",
            input = "echo huge",
            detail = hugeOutput,
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessGroup(
                            listOf(hugeItem),
                            cli = "Codex",
                            initiallyExpanded = true,
                            initiallyOpenItem = hugeItem.id,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("huge_line_240", substring = true, useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("在查看器中查看全部 240 行", useUnmergedTree = true).assertIsDisplayed().performClick()
        assertEquals(1, viewer.openedTexts.size)
        assertEquals(hugeOutput, viewer.openedTexts.single().third)
    }

    @Test
    fun failedCommandKeepsNeutralOutputAndShowsExitCodeInHeader() {
        val okItem = ConversationItem(
            id = "ok-1",
            role = "tool",
            text = "ls",
            input = "ls",
            detail = "README.md",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        val failedItem = ConversationItem(
            id = "fail-1",
            role = "tool",
            text = "ls; command -v optional-tool",
            input = "ls; command -v optional-tool",
            detail = "README.md\nsrc",
            kind = "commandExecution",
            outcome = "failed",
            commandExitCode = 1,
        )
        val cancelledItem = ConversationItem(
            id = "cancel-1",
            role = "tool",
            text = "sleep 99",
            input = "sleep 99",
            detail = "",
            kind = "commandExecution",
            outcome = "cancelled",
        )
        val unknownExitItem = failedItem.copy(id = "unknown-exit", text = "false", input = "false", detail = "", commandExitCode = null)
        lateinit var expectedPalette: ProcessRowPalette
        lateinit var expectedCardColors: ProcessCardColors
        rule.setContent {
            MaterialTheme {
                expectedPalette = processRowPalette(MaterialTheme.colorScheme)
                expectedCardColors = processCardColors(MaterialTheme.colorScheme)
                Box(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(okItem, failedItem, unknownExitItem, cancelledItem),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = failedItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("4 步").assertIsDisplayed()
        rule.onNodeWithText("4 步 · 2 失败").assertDoesNotExist()
        rule.onNodeWithText(failedItem.input)
            .assert(SemanticsMatcher.expectValue(ProcessRowIconKey, MenuSymbol.TERMINAL))
            .assert(SemanticsMatcher.expectValue(ProcessRowTintKey, expectedPalette.emphasis))
        rule.onNodeWithText("ls")
            .assert(SemanticsMatcher.expectValue(ProcessRowIconKey, MenuSymbol.TERMINAL))
            .assert(SemanticsMatcher.expectValue(ProcessRowTintKey, expectedPalette.emphasis))
        rule.onNodeWithText("失败", useUnmergedTree = true).assertIsDisplayed()
        val status = rule.onNodeWithText("退出码 1", useUnmergedTree = true)
        val statusLayouts = mutableListOf<TextLayoutResult>()
        status.assertIsDisplayed().performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(statusLayouts) }
        assertEquals(expectedPalette.error, statusLayouts.single().layoutInput.style.color)

        val failedLayouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
            .assertTextEquals(failedItem.detail)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(failedLayouts) }
        assertEquals(expectedCardColors.primaryText, failedLayouts.single().layoutInput.style.color)

        rule.onNodeWithText("sleep 99", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        status.assertIsDisplayed()
        val cancelledLayouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("已取消。", useUnmergedTree = true)
            .assertIsDisplayed()
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(cancelledLayouts) }
        assertEquals(expectedCardColors.secondaryText, cancelledLayouts.single().layoutInput.style.color)
    }

    @Test
    fun failedRowsPreserveOriginalIconsAndErrorTint() {
        val failedRead = ConversationItem(
            id = "fail-read",
            role = "tool",
            text = "read",
            toolName = "read",
            input = """{"file_path":"src/Missing.kt"}""",
            detail = "File not found",
            kind = "tool",
            outcome = "failed",
        )
        val failedSubAgent = ConversationItem(
            id = "fail-sub",
            role = "tool",
            text = "Explore repo",
            toolName = "explore",
            input = "scan files",
            detail = "Timed out",
            kind = "subAgent",
            outcome = "failed",
            status = "failed",
        )
        val failedEdit = ConversationItem(
            id = "fail-edit",
            role = "tool",
            text = "edit_file",
            toolName = "edit_file",
            toolKind = "edit",
            input = """{"Path":"/workspace/project/Demo.kt","Target":"val a = 1","Replacement":"val a = 2"}""",
            detail = "{}",
            kind = "tool",
            outcome = "failed",
        )
        lateinit var expectedPalette: ProcessRowPalette
        rule.setContent {
            MaterialTheme {
                expectedPalette = processRowPalette(MaterialTheme.colorScheme)
                val editEntryState = rememberSaveableStateHolder()
                Column(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(failedRead, failedSubAgent),
                        cli = "OpenCode",
                        initiallyExpanded = true,
                    )
                    ProcessEditCardGroup(
                        entries = listOf(failedEdit),
                        cli = "Antigravity",
                        entryState = editEntryState,
                        initiallyOpenItem = null,
                        previewDetailClosing = false,
                        previewDetailFraction = null,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("src/Missing.kt")
            .assert(SemanticsMatcher.expectValue(ProcessRowIconKey, MenuSymbol.FILE))
            .assert(SemanticsMatcher.expectValue(ProcessRowTintKey, expectedPalette.error))
        rule.onNodeWithText("Explore repo")
            .assert(SemanticsMatcher.expectValue(ProcessRowIconKey, MenuSymbol.MODEL))
            .assert(SemanticsMatcher.expectValue(ProcessRowTintKey, expectedPalette.error))
        rule.onNodeWithText("Demo.kt")
            .assert(SemanticsMatcher.expectValue(ProcessRowIconKey, MenuSymbol.EDIT_DOCUMENT))
            .assert(SemanticsMatcher.expectValue(ProcessRowTintKey, expectedPalette.error))
    }

    @Test
    fun bandContainerIsFullWidthAndTypographyUsesSansRowsWithMonospaceHighlightedCards() {
        val shellItem = ConversationItem(
            id = "sh-1",
            role = "tool",
            text = "git diff --stat",
            input = "git diff --stat",
            detail = "",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        val grepItem = ConversationItem(
            id = "gr-1",
            role = "tool",
            text = "ProcessGroup",
            input = """{"pattern":"ProcessGroup","config":{"enabled":true,"limit":5}}""",
            detail = """{"matches":2}""",
            kind = "tool",
            toolName = "grep",
            outcome = "succeeded",
        )
        lateinit var expectedMono: FontFamily
        rule.setContent {
            MaterialTheme {
                expectedMono = terminalFont()
                Box(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(shellItem, grepItem),
                        cli = "OpenCode",
                        initiallyExpanded = true,
                        initiallyOpenItem = grepItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        val groupBounds = rule.onNodeWithText("2 步").fetchSemanticsNode().boundsInRoot
        val bandBounds = rule.onNodeWithTag("process-group-band", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertEquals(groupBounds.left, bandBounds.left, 0.5f)
        assertEquals(groupBounds.right, bandBounds.right, 0.5f)
        rule.onAllNodesWithText("shell · git diff --stat", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("grep · ProcessGroup", useUnmergedTree = true).assertCountEquals(0)

        val shellLayouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("git diff --stat", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(shellLayouts) }
        assertNotEquals(expectedMono, shellLayouts.single().layoutInput.style.fontFamily)

        val grepLayouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("ProcessGroup", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(grepLayouts) }
        assertNotEquals(expectedMono, grepLayouts.single().layoutInput.style.fontFamily)
        assertEquals(shellLayouts.single().layoutInput.style.fontFamily, grepLayouts.single().layoutInput.style.fontFamily)

        val kvLayouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText("""{"enabled":true,"limit":5}""", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(kvLayouts) }
        assertEquals(expectedMono, kvLayouts.single().layoutInput.style.fontFamily)
        assertTrue(kvLayouts.single().layoutInput.text.spanStyles.isNotEmpty())

        val outLayouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(outLayouts) }
        assertEquals(expectedMono, outLayouts.single().layoutInput.style.fontFamily)
        assertTrue(outLayouts.single().layoutInput.text.spanStyles.isNotEmpty())
    }

    @Test
    fun bandContainerStaysHiddenForAutoRevealedLiveExcerptAndLocksRowPositionOnManualExpand() {
        var detail by mutableStateOf("")
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(
                            ConversationItem(
                                id = "live-sh",
                                role = "tool",
                                text = "cargo test",
                                input = "cargo test",
                                detail = detail,
                                kind = "commandExecution",
                                outcome = "running",
                            ),
                        ),
                        cli = "Codex",
                        initiallyExpanded = false,
                    )
                }
            }
        }
        rule.waitForIdle()
        val liveRowMatcher = SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "进行中 · 展开shell")
        val bareBounds = rule.onNode(liveRowMatcher).fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("process-group-band", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessBandVisibleKey, false))

        rule.runOnIdle { detail = "running 3 tests\ntest ok\nline 3" }
        rule.waitForIdle()
        rule.onNodeWithText("running 3 tests", substring = true, useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("process-group-band", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessBandVisibleKey, false))
        val liveExcerptBounds = rule.onNode(liveRowMatcher).fetchSemanticsNode().boundsInRoot
        assertEquals("live excerpt must not shift row X", bareBounds.left, liveExcerptBounds.left, 0.5f)
        assertEquals("live excerpt must not shift row Y", bareBounds.top, liveExcerptBounds.top, 0.5f)

        rule.onNodeWithText("正在执行命令…").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("process-group-band", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessBandVisibleKey, true))
        val manualExpandedBounds = rule.onNode(liveRowMatcher).fetchSemanticsNode().boundsInRoot
        assertEquals("manual band reveal must lock row X with zero shift", bareBounds.left, manualExpandedBounds.left, 0.5f)
        assertEquals("manual band reveal must lock row Y with zero shift", bareBounds.top, manualExpandedBounds.top, 0.5f)

        rule.onNodeWithText("正在执行命令…").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("process-group-band", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessBandVisibleKey, false))
        val collapsedBackBounds = rule.onNode(liveRowMatcher).fetchSemanticsNode().boundsInRoot
        assertEquals("collapsing band must lock row X with zero shift", bareBounds.left, collapsedBackBounds.left, 0.5f)
        assertEquals("collapsing band must lock row Y with zero shift", bareBounds.top, collapsedBackBounds.top, 0.5f)

        rule.onNode(liveRowMatcher).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("process-group-band", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessBandVisibleKey, true))
        val manualEntryBounds = rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "进行中 · 收起shell"))
            .fetchSemanticsNode().boundsInRoot
        assertEquals("manually opening running entry must lock row X", bareBounds.left, manualEntryBounds.left, 0.5f)
        assertEquals("manually opening running entry must lock row Y", bareBounds.top, manualEntryBounds.top, 0.5f)
    }

    @Test
    fun overLimitReadCardOpensFullFileViaPreviewFileInsteadOfTextExcerpt() {
        val viewer = RecordingViewerActions()
        val hugeRead = contentBlockReadFixture("huge-read", "Huge.kt", 20).copy(
            input = """{"path":"/project/src/Huge.kt","offset":20,"limit":240}""",
            detail = (20..259).joinToString("\n") { "$it: val line$it = $it" },
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessGroup(
                            listOf(hugeRead),
                            cli = "OpenCode",
                            initiallyExpanded = true,
                            initiallyOpenItem = hugeRead.id,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("显示全部 240 行", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithTag("process-read-open-text-viewer", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithTag("process-read-open-file", useUnmergedTree = true).assertIsDisplayed().performClick()
        assertEquals(listOf(RecordedFilePreview("/project/src/Huge.kt", 20, 259, null)), viewer.openedFiles)
        assertTrue(viewer.openedTexts.isEmpty())
    }

    @Test
    fun readCardOpensFileInViewerWithLineRange() {
        val viewer = RecordingViewerActions()
        val readItem = contentBlockReadFixture("r-view", "Message.kt", 28)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessGroup(
                            listOf(readItem),
                            cli = "OpenCode",
                            initiallyExpanded = true,
                            initiallyOpenItem = readItem.id,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("打开 Message.kt (L28-31)", useUnmergedTree = true).assertIsDisplayed().performClick()
        assertEquals(listOf(RecordedFilePreview("/project/src/Message.kt", 28, 31, null)), viewer.openedFiles)
    }

    @Test
    fun editCardOpensFullFileWithMergedDiffOverlayAndSingleFooterRow() {
        val viewer = RecordingViewerActions()
        val editItem = contentBlockEditFixture.first()
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessGroup(
                            listOf(editItem),
                            cli = "OpenCode",
                            initiallyExpanded = true,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("edit", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        val headerBounds = rule.onNodeWithText("edit", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val cardBounds = rule.onNodeWithTag("process-edit-detail-card", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("edit detail card must sit below the standalone header row", cardBounds.top >= headerBounds.bottom - 1f)
        rule.onAllNodesWithText("查看完整差异", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithTag("process-edit-open-diff", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("打开文件", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithText("打开完整文件", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("打开 Message.kt", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithTag("process-edit-open-file", useUnmergedTree = true)
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(ProcessFooterIconKey, MenuSymbol.CODE))
            .performClick()
        assertTrue(viewer.openedDiffs.isEmpty())
        assertEquals(1, viewer.openedFiles.size)
        val opened = viewer.openedFiles.single()
        assertEquals("/project/src/Message.kt", opened.path)
        assertEquals(29, opened.focusLine)
        assertEquals(29, opened.focusEndLine)
        val overlay = opened.diffOverlay.orEmpty()
        assertTrue(overlay.contains("@@ "))
        assertTrue(overlay.contains("-    renderCard(message)"))
        assertTrue(overlay.contains("+    renderMessage(message)"))
        assertTrue(overlay.contains("+val shape = MessageShape(spacing)"))
    }

    @Test
    fun largePureDiffExpandsNaturallyInlineAndOpensFileWithOverlay() {
        val viewer = RecordingViewerActions()
        val largeEdit = contentBlockEditFixture.first().copy(
            id = "large-edit",
            input = """{"path":"/project/src/LargeEdit.kt","oldString":"old","newString":"new"}""",
            detail = buildString {
                appendLine("--- a/LargeEdit.kt")
                appendLine("+++ b/LargeEdit.kt")
                appendLine("@@ -1,240 +1,240 @@")
                repeat(240) { idx ->
                    val lineNo = idx + 1
                    appendLine("+val largeDiffLine$lineNo = $lineNo")
                }
            },
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Column(Modifier.width(350.dp).verticalScroll(rememberScrollState())) {
                        ProcessGroup(
                            listOf(largeEdit),
                            cli = "OpenCode",
                            initiallyExpanded = true,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("edit", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("查看完整差异", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("largeDiffLine1 =", substring = true, useUnmergedTree = true).assertExists()
        rule.onAllNodesWithText("largeDiffLine17 =", substring = true, useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("打开 LargeEdit.kt", useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
        assertEquals(1, viewer.openedFiles.size)
        assertEquals("/project/src/LargeEdit.kt", viewer.openedFiles.single().path)
        assertEquals(1, viewer.openedFiles.single().focusLine)
        assertEquals(240, viewer.openedFiles.single().focusEndLine)
        assertTrue(viewer.openedFiles.single().diffOverlay.orEmpty().contains("+val largeDiffLine240 = 240"))

        rule.onNodeWithText("显示全部 240 行", useUnmergedTree = true).performScrollTo().assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("largeDiffLine17 =", substring = true, useUnmergedTree = true).assertExists()
        rule.onNodeWithText("收起", useUnmergedTree = true).performScrollTo().assertExists().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("largeDiffLine17 =", substring = true, useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("显示全部 240 行", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
    }

    @Test
    fun editCardWithoutFilePathOmitsOpenFileFooterCleanly() {
        val viewer = RecordingViewerActions()
        val syntheticEdit = ConversationItem(
            id = "synthetic-edit",
            role = "tool",
            text = "",
            input = "{}",
            detail = "@@ -1,2 +1,2 @@\n-oldSyntheticLine\n+newSyntheticLine",
            kind = "tool",
            toolName = "edit",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessEditCardGroup(
                            entries = listOf(syntheticEdit),
                            cli = "OpenCode",
                            entryState = rememberSaveableStateHolder(),
                            initiallyOpenItem = syntheticEdit.id,
                            previewDetailClosing = false,
                            previewDetailFraction = null,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("newSyntheticLine", substring = true, useUnmergedTree = true).assertExists()
        rule.onAllNodesWithText("查看完整差异", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithTag("process-edit-open-diff", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithTag("process-edit-open-file", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun singleFileToolCardOpensFileInViewer() {
        val viewer = RecordingViewerActions()
        val singleFileTool = ConversationItem(
            id = "grep-file",
            role = "tool",
            text = "Config.kt",
            input = """{"pattern":"TIMEOUT","path":"/project/src/Config.kt","line":12}""",
            detail = "12: const val TIMEOUT = 30",
            kind = "tool",
            toolName = "Grep",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessGroup(
                            listOf(singleFileTool),
                            cli = "Claude Code",
                            initiallyExpanded = true,
                            initiallyOpenItem = singleFileTool.id,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("打开 Config.kt (L12)", useUnmergedTree = true).assertIsDisplayed().performClick()
        assertEquals(listOf(RecordedFilePreview("/project/src/Config.kt", 12, null, null)), viewer.openedFiles)
    }

    @Test
    fun openFileFootersReuseConversationFileCardSymbolsAcrossToolReadAndEditCards() {
        val viewer = RecordingViewerActions()
        val mdTool = ConversationItem(
            id = "grep-md",
            role = "tool",
            text = "Guide.md",
            input = """{"pattern":"API","path":"/project/docs/Guide.md"}""",
            detail = "1: # API",
            kind = "tool",
            toolName = "Grep",
            outcome = "succeeded",
        )
        val jsonTool = ConversationItem(
            id = "grep-json",
            role = "tool",
            text = "package.json",
            input = """{"pattern":"name","path":"/project/package.json"}""",
            detail = "2: \"name\": \"luma\"",
            kind = "tool",
            toolName = "Grep",
            outcome = "succeeded",
        )
        val readKt = contentBlockReadFixture("read-kt", "Message.kt", 10)
        val readMd = contentBlockReadFixture("read-md", "Notes.md", 1).copy(
            input = """{"path":"/project/docs/Notes.md","offset":1,"limit":4}""",
            detail = "1: # Notes",
        )
        val editKt = contentBlockEditFixture.first()
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Column(Modifier.width(350.dp).verticalScroll(rememberScrollState())) {
                        ProcessGroup(
                            listOf(mdTool, jsonTool, readKt, readMd, editKt),
                            cli = "OpenCode",
                            initiallyExpanded = true,
                            initiallyOpenItem = mdTool.id,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("process-open-file", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessFooterIconKey, MenuSymbol.ARTICLE))

        rule.onNodeWithText("package.json", useUnmergedTree = true).performScrollTo().performClick()
        rule.waitForIdle()
        val openFileNodes = rule.onAllNodesWithTag("process-open-file", useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue(openFileNodes.any { it.config[ProcessFooterIconKey] == MenuSymbol.DATA })

        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "展开批量读取")).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("process-read-open-file", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessFooterIconKey, MenuSymbol.CODE))

        rule.onNode(hasText("Notes.md") and isSelectable()).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("process-read-open-file", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessFooterIconKey, MenuSymbol.ARTICLE))

        rule.onNodeWithText("edit", useUnmergedTree = true).performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("打开 Message.kt", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("process-edit-open-file", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(ProcessFooterIconKey, MenuSymbol.CODE))
        rule.onAllNodesWithTag("process-edit-open-diff", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun subAgentDetailsUsesHairlineCardWithoutTaskHeaderAndFoldsLongOutput() {
        val longSubAgentDetail = (1..24).joinToString("\n") { "subagent detail line $it" }
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(350.dp)) {
                    SubAgentDetails(
                        task = "Inspect parser",
                        detail = longSubAgentDetail,
                        status = "succeeded",
                        id = "agent-1",
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("Task", useUnmergedTree = true).assertCountEquals(0)
        rule.onAllNodesWithContentDescription("复制").assertCountEquals(0)
        rule.onNodeWithText("显示全部 24 行", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test
    fun applyPatchOpensUpdatedFileWithoutFalseLineFocusAndOmitsDeletedFileAction() {
        val viewer = RecordingViewerActions()
        val patch = "*** Begin Patch\n*** Update File: src/Main.kt\n@@\n-old\n+new\n*** Delete File: unused.kt\n*** End Patch"
        val item = ConversationItem(
            "patch", "tool", kind = "tool", toolName = "apply_patch", toolKind = "edit",
            input = JSONObject().put("input", patch).toString(), outcome = "succeeded",
            detail = "Success. Updated the following files:\nM src/Main.kt\nD unused.kt",
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Column(Modifier.width(350.dp).verticalScroll(rememberScrollState())) {
                        ProcessGroup(listOf(item), initiallyExpanded = true, initiallyOpenItem = item.id, cli = "DeepSeek Harness")
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("+1", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("-1", useUnmergedTree = true).assertIsDisplayed()
        rule.onNodeWithText("文件已删除", useUnmergedTree = true).performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithText("未包含行级差异。", useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithTag("process-edit-open-file", useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(listOf(RecordedFilePreview("src/Main.kt", null, null, null)), viewer.openedFiles)
    }

    @Test
    fun codexFileChangeOpensTheFileForEachSectionWithOnlyItsDiff() {
        val viewer = RecordingViewerActions()
        val first = "@@ -2 +2 @@\n-a old second\n+a new second\n@@ -5 +5 @@\n-a old fifth\n+a new fifth"
        val second = "@@ -7 +7 @@\n-b old seventh\n+b new seventh"
        val changes = JSONArray()
            .put(JSONObject().put("path", "lib/Alpha.kt").put("diff", first))
            .put(JSONObject().put("path", "test/Beta.kt").put("diff", second))
        val item = CodexProjection.item(
            JSONObject().put("id", "codex-edit").put("type", "fileChange").put("status", "completed").put("changes", changes),
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Column(Modifier.width(350.dp).verticalScroll(rememberScrollState())) {
                        ProcessGroup(listOf(item), initiallyExpanded = true, initiallyOpenItem = item.id, cli = "Codex")
                    }
                }
            }
        }
        rule.waitForIdle()
        val footer = hasTestTag("process-edit-open-file")
        rule.onNode(footer and hasText("打开 Alpha.kt")).performScrollTo().assertIsDisplayed().performTouchInput { click(center) }
        rule.onNode(footer and hasText("打开 Beta.kt")).performScrollTo().assertIsDisplayed().performTouchInput { click(center) }

        assertEquals(
            listOf(
                RecordedFilePreview("lib/Alpha.kt", 2, 2, first),
                RecordedFilePreview("test/Beta.kt", 7, 7, second),
            ),
            viewer.openedFiles,
        )
        rule.onNodeWithTag("process-edit-detail-card").assertExists()
    }

    @Test
    fun singleTapOnExpandedToolAndThinkingBodiesCollapsesWithFoldFirstTargetState() {
        val thoughtItem = ConversationItem(
            id = "think-1",
            role = "tool",
            text = "检查调用链",
            detail = "第一段详细推理内容\n\n第二段详细推理内容",
            kind = "reasoning",
            outcome = "succeeded",
        )
        val mediumOutput = (1..30).joinToString("\n") { "tap_line_$it" }
        val toolItem = ConversationItem(
            id = "tap-cmd",
            role = "tool",
            text = "echo tap",
            input = "echo tap",
            detail = mediumOutput,
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(thoughtItem, toolItem),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = thoughtItem.id,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("第二段详细推理内容", useUnmergedTree = true)
            .assertIsDisplayed()
            .performTouchInput { click(center) }
        rule.mainClock.advanceTimeBy(300L)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "展开thought")).assertExists()
        rule.onAllNodesWithText("第二段详细推理内容", useUnmergedTree = true).assertCountEquals(0)

        rule.onNodeWithText("echo tap", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("显示全部 30 行", useUnmergedTree = true).assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("tap_line_30", substring = true, useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
            .performTouchInput { click(topCenter + Offset(0f, 16f)) }
        rule.mainClock.advanceTimeBy(300L)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()
        rule.onAllNodesWithText("tap_line_30", substring = true, useUnmergedTree = true).assertCountEquals(0)
        rule.onNodeWithText("显示全部 30 行", useUnmergedTree = true).assertIsDisplayed()

        rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
            .performTouchInput { click(topCenter + Offset(0f, 16f)) }
        rule.mainClock.advanceTimeBy(300L)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onAllNodesWithTag("process-tool-detail-card", useUnmergedTree = true).assertCountEquals(0)
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "展开shell")).assertExists()
    }

    @Test
    fun singleTapOnLongToolTextSurvivesAutomaticConversationMovement() {
        var offset by mutableStateOf(0.dp)
        var followingOutput by mutableStateOf(false)
        val item = ConversationItem(
            id = "active-output",
            role = "tool",
            text = "list packages",
            input = "list packages",
            detail = (1..120).joinToString("\n") { "package:fixture.example_$it" },
            kind = "commandExecution",
            outcome = "running",
        )
        rule.setContent {
            MaterialTheme {
                TextSelectionHost {
                    CompositionLocalProvider(LocalConversationScrolling provides followingOutput) {
                        Column(Modifier.width(350.dp).verticalScroll(rememberScrollState())) {
                            Box(Modifier.offset(y = offset)) {
                                ProcessGroup(listOf(item), initiallyExpanded = true, initiallyOpenItem = item.id, turnOpen = true)
                            }
                        }
                    }
                }
            }
        }
        val footer = rule.onNodeWithTag("process-fold-toggle")
        footer.performScrollTo().performTouchInput { click(center) }
        rule.waitForIdle()
        footer.assertTextEquals("收起")

        val output = rule.onNodeWithText("package:fixture.example_1\n", substring = true, useUnmergedTree = true)
        output.performScrollTo()
        output.performTouchInput { swipe(Offset(20f, 12f), Offset(20f, 88f), 160) }
        rule.mainClock.advanceTimeBy(350L)
        rule.waitForIdle()
        footer.assertTextEquals("收起")
        rule.runOnIdle { followingOutput = true }
        output.performTouchInput { down(Offset(20f, 12f)) }
        rule.runOnIdle { offset = 32.dp }
        output.performTouchInput { up() }
        rule.mainClock.advanceTimeBy(900L)
        rule.waitForIdle()
        footer.assertTextEquals("显示全部 120 行")
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()
    }

    @Test
    fun singleTapResumesAfterDismissingSelectionWithoutAToolbar() {
        var registry: ActiveTextSelectionRegistry? = null
        val item = ConversationItem(
            id = "output-after-selection",
            role = "tool",
            text = "echo test",
            detail = "tool output",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalNativeTextActionMode provides { _, _ -> null }) {
                    TextSelectionHost {
                        val currentRegistry = LocalActiveTextSelectionRegistry.current
                        SideEffect { registry = currentRegistry }
                        Column(Modifier.width(350.dp)) {
                            LumaSelectionContainer { Text("alpha beta gamma") }
                            ProcessGroup(listOf(item), initiallyExpanded = true, initiallyOpenItem = item.id)
                        }
                    }
                }
            }
        }
        rule.onNodeWithText("alpha beta gamma").performTouchInput { longClick(Offset(12f, 12f)) }
        rule.runOnIdle { assertTrue(requireNotNull(registry).hasActiveSelection) }
        val output = rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
        output.performTouchInput { click(center) }
        rule.mainClock.advanceTimeBy(850L)
        rule.waitForIdle()
        rule.runOnIdle { assertFalse(requireNotNull(registry).hasActiveSelection) }
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()

        output.performTouchInput { click(center) }
        rule.mainClock.advanceTimeBy(850L)
        rule.waitForIdle()
        rule.onAllNodesWithTag("process-tool-detail-card", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test
    fun singleTapBodyProtectsDoubleTapLongPressSelectionAndChildButtons() {
        val viewer = RecordingViewerActions()
        val grepItem = ConversationItem(
            id = "guard-grep",
            role = "tool",
            text = "Config.kt",
            input = """{"pattern":"TIMEOUT","path":"/project/src/Config.kt","line":12}""",
            detail = (1..24).joinToString("\n") { "$it: alpha beta line_$it" },
            kind = "tool",
            toolName = "Grep",
            outcome = "succeeded",
        )
        val readA = contentBlockReadFixture("guard-read-a", "Message.kt", 10)
        val readB = contentBlockReadFixture("guard-read-b", "Theme.kt", 32)
        val editItem = contentBlockEditFixture.first()
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalProcessViewerActions provides viewer) {
                    Box(Modifier.width(350.dp)) {
                        ProcessGroup(
                            listOf(grepItem, readA, readB, editItem),
                            cli = "OpenCode",
                            initiallyExpanded = true,
                            initiallyOpenItem = grepItem.id,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        val outputNode = rule.onNodeWithTag("process-tool-output", useUnmergedTree = true)
        outputNode.performTouchInput { doubleClick(topCenter + Offset(0f, 16f)) }
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()

        val layouts = mutableListOf<TextLayoutResult>()
        outputNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val wordPos = layouts.single().getBoundingBox(5).center
        outputNode.performTouchInput { longClick(wordPos) }
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()

        outputNode.performTouchInput { click(topCenter + Offset(0f, 16f)) }
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()

        rule.onNodeWithText("显示全部 24 行", useUnmergedTree = true).assertIsDisplayed().performClick()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()
        rule.onNodeWithText("line_24", substring = true, useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("process-open-file", useUnmergedTree = true).assertIsDisplayed().performClick()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        assertEquals(1, viewer.openedFiles.size)
        rule.onNodeWithTag("process-tool-detail-card", useUnmergedTree = true).assertExists()

        rule.onNodeWithText("Config.kt", useUnmergedTree = true).performClick()
        rule.waitForIdle()

        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "展开批量读取")).performClick()
        rule.waitForIdle()
        rule.onNode(hasText("Theme.kt") and isSelectable()).performClick()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        rule.onNode(hasText("Theme.kt") and isSelectable()).assertIsSelected()
        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "收起批量读取")).assertExists()

        rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "收起批量读取")).performClick()
        rule.waitForIdle()

        rule.onNodeWithText("edit", useUnmergedTree = true).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("process-edit-open-file", useUnmergedTree = true).performClick()
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        assertEquals(2, viewer.openedFiles.size)
        assertTrue(viewer.openedFiles.last().diffOverlay.orEmpty().contains("@@ "))
        rule.onNodeWithTag("process-edit-detail-card", useUnmergedTree = true).assertExists()
    }

    @Test
    fun foldShowAllAndCollapseAnimatesHeightSmoothlyWithSpringFrames() {
        val mediumOutput = (1..32).joinToString("\n") { "spring_fold_line_$it" }
        val item = ConversationItem(
            id = "spring-fold-cmd",
            role = "tool",
            text = "echo fold",
            input = "echo fold",
            detail = mediumOutput,
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.mainClock.autoAdvance = false
        rule.setContent {
            MaterialTheme {
                Column(Modifier.width(350.dp)) {
                    ProcessGroup(
                        listOf(item),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = item.id,
                    )
                    Text("fold-anchor")
                }
            }
        }
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()

        val anchor = rule.onNodeWithText("fold-anchor")
        val foldedTop = anchor.fetchSemanticsNode().boundsInRoot.top

        rule.onNodeWithText("显示全部 32 行", useUnmergedTree = true).performClick()
        val expandTops = mutableListOf<Float>()
        var prevExpandTop = foldedTop
        repeat(24) {
            rule.mainClock.advanceTimeBy(16L)
            rule.waitForIdle()
            val curTop = anchor.fetchSemanticsNode().boundsInRoot.top
            assertTrue("fold expand must move monotonically downward: $prevExpandTop -> $curTop", curTop >= prevExpandTop - 0.5f)
            expandTops += curTop
            prevExpandTop = curTop
        }
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        val expandedTop = anchor.fetchSemanticsNode().boundsInRoot.top
        assertTrue("fold expand must grow height: folded=$foldedTop expanded=$expandedTop", expandedTop > foldedTop + 40f)
        assertTrue(
            "fold expand must animate through intermediate spring heights: $expandTops -> $expandedTop",
            expandTops.any { it > foldedTop + 4f && it < expandedTop - 4f },
        )

        rule.onNodeWithText("收起", useUnmergedTree = true).performClick()
        repeat(4) {
            rule.mainClock.advanceTimeBy(16L)
            rule.waitForIdle()
        }
        val midCollapseTop = anchor.fetchSemanticsNode().boundsInRoot.top
        assertTrue("mid-collapse should have started shrinking: mid=$midCollapseTop expanded=$expandedTop", midCollapseTop < expandedTop - 2f)
        rule.onNodeWithText("显示全部 32 行", useUnmergedTree = true).performClick()
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        assertEquals("mid-collapse reversal must settle cleanly back to expanded height", expandedTop, anchor.fetchSemanticsNode().boundsInRoot.top, 1.5f)
        rule.onNodeWithText("spring_fold_line_32", substring = true, useUnmergedTree = true).assertExists()

        rule.onNodeWithText("收起", useUnmergedTree = true).performClick()
        val collapseTops = mutableListOf<Float>()
        var prevCollapseTop = expandedTop
        repeat(24) {
            rule.mainClock.advanceTimeBy(16L)
            rule.waitForIdle()
            val curTop = anchor.fetchSemanticsNode().boundsInRoot.top
            assertTrue("fold collapse must move monotonically upward: $prevCollapseTop -> $curTop", curTop <= prevCollapseTop + 0.5f)
            collapseTops += curTop
            prevCollapseTop = curTop
        }
        rule.mainClock.advanceTimeBy(500L)
        rule.waitForIdle()
        val settledTop = anchor.fetchSemanticsNode().boundsInRoot.top
        assertTrue(
            "fold collapse must animate through intermediate spring heights: $collapseTops -> $settledTop",
            collapseTops.any { it < expandedTop - 4f && it > foldedTop + 4f },
        )
        assertEquals(foldedTop, settledTop, 1.5f)
    }

    @Test
    fun taskPlanManualExpansionSurvivesProcessGroupCollapseAndReexpand() {
        val tool = ConversationItem(
            id = "tp-tool-1",
            role = "tool",
            text = "ls",
            input = "ls",
            detail = "ok",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        val plan = TaskPlan(
            entries = listOf(
                TaskPlanEntry("Audit step alpha", TaskPlanEntryStatus.Completed),
                TaskPlanEntry("Audit step beta", TaskPlanEntryStatus.Completed),
            ),
            turnOrdinal = 1,
            source = "codex",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(350.dp)) {
                    ProcessGroup(
                        entries = listOf(tool),
                        cli = "Codex",
                        taskPlan = plan,
                        taskPlanRunning = false,
                        initiallyExpanded = true,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Audit step alpha", substring = true, useUnmergedTree = true).assertDoesNotExist()

        rule.onNodeWithText("执行计划", substring = true, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Audit step alpha", substring = true, useUnmergedTree = true).assertIsDisplayed()

        rule.onNodeWithText("1 步", useUnmergedTree = true).performClick()
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        rule.onNodeWithText("Audit step alpha", substring = true, useUnmergedTree = true).assertDoesNotExist()

        rule.onNodeWithText("1 步", useUnmergedTree = true).performClick()
        rule.mainClock.advanceTimeBy(600L)
        rule.waitForIdle()
        rule.onNodeWithText("Audit step alpha", substring = true, useUnmergedTree = true).assertIsDisplayed()
    }
}
