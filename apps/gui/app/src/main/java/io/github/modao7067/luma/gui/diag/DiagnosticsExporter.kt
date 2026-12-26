package io.github.modao7067.luma.gui.diag

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal data class DiagnosticsShareArchive(val uri: Uri, val dir: File, val result: DiagZipResult)

internal object DiagnosticsExporter {
    private const val SHARE_TTL_MS = 10L * 60 * 1000
    private val cleaner = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "LumaDiagShareCleanup").apply { isDaemon = true }
    }

    fun defaultFileName(nowMs: Long = System.currentTimeMillis()): String {
        val format = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        return "luma-diagnostics-${format.format(Date(nowMs))}.zip"
    }

    fun exportToUri(context: Context, uri: Uri): DiagZipResult {
        val flushed = LumaDiag.flushForExport(500L)
        val incomplete = if (flushed) emptyList() else listOf("queue-flush")
        val roots = LumaDiag.managedRootsForExport()
        return try {
            val output = context.contentResolver.openOutputStream(uri, "w")
                ?: return DiagZipResult(false, 0, 0L, incomplete, "open_failed")
            output.use { stream ->
                DiagZipCore.export(roots, stream, LumaDiag.currentBuildId(), LumaDiag.currentRunId(), incomplete)
            }
        } catch (_: Exception) {
            DiagZipResult(false, 0, 0L, incomplete, "io_error")
        }
    }

    fun createShareArchive(context: Context): DiagnosticsShareArchive? {
        val app = context.applicationContext ?: context
        cleanupStale(app)
        val flushed = LumaDiag.flushForExport(500L)
        val incomplete = if (flushed) emptyList() else listOf("queue-flush")
        val roots = LumaDiag.managedRootsForExport()
        val token = "open-diag-" + UUID.randomUUID().toString()
        val base = File(app.cacheDir, "terminal-open")
        val dir = File(base, token)
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val file = File(dir, defaultFileName())
        val result = try {
            FileOutputStream(file).use { output ->
                DiagZipCore.export(roots, output, LumaDiag.currentBuildId(), LumaDiag.currentRunId(), incomplete)
            }
        } catch (_: Exception) {
            DiagZipResult(false, 0, 0L, incomplete, "io_error")
        }
        if (!result.ok) {
            DiagFiles.deleteTree(dir)
            return null
        }
        val uri = Uri.Builder()
            .scheme("content")
            .authority("${app.packageName}.terminal-files")
            .appendPath(token)
            .appendPath(file.name)
            .build()
        cleaner.schedule({ DiagFiles.deleteTree(dir) }, SHARE_TTL_MS, TimeUnit.MILLISECONDS)
        return DiagnosticsShareArchive(uri, dir, result)
    }

    fun shareIntent(uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
        type = "application/zip"
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newRawUri("diagnostics", uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    fun cleanupShareDir(dir: File?) {
        if (dir == null) return
        if (dir.parentFile?.name == "terminal-open" && dir.name.startsWith("open-diag-")) DiagFiles.deleteTree(dir)
    }

    fun cleanupShareUri(context: Context, uri: Uri?) {
        val token = uri?.pathSegments?.firstOrNull() ?: return
        if (!token.startsWith("open-diag-") || !token.matches(Regex("^open-[A-Za-z0-9.-]+$"))) return
        val app = context.applicationContext ?: context
        val base = File(app.cacheDir, "terminal-open")
        val dir = File(base, token)
        if (DiagFiles.isWithin(base, dir)) DiagFiles.deleteTree(dir)
    }

    private fun cleanupStale(context: Context) {
        val base = File(context.cacheDir, "terminal-open")
        val children = base.listFiles() ?: return
        val cutoff = System.currentTimeMillis() - SHARE_TTL_MS
        for (child in children) {
            if (!child.isDirectory || !child.name.startsWith("open-diag-")) continue
            if (child.lastModified() < cutoff) DiagFiles.deleteTree(child)
        }
    }
}
