package io.github.modao7067.luma.gui.ui

import android.app.Application
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.modao7067.luma.gui.session.DraftSkill
import io.github.modao7067.luma.gui.session.SessionController
import io.github.modao7067.luma.gui.session.SessionRecord
import io.github.modao7067.luma.gui.session.SessionStore
import io.github.modao7067.luma.gui.session.SessionSummary
import io.github.modao7067.luma.gui.session.SessionView
import io.github.modao7067.luma.gui.session.StartupRestoreGuard
import io.github.modao7067.luma.gui.session.StartupRestoreState
import io.github.modao7067.luma.gui.session.StoredImage
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode
import kotlin.coroutines.CoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w393dp-h852dp")
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class StartupRestoreLoopInteractionTest {
    @get:Rule val rule = createComposeRule()

    private class PausedDispatcher : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) {}
    }

    private fun readField(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    private fun writeField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(target, value)
    }

    private fun invokePublish(controller: SessionController, id: String) {
        controller.javaClass.getDeclaredMethod("publish", String::class.java).apply { isAccessible = true }.invoke(controller, id)
    }

    private fun newPausedUiController(app: Application): Pair<SessionController, CoroutineScope> {
        val ctor = SessionController::class.java.getDeclaredConstructor(Context::class.java, Boolean::class.javaPrimitiveType)
        ctor.isAccessible = true
        val controller = ctor.newInstance(app, true)
        (readField(controller, "scope") as CoroutineScope).cancel()
        val paused = CoroutineScope(SupervisorJob() + PausedDispatcher())
        writeField(controller, "scope", paused)
        return controller to paused
    }

    @Test fun repeatedPreFirstFrameCrashFallsBackToBlankPreservingSessionsAndDraftsAndSupportsManualReopen() {
        val app = RuntimeEnvironment.getApplication()
        StartupRestoreGuard(app).clear()
        val store = SessionStore(app)
        val env = io.github.modao7067.luma.gui.GuiProduct.environment
        val crashy = SessionRecord(
            id = "broken-session",
            title = "异常恢复会话",
            environment = env,
            cwd = "/workspace/project-a",
            threadId = "th-broken",
            draft = "会话内未发草稿",
            cli = "Codex",
            images = mutableListOf(StoredImage("img-1", "private://img", "/workspace/img.png", "img.png")),
            skills = mutableListOf(DraftSkill("sk-1", "Skill", "/workspace/SKILL.md")),
            lastActiveAt = 200L,
        )
        val sibling = SessionRecord(
            id = "other-session",
            title = "其他项目",
            environment = env,
            cwd = "/workspace/other",
            threadId = "th-other",
            draft = "另一会话草稿",
            cli = "Codex",
            lastActiveAt = 100L,
        )
        store.navigation.initialized = true
        store.navigation.selectedId = "broken-session"
        store.navigation.blank.cli = "pi"
        store.navigation.blank.cwd = "/workspace/blank-dir"
        store.navigation.blank.text = "空白页原有草稿"
        store.saveDurable(listOf(crashy, sibling))

        val (launch1, scope1) = newPausedUiController(app)
        try {
            assertEquals("broken-session", launch1.state.value.selected?.summary?.id)
            assertTrue(launch1.state.value.selected?.loading == true)
            assertNull(launch1.state.value.awaitingStartupRestoreSessionId)
            assertEquals(StartupRestoreState(env, "broken-session", 0, inFlight = true), StartupRestoreGuard(app).load())
        } finally {
            scope1.cancel()
        }

        val (launch2, scope2) = newPausedUiController(app)
        try {
            assertEquals("broken-session", launch2.state.value.selected?.summary?.id)
            assertEquals(StartupRestoreState(env, "broken-session", 1, inFlight = true), StartupRestoreGuard(app).load())
        } finally {
            scope2.cancel()
        }

        val (launch3, scope3) = newPausedUiController(app)
        try {
            val s3 = launch3.state.value
            assertNull(s3.selected)
            assertEquals(setOf("broken-session", "other-session"), s3.sessions.map { it.id }.toSet())
            assertEquals("空白页原有草稿", s3.blank.draft)
            assertEquals("/workspace/blank-dir", s3.blank.cwd)
            assertEquals("pi", s3.blank.cli)
            assertEquals("broken-session", s3.startupRestoreFallback?.id)
            assertEquals("异常恢复会话", s3.startupRestoreFallback?.title)
            store.flush()

            val persisted = SessionStore(app)
            val records = persisted.load()
            assertNull(persisted.navigation.selectedId)
            val preservedCrashy = records.single { it.id == "broken-session" }
            assertEquals("会话内未发草稿", preservedCrashy.draft)
            assertEquals(1, preservedCrashy.images.size)
            assertEquals(1, preservedCrashy.skills.size)
            assertEquals("th-broken", preservedCrashy.threadId)

            rule.setContent {
                val state by launch3.state.collectAsState()
                MaterialTheme {
                    CockpitScreen(
                        state,
                        launch3,
                        currentSessionId = { launch3.state.value.selected?.summary?.id },
                        currentBlankKey = { launch3.state.value.blank.key },
                    )
                }
            }
            rule.waitForIdle()

            rule.onNodeWithTag("startup-restore-fallback").assertIsDisplayed()
            rule.onNodeWithText("已跳过自动恢复「异常恢复会话」", substring = true).assertIsDisplayed()
            rule.onNodeWithTag("startup-restore-reopen").performClick()
            rule.waitForIdle()

            assertEquals("broken-session", launch3.state.value.selected?.summary?.id)
            assertEquals("会话内未发草稿", launch3.state.value.selected?.draft)
            assertNull(launch3.state.value.startupRestoreFallback)
            assertEquals(StartupRestoreState(env, "broken-session", 1, inFlight = true), StartupRestoreGuard(app).load())
        } finally {
            scope3.cancel()
        }

        val (launch4, scope4) = newPausedUiController(app)
        try {
            assertNull(launch4.state.value.selected)
            assertEquals("broken-session", launch4.state.value.startupRestoreFallback?.id)
            launch4.reopenStartupFallback()
            assertEquals("broken-session", launch4.state.value.selected?.summary?.id)

            val live = (readField(launch4, "sessions") as Map<*, *>)["broken-session"]!!
            writeField(live, "observing", true)
            writeField(live, "hydrating", false)
            writeField(
                live,
                "view",
                SessionView(
                    summary = SessionSummary("broken-session", "异常恢复会话", env, "/workspace/project-a", threadId = "th-broken", cli = "Codex"),
                    connected = true,
                    loading = false,
                    draft = "会话内未发草稿",
                ),
            )
            rule.runOnIdle { invokePublish(launch4, "broken-session") }
            assertNotNull(launch4.state.value.awaitingStartupRestoreSessionId)
        } finally {
            scope4.cancel()
        }
    }

    @Test fun settledSessionFirstFrameClearsStartupRestoreGuardThroughComposeDraw() {
        val app = RuntimeEnvironment.getApplication()
        StartupRestoreGuard(app).clear()
        val store = SessionStore(app)
        val env = io.github.modao7067.luma.gui.GuiProduct.environment
        val record = SessionRecord(
            id = "healthy-restore",
            title = "正常会话",
            environment = env,
            cwd = "/workspace",
            threadId = "th-ok",
            draft = "保留草稿",
            cli = "Codex",
        )
        store.navigation.initialized = true
        store.navigation.selectedId = "healthy-restore"
        store.saveDurable(listOf(record))

        val (controller, pausedScope) = newPausedUiController(app)
        try {
            assertEquals(StartupRestoreState(env, "healthy-restore", 0, inFlight = true), StartupRestoreGuard(app).load())
            val live = (readField(controller, "sessions") as Map<*, *>)["healthy-restore"]!!
            writeField(live, "observing", true)
            writeField(live, "hydrating", false)
            writeField(
                live,
                "view",
                SessionView(
                    summary = SessionSummary("healthy-restore", "正常会话", env, "/workspace", threadId = "th-ok", cli = "Codex"),
                    connected = false,
                    loading = true,
                    error = null,
                    draft = "保留草稿",
                ),
            )
            invokePublish(controller, "healthy-restore")
            rule.setContent {
                val state by controller.state.collectAsState()
                MaterialTheme {
                    CockpitScreen(
                        state,
                        controller,
                        currentSessionId = { controller.state.value.selected?.summary?.id },
                        currentBlankKey = { controller.state.value.blank.key },
                    )
                }
            }
            rule.waitForIdle()
            assertEquals(StartupRestoreState(env, "healthy-restore", 0, inFlight = true), StartupRestoreGuard(app).load())

            writeField(
                live,
                "view",
                SessionView(
                    summary = SessionSummary("healthy-restore", "正常会话", env, "/workspace", threadId = "th-ok", cli = "Codex"),
                    connected = true,
                    loading = false,
                    draft = "保留草稿",
                ),
            )
            rule.runOnIdle { invokePublish(controller, "healthy-restore") }
            rule.waitForIdle()

            assertEquals(StartupRestoreState(), StartupRestoreGuard(app).load())
            assertNull(controller.state.value.awaitingStartupRestoreSessionId)
            assertTrue(rule.onAllNodesWithTag("startup-restore-fallback").fetchSemanticsNodes().isEmpty())
        } finally {
            pausedScope.cancel()
        }
    }
}
