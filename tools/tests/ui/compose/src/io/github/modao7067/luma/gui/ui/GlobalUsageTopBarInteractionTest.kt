package io.github.modao7067.luma.gui.ui

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.junit4.createComposeRule
import io.github.modao7067.luma.gui.LumaTheme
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
class GlobalUsageTopBarInteractionTest {
    @get:Rule val rule = createComposeRule()

    private val sampleSummary = GlobalUsageSummary(
        generatedAt = "2026-12-04T00:00:00Z",
        period = "month",
        days = 30,
        granularity = "day",
        totals = UsageTotals(
            events = 12,
            uncachedInputTokens = 120_000L,
            cachedInputTokens = 280_000L,
            outputTokens = 45_000L,
            totalTokens = 445_000L,
            costUsd = 2.40,
        ),
        byProvider = listOf(
            ProviderUsageTotal(
                cli = "Codex",
                events = 12,
                totalTokens = 445_000L,
                uncachedInputTokens = 120_000L,
                cachedInputTokens = 280_000L,
                cacheCreationTokens = 0L,
                outputTokens = 45_000L,
                reasoningTokens = 0L,
                costUsd = 2.40,
                providerReportedCostUsd = 2.40,
                modelPricedCostUsd = 0.0,
                unpricedTokens = 0L,
            ),
        ),
    )

    private val sampleLimits = GlobalUsageLimits(
        generatedAt = "2026-12-04T00:00:00Z",
        providers = listOf(
            ProviderLimitSnapshot(
                cli = "Codex",
                planType = "Plus",
                updatedAt = "2026-12-04T00:00:00Z",
                source = "live",
                status = "ok",
                windows = listOf(
                    UsageLimitWindow(
                        id = "5h",
                        label = "5h 窗口",
                        usedPercent = 28.0,
                        remainingPercent = 72.0,
                    ),
                ),
            ),
        ),
    )

    @Test fun allTimeShowsIntervalAndTappedRange() {
        val summary = allTimeUsageFixture()
        rule.setContent {
            LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = false) {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    GlobalUsageScreen(
                        environment = "root", onDismiss = {}, suppliedSummary = summary, suppliedLimits = sampleLimits,
                    )
                }
            }
        }
        rule.onNodeWithTag("usage-window-all").performClick()
        rule.onNodeWithText("累计总览 · 每 2 天").assertIsDisplayed()
        rule.onNodeWithTag("usage-stacked-bars").performTouchInput { click(center) }
        rule.onNodeWithText("2026-11-14 – 11-15").assertIsDisplayed()
        rule.onNodeWithText("返回总览").performClick()
        rule.onNodeWithText("累计总览 · 每 2 天").assertIsDisplayed()
    }

    @Test fun topBarIntegratesSegmentedSwitcherAndTabsSwitchPages() {
        var dismissed = 0
        rule.setContent {
            LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = false) {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    GlobalUsageScreen(
                        environment = "noroot",
                        onDismiss = { dismissed++ },
                        suppliedSummary = sampleSummary,
                        suppliedLimits = sampleLimits,
                    )
                }
            }
        }
        rule.waitForIdle()

        val backBounds = rule.onNodeWithTag("usage-back").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val switcherBounds = rule.onNodeWithTag("usage-metric-switcher").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val refreshBounds = rule.onNodeWithTag("usage-refresh").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val periodBounds = rule.onNodeWithTag("usage-window-month").assertIsDisplayed().fetchSemanticsNode().boundsInRoot

        assertTrue("Switcher should sit between back and refresh buttons", switcherBounds.left >= backBounds.right && switcherBounds.right <= refreshBounds.left)
        assertTrue("Switcher should align vertically inside the top bar", switcherBounds.top >= backBounds.top - 2f && switcherBounds.bottom <= backBounds.bottom + 2f)
        assertTrue(
            "Period selector should sit directly below native top bar without a separate floating tab bar",
            periodBounds.top - backBounds.bottom < 32f * rule.density.density,
        )

        rule.onNodeWithTag("usage-tab-stats").assertIsDisplayed().assertIsSelected()
        rule.onNodeWithTag("usage-tab-limits").assertIsDisplayed().assertIsNotSelected()
        rule.onNodeWithTag("usage-environment-stats").assertIsDisplayed()
        rule.onNodeWithText("本月总览").assertIsDisplayed()
        rule.onAllNodesWithText("445.0K")[0].assertIsDisplayed()

        rule.onNodeWithTag("usage-tab-limits").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("usage-tab-limits").assertIsSelected()
        rule.onNodeWithTag("usage-tab-stats").assertIsNotSelected()
        rule.onNodeWithTag("usage-environment-limits").assertIsDisplayed()
        rule.onNodeWithText("短期").assertIsDisplayed()

        rule.onNodeWithTag("usage-tab-stats").performClick()
        rule.waitForIdle()

        rule.onNodeWithTag("usage-tab-stats").assertIsSelected()
        rule.onNodeWithTag("usage-tab-limits").assertIsNotSelected()
        rule.onNodeWithText("本月总览").assertIsDisplayed()
        rule.onAllNodesWithText("445.0K")[0].assertIsDisplayed()

        rule.onNodeWithTag("usage-back").performClick()
        rule.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test fun horizontalPagerSwipeSyncsTopBarSegmentedSwitcher() {
        rule.setContent {
            LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = true) {
                CompositionLocalProvider(LocalInspectionMode provides true) {
                    GlobalUsageScreen(
                        environment = "root",
                        onDismiss = {},
                        suppliedSummary = sampleSummary,
                        suppliedLimits = sampleLimits,
                    )
                }
            }
        }
        rule.waitForIdle()

        rule.onNodeWithTag("usage-tab-stats").assertIsSelected()
        rule.onNodeWithTag("usage-tab-limits").assertIsNotSelected()

        rule.onNodeWithTag("usage-pager").performTouchInput {
            swipeLeft(startX = width * 0.85f, endX = width * 0.15f, durationMillis = 220L)
        }
        rule.waitForIdle()

        rule.onNodeWithTag("usage-tab-limits").assertIsSelected()
        rule.onNodeWithTag("usage-tab-stats").assertIsNotSelected()
        rule.onNodeWithText("短期").assertIsDisplayed()

        rule.onNodeWithTag("usage-pager").performTouchInput {
            swipeRight(startX = width * 0.15f, endX = width * 0.85f, durationMillis = 220L)
        }
        rule.waitForIdle()

        rule.onNodeWithTag("usage-tab-stats").assertIsSelected()
        rule.onNodeWithTag("usage-tab-limits").assertIsNotSelected()
        rule.onNodeWithText("本月总览").assertIsDisplayed()
        rule.onAllNodesWithText("445.0K")[0].assertIsDisplayed()
    }

    @Test fun nativeDetailTopBarRendersTitleSubtitleAndHandlesBack() {
        var backClicks = 0
        rule.setContent {
            LumaTheme(seedArgb = 0xFF6750A4.toInt(), darkTheme = true) {
                NativeDetailTopBar(
                    onBack = { backClicks++ },
                    title = "文件",
                    subtitle = "/workspace/project/src/Main.kt",
                    backTestTag = "detail-back",
                )
            }
        }
        rule.waitForIdle()

        rule.onNodeWithText("文件").assertIsDisplayed()
        rule.onNodeWithText("/workspace/project/src/Main.kt").assertIsDisplayed()
        rule.onNodeWithTag("detail-back").assertIsDisplayed().performClick()
        rule.runOnIdle { assertEquals(1, backClicks) }
    }
}
