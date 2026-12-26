package io.github.modao7067.luma.gui.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.modao7067.luma.gui.diag.AndroidDiagnosticsSettingsAccess
import io.github.modao7067.luma.gui.diag.DiagZipResult
import io.github.modao7067.luma.gui.diag.DiagnosticsExporter
import io.github.modao7067.luma.gui.diag.DiagnosticsShareArchive
import io.github.modao7067.luma.gui.i18n.tr
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class DiagnosticsMirrorUiState(
    val enabled: Boolean = false,
    val hasUri: Boolean = false,
    val dirName: String = "",
    val syncing: Boolean = false,
    val lastSyncMs: Long = 0L,
    val error: String? = null,
    val revoked: Boolean = false,
)

internal data class DiagnosticsUiState(
    val logPath: String = "",
    val staging: Boolean = false,
    val externalAvailable: Boolean = true,
    val usedBytes: Long = 0L,
    val lastWriteMs: Long = 0L,
    val deepUntilMs: Long = 0L,
    val mirror: DiagnosticsMirrorUiState = DiagnosticsMirrorUiState(),
    val loaded: Boolean = false,
    val readFailed: Boolean = false,
)

internal interface DiagnosticsSettingsAccess {
    val state: kotlinx.coroutines.flow.StateFlow<DiagnosticsUiState>
    fun refresh()
    fun setDeepMode(enabled: Boolean)
    fun clearLogs()
    fun exportTo(uri: Uri, onResult: (DiagZipResult) -> Unit)
    fun createShare(callback: (DiagnosticsShareArchive?) -> Unit)
    fun cleanupShare(archive: DiagnosticsShareArchive?)
    fun startMirror(treeUri: Uri)
    fun stopMirror()
    fun close() {}
}

