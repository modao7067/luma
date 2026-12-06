package io.github.modao7067.luma.gui.ui

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.session.SessionSummary
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h852dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SessionSidebarMoreInteractionTest {
    @get:Rule val rule = createComposeRule()

    private val preferences
        get() = ApplicationProvider.getApplicationContext<Context>()
            .getSharedPreferences("cockpit-navigation", Context.MODE_PRIVATE)

    @Before fun resetPreferences() {
        preferences.edit().clear().commit()
    }

    private fun codexSessions(count: Int): List<SessionSummary> =
        (1..count).map { index ->
            SessionSummary(
                id = "c-$index",
                title = "Codex session $index",
                environment = "noroot",
                cwd = "/workspace",
                cli = "Codex",
                lastActiveAt = index.toLong() * 1_000L,
            )
        }

    @Test fun expandedCliCapsAtSixMostRecentAndAlignsMoreWithSessionTitleIndent() {
        val openCodeSessions = (1..4).map { index ->
            SessionSummary(
                id = "o-$index",
                title = "OpenCode session $index",
                environment = "noroot",
                cwd = "/workspace",
                cli = "OpenCode",
                lastActiveAt = index.toLong() * 1_000L,
            )
        }
        val sessions = codexSessions(9) + openCodeSessions
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDrawerOpen provides true) {
                    SessionSidebar(
                        sessions = sessions,
                        selected = "c-9",
                        onOpen = {},
                        onNew = {},
                        enabledClis = setOf("Codex", "OpenCode"),
                    )
                }
            }
        }

        rule.onNodeWithText("Codex", substring = false).performClick()
        rule.waitForIdle()

        for (index in 9 downTo 4) {
            rule.onNodeWithText("Codex session $index").assertExists()
        }
        for (index in 3 downTo 1) {
            rule.onNodeWithText("Codex session $index").assertDoesNotExist()
        }
        rule.onNodeWithTag("sidebar-more:Codex").assertIsDisplayed()

        val moreLabel = tr("更多", "More")
        val headerRowLeft = rule.onNodeWithText("Codex", substring = false).fetchSemanticsNode().boundsInRoot.left
        val sessionRowLeft = rule.onNodeWithText("Codex session 9").fetchSemanticsNode().boundsInRoot.left
        val moreButtonLeft = rule.onNodeWithTag("sidebar-more:Codex").fetchSemanticsNode().boundsInRoot.left
        val sessionTitleLeft = rule.onNodeWithText("Codex session 9", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        val moreTextLeft = rule.onNodeWithText(moreLabel, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left
        assertEquals(sessionTitleLeft, moreTextLeft, 1f)
        assertEquals(sessionRowLeft, moreButtonLeft, 1f)
        assertTrue("Expected More button ($moreButtonLeft) to indent inside level-1 CLI header ($headerRowLeft)", moreButtonLeft > headerRowLeft)
        assertTrue("Expected More label ($moreTextLeft) to indent past level-1 CLI header edge ($headerRowLeft)", moreTextLeft > headerRowLeft)

        rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasText("OpenCode", substring = false))
        rule.onNodeWithText("OpenCode", substring = false).performClick()
        rule.waitForIdle()
        for (index in 4 downTo 1) {
            rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasText("OpenCode session $index"))
            rule.onNodeWithText("OpenCode session $index").assertExists()
        }
        rule.onNodeWithTag("sidebar-more:OpenCode").assertDoesNotExist()
    }

    @Test fun tappingMoreRemembersWhileDrawerStaysOpenAndResetsOnlyWhenDrawerCloses() {
        val sessions = codexSessions(9)
        var drawerOpen by mutableStateOf(true)
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDrawerOpen provides drawerOpen) {
                    SessionSidebar(
                        sessions = sessions,
                        selected = "c-9",
                        onOpen = {},
                        onNew = {},
                        enabledClis = setOf("Codex"),
                    )
                }
            }
        }

        rule.onNodeWithText("Codex", substring = false).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("sidebar-more:Codex").assertIsDisplayed().performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("sidebar-more:Codex").assertDoesNotExist()
        rule.onNodeWithText("收起", substring = true).assertDoesNotExist()
        rule.onNodeWithText("Less", substring = true, ignoreCase = true).assertDoesNotExist()
        rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasText("Codex session 1"))
        rule.onNodeWithText("Codex session 1").assertExists()

        rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasText("Codex", substring = false))
        rule.onNodeWithText("Codex", substring = false).performClick()
        rule.waitForIdle()
        rule.onNodeWithText("Codex session 9").assertDoesNotExist()
        rule.onNodeWithText("Codex session 1").assertDoesNotExist()

        rule.onNodeWithText("Codex", substring = false).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("sidebar-more:Codex").assertDoesNotExist()
        rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasText("Codex session 1"))
        rule.onNodeWithText("Codex session 1").assertExists()

        rule.runOnIdle { drawerOpen = false }
        rule.waitForIdle()
        rule.runOnIdle { drawerOpen = true }
        rule.waitForIdle()

        rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasText("Codex session 9"))
        rule.onNodeWithText("Codex session 9").assertExists()
        rule.onNodeWithText("Codex session 4").assertExists()
        rule.onNodeWithText("Codex session 3").assertDoesNotExist()
        rule.onNodeWithText("Codex session 1").assertDoesNotExist()
        rule.onNodeWithTag("session-sidebar-list").performScrollToNode(hasTestTag("sidebar-more:Codex"))
        rule.onNodeWithTag("sidebar-more:Codex").assertIsDisplayed()
    }

    @Test fun expandingGroupAndMoreAnimateSmoothlyInLockstepWithLowerCliHeader() {
        val openCodeSessions = listOf(
            SessionSummary("o-1", "OpenCode session 1", "noroot", "/workspace", cli = "OpenCode", lastActiveAt = 1_000L),
        )
        val sessions = codexSessions(9) + openCodeSessions
        rule.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalDrawerOpen provides true) {
                    SessionSidebar(
                        sessions = sessions,
                        selected = "c-9",
                        onOpen = {},
                        onNew = {},
                        enabledClis = setOf("Codex", "OpenCode"),
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.mainClock.autoAdvance = false
        rule.onNodeWithText("Codex", substring = false).performClick()
        val expandGaps = mutableListOf<Float>()
        repeat(20) {
            rule.mainClock.advanceTimeBy(16)
            rule.waitForIdle()
            val moreNodes = rule.onAllNodesWithTag("sidebar-more:Codex").fetchSemanticsNodes()
            val openCodeNodes = rule.onAllNodesWithText("OpenCode", substring = false).fetchSemanticsNodes()
            if (moreNodes.isNotEmpty() && openCodeNodes.isNotEmpty() && moreNodes.first().boundsInRoot.height > 1f) {
                expandGaps += openCodeNodes.first().boundsInRoot.top - moreNodes.first().boundsInRoot.bottom
            }
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        val settledMoreBottom = rule.onNodeWithTag("sidebar-more:Codex").fetchSemanticsNode().boundsInRoot.bottom
        val settledOpenCodeTop = rule.onNodeWithText("OpenCode", substring = false).fetchSemanticsNode().boundsInRoot.top
        val settledGap = settledOpenCodeTop - settledMoreBottom
        assertTrue("Expected intermediate expand frames with visible More row", expandGaps.isNotEmpty())
        assertTrue(
            "Lower CLI header must stay in 1:1 lockstep with expanding children (settledGap=$settledGap, gaps=$expandGaps)",
            expandGaps.all { it <= settledGap + 6f },
        )

        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("sidebar-more:Codex").performClick()
        val moreOpenCodeYs = mutableListOf(settledOpenCodeTop)
        repeat(20) {
            rule.mainClock.advanceTimeBy(16)
            rule.waitForIdle()
            val openCodeNodes = rule.onAllNodesWithText("OpenCode", substring = false).fetchSemanticsNodes()
            if (openCodeNodes.isNotEmpty()) {
                moreOpenCodeYs += openCodeNodes.first().boundsInRoot.top
            }
        }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()

        rule.onNodeWithTag("sidebar-more:Codex").assertDoesNotExist()
        rule.onNodeWithText("Codex session 1").assertExists()
        val finalOpenCodeTop = rule.onNodeWithText("OpenCode", substring = false).fetchSemanticsNode().boundsInRoot.top
        assertTrue("Expanding More must push OpenCode downward (before=$settledOpenCodeTop, after=$finalOpenCodeTop)", finalOpenCodeTop > settledOpenCodeTop + 50f)
        val midFlight = moreOpenCodeYs.any { it > settledOpenCodeTop + 5f && it < finalOpenCodeTop - 5f }
        assertTrue("Expanding More must animate smoothly across intermediate frames (ys=$moreOpenCodeYs)", midFlight)
    }
}
