package io.github.modao7067.luma.gui.ui

import android.app.Application
import android.content.Context
import android.view.ActionMode
import android.view.KeyEvent
import android.view.MenuInflater
import android.view.View
import android.widget.PopupMenu
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.session.CockpitActions
import io.github.modao7067.luma.gui.session.FilePreview
import io.github.modao7067.luma.gui.session.FilePreviewKind
import io.github.modao7067.luma.gui.session.MediaResource
import java.util.concurrent.Executor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h852dp", shadows = [SelectionMagnifierShadow::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class FilePreviewInteractionTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var app: Context

    @Before
    fun resetViewerPrefs() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences(VIEWER_PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        setLumaHapticsEnabled(app, true)
    }

    @Test
    fun moreMenuOpensStandaloneFontSizeBarWithIntegerStepsDetentsAndPersistence() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        val source = MediaResource("apps/gui/src/Engine.kt", "Engine.kt", "text/x-kotlin", "s1", "/work")
        val preview = FilePreview(
            path = "Engine.kt",
            text = "fun main() {\n    println(\"ready\")\n}",
            sourceResource = source,
            displayPath = "apps/gui/src/Engine.kt",
            kind = FilePreviewKind.TEXT,
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                    Box(Modifier.fillMaxSize()) {
                        FilePreviewScreen(preview, previewActions)
                    }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("Engine.kt").assertIsDisplayed()
        rule.onNodeWithText("apps/gui/src/Engine.kt").assertIsDisplayed()
        rule.onNodeWithText("复制全文").assertDoesNotExist()
        rule.onNodeWithText("用其他应用打开").assertDoesNotExist()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("自动换行").assertIsDisplayed()
        rule.onNodeWithText("字号").assertIsDisplayed()
        rule.onNodeWithText("14sp").assertIsDisplayed()
        rule.onNodeWithText("复制全文").assertIsDisplayed()
        rule.onNodeWithText("保存原文件").assertIsDisplayed()
        rule.onNodeWithText("用其他应用打开").assertIsDisplayed()

        haptics.clear()
        rule.onNodeWithText("字号").performClick()
        rule.waitForIdle()
        val barBounds = rule.onNodeWithTag("viewer-font-size-bar").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val barWidthDp = with(rule.density) { barBounds.width.toDp() }
        assertTrue("Font size bar should be full width (>=300dp), got $barWidthDp", barWidthDp >= 300.dp)
        rule.onNodeWithTag("viewer-font-slider").assertIsDisplayed()
        rule.onNodeWithTag("viewer-font-size-value").assertDoesNotExist()
        rule.onNodeWithTag("viewer-font-reset").assertDoesNotExist()
        rule.onNodeWithTag("viewer-font-close").assertDoesNotExist()
        rule.onNodeWithTag("viewer-font-decrease").assertDoesNotExist()
        rule.onNodeWithTag("viewer-font-increase").assertDoesNotExist()
        rule.onNodeWithText("默认").assertDoesNotExist()

        haptics.clear()
        rule.onNodeWithTag("viewer-font-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(-1f) }
        rule.waitForIdle()
        assertEquals(-1, ViewerFontSizePrefs.readDeltaSp(app))
        assertEquals(listOf(HapticFeedbackType.SegmentFrequentTick), haptics)

        haptics.clear()
        rule.onNodeWithTag("viewer-font-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(-6f) }
        rule.waitForIdle()
        assertEquals(-6, ViewerFontSizePrefs.readDeltaSp(app))
        assertEquals(listOf(HapticFeedbackType.SegmentTick), haptics)

        haptics.clear()
        rule.onNodeWithTag("viewer-font-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(3f) }
        rule.waitForIdle()
        assertEquals(3, ViewerFontSizePrefs.readDeltaSp(app))
        assertEquals(listOf(HapticFeedbackType.SegmentTick), haptics)

        haptics.clear()
        rule.onNodeWithTag("viewer-font-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        rule.waitForIdle()
        assertEquals(0, ViewerFontSizePrefs.readDeltaSp(app))
        assertEquals(listOf(HapticFeedbackType.SegmentTick), haptics)

        rule.onNodeWithTag("viewer-font-slider").performSemanticsAction(SemanticsActions.SetProgress) { it(-2f) }
        rule.waitForIdle()
        assertEquals(-2, ViewerFontSizePrefs.readDeltaSp(app))

        rule.onNodeWithTag("viewer-font-size-bar").performTouchInput {
            click(Offset(4f, centerY))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-font-size-bar").assertIsDisplayed()
        assertEquals(-2, ViewerFontSizePrefs.readDeltaSp(app))

        rule.onNodeWithTag("viewer-font-bar-scrim").performTouchInput {
            click(Offset(centerX, bottom - 40f))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-font-size-bar").assertDoesNotExist()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("12sp").assertIsDisplayed()
    }

    @Test
    fun wrapLinesTogglePersistsAndUpdatesMenuState() {
        val longLine = "val banner = \"" + "segment_".repeat(40) + "\""
        val preview = FilePreview(
            path = "Wide.kt",
            text = "$longLine\nval done = true",
            displayPath = "src/Wide.kt",
            kind = FilePreviewKind.TEXT,
        )
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(preview, previewActions)
            }
        }
        rule.waitForIdle()
        assertFalse(ViewerFontSizePrefs.readWrapLines(app))

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("关").assertIsDisplayed()
        rule.onNodeWithText("自动换行").performClick()
        rule.waitForIdle()
        assertTrue(ViewerFontSizePrefs.readWrapLines(app))
        rule.onNodeWithText("val done = true", substring = true).assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("开").assertIsDisplayed()
    }

    @Test
    fun markdownSwitchesBetweenRenderedPreviewAndSourceWithWrapControl() {
        val md = "# 标题文档\n\n正文段落内容与 `inlineCode` 示例。"
        val source = MediaResource("docs/README.md", "README.md", "text/markdown", "s1", "/work")
        val preview = FilePreview(
            path = "README.md",
            text = md,
            sourceResource = source,
            displayPath = "docs/README.md",
            kind = FilePreviewKind.MARKDOWN,
        )
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(preview, previewActions)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("标题文档").assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("查看源码").assertIsDisplayed()
        rule.onNodeWithText("16sp").assertIsDisplayed()
        rule.onNodeWithText("自动换行").assertDoesNotExist()

        rule.onNodeWithText("查看源码").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("# 标题文档", substring = true).assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("渲染预览").assertIsDisplayed()
        rule.onNodeWithText("自动换行").assertIsDisplayed()
        rule.onNodeWithText("14sp").assertIsDisplayed()

        rule.onNodeWithText("自动换行").performClick()
        rule.waitForIdle()
        assertTrue(ViewerFontSizePrefs.readWrapLines(app))
        rule.onNodeWithText("# 标题文档", substring = true).assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("渲染预览").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("标题文档").assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("字号").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-font-slider").performTouchInput {
            swipe(
                start = Offset(centerX, centerY),
                end = Offset(right + 40f, centerY),
            )
        }
        rule.waitForIdle()
        assertEquals(3, ViewerFontSizePrefs.readDeltaSp(app))

        rule.onNodeWithTag("viewer-font-bar-scrim").performTouchInput {
            click(Offset(centerX, bottom - 40f))
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-font-size-bar").assertDoesNotExist()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("19sp").assertIsDisplayed()
    }

    @Test
    fun errorStateSupportsRetryAndExternalOpenAndTruncatedShowsBanner() {
        var retries = 0
        val externalCalls = mutableListOf<MediaResource>()
        val source = MediaResource("logs/app.log", "app.log", "text/plain", "s1", "/work")
        val actions = object : CockpitActions by previewActions {
            override fun retryPreview() {
                retries++
            }
            override suspend fun openMediaExternally(resource: MediaResource) {
                externalCalls += resource
            }
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "app.log",
                        text = "",
                        sourceResource = source,
                        displayPath = "logs/app.log",
                        kind = FilePreviewKind.TEXT,
                        error = "无法读取：权限不足",
                    ),
                    actions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-error-state").assertIsDisplayed()
        rule.onNodeWithText("无法读取：权限不足").assertIsDisplayed()
        rule.onNodeWithText("重试").assertIsEnabled().performClick()
        rule.onNodeWithText("用其他应用打开").assertIsEnabled().performClick()
        rule.runOnIdle {
            assertEquals(1, retries)
            assertEquals(listOf(source), externalCalls)
        }
    }

    @Test
    fun truncatedPreviewShowsSizeBannerAndExternalOpen() {
        val source = MediaResource("logs/huge.log", "huge.log", "text/plain", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "huge.log",
                        text = "line 1\nline 2\nline 3",
                        sourceResource = source,
                        displayPath = "logs/huge.log",
                        kind = FilePreviewKind.TEXT,
                        truncated = true,
                        totalBytes = 1_048_576L,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-truncated-banner").assertIsDisplayed()
        rule.onNodeWithText("1.0 MB", substring = true).assertIsDisplayed()
        rule.onNodeWithText("目标行未加载", substring = true).assertDoesNotExist()
        rule.onNodeWithText("用其他应用打开").assertIsDisplayed()
    }

    @Test
    fun truncatedPreviewShowsTargetLineUnloadedBannerWhenFocusLineUnloaded() {
        val source = MediaResource("https://example.test/logs/huge.log", "huge.log", "text/plain", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "huge.log",
                        text = "line 1\nline 2\nline 3",
                        sourceResource = source,
                        displayPath = "https://example.test/logs/huge.log",
                        kind = FilePreviewKind.TEXT,
                        truncated = true,
                        totalBytes = 70L * 1024 * 1024,
                        focusLineUnloaded = true,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-truncated-banner").assertIsDisplayed()
        rule.onNodeWithText("70.0 MB", substring = true).assertIsDisplayed()
        rule.onNodeWithText("目标行未加载", substring = true).assertIsDisplayed()
        rule.onNodeWithText("用其他应用打开").assertIsDisplayed()
    }

    @Test
    fun multiFileDiffRendersPerFileHeadersCountsAndSupportsWrapToggle() {
        val diff = """
            diff --git a/src/Alpha.kt b/src/Alpha.kt
            --- a/src/Alpha.kt
            +++ b/src/Alpha.kt
            @@ -1,3 +1,4 @@
             fun alpha() {
            -    println("old")
            +    println("new")
            +    println("extra")
             }
            diff --git a/pkg/Beta.kt b/pkg/Beta.kt
            --- a/pkg/Beta.kt
            +++ b/pkg/Beta.kt
            @@ -1,2 +1,3 @@
             fun beta() {
            +    println("beta_added")
             }
        """.trimIndent()
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "工作区 Diff",
                        text = diff,
                        displayPath = "/work",
                        kind = FilePreviewKind.DIFF,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("diff-document-view").assertIsDisplayed()
        val header0Bounds = rule.onNodeWithTag("diff-file-header-0").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val screenWidthPx = with(rule.density) { 393.dp.toPx() }
        assertTrue("Multi-file diff header should start at left edge (left=${header0Bounds.left})", header0Bounds.left <= 1f)
        assertTrue("Multi-file diff header should span full width (width=${header0Bounds.width}, screen=$screenWidthPx)", header0Bounds.width >= screenWidthPx - 2f)
        rule.onNodeWithTag("diff-file-header-1").assertIsDisplayed()
        rule.onNodeWithText("Alpha.kt").assertIsDisplayed()
        rule.onNodeWithText("Beta.kt").assertIsDisplayed()
        rule.onNodeWithText("+2").assertIsDisplayed()
        rule.onNodeWithText("-1").assertIsDisplayed()
        rule.onNodeWithText("+1").assertIsDisplayed()
        rule.onNodeWithText("beta_added", substring = true).assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制补丁").assertIsDisplayed()
        rule.onNodeWithText("自动换行").performClick()
        rule.waitForIdle()
        assertTrue(ViewerFontSizePrefs.readWrapLines(app))
        rule.onNodeWithText("beta_added", substring = true).assertIsDisplayed()
    }

    @Test
    fun markdownDiffRendersDiffDocumentViewWithDiffMoreMenuAndEdgeToEdgeLayout() {
        val diff = """
            --- a/docs/GUIDE.md
            +++ b/docs/GUIDE.md
            @@ -1,3 +1,4 @@
             # 指南标题
            -旧说明段落
            +新说明段落
            +## 新增小节
        """.trimIndent()
        val preview = FilePreview(
            path = "GUIDE.md",
            text = diff,
            sourceResource = MediaResource("docs/GUIDE.md", "GUIDE.md", "text/markdown", "s1", "/work"),
            displayPath = "docs/GUIDE.md",
            kind = FilePreviewKind.DIFF,
        )
        assertFalse(filePreviewIsMarkdown(preview))
        assertTrue(filePreviewIsDiff(preview))
        assertFalse(
            filePreviewIsMarkdown(
                FilePreview(
                    path = "NOTES.md",
                    text = diff,
                    displayPath = "NOTES.md",
                    kind = FilePreviewKind.DIFF,
                ),
            ),
        )
        assertFalse(
            filePreviewIsMarkdown(
                FilePreview(
                    path = "changes.md.patch",
                    text = diff,
                    displayPath = "changes.md.patch",
                    kind = FilePreviewKind.TEXT,
                ),
            ),
        )

        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(preview, previewActions)
            }
        }
        rule.waitForIdle()
        val diffBounds = rule.onNodeWithTag("diff-document-view").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val screenWidthPx = with(rule.density) { 393.dp.toPx() }
        assertTrue("Single-file diff should start at left edge (left=${diffBounds.left})", diffBounds.left <= 1f)
        assertTrue("Single-file diff should span full width (width=${diffBounds.width}, screen=$screenWidthPx)", diffBounds.width >= screenWidthPx - 2f)
        rule.onNodeWithTag("diff-file-header-0").assertDoesNotExist()
        rule.onAllNodesWithText("GUIDE.md").assertCountEquals(1)
        rule.onNodeWithText("## 新增小节", substring = true).assertIsDisplayed()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("查看源码").assertDoesNotExist()
        rule.onNodeWithText("渲染预览").assertDoesNotExist()
        rule.onNodeWithText("自动换行").assertIsDisplayed()
        rule.onNodeWithText("字号").assertIsDisplayed()
        rule.onNodeWithText("14sp").assertIsDisplayed()
        rule.onNodeWithText("复制补丁").assertIsDisplayed()
    }

    @Test
    fun focusLineAutoScrollsTargetIntoVisibleWindow() {
        val code = (1..240).joinToString("\n") { line ->
            val tag = line.toString().padStart(3, '0')
            "val entry$tag = \"focus_target_$tag\""
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "LongFile.kt",
                        text = code,
                        displayPath = "src/LongFile.kt",
                        kind = FilePreviewKind.TEXT,
                        focusLine = 150,
                        focusEndLine = 154,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("focus_target_150", substring = true).assertExists()
        rule.onAllNodesWithText("focus_target_001", substring = true).assertCountEquals(0)
    }

    @Test
    fun hugeTenThousandLineFileRendersAndScrollsWithoutConstraintsCrashInNoWrapAndWrapModes() {
        val hugeCode = (1..10_000).joinToString("\n") { line ->
            val tag = line.toString().padStart(5, '0')
            "val hugeEntry$tag = \"huge_line_marker_$tag\""
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Huge10k.kt",
                        text = hugeCode,
                        displayPath = "src/Huge10k.kt",
                        kind = FilePreviewKind.TEXT,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        val viewerBounds = rule.onNodeWithTag("code-file-viewer").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val screenWidthPx = with(rule.density) { 393.dp.toPx() }
        assertTrue("Code viewer should start at left edge (left=${viewerBounds.left})", viewerBounds.left <= 1f)
        assertTrue("Code viewer should span full width (width=${viewerBounds.width}, screen=$screenWidthPx)", viewerBounds.width >= screenWidthPx - 2f)
        rule.onNodeWithText("huge_line_marker_00001", substring = true).assertExists()
        rule.onAllNodesWithText("huge_line_marker_10000", substring = true).assertCountEquals(0)

        rule.onNodeWithTag("file-preview-scroll").performTouchInput { swipeUp() }
        rule.waitForIdle()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("自动换行").performClick()
        rule.waitForIdle()
        assertTrue(ViewerFontSizePrefs.readWrapLines(app))

        rule.onNodeWithTag("file-preview-scroll").performTouchInput { swipeUp() }
        rule.waitForIdle()
        rule.onNodeWithTag("code-file-viewer").assertIsDisplayed()
    }

    @Test
    fun hugeTenThousandLineFileFocusesDeepLineWithoutConstraintsCrash() {
        val hugeCode = (1..10_000).joinToString("\n") { line ->
            val tag = line.toString().padStart(5, '0')
            "fun fn$tag() = \"deep_marker_$tag\""
        }
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Deep10k.kt",
                        text = hugeCode,
                        displayPath = "src/Deep10k.kt",
                        kind = FilePreviewKind.TEXT,
                        focusLine = 8_500,
                        focusEndLine = 8_504,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("deep_marker_08500", substring = true).assertExists()
        rule.onAllNodesWithText("deep_marker_00001", substring = true).assertCountEquals(0)
    }

    @Test
    fun fullFileInlineDiffOverlayRendersFullContextAndInlineRedGreenChanges() {
        val fullCode = (1..120).joinToString("\n") { idx ->
            val tag = idx.toString().padStart(3, '0')
            when (idx) {
                60 -> "    val updatedMode = \"inline_diff_added_line\""
                61 -> "    val secondAdded = true"
                else -> "    val contextLine$tag = \"full_context_$tag\""
            }
        }
        val diffOverlay = """
            --- a/src/Overlay.kt
            +++ b/src/Overlay.kt
            @@ -59,3 +59,4 @@
                 val contextLine059 = "full_context_059"
            -    val obsoleteMode = "inline_diff_removed_line"
            +    val updatedMode = "inline_diff_added_line"
            +    val secondAdded = true
                 val contextLine062 = "full_context_062"
        """.trimIndent()
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Overlay.kt",
                        text = fullCode,
                        sourceResource = MediaResource("src/Overlay.kt", "Overlay.kt", "text/x-kotlin", "s1", "/work"),
                        displayPath = "src/Overlay.kt",
                        kind = FilePreviewKind.TEXT,
                        diffOverlay = diffOverlay,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        val overlayBounds = rule.onNodeWithTag("full-file-inline-diff-view").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val screenWidthPx = with(rule.density) { 393.dp.toPx() }
        assertTrue("Full-file inline diff should start at left edge (left=${overlayBounds.left})", overlayBounds.left <= 1f)
        assertTrue("Full-file inline diff should span full width (width=${overlayBounds.width}, screen=$screenWidthPx)", overlayBounds.width >= screenWidthPx - 2f)

        rule.onNodeWithText("full_context_058", substring = true).assertExists()
        rule.onNodeWithText("inline_diff_removed_line", substring = true).assertExists()
        rule.onNodeWithText("inline_diff_added_line", substring = true).assertExists()
        rule.onNodeWithText("full_context_063", substring = true).assertExists()
        rule.onAllNodesWithText("full_context_001", substring = true).assertCountEquals(0)
    }

    @Test
    fun markdownWithDiffOverlayDefaultsToFullFileInlineDiffAndAllowsRenderedPreviewToggle() {
        val fullMarkdown = "# 发布说明\n\n第一段保留内容。\n\n新段落内容。\n"
        val diffOverlay = listOf(
            "--- a/docs/NOTES.md",
            "+++ b/docs/NOTES.md",
            "@@ -1,5 +1,5 @@",
            " # 发布说明",
            " ",
            " 第一段保留内容。",
            " ",
            "-旧段落内容。",
            "+新段落内容。",
        ).joinToString("\n")
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "NOTES.md",
                        text = fullMarkdown,
                        sourceResource = MediaResource("docs/NOTES.md", "NOTES.md", "text/markdown", "s1", "/work"),
                        displayPath = "docs/NOTES.md",
                        kind = FilePreviewKind.MARKDOWN,
                        diffOverlay = diffOverlay,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("full-file-inline-diff-view").assertIsDisplayed()
        rule.onNodeWithText("旧段落内容。", substring = true).assertExists()
        rule.onNodeWithText("新段落内容。", substring = true).assertExists()
        rule.onNodeWithText("第一段保留内容。", substring = true).assertExists()

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("渲染预览").assertIsDisplayed()
        rule.onNodeWithText("自动换行").assertIsDisplayed()
        rule.onNodeWithText("复制全文").assertIsDisplayed()
        rule.onNodeWithText("保存原文件").assertIsDisplayed()
        rule.onNodeWithText("用其他应用打开").assertIsDisplayed()

        rule.onNodeWithText("渲染预览").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("full-file-inline-diff-view").assertDoesNotExist()
        rule.onNodeWithText("发布说明").assertIsDisplayed()
    }

    @Test
    fun unreadableFileWithDiffOverlayRendersErrorRetryAndFallbackDiffHunks() {
        var retries = 0
        val actions = object : CockpitActions by previewActions {
            override fun retryPreview() {
                retries++
            }
        }
        val diffOverlay = """
            --- a/src/Deleted.kt
            +++ b/src/Deleted.kt
            @@ -1,2 +1,2 @@
            -val deletedBefore = 1
            +val deletedAfter = 2
        """.trimIndent()
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "Deleted.kt",
                        text = "",
                        sourceResource = MediaResource("src/Deleted.kt", "Deleted.kt", "text/x-kotlin", "s1", "/work"),
                        displayPath = "src/Deleted.kt",
                        kind = FilePreviewKind.TEXT,
                        error = "无法读取：文件不存在",
                        diffOverlay = diffOverlay,
                    ),
                    actions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("viewer-error-state").assertIsDisplayed()
        rule.onNodeWithTag("diff-document-view").assertIsDisplayed()
        rule.onNodeWithText("deletedBefore", substring = true).assertExists()
        rule.onNodeWithText("deletedAfter", substring = true).assertExists()
        rule.onNodeWithText("重试").performClick()
        rule.runOnIdle { assertEquals(1, retries) }
    }

    @Test
    fun settingsHapticsToggleDoesNotVibrateWhenTurningOffAndTicksOnceWhenTurningOn() {
        val haptics = mutableListOf<HapticFeedbackType>()
        val recordingHaptic = object : HapticFeedback {
            override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) {
                haptics += hapticFeedbackType
            }
        }
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalHapticFeedback provides recordingHaptic) {
                    SettingsScreen(
                        enabledClis = setOf("Codex"),
                        onToggleCli = { _, _ -> },
                        onDismiss = {},
                        environment = "root",
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-back").assertIsDisplayed()
        rule.onNodeWithText("震动反馈").assertIsDisplayed()
        assertTrue(isLumaHapticsEnabled(app))

        haptics.clear()
        rule.onNodeWithText("震动反馈").performClick()
        rule.waitForIdle()
        assertFalse(isLumaHapticsEnabled(app))
        assertTrue("Turning haptics OFF must not fire any haptic tick: $haptics", haptics.isEmpty())

        haptics.clear()
        rule.onNodeWithText("震动反馈").performClick()
        rule.waitForIdle()
        assertTrue(isLumaHapticsEnabled(app))
        assertEquals(listOf(HapticFeedbackType.TextHandleMove), haptics)
    }

    @Test
    fun truncatedPreviewUsesLoadedContentCopyLabelAndSnackbarFeedback() {
        var copied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                copied = annotatedString
            }
            override fun getText(): AnnotatedString? = copied
        }
        val snippet = "line 1\nline 2\nline 3"
        val source = MediaResource("logs/huge.log", "huge.log", "text/plain", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "huge.log",
                            text = snippet,
                            sourceResource = source,
                            displayPath = "logs/huge.log",
                            kind = FilePreviewKind.TEXT,
                            truncated = true,
                            totalBytes = 68_157_440L,
                        ),
                        previewActions,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制已加载内容").assertIsDisplayed()
        rule.onNodeWithText("复制全文").assertDoesNotExist()

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("复制已加载内容").performClick()
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeBy(300L)
            rule.waitForIdle()
            assertEquals(snippet, copied?.text)
            rule.onNodeWithText("已复制已加载内容").assertIsDisplayed()
            rule.onNodeWithText("已复制全文").assertDoesNotExist()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun truncatedDiffPreviewUsesLoadedPatchCopyLabelAndSnackbarFeedback() {
        var copied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                copied = annotatedString
            }
            override fun getText(): AnnotatedString? = copied
        }
        val patch = "--- a/src/App.kt\n+++ b/src/App.kt\n@@ -1,1 +1,1 @@\n-old\n+new"
        val source = MediaResource("changes.diff", "changes.diff", "text/x-diff", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "changes.diff",
                            text = patch,
                            sourceResource = source,
                            displayPath = "changes.diff",
                            kind = FilePreviewKind.DIFF,
                            truncated = true,
                            totalBytes = 2_097_152L,
                        ),
                        previewActions,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制已加载补丁").assertIsDisplayed()
        rule.onNodeWithText("复制补丁").assertDoesNotExist()
        rule.onNodeWithText("复制已加载内容").assertDoesNotExist()

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("复制已加载补丁").performClick()
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeBy(300L)
            rule.waitForIdle()
            assertEquals(patch, copied?.text)
            rule.onNodeWithText("已复制已加载补丁").assertIsDisplayed()
            rule.onNodeWithText("已复制补丁").assertDoesNotExist()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun nonTruncatedDiffPreviewKeepsPatchCopyLabelAndSnackbarFeedback() {
        var copied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                copied = annotatedString
            }
            override fun getText(): AnnotatedString? = copied
        }
        val patch = "--- a/src/App.kt\n+++ b/src/App.kt\n@@ -1,1 +1,1 @@\n-old\n+new"
        val source = MediaResource("changes.diff", "changes.diff", "text/x-diff", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "changes.diff",
                            text = patch,
                            sourceResource = source,
                            displayPath = "changes.diff",
                            kind = FilePreviewKind.DIFF,
                            truncated = false,
                            totalBytes = patch.toByteArray(Charsets.UTF_8).size.toLong(),
                        ),
                        previewActions,
                    )
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制补丁").assertIsDisplayed()
        rule.onNodeWithText("复制已加载补丁").assertDoesNotExist()

        rule.mainClock.autoAdvance = false
        try {
            rule.onNodeWithText("复制补丁").performClick()
            rule.mainClock.advanceTimeByFrame()
            rule.mainClock.advanceTimeBy(300L)
            rule.waitForIdle()
            assertEquals(patch, copied?.text)
            rule.onNodeWithText("已复制补丁").assertIsDisplayed()
            rule.onNodeWithText("已复制已加载补丁").assertDoesNotExist()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test
    fun emptyZeroByteFilePreviewShowsEmptyStateAndKeepsSourceActions() {
        val source = MediaResource("docs/empty.txt", "empty.txt", "text/plain", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(
                    FilePreview(
                        path = "empty.txt",
                        text = "",
                        sourceResource = source,
                        displayPath = "docs/empty.txt",
                        kind = FilePreviewKind.TEXT,
                        truncated = false,
                        totalBytes = 0L,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitForIdle()
        rule.onNodeWithText("文件为空。").assertIsDisplayed()
        rule.onNodeWithTag("viewer-error-state").assertDoesNotExist()
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("保存原文件").assertIsDisplayed()
        rule.onNodeWithText("用其他应用打开").assertIsDisplayed()
    }

    @Test
    fun longMarkdownPreviewLazilyComposesTopLevelBlocksPreservesOrderLinksAndFullCopy() {
        var copied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                copied = annotatedString
            }
            override fun getText(): AnnotatedString? = copied
        }
        val previewedResources = mutableListOf<MediaResource>()
        val actions = object : CockpitActions by previewActions {
            override fun previewResource(resource: MediaResource) {
                previewedResources += resource
            }
        }
        val longMarkdown = buildString {
            appendLine("# 长文档架构说明")
            appendLine()
            appendLine("开篇摘要段落 md_top_marker 参考设计[^note1] 与 [顶部入口](src/TopEntry.kt)。")
            appendLine()
            for (i in 1..40) {
                val tag = i.toString().padStart(3, '0')
                appendLine("## 第 $tag 节")
                appendLine()
                appendLine("第 $tag 节正文段落 md_para_$tag，用于验证独立预览按顶层块懒加载并保持完整滚动顺序。")
                appendLine()
                if (i % 10 == 0) {
                    appendLine("| 阶段 | 状态 |")
                    appendLine("| --- | --- |")
                    appendLine("| md_mid_table_$tag | ready_$tag |")
                    appendLine()
                }
                if (i % 10 == 5) {
                    appendLine("```kotlin")
                    appendLine("val midCode$tag = \"md_mid_code_$tag\"")
                    appendLine("```")
                    appendLine()
                }
            }
            appendLine("## 尾部结论章节")
            appendLine()
            appendLine("| 指标 | 数值 |")
            appendLine("| --- | --- |")
            appendLine("| md_tail_table_key | md_tail_table_val |")
            appendLine()
            appendLine("```kotlin")
            appendLine("fun tailCheck() = \"md_tail_code_marker\"")
            appendLine("```")
            appendLine()
            appendLine("尾部收束段落 md_tail_marker 参见[^note2] 与 [尾部目标文件](docs/TailTarget.kt)。")
            appendLine()
            appendLine("[^note1]: 首个脚注说明 md_footnote_one")
            appendLine("[^note2]: 尾部脚注说明 md_footnote_two")
        }
        val source = MediaResource("docs/LONG_GUIDE.md", "LONG_GUIDE.md", "text/markdown", "s1", "/work")
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "LONG_GUIDE.md",
                            text = longMarkdown,
                            sourceResource = source,
                            displayPath = "docs/LONG_GUIDE.md",
                            kind = FilePreviewKind.MARKDOWN,
                            sessionId = "s1",
                            cwd = "/work",
                        ),
                        actions,
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("长文档架构说明").fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
        rule.onNodeWithText("长文档架构说明").assertIsDisplayed()
        rule.onNodeWithText("md_top_marker", substring = true).assertIsDisplayed()
        rule.onAllNodesWithText("尾部结论章节", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("md_tail_table_key", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("md_tail_code_marker", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("md_tail_marker", substring = true).assertCountEquals(0)
        rule.onAllNodesWithText("md_footnote_two", substring = true).assertCountEquals(0)

        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制全文").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(longMarkdown, copied?.text)

        rule.onNodeWithTag("file-preview-scroll").performScrollToNode(hasText("md_mid_code_025", substring = true))
        rule.waitForIdle()
        rule.onNodeWithText("md_mid_code_025", substring = true).assertExists()
        rule.onAllNodesWithText("长文档架构说明").assertCountEquals(0)

        rule.onNodeWithTag("file-preview-scroll").performScrollToNode(hasText("md_footnote_two", substring = true))
        rule.waitForIdle()
        val tailHeadingBounds = rule.onNodeWithText("尾部结论章节").fetchSemanticsNode().boundsInRoot
        val tailTableBounds = rule.onNodeWithText("md_tail_table_key", substring = true).fetchSemanticsNode().boundsInRoot
        val tailCodeBounds = rule.onNodeWithText("md_tail_code_marker", substring = true).fetchSemanticsNode().boundsInRoot
        val tailParaNode = rule.onNodeWithText("md_tail_marker", substring = true)
        val tailParaBounds = tailParaNode.fetchSemanticsNode().boundsInRoot
        val footnoteOneBounds = rule.onNodeWithText("md_footnote_one", substring = true).fetchSemanticsNode().boundsInRoot
        val footnoteTwoBounds = rule.onNodeWithText("md_footnote_two", substring = true).fetchSemanticsNode().boundsInRoot
        assertTrue(
            "tail blocks must stay ordered: heading=${tailHeadingBounds.top} table=${tailTableBounds.top} code=${tailCodeBounds.top} para=${tailParaBounds.top} fn1=${footnoteOneBounds.top} fn2=${footnoteTwoBounds.top}",
            tailHeadingBounds.top < tailTableBounds.top &&
                tailTableBounds.top < tailCodeBounds.top &&
                tailCodeBounds.top < tailParaBounds.top &&
                tailParaBounds.top < footnoteOneBounds.top &&
                footnoteOneBounds.top < footnoteTwoBounds.top,
        )
        rule.onAllNodesWithText("长文档架构说明").assertCountEquals(0)

        val layouts = mutableListOf<TextLayoutResult>()
        tailParaNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.first()
        val linkIndex = layout.layoutInput.text.text.indexOf("尾部目标文件")
        assertTrue("tail file link text must be present", linkIndex >= 0)
        val linkCenter = layout.getBoundingBox(linkIndex + 2).center
        tailParaNode.performTouchInput { click(linkCenter) }
        rule.waitForIdle()
        assertEquals(listOf("docs/TailTarget.kt"), previewedResources.map { it.source })
        assertEquals("s1", previewedResources.single().sessionId)
        assertEquals("/work", previewedResources.single().cwd)
    }

    private class RecordingActionMode(
        private val context: Context,
        val callback: ActionMode.Callback2,
    ) : ActionMode() {
        private val contents = PopupMenu(context, View(context)).menu
        var finished = false
        override fun getMenu() = contents
        fun choose(id: Int) { check(callback.onActionItemClicked(this, contents.findItem(id))) }
        override fun finish() { finished = true; callback.onDestroyActionMode(this) }
        override fun invalidate() { callback.onPrepareActionMode(this, contents) }
        override fun invalidateContentRect() {}
        override fun getMenuInflater() = MenuInflater(context)
        override fun setTitle(title: CharSequence?) {}
        override fun setTitle(resId: Int) {}
        override fun setSubtitle(subtitle: CharSequence?) {}
        override fun setSubtitle(resId: Int) {}
        override fun setCustomView(view: View?) {}
        override fun getTitle(): CharSequence = ""
        override fun getSubtitle(): CharSequence = ""
        override fun getCustomView(): View? = null
    }

    private class RecordingTextToolbar(
        private val delegate: TextToolbar,
    ) : TextToolbar {
        var showCount = 0
        var lastCopyRequested: (() -> Unit)? = null
        var lastSelectAllRequested: (() -> Unit)? = null

        override val status: TextToolbarStatus
            get() = delegate.status

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
        ) {
            showCount++
            lastCopyRequested = onCopyRequested
            lastSelectAllRequested = onSelectAllRequested
            delegate.showMenu(rect, onCopyRequested, onPasteRequested, onCutRequested, onSelectAllRequested)
        }

        override fun showMenu(
            rect: Rect,
            onCopyRequested: (() -> Unit)?,
            onPasteRequested: (() -> Unit)?,
            onCutRequested: (() -> Unit)?,
            onSelectAllRequested: (() -> Unit)?,
            onAutofillRequested: (() -> Unit)?,
        ) {
            showCount++
            lastCopyRequested = onCopyRequested
            lastSelectAllRequested = onSelectAllRequested
            delegate.showMenu(rect, onCopyRequested, onPasteRequested, onCutRequested, onSelectAllRequested, onAutofillRequested)
        }

        override fun hide() {
            delegate.hide()
        }
    }

    @Composable
    private fun SelectionTestHost(
        onMode: (RecordingActionMode) -> Unit,
        onToolbar: ((RecordingTextToolbar) -> Unit)? = null,
        content: @Composable () -> Unit,
    ) {
        val latestOnMode by rememberUpdatedState(onMode)
        val catalog = remember {
            ProcessTextCatalog(app, Executor { it.run() }, registerPackageReceiver = false)
        }
        val factory: (View, ActionMode.Callback2) -> ActionMode? = remember {
            { view, callback ->
                RecordingActionMode(view.context, callback).also {
                    latestOnMode(it)
                    callback.onCreateActionMode(it, it.menu)
                }
            }
        }
        CompositionLocalProvider(
            LocalNativeTextActionMode provides factory,
            LocalProcessTextCatalog provides catalog,
        ) {
            MaterialTheme {
                TextSelectionHost {
                    if (onToolbar != null) {
                        val delegate = LocalTextToolbar.current
                        val recorder = remember(delegate) { RecordingTextToolbar(delegate) }
                        SideEffect { onToolbar(recorder) }
                        CompositionLocalProvider(LocalTextToolbar provides recorder) {
                            content()
                        }
                    } else {
                        content()
                    }
                }
            }
        }
    }

    private fun longPressWordInNode(node: SemanticsNodeInteraction, target: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val layout = layouts.first()
        val start = layout.layoutInput.text.text.indexOf(target)
        assertTrue("target '$target' must exist in text", start >= 0)
        val charIndex = (start + target.length / 2).coerceAtMost(layout.layoutInput.text.length - 1)
        val position = layout.getBoundingBox(charIndex).center
        node.performTouchInput { longClick(position) }
        rule.waitForIdle()
    }

    @Test
    fun shortMarkdownPreviewSuppressesSelectAllAndKeepsLocalAndFullCopy() {
        val systemClipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        systemClipboard.clearPrimaryClip()
        var fullCopied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                fullCopied = annotatedString
            }
            override fun getText(): AnnotatedString? = fullCopied
        }
        var activeMode: RecordingActionMode? = null
        var recorder: RecordingTextToolbar? = null
        val shortMarkdown = "# 短文标题\n\nalpha beta gamma"
        val source = MediaResource("docs/SHORT.md", "SHORT.md", "text/markdown", "s1", "/work")
        rule.setContent {
            SelectionTestHost(
                onMode = { activeMode = it },
                onToolbar = { recorder = it },
            ) {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "SHORT.md",
                            text = shortMarkdown,
                            sourceResource = source,
                            displayPath = "docs/SHORT.md",
                            kind = FilePreviewKind.MARKDOWN,
                            sessionId = "s1",
                            cwd = "/work",
                        ),
                        previewActions,
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("alpha beta gamma").fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
        longPressWordInNode(rule.onNodeWithText("alpha beta gamma"), "beta")
        rule.runOnIdle {
            val toolbar = requireNotNull(recorder)
            val mode = requireNotNull(activeMode)
            assertTrue(toolbar.showCount > 0)
            assertNotNull(toolbar.lastCopyRequested)
            assertNull(toolbar.lastSelectAllRequested)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            assertNull(mode.menu.findItem(android.R.id.selectAll))
            mode.choose(android.R.id.copy)
            assertEquals("beta", systemClipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制全文").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(shortMarkdown, fullCopied?.text)
    }

    @Test
    fun longMarkdownPreviewSuppressesSelectAllBlocksSelectAllKeysAndKeepsFullCopy() {
        val systemClipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        systemClipboard.clearPrimaryClip()
        var fullCopied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                fullCopied = annotatedString
            }
            override fun getText(): AnnotatedString? = fullCopied
        }
        var activeMode: RecordingActionMode? = null
        var hostView: View? = null
        val longMarkdown = buildString {
            appendLine("# 长文档选区验证")
            appendLine()
            appendLine("alpha beta gamma")
            appendLine()
            for (i in 1..40) {
                val tag = i.toString().padStart(3, '0')
                appendLine("## 第 $tag 节")
                appendLine()
                appendLine("第 $tag 节正文段落 tail_marker_$tag。")
                appendLine()
            }
        }
        val source = MediaResource("docs/LONG_SELECT.md", "LONG_SELECT.md", "text/markdown", "s1", "/work")
        rule.setContent {
            SelectionTestHost(onMode = { activeMode = it }) {
                hostView = LocalView.current
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "LONG_SELECT.md",
                            text = longMarkdown,
                            sourceResource = source,
                            displayPath = "docs/LONG_SELECT.md",
                            kind = FilePreviewKind.MARKDOWN,
                            sessionId = "s1",
                            cwd = "/work",
                        ),
                        previewActions,
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("alpha beta gamma").fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("tail_marker_040", substring = true).assertCountEquals(0)
        longPressWordInNode(rule.onNodeWithText("alpha beta gamma"), "beta")
        rule.runOnIdle {
            val mode = requireNotNull(activeMode)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            assertNull(mode.menu.findItem(android.R.id.selectAll))
            val ctrlADown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_CTRL_ON)
            val metaADown = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_META_ON)
            assertTrue(requireNotNull(hostView).dispatchKeyEvent(ctrlADown))
            assertTrue(requireNotNull(hostView).dispatchKeyEvent(metaADown))
            mode.choose(android.R.id.copy)
            assertEquals("beta", systemClipboard.primaryClip!!.getItemAt(0).text.toString())
        }
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制全文").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(longMarkdown, fullCopied?.text)
        assertTrue(fullCopied!!.text.contains("tail_marker_040"))
    }

    @Test
    fun longMarkdownCodeFenceSuppressesSelectAllInBothWrapModes() {
        val systemClipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        var activeMode: RecordingActionMode? = null
        val code = buildString {
            appendLine("beta()")
            repeat(180) { appendLine("val marker_$it = $it") }
        }
        rule.setContent {
            SelectionTestHost(onMode = { activeMode = it }) {
                FilePreviewScreen(
                    FilePreview(path = "CODE.md", text = "```kotlin\n" + code + "```\n", kind = FilePreviewKind.MARKDOWN),
                    previewActions,
                )
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("beta()", substring = true).fetchSemanticsNodes().isNotEmpty()
        }

        fun checkLocalCopy() {
            rule.onAllNodesWithText("marker_179", substring = true).assertCountEquals(0)
            longPressWordInNode(rule.onNodeWithText("beta()", substring = true), "beta")
            rule.runOnIdle {
                val mode = requireNotNull(activeMode)
                assertFalse(mode.finished)
                assertNull(mode.menu.findItem(android.R.id.selectAll))
                assertNotNull(mode.menu.findItem(android.R.id.copy))
                mode.choose(android.R.id.copy)
                assertEquals("beta", systemClipboard.primaryClip!!.getItemAt(0).text.toString())
            }
        }

        checkLocalCopy()
        rule.onNodeWithContentDescription("自动换行").performClick()
        rule.onNodeWithContentDescription("不换行").assertIsDisplayed()
        checkLocalCopy()
        rule.onNodeWithContentDescription("复制").performClick()
        rule.runOnIdle { assertEquals(code.trimEnd('\n'), systemClipboard.primaryClip!!.getItemAt(0).text.toString()) }
    }

    @Test
    fun shortMarkdownCodeFenceKeepsSelectAll() {
        var activeMode: RecordingActionMode? = null
        rule.setContent {
            SelectionTestHost(onMode = { activeMode = it }) {
                FilePreviewScreen(
                    FilePreview(
                        path = "CODE.md",
                        text = "```kotlin\nprintln(\"alpha beta gamma\")\n```\n",
                        kind = FilePreviewKind.MARKDOWN,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("alpha beta gamma", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        longPressWordInNode(rule.onNodeWithText("alpha beta gamma", substring = true), "beta")
        rule.runOnIdle {
            val mode = requireNotNull(activeMode)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.selectAll))
        }
    }

    @Test
    fun codePreviewSuppressesSelectAllAndKeepsLocalAndFullCopy() {
        val systemClipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        systemClipboard.clearPrimaryClip()
        var fullCopied: AnnotatedString? = null
        val clipboard = object : ClipboardManager {
            override fun setText(annotatedString: AnnotatedString) {
                fullCopied = annotatedString
            }
            override fun getText(): AnnotatedString? = fullCopied
        }
        var activeMode: RecordingActionMode? = null
        var recorder: RecordingTextToolbar? = null
        val longCode = buildString {
            appendLine("val first = alpha beta")
            for (i in 2..120) {
                appendLine("val line$i = $i")
            }
        }
        val source = MediaResource("src/LongCode.kt", "LongCode.kt", "text/x-kotlin", "s1", "/work")
        rule.setContent {
            SelectionTestHost(
                onMode = { activeMode = it },
                onToolbar = { recorder = it },
            ) {
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    FilePreviewScreen(
                        FilePreview(
                            path = "LongCode.kt",
                            text = longCode,
                            sourceResource = source,
                            displayPath = "src/LongCode.kt",
                            kind = FilePreviewKind.TEXT,
                        ),
                        previewActions,
                    )
                }
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("val first = alpha beta", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
        rule.onAllNodesWithText("val line120 = 120", substring = true).assertCountEquals(0)
        longPressWordInNode(rule.onNodeWithText("val first = alpha beta", substring = true), "val")
        rule.runOnIdle {
            val toolbar = requireNotNull(recorder)
            val mode = requireNotNull(activeMode)
            assertTrue(toolbar.showCount > 0)
            assertNotNull(toolbar.lastCopyRequested)
            assertNull(toolbar.lastSelectAllRequested)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            assertNull(mode.menu.findItem(android.R.id.selectAll))
            mode.choose(android.R.id.copy)
            val localCopied = systemClipboard.primaryClip!!.getItemAt(0).text.toString()
            assertEquals("val", localCopied)
            assertTrue(localCopied != longCode)
        }
        rule.onNodeWithTag("file-preview-more").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("复制全文").assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(longCode, fullCopied?.text)
    }

    @Test
    fun unifiedDiffPreviewSuppressesSelectAllAndKeepsLocalCopy() {
        val systemClipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        systemClipboard.clearPrimaryClip()
        var activeMode: RecordingActionMode? = null
        var recorder: RecordingTextToolbar? = null
        val diffText = """
            diff --git a/src/Sample.kt b/src/Sample.kt
            --- a/src/Sample.kt
            +++ b/src/Sample.kt
            @@ -1,2 +1,2 @@
            -val prev = alpha beta
            +val next = gamma delta
        """.trimIndent()
        rule.setContent {
            SelectionTestHost(
                onMode = { activeMode = it },
                onToolbar = { recorder = it },
            ) {
                FilePreviewScreen(
                    FilePreview(
                        path = "Sample.diff",
                        text = diffText,
                        sourceResource = MediaResource("src/Sample.diff", "Sample.diff", "text/x-diff", "s1", "/work"),
                        displayPath = "src/Sample.diff",
                        kind = FilePreviewKind.DIFF,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("alpha beta", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
        longPressWordInNode(rule.onNodeWithText("alpha beta", substring = true), "-")
        rule.runOnIdle {
            val toolbar = requireNotNull(recorder)
            val mode = requireNotNull(activeMode)
            assertTrue(toolbar.showCount > 0)
            assertNotNull(toolbar.lastCopyRequested)
            assertNull(toolbar.lastSelectAllRequested)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            assertNull(mode.menu.findItem(android.R.id.selectAll))
            mode.choose(android.R.id.copy)
            val localCopied = systemClipboard.primaryClip!!.getItemAt(0).text.toString()
            assertEquals("-", localCopied)
            assertTrue(localCopied != diffText)
        }
    }

    @Test
    fun fullFileInlineDiffPreviewSuppressesSelectAllAndKeepsLocalCopy() {
        val systemClipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        systemClipboard.clearPrimaryClip()
        var activeMode: RecordingActionMode? = null
        var recorder: RecordingTextToolbar? = null
        val fullCode = "val first = alpha beta\nval second = gamma delta\nval third = epsilon zeta"
        val diffOverlay = """
            --- a/src/Overlay.kt
            +++ b/src/Overlay.kt
            @@ -1,3 +1,3 @@
            -val first = old value
            +val first = alpha beta
             val second = gamma delta
             val third = epsilon zeta
        """.trimIndent()
        rule.setContent {
            SelectionTestHost(
                onMode = { activeMode = it },
                onToolbar = { recorder = it },
            ) {
                FilePreviewScreen(
                    FilePreview(
                        path = "Overlay.kt",
                        text = fullCode,
                        sourceResource = MediaResource("src/Overlay.kt", "Overlay.kt", "text/x-kotlin", "s1", "/work"),
                        displayPath = "src/Overlay.kt",
                        kind = FilePreviewKind.TEXT,
                        diffOverlay = diffOverlay,
                    ),
                    previewActions,
                )
            }
        }
        rule.waitUntil(5_000) {
            rule.onAllNodesWithText("alpha beta", substring = true).fetchSemanticsNodes().isNotEmpty()
        }
        rule.waitForIdle()
        longPressWordInNode(rule.onNodeWithText("alpha beta", substring = true), "val")
        rule.runOnIdle {
            val toolbar = requireNotNull(recorder)
            val mode = requireNotNull(activeMode)
            assertTrue(toolbar.showCount > 0)
            assertNotNull(toolbar.lastCopyRequested)
            assertNull(toolbar.lastSelectAllRequested)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            assertNull(mode.menu.findItem(android.R.id.selectAll))
            mode.choose(android.R.id.copy)
            val localCopied = systemClipboard.primaryClip!!.getItemAt(0).text.toString()
            assertEquals("val", localCopied)
            assertTrue(localCopied != fullCode)
        }
    }

    @Test
    fun nonLazySelectionContainerKeepsSelectAllEnabled() {
        var activeMode: RecordingActionMode? = null
        var recorder: RecordingTextToolbar? = null
        rule.setContent {
            SelectionTestHost(
                onMode = { activeMode = it },
                onToolbar = { recorder = it },
            ) {
                LumaSelectionContainer {
                    Column(Modifier.fillMaxSize()) {
                        Text("alpha beta")
                        Text("gamma delta")
                    }
                }
            }
        }
        rule.waitForIdle()
        longPressWordInNode(rule.onNodeWithText("alpha beta"), "beta")
        rule.runOnIdle {
            val toolbar = requireNotNull(recorder)
            val mode = requireNotNull(activeMode)
            assertTrue(toolbar.showCount > 0)
            assertNotNull(toolbar.lastCopyRequested)
            assertNotNull(toolbar.lastSelectAllRequested)
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            assertNotNull(mode.menu.findItem(android.R.id.selectAll))
            assertTrue(isSelectAllKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_CTRL_ON))))
            assertTrue(isSelectAllKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_META_ON))))
            assertFalse(isSelectAllKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 0, KeyEvent.META_CTRL_ON))))
            assertFalse(isSelectAllKeyEvent(androidx.compose.ui.input.key.KeyEvent(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 0, KeyEvent.META_CTRL_ON))))
        }
    }

    @Test
    fun dotsPyPreviewShowsRunButtonAndHidesForPlainPython() {
        var ranPreview: FilePreview? = null
        val actions = object : CockpitActions by previewActions {
            override suspend fun runDotsPreview(preview: FilePreview) {
                ranPreview = preview
            }
        }
        val dotsPreview = FilePreview(
            path = "toy.dots.py",
            text = "import lumadots\nlumadots.run(lambda s, t: s.clear())\n",
            cwd = "/project",
            sourceResource = MediaResource("/project/toy.dots.py", "toy.dots.py", "text/x-python", "s1", "/project"),
            displayPath = "toy.dots.py",
            kind = FilePreviewKind.TEXT,
        )
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(dotsPreview, actions)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("file-preview-run-dots").assertIsDisplayed().performClick()
        rule.runOnIdle {
            assertEquals("toy.dots.py", ranPreview?.path)
        }
    }

    @Test
    fun plainPythonPreviewHidesRunButton() {
        val plainPreview = FilePreview(
            path = "helper.py",
            text = "print('hello')\n",
            cwd = "/project",
            sourceResource = MediaResource("/project/helper.py", "helper.py", "text/x-python", "s1", "/project"),
            displayPath = "helper.py",
            kind = FilePreviewKind.TEXT,
        )
        rule.setContent {
            MaterialTheme {
                FilePreviewScreen(plainPreview, previewActions)
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("file-preview-run-dots").assertDoesNotExist()
    }
}
