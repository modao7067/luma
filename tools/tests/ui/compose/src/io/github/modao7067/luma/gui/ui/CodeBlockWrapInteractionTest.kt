package io.github.modao7067.luma.gui.ui

import android.app.Application
import android.content.ClipData
import android.content.Context
import android.view.ActionMode
import android.view.MenuInflater
import android.view.View
import android.widget.PopupMenu
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager as ComposeClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.Executor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class CodeBlockWrapInteractionTest {
    @get:Rule val rule = createComposeRule()

    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private var copied: AnnotatedString? = null
    private val clipboard = object : ComposeClipboardManager {
        override fun setText(annotatedString: AnnotatedString) {
            copied = annotatedString
        }

        override fun getText() = copied
    }

    private fun codeLayoutOf(code: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(code, useUnmergedTree = true)
            .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single()
    }

    @Test fun defaultNoWrapTogglesToWrappedAndBackWhileKeepingCopyWorking() {
        val code = "val first = \"short\"\nval longPath = \"" + "segment/".repeat(45) + "File.kt\""
        lateinit var horizontal: ScrollState
        rule.setContent {
            MaterialTheme {
                horizontal = rememberScrollState()
                CompositionLocalProvider(LocalClipboardManager provides clipboard) {
                    Box(Modifier.width(240.dp)) {
                        CodeBlock(
                            code = code,
                            language = "kotlin",
                            bodyHorizontalScrollState = horizontal,
                        )
                    }
                }
            }
        }
        rule.waitForIdle()

        val wrapToggleBounds = rule.onNodeWithContentDescription("自动换行").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val copyBounds = rule.onNodeWithContentDescription("复制").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("wrap toggle must sit left of copy button", wrapToggleBounds.right <= copyBounds.left)
        assertFalse(codeLayoutOf(code).layoutInput.softWrap)
        rule.runOnIdle { assertTrue("no-wrap mode must expose horizontal scroll", horizontal.maxValue > 0) }

        rule.onNodeWithContentDescription("复制").performClick()
        assertEquals(code, copied?.text)

        copied = null
        rule.onNodeWithContentDescription("自动换行").performClick()
        rule.waitForIdle()

        rule.onNodeWithContentDescription("不换行").assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange), useUnmergedTree = true)
            .assertCountEquals(0)
        val wrappedLayout = codeLayoutOf(code)
        assertTrue(wrappedLayout.layoutInput.softWrap)
        assertTrue(wrappedLayout.layoutInput.constraints.maxWidth in 1 until Int.MAX_VALUE)
        rule.onNodeWithContentDescription("复制").performClick()
        assertEquals(code, copied?.text)

        copied = null
        rule.onNodeWithContentDescription("不换行").performClick()
        rule.waitForIdle()

        rule.onNodeWithContentDescription("自动换行").assertIsDisplayed()
        assertFalse(codeLayoutOf(code).layoutInput.softWrap)
        rule.runOnIdle { assertTrue("no-wrap mode must expose horizontal scroll", horizontal.maxValue > 0) }
        rule.onNodeWithContentDescription("复制").performClick()
        assertEquals(code, copied?.text)
    }

    @Test fun initialSoftWrapTrueStartsInWrappedAndTogglesToNoWrap() {
        val code = "val wide = \"" + "segment_".repeat(45) + "\""
        lateinit var horizontal: ScrollState
        rule.setContent {
            MaterialTheme {
                horizontal = rememberScrollState()
                Box(Modifier.width(240.dp)) {
                    CodeBlock(
                        code = code,
                        language = "kotlin",
                        bodyHorizontalScrollState = horizontal,
                        softWrap = true,
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithContentDescription("不换行").assertIsDisplayed()
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange), useUnmergedTree = true)
            .assertCountEquals(0)
        assertTrue(codeLayoutOf(code).layoutInput.softWrap)

        rule.onNodeWithContentDescription("不换行").performClick()
        rule.waitForIdle()

        rule.onNodeWithContentDescription("自动换行").assertIsDisplayed()
        assertFalse(codeLayoutOf(code).layoutInput.softWrap)
        rule.runOnIdle { assertTrue(horizontal.maxValue > 0) }
    }

    @Test fun manualWrapTogglePersistsAcrossLazyListDisposalAndNotifiesManualLayoutToggle() {
        val codeA = "val blockA = \"" + "alpha_".repeat(36) + "\""
        val codeB = "val blockB = \"" + "beta_".repeat(36) + "\""
        var manualToggleNotifications = 0
        lateinit var listState: androidx.compose.foundation.lazy.LazyListState
        rule.setContent {
            MaterialTheme {
                listState = rememberLazyListState()
                CompositionLocalProvider(
                    LocalManualLayoutToggle provides { manualToggleNotifications++ },
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.width(240.dp).height(220.dp),
                    ) {
                        item(key = "markdown-row") {
                            NativeMarkdown("```kotlin\n$codeA\n```\n\n```kotlin\n$codeB\n```")
                        }
                        items(16, key = { "spacer-$it" }) { idx ->
                            Box(Modifier.width(240.dp).height(180.dp)) {
                                Text("spacer_$idx")
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        rule.onAllNodesWithContentDescription("自动换行").assertCountEquals(2)
        assertFalse(codeLayoutOf(codeA).layoutInput.softWrap)
        assertFalse(codeLayoutOf(codeB).layoutInput.softWrap)

        rule.onAllNodesWithContentDescription("自动换行")[0].performClick()
        rule.waitForIdle()

        assertEquals(1, manualToggleNotifications)
        assertTrue(codeLayoutOf(codeA).layoutInput.softWrap)
        assertFalse(codeLayoutOf(codeB).layoutInput.softWrap)

        rule.runOnIdle { runBlocking { listState.scrollToItem(12) } }
        rule.waitForIdle()
        rule.onAllNodesWithText(codeA, useUnmergedTree = true).assertCountEquals(0)

        rule.runOnIdle { runBlocking { listState.scrollToItem(0) } }
        rule.waitForIdle()

        assertTrue(codeLayoutOf(codeA).layoutInput.softWrap)
        assertFalse(codeLayoutOf(codeB).layoutInput.softWrap)
        rule.onAllNodesWithContentDescription("不换行").assertCountEquals(1)
        rule.onAllNodesWithContentDescription("自动换行").assertCountEquals(1)
    }

    @Test fun selectionWorksInBothWrappedAndNoWrapModes() {
        val code = "selectableToken\nval wide = \"" + "segment_".repeat(40) + "\""
        val systemClipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        lateinit var mode: RecordingActionMode
        val factory: (View, ActionMode.Callback2) -> ActionMode? = { view, callback ->
            RecordingActionMode(view.context, callback).also {
                mode = it
                callback.onCreateActionMode(it, it.menu)
            }
        }
        rule.setContent {
            val catalog = remember {
                ProcessTextCatalog(context, Executor { it.run() }, registerPackageReceiver = false)
            }
            CompositionLocalProvider(
                LocalNativeTextActionMode provides factory,
                LocalProcessTextCatalog provides catalog,
                LocalProcessTextLauncher provides { _, _ -> },
            ) {
                MaterialTheme {
                    TextSelectionHost {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.width(240.dp)) {
                                CodeBlock(code = code, language = "kotlin")
                            }
                        }
                    }
                }
            }
        }
        rule.waitForIdle()

        fun longPressToken() {
            val node = rule.onNodeWithText(code, useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val position = layouts.single().getBoundingBox(4).center
            node.performTouchInput { longClick(position) }
            rule.waitForIdle()
        }

        systemClipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "before-nowrap"))
        longPressToken()
        rule.runOnIdle {
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            mode.choose(android.R.id.copy)
            assertEquals("selectableToken", systemClipboard.primaryClip!!.getItemAt(0).text.toString())
        }

        rule.onNodeWithContentDescription("自动换行").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("不换行").assertIsDisplayed()

        systemClipboard.setPrimaryClip(ClipData.newPlainText("sentinel", "before-wrapped"))
        longPressToken()
        rule.runOnIdle {
            assertFalse(mode.finished)
            assertNotNull(mode.menu.findItem(android.R.id.copy))
            mode.choose(android.R.id.copy)
            assertEquals("selectableToken", systemClipboard.primaryClip!!.getItemAt(0).text.toString())
        }
    }

    private class RecordingActionMode(
        private val context: Context,
        private val callback: ActionMode.Callback2,
    ) : ActionMode() {
        private val contents = PopupMenu(context, View(context)).menu
        var finished = false
        override fun getMenu() = contents
        fun choose(id: Int) {
            check(callback.onActionItemClicked(this, contents.findItem(id)))
        }
        override fun finish() {
            finished = true
            callback.onDestroyActionMode(this)
        }
        override fun invalidate() {
            callback.onPrepareActionMode(this, contents)
        }
        override fun invalidateContentRect() = Unit
        override fun getMenuInflater() = MenuInflater(context)
        override fun setTitle(title: CharSequence?) = Unit
        override fun setTitle(resId: Int) = Unit
        override fun setSubtitle(subtitle: CharSequence?) = Unit
        override fun setSubtitle(resId: Int) = Unit
        override fun setCustomView(view: View?) = Unit
        override fun getTitle(): CharSequence = ""
        override fun getSubtitle(): CharSequence = ""
        override fun getCustomView(): View? = null
    }
}
