package io.github.modao7067.luma.gui.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import io.github.modao7067.luma.gui.i18n.tr
import io.github.modao7067.luma.gui.session.CockpitActions
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h700dp", shadows = [SelectionMagnifierShadow::class])
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class RequestSheetInteractionTest {
    @get:Rule val rule = createComposeRule()

    @Test fun markdownPlanIsReadableBeforeExplicitSelection() {
        val replies = mutableListOf<Pair<String, Map<String, List<String>>>>()
        val actions = object : CockpitActions by previewActions {
            override fun answer(requestId: String, choice: String, answers: Map<String, List<String>>) {
                replies.add(choice to answers)
            }
        }
        rule.setContent {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                MaterialTheme { SessionTypography { RequestSheet(planReviewFixture, actions) {} } }
            }
        }
        rule.onNodeWithText("迁移阅读进度", substring = true).assertIsDisplayed()
        val submit = rule.onNodeWithText(tr("提交", "Submit"))
        submit.assertIsNotEnabled()
        rule.onNodeWithText("Keep planning").performScrollTo().performClick()
        submit.assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals(listOf("allow" to mapOf("plan-review" to listOf("Keep planning"))), replies) }
    }
}
