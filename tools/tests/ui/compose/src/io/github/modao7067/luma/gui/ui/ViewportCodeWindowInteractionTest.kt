package io.github.modao7067.luma.gui.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.FilePreview
import io.github.modao7067.luma.gui.session.FilePreviewKind
import kotlinx.coroutines.runBlocking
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
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h852dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ViewportCodeWindowInteractionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun codeBlockSoftWrapOnlyMountsVisibleWindowAndUpdatesOnScroll() {
        val code = (0 until 320).joinToString("\n") { idx -> "val item$idx = \"marker_$idx\"" }
        lateinit var vScroll: androidx.compose.foundation.ScrollState
        rule.setContent {
            MaterialTheme {
                vScroll = rememberScrollState()
                Box(Modifier.width(360.dp)) {
                    CodeBlock(code = code, language = "kotlin", bodyVerticalScrollState = vScroll, softWrap = true)
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("marker_0", substring = true).assertExists()
        rule.onAllNodesWithText("marker_319", substring = true).assertCountEquals(0)

        rule.runOnIdle { runBlocking { vScroll.scrollTo(vScroll.maxValue) } }
        rule.waitForIdle()
        rule.onNodeWithText("marker_319", substring = true).assertExists()
        rule.onAllNodesWithText("marker_0", substring = true).assertCountEquals(0)
    }

    @Test fun codeBlockNoWrapOnlyMountsVisibleWindowAndSupportsHorizontalScroll() {
        val code = (0 until 240).joinToString("\n") { idx ->
            val tag = idx.toString().padStart(3, '0')
            "val wide$tag = \"nowrap_marker_$tag\" + \"${"segment_".repeat(70)}\""
        }
        lateinit var vScroll: androidx.compose.foundation.ScrollState
        lateinit var hScroll: androidx.compose.foundation.ScrollState
        rule.setContent {
            MaterialTheme {
                vScroll = rememberScrollState()
                hScroll = rememberScrollState()
                Box(Modifier.width(320.dp)) {
                    CodeBlock(code = code, language = "kotlin", bodyVerticalScrollState = vScroll, bodyHorizontalScrollState = hScroll, softWrap = false)
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("nowrap_marker_000", substring = true).assertExists()
        rule.onAllNodesWithText("nowrap_marker_239", substring = true).assertCountEquals(0)
        rule.runOnIdle { assertTrue("wide no-wrap code must allow horizontal scroll", hScroll.maxValue > 0) }

        rule.runOnIdle { runBlocking { vScroll.scrollTo(vScroll.maxValue) } }
        rule.waitForIdle()
        rule.onNodeWithText("nowrap_marker_239", substring = true).assertExists()
        rule.onAllNodesWithText("nowrap_marker_000", substring = true).assertCountEquals(0)
    }

    @Test fun processMergedToolCardCullsOffscreenOutputWhenTopInputIsVisible() {
        val input = (0 until 180).joinToString("\n") { idx -> "echo input_marker_${idx.toString().padStart(3, '0')}" }
        val output = (0 until 180).joinToString("\n") { idx -> "output_marker_${idx.toString().padStart(3, '0')}" }
        val item = ConversationItem(
            id = "long-tool",
            role = "tool",
            text = input,
            input = input,
            detail = output,
            kind = "commandExecution",
            outcome = "succeeded",
        )
        rule.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    ProcessGroup(
                        listOf(item),
                        cli = "Codex",
                        initiallyExpanded = true,
                        initiallyOpenItem = item.id,
                        previewDetailFraction = 1f,
                        previewGroupFraction = 1f,
                    )
                }
            }
        }
        rule.waitForIdle()
        assertTrue(rule.onAllNodesWithText("input_marker_000", substring = true).fetchSemanticsNodes().isNotEmpty())
        rule.onAllNodesWithText("output_marker_179", substring = true).assertCountEquals(0)
    }

    @Test fun readAndDiffCardsCullOffscreenCodeChunks() {
        val readItem = contentBlockReadFixture("long-read-window", "Engine.kt").copy(
            input = """{"path":"/project/src/Engine.kt","offset":1,"limit":120}""",
            detail = (1..120).joinToString("\n") { idx ->
                val tag = idx.toString().padStart(3, '0')
                "$idx: val readLine$tag = \"read_marker_$tag\""
            },
        )
        val diffItem = contentBlockEditFixture.first().copy(
            detail = buildString {
                appendLine("@@ -1,110 +1,110 @@")
                repeat(110) { idx ->
                    val tag = idx.toString().padStart(3, '0')
                    appendLine("+val diffLine$tag = \"diff_marker_$tag\"")
                }
            },
        )
        val hugeReadItem = contentBlockReadFixture("huge-read-window", "Massive.kt").copy(
            input = """{"path":"/project/src/Massive.kt","offset":1,"limit":260}""",
            detail = (1..260).joinToString("\n") { idx ->
                val tag = idx.toString().padStart(3, '0')
                "$idx: val hugeLine$tag = \"huge_marker_$tag\""
            },
        )
        rule.setContent {
            MaterialTheme {
                Column(Modifier.width(360.dp).verticalScroll(rememberScrollState())) {
                    ProcessGroup(
                        listOf(readItem),
                        cli = "OpenCode",
                        initiallyExpanded = true,
                        initiallyOpenItem = readItem.id,
                        previewDetailFraction = 1f,
                        previewGroupFraction = 1f,
                    )
                    ProcessEditCardGroup(
                        entries = listOf(diffItem),
                        cli = "OpenCode",
                        entryState = rememberSaveableStateHolder(),
                        initiallyOpenItem = diffItem.id,
                        previewDetailClosing = false,
                        previewDetailFraction = 1f,
                    )
                    ProcessGroup(
                        listOf(hugeReadItem),
                        cli = "OpenCode",
                        initiallyExpanded = true,
                        initiallyOpenItem = hugeReadItem.id,
                        previewDetailFraction = 1f,
                        previewGroupFraction = 1f,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("read_marker_001", substring = true).assertExists()
        rule.onAllNodesWithText("read_marker_017", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("read_marker_120", substring = true).assertCountEquals(0)
        rule.onNodeWithText("diff_marker_000", substring = true).assertExists()
        rule.onAllNodesWithText("diff_marker_016", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("diff_marker_109", substring = true).assertCountEquals(0)
        rule.onNodeWithText("huge_marker_001", substring = true).assertExists()
        rule.onAllNodesWithText("huge_marker_017", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("huge_marker_260", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("显示全部 260 行", useUnmergedTree = true).assertCountEquals(0)

        rule.onNodeWithText("显示全部 120 行").performScrollTo().performClick()
        rule.waitForIdle()
        val readChunk0 = rule.onNodeWithText("read_marker_001", substring = true).fetchSemanticsNode().boundsInRoot
        val readChunk1 = rule.onNodeWithText("read_marker_017", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "read chunks must stay contiguous (chunk0Bottom=${readChunk0.bottom}, chunk1Top=${readChunk1.top})",
            readChunk1.top <= readChunk0.bottom + 2f,
        )
        rule.onNodeWithText("收起").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onAllNodesWithText("read_marker_017", substring = true).assertCountEquals(0)

        rule.onNodeWithText("显示全部 110 行").performScrollTo().performClick()
        rule.waitForIdle()
        val diffChunk0 = rule.onNodeWithText("diff_marker_000", substring = true).fetchSemanticsNode().boundsInRoot
        val diffChunk1 = rule.onNodeWithText("diff_marker_016", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "diff chunks must stay contiguous (chunk0Bottom=${diffChunk0.bottom}, chunk1Top=${diffChunk1.top})",
            diffChunk1.top <= diffChunk0.bottom + 2f,
        )
    }

    @Test fun windowedDiffHunkViewCullsOffscreenChunksInScrollContainer() {
        val diffLines = List(220) { idx ->
            val tag = idx.toString().padStart(3, '0')
            DiffLine(DiffLineKind.ADDITION, null, idx + 1, "val diffLine$tag = \"window_diff_$tag\"")
        }
        lateinit var vScroll: androidx.compose.foundation.ScrollState
        rule.setContent {
            MaterialTheme {
                val colors = MaterialTheme.colorScheme
                val codeStyle = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = terminalFont(),
                    lineHeight = 19.sp,
                )
                val gutterStyle = codeStyle.copy(color = colors.onSurfaceVariant)
                val measurer = rememberTextMeasurer(cacheSize = 256)
                vScroll = rememberScrollState()
                val hScroll = rememberScrollState()
                var viewportH by remember { mutableFloatStateOf(0f) }
                Box(Modifier.width(360.dp).height(260.dp).onSizeChanged { viewportH = it.height.toFloat() }) {
                    Column(Modifier.verticalScroll(vScroll)) {
                        ViewportDiffHunkView(
                            diffLines = diffLines,
                            language = "kotlin",
                            colors = colors,
                            codeStyle = codeStyle,
                            gutterNumStyle = gutterStyle,
                            gutterWidthDp = 56.dp,
                            gutterDefaultBg = colors.surfaceVariant,
                            borderColor = colors.outlineVariant,
                            addGutterBg = Color(0x283FB950),
                            addRowBg = Color(0x1E3FB950),
                            addBarColor = Color(0xFF3FB950),
                            delGutterBg = Color(0x28F85149),
                            delRowBg = Color(0x1EF85149),
                            delBarColor = Color(0xFFF85149),
                            vPad = 6.dp,
                            hScroll = hScroll,
                            minCodeContentWidthPx = 0,
                            viewportTopPx = { vScroll.value.toFloat() },
                            viewportHeightPx = { viewportH },
                            gutterMeasurer = measurer,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        val diffChunk0 = rule.onNodeWithText("window_diff_000", substring = true).fetchSemanticsNode().boundsInRoot
        val diffChunk1 = rule.onNodeWithText("window_diff_016", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "windowed diff chunks must stay contiguous (chunk0Bottom=${diffChunk0.bottom}, chunk1Top=${diffChunk1.top})",
            diffChunk1.top <= diffChunk0.bottom + 2f,
        )
        rule.onAllNodesWithText("window_diff_219", substring = true).assertCountEquals(0)

        rule.runOnIdle { runBlocking { vScroll.scrollTo(vScroll.maxValue) } }
        rule.waitForIdle()
        rule.onNodeWithText("window_diff_219", substring = true).assertExists()
        rule.onAllNodesWithText("window_diff_000", substring = true).assertCountEquals(0)
    }

    @Test fun filePreviewCodeViewerOnlyMountsVisibleWindowAndStaysContiguousOnScroll() {
        val code = (1..360).joinToString("\n") { idx ->
            val tag = idx.toString().padStart(3, '0')
            "fun line$tag() = \"file_marker_$tag\""
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Viewer.kt",
                        text = code,
                        displayPath = "src/Viewer.kt",
                        kind = FilePreviewKind.TEXT,
                    ),
                    previewActions,
                    initialWrapLines = false,
                    initialFontDeltaSp = 0,
                )
            }
        }
        rule.waitForIdle()
        val firstChunkBounds = rule.onNodeWithText("file_marker_001", substring = true).fetchSemanticsNode().boundsInRoot
        val secondChunkBounds = rule.onNodeWithText("file_marker_025", substring = true).fetchSemanticsNode().boundsInRoot
        val expectedGutterPx = with(rule.density) { codeGutterWidthDp(360, VIEWER_CODE_BASE_SP).toPx() }
        assertTrue(
            "code content must leave space for line-number gutter (left=${firstChunkBounds.left}, gutter=$expectedGutterPx)",
            firstChunkBounds.left >= expectedGutterPx,
        )
        assertTrue(
            "adjacent chunks must not leave a blank vertical gap (firstBottom=${firstChunkBounds.bottom}, secondTop=${secondChunkBounds.top})",
            secondChunkBounds.top <= firstChunkBounds.bottom + 2f,
        )
        rule.onAllNodesWithText("file_marker_360", substring = true).assertCountEquals(0)

        rule.onNodeWithTag("file-preview-scroll").performScrollToIndex(14)
        rule.waitForIdle()
        rule.onNodeWithText("file_marker_360", substring = true).assertExists()
        rule.onAllNodesWithText("file_marker_001", substring = true).assertCountEquals(0)
        rule.onAllNodes(
            hasAnyAncestor(hasTestTag("code-file-viewer")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
            useUnmergedTree = true,
        )
            .fetchSemanticsNodes()
            .let { nodes ->
                assertTrue("windowed file viewer should keep mounted text nodes bounded (actual=${nodes.size})", nodes.size <= 12)
            }
    }

    @Test fun filePreviewCodeViewerWrapModeKeepsChunksContiguousAndCullsOffscreen() {
        val code = (1..360).joinToString("\n") { idx ->
            val tag = idx.toString().padStart(3, '0')
            if (idx == 1) {
                "fun wide$tag() = \"${"wrap segment ".repeat(60)}wrap_marker_$tag\""
            } else {
                "fun line$tag() = \"wrap_marker_$tag\""
            }
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Wrapped.kt",
                        text = code,
                        displayPath = "src/Wrapped.kt",
                        kind = FilePreviewKind.TEXT,
                    ),
                    previewActions,
                    initialWrapLines = true,
                    initialFontDeltaSp = 0,
                )
            }
        }
        rule.waitForIdle()
        val viewerBounds = rule.onNodeWithTag("code-file-viewer").fetchSemanticsNode().boundsInRoot
        val firstNode = rule.onNodeWithText("wrap_marker_001", substring = true)
        val firstBounds = firstNode.fetchSemanticsNode().boundsInRoot
        val secondBounds = rule.onNodeWithText("wrap_marker_025", substring = true).fetchSemanticsNode().boundsInRoot
        val layouts = mutableListOf<TextLayoutResult>()
        firstNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.first()
        assertTrue("wrapped chunk must enable softWrap", layout.layoutInput.softWrap)
        assertTrue("wrapped chunk must have bounded width", layout.layoutInput.constraints.hasBoundedWidth)
        assertTrue(
            "wrapped chunk maxWidth must stay inside code area minus gutter (maxWidth=${layout.layoutInput.constraints.maxWidth}, viewerWidth=${viewerBounds.width})",
            layout.layoutInput.constraints.maxWidth in 1 until viewerBounds.width.toInt(),
        )
        rule.onAllNodes(
            hasAnyAncestor(hasTestTag("code-file-viewer")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange),
            useUnmergedTree = true,
        ).assertCountEquals(0)
        assertTrue(
            "wrapped code must fit within viewer width (right=${firstBounds.right}, viewerRight=${viewerBounds.right})",
            firstBounds.right <= viewerBounds.right + 2f,
        )
        assertTrue(
            "adjacent wrapped chunks must not leave a blank vertical gap (firstBottom=${firstBounds.bottom}, secondTop=${secondBounds.top})",
            secondBounds.top <= firstBounds.bottom + 2f,
        )
        rule.onAllNodesWithText("wrap_marker_360", substring = true).assertCountEquals(0)

        rule.onNodeWithTag("file-preview-scroll").performScrollToIndex(14)
        rule.waitForIdle()
        rule.onNodeWithText("wrap_marker_360", substring = true).assertExists()
        rule.onAllNodesWithText("wrap_marker_001", substring = true).assertCountEquals(0)
    }

    @Test fun filePreviewCodeViewerFocusLineHonorsStartLineNumberAndGutterWidth() {
        val code = (1..360).joinToString("\n") { idx ->
            val tag = idx.toString().padStart(3, '0')
            "val entry$tag = \"focus_line_$tag\""
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Windowed.kt",
                        text = code,
                        displayPath = "src/Windowed.kt",
                        kind = FilePreviewKind.TEXT,
                        startLineNumber = 1_000,
                        focusLine = 1_200,
                        focusEndLine = 1_204,
                    ),
                    previewActions,
                    initialWrapLines = true,
                    initialFontDeltaSp = 0,
                )
            }
        }
        rule.waitForIdle()
        val targetBounds = rule.onNodeWithText("focus_line_201", substring = true).fetchSemanticsNode().boundsInRoot
        val fourDigitGutterPx = with(rule.density) { codeGutterWidthDp(1_359, VIEWER_CODE_BASE_SP).toPx() }
        val twoDigitGutterPx = with(rule.density) { codeGutterWidthDp(99, VIEWER_CODE_BASE_SP).toPx() }
        assertTrue("4-digit gutter must be wider than 2-digit gutter", fourDigitGutterPx > twoDigitGutterPx)
        assertTrue(
            "code content must clear 4-digit line-number gutter (left=${targetBounds.left}, gutter=$fourDigitGutterPx)",
            targetBounds.left >= fourDigitGutterPx,
        )
        rule.onAllNodesWithText("focus_line_001", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("focus_line_360", substring = true).assertCountEquals(0)
    }

    @Test fun markdownDocumentCardSourceModeCullsOffscreenLinesInScrollContainer() {
        val markdownSource = buildString {
            appendLine("# Heading")
            repeat(280) { idx ->
                appendLine("Paragraph line md_marker_$idx with `code_$idx`.")
            }
        }
        lateinit var scroll: androidx.compose.foundation.ScrollState
        rule.setContent {
            MaterialTheme {
                scroll = rememberScrollState()
                Box(Modifier.width(360.dp).height(320.dp)) {
                    Column(Modifier.verticalScroll(scroll)) {
                        MarkdownDocumentCard(
                            code = markdownSource,
                            language = "markdown",
                            initiallyExpanded = true,
                            initiallyShowSource = true,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("md_marker_0", substring = true).assertExists()
        rule.onAllNodesWithText("md_marker_279", substring = true).assertCountEquals(0)

        rule.runOnIdle { runBlocking { scroll.scrollTo(scroll.maxValue) } }
        rule.waitForIdle()
        rule.onNodeWithText("md_marker_279", substring = true).assertExists()
    }

    @Test fun expandedLongToolCardProgressivelyHighlightsOnlyViewportChunks() {
        val longScript = (0 until 160).joinToString("\n") { idx ->
            val tag = idx.toString().padStart(3, '0')
            "echo \"tool_line_$tag\" --flag-$tag"
        }
        val item = ConversationItem(
            id = "long-bash",
            role = "tool",
            text = "long script",
            input = longScript,
            detail = "ok",
            kind = "commandExecution",
            outcome = "succeeded",
        )
        lateinit var scroll: androidx.compose.foundation.ScrollState
        rule.setContent {
            MaterialTheme {
                scroll = rememberScrollState()
                Box(Modifier.width(360.dp).height(300.dp)) {
                    Column(Modifier.verticalScroll(scroll)) {
                        ProcessGroup(
                            listOf(item),
                            cli = "Codex",
                            initiallyExpanded = true,
                            initiallyOpenItem = item.id,
                            previewDetailFraction = 1f,
                            previewGroupFraction = 1f,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("显示全部 160 行").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithText("tool_line_000", substring = true).assertExists()
        rule.onAllNodesWithText("tool_line_159", substring = true).assertCountEquals(0)
        rule.waitUntil(5_000) {
            val layouts = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText("tool_line_000", substring = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            layouts.firstOrNull()?.layoutInput?.text?.spanStyles?.isNotEmpty() == true
        }

        rule.runOnIdle { runBlocking { scroll.scrollTo(scroll.maxValue) } }
        rule.waitForIdle()
        rule.onNodeWithText("tool_line_159", substring = true).assertExists()
        rule.onAllNodesWithText("tool_line_000", substring = true).assertCountEquals(0)
        rule.waitUntil(5_000) {
            val layouts = mutableListOf<TextLayoutResult>()
            rule.onNodeWithText("tool_line_159", substring = true)
                .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            layouts.firstOrNull()?.layoutInput?.text?.spanStyles?.isNotEmpty() == true
        }
    }
}
