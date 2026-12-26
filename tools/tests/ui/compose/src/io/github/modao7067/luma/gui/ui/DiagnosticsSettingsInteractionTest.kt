package io.github.modao7067.luma.gui.ui

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.activity.ComponentActivity
import io.github.modao7067.luma.gui.diag.DiagZipResult
import io.github.modao7067.luma.gui.diag.DiagnosticsShareArchive
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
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
class DiagnosticsSettingsInteractionTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private class Access(initial: DiagnosticsUiState) : DiagnosticsSettingsAccess {
        override val state = MutableStateFlow(initial)
        var refreshes = 0
        var deepModes = mutableListOf<Boolean>()
        var clears = 0
        var stopped = 0
        var started = mutableListOf<Uri>()
        var shareCalls = 0
        var shareResult: DiagnosticsShareArchive? = null
        var exportResult: DiagZipResult? = null
        var closed = 0
        override fun refresh() { refreshes++ }
        override fun setDeepMode(enabled: Boolean) {
            deepModes += enabled
            state.value = state.value.copy(deepUntilMs = if (enabled) System.currentTimeMillis() + 15 * 60 * 1000L else 0L)
        }
        override fun clearLogs() { clears++ }
        override fun exportTo(uri: Uri, onResult: (DiagZipResult) -> Unit) {
            exportResult?.let(onResult)
        }
        override fun createShare(callback: (DiagnosticsShareArchive?) -> Unit) {
            shareCalls++
            callback(shareResult)
        }
        override fun cleanupShare(archive: DiagnosticsShareArchive?) {}
        override fun startMirror(treeUri: Uri) { started += treeUri }
        override fun stopMirror() { stopped++ }
        override fun close() { closed++ }
    }

    private fun loadedState(mirror: DiagnosticsMirrorUiState = DiagnosticsMirrorUiState()) = DiagnosticsUiState(
        logPath = "/storage/emulated/0/Android/data/example/files/log",
        staging = false,
        externalAvailable = true,
        usedBytes = 2048L,
        lastWriteMs = 1_700_000_000_000L,
        mirror = mirror,
        loaded = true,
    )

    private fun show(access: Access, environment: String = "noroot", dismiss: () -> Unit = {}) {
        rule.setContent {
            MaterialTheme {
                SettingsDialog(
                    enabledClis = setOf("Codex"),
                    onToggleCli = { _, _ -> },
                    onDismiss = dismiss,
                    environment = environment,
                    initialPage = "main",
                    diagnosticsAccess = access,
                )
            }
        }
    }

    @Test fun settingsNavigatesToDiagnosticsCopiesPathAndReturnsThroughBackStack() {
        val access = Access(loadedState())
        var dismissed = 0
        show(access) { dismissed++ }
        rule.onNodeWithText("诊断与日志").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("/storage/emulated/0/Android/data/example/files/log").performScrollTo().assertExists()
        rule.onNodeWithText("外部存储").assertExists()
        rule.onNodeWithText("已用 2.0 KiB").assertExists()
        rule.onNodeWithTag("diag-log-path").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("已复制路径").assertExists()
        val clipboard = rule.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("/storage/emulated/0/Android/data/example/files/log", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        rule.runOnIdle { assertTrue(access.refreshes >= 1); assertEquals(0, dismissed) }
        rule.onNodeWithTag("settings-back").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("诊断与日志").assertExists()
        rule.onNodeWithTag("settings-back").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.runOnIdle { assertEquals(1, dismissed) }
    }

    @Test fun diagnosticsEntryIsAvailableInRootModeToo() {
        val access = Access(loadedState())
        show(access, environment = "root")
        rule.onNodeWithText("环境设置").assertDoesNotExist()
        rule.onNodeWithText("诊断与日志").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithTag("diag-log-path").assertExists()
    }

    @Test fun stagingAndLoadFailureStatesAreShownWithoutInventedSuccess() {
        val access = Access(DiagnosticsUiState(loaded = true, readFailed = true, externalAvailable = false, staging = true, logPath = "/data/user/0/example/files/diag-staging"))
        show(access)
        rule.onNodeWithText("诊断与日志").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("读取失败").performScrollTo().assertExists()
        rule.onNodeWithText("尚未写入").assertDoesNotExist()

        rule.runOnIdle {
            access.state.value = DiagnosticsUiState(
                logPath = "/data/user/0/example/files/diag-staging",
                staging = true,
                externalAvailable = false,
                usedBytes = 512L,
                loaded = true,
            )
        }
        rule.waitForIdle()
        rule.onNodeWithText("暂存中（外部存储不可用）").assertExists()
        rule.onNodeWithText("已用 512 B").assertExists()
        rule.onNodeWithText("尚未写入").assertExists()
    }

    @Test fun deepDiagnosticsTogglesAndShowsRemainingTime() {
        val access = Access(loadedState())
        show(access)
        rule.onNodeWithText("诊断与日志").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("深度诊断（15 分钟）").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(listOf(true), access.deepModes) }
        rule.onNodeWithText("剩余", substring = true).assertExists()
        rule.onNodeWithText("深度诊断（15 分钟）").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(listOf(true, false), access.deepModes) }
        rule.onNodeWithText("剩余", substring = true).assertDoesNotExist()
    }

    @Test fun mirrorRequiresConfirmationShowsDirectoryStopsOnRequestAndReportsRevocation() {
        val access = Access(loadedState())
        show(access)
        rule.onNodeWithText("诊断与日志").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithTag("diag-mirror-start").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.onNodeWithText("开启共享目录镜像？").assertExists()
        rule.onNodeWithText("仅镜像脱敏后的诊断文件。卸载 Luma 后，共享目录中的副本可能保留。").assertExists()
        rule.onNodeWithText("取消").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("开启共享目录镜像？").assertDoesNotExist()
        rule.runOnIdle { assertTrue(access.started.isEmpty()) }

        rule.runOnIdle {
            access.state.value = access.state.value.copy(
                mirror = DiagnosticsMirrorUiState(enabled = true, hasUri = true, dirName = "LumaShare", lastSyncMs = 1_700_000_000_000L),
            )
        }
        rule.waitForIdle()
        rule.onNodeWithText("LumaShare · 已同步", substring = true).performScrollTo().assertExists()
        rule.onNodeWithTag("diag-mirror-stop").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.runOnIdle { assertEquals(1, access.stopped) }

        rule.runOnIdle {
            access.state.value = access.state.value.copy(
                mirror = DiagnosticsMirrorUiState(enabled = false, error = "permission_revoked", revoked = true),
            )
        }
        rule.waitForIdle()
        rule.onNodeWithText("权限已撤销，镜像已停止").performScrollTo().assertExists()
    }

    @Test fun clearLogsNeedsSecondConfirmationAndShareFailureIsReported() {
        val access = Access(loadedState())
        show(access)
        rule.onNodeWithText("诊断与日志").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithTag("diag-clear-logs").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.onNodeWithText("清除日志？").assertExists()
        rule.onNodeWithText("清除本机全部诊断日志，不影响会话、工作区或已导出的文件。").assertExists()
        rule.onNodeWithText("取消").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.onNodeWithText("清除日志？").assertDoesNotExist()
        rule.runOnIdle { assertEquals(0, access.clears) }
        rule.onNodeWithTag("diag-clear-logs").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.onNodeWithTag("diag-clear-confirm").performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1, access.clears) }

        rule.onNodeWithTag("diag-export-share").performScrollTo().performSemanticsAction(SemanticsActions.OnClick) { it() }
        rule.waitForIdle()
        rule.runOnIdle { assertEquals(1, access.shareCalls) }
        rule.onNodeWithText("导出失败").assertExists()
    }
}
