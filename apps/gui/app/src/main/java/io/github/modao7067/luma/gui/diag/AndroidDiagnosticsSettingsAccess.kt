package io.github.modao7067.luma.gui.diag

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import io.github.modao7067.luma.gui.ui.DiagnosticsMirrorUiState
import io.github.modao7067.luma.gui.ui.DiagnosticsSettingsAccess
import io.github.modao7067.luma.gui.ui.DiagnosticsUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal class AndroidDiagnosticsSettingsAccess(context: Context) : DiagnosticsSettingsAccess {
    private val app = context.applicationContext ?: context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    override val state: StateFlow<DiagnosticsUiState> = combine(
        LumaDiag.uiState,
        DiagnosticsSafMirror.uiState,
    ) { log, mirror ->
        DiagnosticsUiState(
            logPath = log.logPath,
            staging = log.staging,
            externalAvailable = log.externalAvailable,
            usedBytes = log.usedBytes,
            lastWriteMs = log.lastWriteMs,
            deepUntilMs = log.deepUntilMs,
            mirror = DiagnosticsMirrorUiState(
                enabled = mirror.enabled,
                hasUri = mirror.treeUri != null,
                dirName = mirror.dirName,
                syncing = mirror.syncing,
                lastSyncMs = mirror.lastSyncMs,
                error = mirror.error,
                revoked = mirror.revoked,
            ),
            loaded = log.loaded,
            readFailed = log.readFailed,
        )
    }.stateIn(scope, SharingStarted.Eagerly, DiagnosticsUiState())

    init {
        refresh()
    }

    override fun refresh() {
        scope.launch(Dispatchers.IO) {
            DiagnosticsSafMirror.initialize(app)
            LumaDiag.refreshState()
            DiagnosticsSafMirror.refresh(app)
        }
    }

    override fun setDeepMode(enabled: Boolean) {
        LumaDiag.setDeepMode(enabled)
    }

    override fun clearLogs() {
        scope.launch(Dispatchers.IO) {
            LumaDiag.clearLogs()
            DiagnosticsSafMirror.onLogsCleared(app)
            LumaDiag.refreshState()
        }
    }

    override fun exportTo(uri: Uri, onResult: (DiagZipResult) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val result = DiagnosticsExporter.exportToUri(app, uri)
            mainHandler.post { onResult(result) }
        }
    }

    override fun createShare(callback: (DiagnosticsShareArchive?) -> Unit) {
        scope.launch(Dispatchers.IO) {
            val archive = DiagnosticsExporter.createShareArchive(app)
            mainHandler.post { callback(archive) }
        }
    }

    override fun cleanupShare(archive: DiagnosticsShareArchive?) {
        if (archive == null) return
        scope.launch(Dispatchers.IO) {
            DiagnosticsExporter.cleanupShareDir(archive.dir)
        }
    }

    override fun startMirror(treeUri: Uri) {
        scope.launch(Dispatchers.IO) {
            DiagnosticsSafMirror.enable(app, treeUri)
        }
    }

    override fun stopMirror() {
        scope.launch(Dispatchers.IO) {
            DiagnosticsSafMirror.disable(app)
        }
    }

    override fun close() {
        scope.cancel()
    }
}
