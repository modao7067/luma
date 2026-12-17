package io.github.modao7067.luma.gui.ui

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import io.github.modao7067.luma.gui.session.ConversationItem
import io.github.modao7067.luma.gui.session.SessionSummary
import io.github.modao7067.luma.gui.session.SessionView
import org.junit.Assert.assertEquals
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
class WorkspacePickerInteractionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun manualWorkspaceInsertsDirectlyAboveMoreAndPushesBaseItemsUpward() {
        var cwd by mutableStateOf("/workspace")
        val recents = listOf("/workspace/project", "/workspace/docs", "/workspace/tools", "/workspace/app")
        var pickedMore = 0
        rule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    EmptySessionWorkspacePicker(
                        cwd = cwd,
                        recentWorkspaces = recents,
                        overlayPadding = PaddingValues(top = 64.dp, bottom = 72.dp),
                        onSelectWorkspace = { cwd = it },
                        onPickMore = { pickedMore++ },
                    )
                }
            }
        }
        rule.waitForIdle()
        val workspaceTopBefore = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot.top
        rule.onNodeWithTag("workspace-more").performClick()
        rule.runOnIdle { assertEquals(1, pickedMore) }

        rule.runOnIdle { cwd = "/tmp/manual-repo" }
        rule.waitForIdle()

        val workspaceTopAfter = rule.onNodeWithTag("workspace-item:/workspace").fetchSemanticsNode().boundsInRoot.top
        val fourthRecentBottom = rule.onNodeWithTag("workspace-item:/workspace/app").fetchSemanticsNode().boundsInRoot.bottom
        val manualBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        val moreTop = rule.onNodeWithTag("workspace-more").fetchSemanticsNode().boundsInRoot.top

        assertTrue("Expected top items pushed upward: before=$workspaceTopBefore after=$workspaceTopAfter", workspaceTopAfter < workspaceTopBefore)
        assertTrue("Expected manual slot below fifth item: fourthBottom=$fourthRecentBottom manualTop=${manualBounds.top}", manualBounds.top >= fourthRecentBottom - 1f)
        assertTrue("Expected manual slot directly above More: manualBottom=${manualBounds.bottom} moreTop=$moreTop", manualBounds.bottom <= moreTop + 1f)
        rule.onNodeWithText("manual-repo").assertIsDisplayed()
        rule.onNodeWithTag("workspace-selected").assertIsSelected()
    }

    @Test fun keyboardPushLiftsFullWidthCapsuleThenNarrowsToCompactPillAndRestoresOnClose() {
        var cwd by mutableStateOf("/workspace/project")
        var imeBottomPx by mutableIntStateOf(0)
        var imeTargetPx by mutableIntStateOf(0)
        var bottomDp by mutableStateOf(72.dp)
        rule.setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    EmptySessionWorkspacePicker(
                        cwd = cwd,
                        recentWorkspaces = listOf("/workspace/project", "/workspace/docs"),
                        overlayPadding = PaddingValues(top = 64.dp, bottom = bottomDp),
                        onSelectWorkspace = { cwd = it },
                        onPickMore = {},
                        previewImeBottomPx = imeBottomPx,
                        previewImeTargetPx = imeTargetPx,
                    )
                }
            }
        }
        rule.waitForIdle()
        val restingBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot

        rule.runOnIdle {
            imeTargetPx = 900
            imeBottomPx = 450
            bottomDp = 260.dp
        }
        rule.waitForIdle()
        val midOpenBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        assertTrue("Expected composer to push capsule upward: resting=${restingBounds.top} mid=${midOpenBounds.top}", midOpenBounds.top < restingBounds.top)
        assertEquals("Expected full width while keyboard is still rising", restingBounds.width, midOpenBounds.width, 2f)

        rule.runOnIdle {
            imeBottomPx = 900
            bottomDp = 420.dp
        }
        rule.waitForIdle()
        val settledOpenBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        assertTrue("Expected capsule to narrow after keyboard settles: full=${restingBounds.width} pill=${settledOpenBounds.width}", settledOpenBounds.width < restingBounds.width * 0.7f)
        assertEquals("Expected left edge anchored", restingBounds.left, settledOpenBounds.left, 2f)

        rule.runOnIdle {
            imeTargetPx = 0
            imeBottomPx = 450
            bottomDp = 260.dp
        }
        rule.waitForIdle()
        val midCloseBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        assertEquals("Expected pill to stay narrow while descending", settledOpenBounds.width, midCloseBounds.width, 2f)

        rule.runOnIdle {
            imeTargetPx = 0
            imeBottomPx = 40
            bottomDp = 96.dp
        }
        rule.waitForIdle()
        val nearBottomCloseBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        val restingCenterY = (restingBounds.top + restingBounds.bottom) / 2f
        val nearBottomCenterY = (nearBottomCloseBounds.top + nearBottomCloseBounds.bottom) / 2f
        assertEquals("Expected pill to park at resting slot without dropping past it", restingCenterY, nearBottomCenterY, 2f)
        assertEquals("Expected pill to remain narrow until keyboard fully closes", settledOpenBounds.width, nearBottomCloseBounds.width, 2f)

        rule.runOnIdle {
            imeBottomPx = 0
            bottomDp = 114.dp
        }
        rule.waitForIdle()
        val composerStillShrinkingBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        assertEquals("Expected no upward bounce while composer finishes collapsing", restingBounds.top, composerStillShrinkingBounds.top, 2f)

        rule.runOnIdle {
            bottomDp = 72.dp
        }
        rule.waitForIdle()
        val restoredBounds = rule.onNodeWithTag("workspace-selected").fetchSemanticsNode().boundsInRoot
        assertEquals("Expected capsule to restore full width after landing", restingBounds.width, restoredBounds.width, 2f)
        assertEquals("Expected capsule to restore resting position", restingBounds.top, restoredBounds.top, 2f)
        rule.onNodeWithTag("workspace-more").assertIsDisplayed()
    }

    @Test fun conversationHeaderSwitchesSubtitleToWorkspaceFolderNameAfterChatStarts() {
        var view by mutableStateOf(
            SessionView(
                SessionSummary("s1", "未命名会话", "noroot", "/workspace/project", model = "gpt-6", modelLabel = "GPT-6", cli = "Codex"),
                effort = "high",
                connected = true,
                workspaceMutable = true,
            ),
        )
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    ConversationHeader(view, previewActions, {}, {})
                }
            }
        }
        rule.onNodeWithText("GPT-6·high").assertIsDisplayed()

        rule.runOnIdle {
            view = view.copy(
                messages = listOf(ConversationItem("u1", "user", "hello")),
                workspaceMutable = false,
            )
        }
        rule.onNodeWithText("project").assertIsDisplayed()
        rule.onNodeWithText("GPT-6·high").assertDoesNotExist()

        rule.onNodeWithContentDescription("会话 Dashboard").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("/workspace/project").assertIsDisplayed()
    }
}