@Composable
private fun DiagnosticsStatusCard(state: DiagnosticsUiState, onCopyPath: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = LumaCardShape(20.dp), color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(tr("日志目录", "Log directory"), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
            if (!state.loaded) {
                Text(tr("读取中…", "Loading…"), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (state.readFailed) {
                Text(tr("读取失败", "Failed to load"), style = MaterialTheme.typography.bodyMedium, color = colors.error)
            }
            if (state.logPath.isNotBlank()) {
                Text(
                    state.logPath,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("diag-log-path")
                        .clickable(onClick = onCopyPath),
                )
            }
            if (state.loaded && !state.readFailed) {
                Text(
                    if (state.externalAvailable) tr("外部存储", "External storage") else tr("暂存中（外部存储不可用）", "Staged (external storage unavailable)"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.externalAvailable) colors.onSurfaceVariant else colors.error,
                )
                Text(
                    tr("已用 ${formatDiagBytes(state.usedBytes)}", "Used ${formatDiagBytes(state.usedBytes)}"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
                Text(
                    if (state.lastWriteMs > 0L) tr("最后写入 ${formatDiagTime(state.lastWriteMs)}", "Last write ${formatDiagTime(state.lastWriteMs)}") else tr("尚未写入", "No writes yet"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun DiagnosticsActionRow(
    title: String,
    symbol: MenuSymbol,
    detail: String,
    buttonLabel: String?,
    buttonEnabled: Boolean = true,
    buttonTag: String? = null,
    onAction: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = LumaCardShape(20.dp), color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(Modifier.size(38.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides colors.onPrimaryContainer) {
                    MenuIcon(symbol, size = 19.dp)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
                if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (buttonLabel != null) {
                FilledTonalButton(
                    onClick = onAction,
                    enabled = buttonEnabled,
                    modifier = if (buttonTag != null) Modifier.testTag(buttonTag) else Modifier,
                ) { Text(buttonLabel) }
            }
        }
    }
}

@Composable
private fun DiagnosticsExportRow(
    state: DiagnosticsUiState,
    exporting: Boolean,
    message: String?,
    onSave: () -> Unit,
    onShare: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = LumaCardShape(20.dp), color = colors.surfaceContainerLow, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Box(Modifier.size(38.dp).background(colors.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides colors.onPrimaryContainer) {
                        MenuIcon(MenuSymbol.DOWNLOAD, size = 19.dp)
                    }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(tr("导出诊断报告", "Export diagnostics"), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold))
                    if (exporting) {
                        Text(tr("导出中…", "Exporting…"), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    } else if (message != null) {
                        Text(message, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledTonalButton(
                    onClick = onSave,
                    enabled = state.loaded && !exporting && !state.readFailed,
                    modifier = Modifier.testTag("diag-export-save"),
                ) { Text(tr("保存", "Save")) }
                OutlinedButton(
                    onClick = onShare,
                    enabled = state.loaded && !exporting && !state.readFailed,
                    modifier = Modifier.testTag("diag-export-share"),
                ) { Text(tr("分享", "Share")) }
            }
        }
    }
}

@Composable
private fun mirrorErrorText(error: String): String = when (error) {
    "permission_revoked" -> tr("权限已撤销，镜像已停止", "Permission revoked; mirror stopped")
    "directory_unavailable" -> tr("共享目录不可用，镜像已停止", "Shared folder unavailable; mirror stopped")
    "write_failed" -> tr("写入失败，镜像已停止", "Write failed; mirror stopped")
    else -> tr("同步失败，镜像已停止", "Sync failed; mirror stopped")
}

internal fun diagnosticsExportMessage(result: DiagZipResult): String = if (!result.ok) {
    tr("导出失败", "Export failed")
} else if (result.incompleteSources.isNotEmpty()) {
    tr("已导出 ${result.fileCount} 个文件 · 部分来源未响应", "Exported ${result.fileCount} files · some sources did not respond")
} else {
    tr("已导出 ${result.fileCount} 个文件 · ${formatDiagBytes(result.bytes)}", "Exported ${result.fileCount} files · ${formatDiagBytes(result.bytes)}")
}

internal fun formatDiagBytes(bytes: Long): String {
    val value = bytes.coerceAtLeast(0L)
    return when {
        value < 1024L -> "$value B"
        value < 1024L * 1024L -> String.format(Locale.US, "%.1f KiB", value / 1024.0)
        else -> String.format(Locale.US, "%.1f MiB", value / (1024.0 * 1024.0))
    }
}

internal fun formatDiagTime(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

private fun formatRemaining(ms: Long): String {
    val total = (ms.coerceAtLeast(0L) / 1000L).toInt()
    return String.format(Locale.US, "%02d:%02d", total / 60, total % 60)
}

@Composable
internal fun ColumnScope.DiagnosticsSettingsContent(suppliedAccess: DiagnosticsSettingsAccess? = null) {
    val context = LocalContext.current
    val access = suppliedAccess ?: remember(context) { AndroidDiagnosticsSettingsAccess(context) }
    DisposableEffect(access) {
        onDispose { if (suppliedAccess == null) access.close() }
    }
    val state by access.state.collectAsState()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(access) { access.refresh() }
    DisposableEffect(lifecycle, access) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) access.refresh()
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.deepUntilMs) {
        while (state.deepUntilMs > 0L) {
            val now = System.currentTimeMillis()
            nowMs = now
            if (now >= state.deepUntilMs) {
                access.refresh()
                break
            }
            delay(1000L)
        }
    }
    val deepActive = state.deepUntilMs > nowMs
    val remaining = (state.deepUntilMs - nowMs).coerceAtLeast(0L)
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(1500L)
            copied = false
        }
    }
    var exporting by remember { mutableStateOf(false) }
    var exportMessage by remember { mutableStateOf<String?>(null) }
    var lastShare by remember { mutableStateOf<DiagnosticsShareArchive?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    var confirmMirror by remember { mutableStateOf(false) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            exporting = true
            exportMessage = null
            access.exportTo(uri) { result ->
                exporting = false
                exportMessage = diagnosticsExportMessage(result)
            }
        }
    }
    val shareLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != Activity.RESULT_OK) access.cleanupShare(lastShare)
        lastShare = null
    }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) access.startMirror(uri)
    }

    DiagnosticsStatusCard(state) {
        if (state.logPath.isNotBlank()) {
            runCatching {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("luma-diagnostics", state.logPath))
            }
            copied = true
        }
    }
    if (copied) {
        Text(
            tr("已复制路径", "Path copied"),
            Modifier.padding(start = 4.dp).testTag("diag-path-copied"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    DiagnosticsExportRow(
        state = state,
        exporting = exporting,
        message = exportMessage,
        onSave = { saveLauncher.launch(DiagnosticsExporter.defaultFileName()) },
        onShare = {
            exporting = true
            exportMessage = null
            access.createShare { archive ->
                exporting = false
                if (archive == null) {
                    exportMessage = tr("导出失败", "Export failed")
                } else {
                    exportMessage = diagnosticsExportMessage(archive.result)
                    lastShare = archive
                    val launched = runCatching {
                        shareLauncher.launch(Intent.createChooser(DiagnosticsExporter.shareIntent(archive.uri), null))
                    }.isSuccess
                    if (!launched) {
                        access.cleanupShare(archive)
                        lastShare = null
                        exportMessage = tr("导出失败", "Export failed")
                    }
                }
            }
        },
    )
    SettingsToggleRow(
        title = tr("深度诊断（15 分钟）", "Deep diagnostics (15 minutes)"),
        symbol = MenuSymbol.LIGHTBULB,
        detail = if (deepActive) tr("剩余 ${formatRemaining(remaining)}", "${formatRemaining(remaining)} remaining") else "",
        checked = deepActive,
    ) {
        access.setDeepMode(!deepActive)
    }
    val mirror = state.mirror
    if (mirror.enabled) {
        val detail = buildString {
            append(mirror.dirName.ifBlank { tr("共享目录", "Shared folder") })
            append(" · ")
            append(
                when {
                    mirror.syncing -> tr("同步中…", "Syncing…")
                    mirror.error != null -> mirrorErrorText(mirror.error)
                    mirror.lastSyncMs > 0L -> tr("已同步 ${formatDiagTime(mirror.lastSyncMs)}", "Synced ${formatDiagTime(mirror.lastSyncMs)}")
                    else -> tr("等待同步", "Waiting to sync")
                },
            )
        }
        DiagnosticsActionRow(
            title = tr("共享目录镜像", "Shared folder mirror"),
            symbol = MenuSymbol.FOLDER,
            detail = detail,
            buttonLabel = tr("停止", "Stop"),
            buttonTag = "diag-mirror-stop",
            onAction = { access.stopMirror() },
        )
        if (mirror.error != null) {
            Text(
                mirrorErrorText(mirror.error),
                Modifier.padding(start = 4.dp).testTag("diag-mirror-error"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    } else {
        DiagnosticsActionRow(
            title = tr("共享目录镜像", "Shared folder mirror"),
            symbol = MenuSymbol.FOLDER,
            detail = if (mirror.error != null) mirrorErrorText(mirror.error) else "",
            buttonLabel = tr("开启", "Enable"),
            buttonTag = "diag-mirror-start",
            onAction = { confirmMirror = true },
        )
    }
    DiagnosticsActionRow(
        title = tr("清除日志", "Clear logs"),
        symbol = MenuSymbol.DELETE,
        detail = "",
        buttonLabel = tr("清除", "Clear"),
        buttonTag = "diag-clear-logs",
        onAction = { confirmClear = true },
    )
    if (confirmMirror) {
        AlertDialog(
            onDismissRequest = { confirmMirror = false },
            title = { Text(tr("开启共享目录镜像？", "Enable shared folder mirror?")) },
            text = {
                Text(tr("仅镜像脱敏后的诊断文件。卸载 Luma 后，共享目录中的副本可能保留。", "Mirrors redacted diagnostics only. Copies in the shared folder may remain after uninstalling Luma."))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmMirror = false
                        treeLauncher.launch(null)
                    },
                    modifier = Modifier.testTag("diag-mirror-confirm"),
                ) { Text(tr("选择目录", "Choose folder")) }
            },
            dismissButton = { TextButton(onClick = { confirmMirror = false }) { Text(tr("取消", "Cancel")) } },
        )
    }
    if (confirmClear) {
        LiquidModalDialog(
            title = tr("清除日志？", "Clear logs?"),
            onDismiss = { confirmClear = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        access.clearLogs()
                    },
                    modifier = Modifier.testTag("diag-clear-confirm"),
                ) { Text(tr("确认清除", "Clear")) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(tr("取消", "Cancel")) } },
        ) {
            Text(tr("清除本机全部诊断日志，不影响会话、工作区或已导出的文件。", "Clears all local diagnostic logs; sessions, workspaces, and exported files are unaffected."))
        }
    }
}
