package io.github.modao7067.luma.gui.diag

import android.app.ActivityManager
import android.app.Application
import android.app.ApplicationExitInfo
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream

internal object ExitInfoCollector {
    private const val MAX_SEEN = 256
    private const val MAX_TRACE_BYTES = 64 * 1024

    fun collectAsync(context: Context) {
        val app = context.applicationContext ?: context
        Thread({ runCatching { collect(app) } }, "LumaExitInfo").apply {
            isDaemon = true
            start()
        }
    }

    internal fun collect(context: Context) {
        if (!LumaDiag.isInitialized()) return
        val app = context.applicationContext ?: context
        val stateDir = File(app.filesDir, "diag-state")
        val seenFile = File(stateDir, "exit-seen.json")
        val seen = readSeen(seenFile)
        val newKeys = ArrayList<String>()
        val records = runCatching {
            val manager = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            manager.getHistoricalProcessExitReasons(app.packageName, 0, 16)
        }.getOrDefault(emptyList())
        val date = DiagFiles.utcDate(System.currentTimeMillis())
        val run = LumaDiag.currentRunId()
        var seq = 0
        for (record in records) {
            val processName = runCatching { record.processName }.getOrNull().orEmpty()
            val key = "${record.pid}|${record.timestamp}|$processName"
            if (!seen.add(key)) continue
            newKeys.add(key)
            val proc = classifyProcess(processName, app.packageName)
            val name = "$date.$proc-$run.${(++seq).toString().padStart(3, '0')}.json"
            val hasTrace: Boolean
            val traceFrames: JSONArray
            val trace = runCatching { record.traceInputStream }.getOrNull()
            if (trace != null) {
                hasTrace = true
                traceFrames = readTraceFrames(trace)
                runCatching { trace.close() }
            } else {
                hasTrace = false
                traceFrames = JSONArray()
            }
            val json = JSONObject().apply {
                put("schema", 1)
                put("capturedAt", DiagFiles.isoUtc(System.currentTimeMillis()))
                put("process", proc)
                put("reason", reasonName(record.reason))
                put("reasonCode", record.reason)
                put("status", record.status)
                put("importance", record.importance)
                put("pssKb", record.pss)
                put("rssKb", record.rss)
                put("exitTimestamp", record.timestamp)
                put("hasTrace", hasTrace)
                put("traceFrames", traceFrames)
                put("build", LumaDiag.currentBuildId())
                put("run", run)
            }
            LumaDiag.faultWrite("exit", name, json)
        }
        val markerFile = File(stateDir, "last-run.json")
        val previous = readMarker(markerFile)
        if (previous != null && newKeys.isEmpty()) {
            val prevRun = previous.optString("run", "unknown")
            val prevProc = previous.optString("proc", "main")
            if (prevRun != "unknown" && prevRun != run) {
                val json = JSONObject().apply {
                    put("schema", 1)
                    put("capturedAt", DiagFiles.isoUtc(System.currentTimeMillis()))
                    put("state", "unclean_previous_run")
                    put("previousRun", prevRun)
                    put("process", if (prevProc in setOf("main", "root")) prevProc else "other")
                    put("build", LumaDiag.currentBuildId())
                    put("run", run)
                }
                LumaDiag.faultWrite("exit", "$date.$prevProc-$prevRun.unclean.json", json)
            }
        }
        val marker = JSONObject().apply {
            put("run", run)
            put("proc", procName(app))
            put("startedAt", System.currentTimeMillis())
        }
        DiagFiles.atomicWriteText(markerFile, marker.toString() + "\n")
        trimSeen(seen)
        val array = JSONArray()
        for (key in seen) array.put(key)
        val seenJson = JSONObject().apply { put("schema", 1); put("keys", array) }
        DiagFiles.atomicWriteText(seenFile, seenJson.toString() + "\n")
    }

    private fun procName(app: Context): String {
        val name = runCatching { Application.getProcessName() }.getOrDefault(app.packageName)
        return classifyProcess(name, app.packageName)
    }

    private fun classifyProcess(name: String, packageName: String): String = when {
        name == packageName -> "main"
        name.endsWith(":root") -> "root"
        else -> "other"
    }

    private fun reasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "exit_self"
        ApplicationExitInfo.REASON_SIGNALED -> "signaled"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "low_memory"
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash_native"
        ApplicationExitInfo.REASON_ANR -> "anr"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization_failure"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission_change"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "user_requested"
        ApplicationExitInfo.REASON_USER_STOPPED -> "user_stopped"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "dependency_died"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive_resource_usage"
        ApplicationExitInfo.REASON_FREEZER -> "freezer"
        ApplicationExitInfo.REASON_OTHER -> "other"
        else -> "unknown"
    }

    private fun readTraceFrames(stream: InputStream): JSONArray {
        val out = JSONArray()
        val buffer = ByteArray(MAX_TRACE_BYTES)
        var total = 0
        while (total < buffer.size) {
            val read = runCatching { stream.read(buffer, total, buffer.size - total) }.getOrDefault(-1)
            if (read <= 0) break
            total += read
        }
        val text = String(buffer, 0, total, Charsets.UTF_8)
        val pattern = Regex("at\\s+([A-Za-z0-9_.$]+)\\.([A-Za-z0-9_$<>]+)\\(([A-Za-z0-9_.$-]+):(\\d+)\\)")
        for (match in pattern.findAll(text)) {
            if (out.length() >= 64) break
            val raw = "${match.groupValues[1]}.${match.groupValues[2]}(${match.groupValues[3]}:${match.groupValues[4]})"
            val clean = DiagSanitizer.sanitizeFrameText(raw) ?: continue
            if (clean != "other") out.put(clean)
        }
        return out
    }

    private fun readSeen(file: File): LinkedHashSet<String> {
        val result = LinkedHashSet<String>()
        val parsed = runCatching { if (file.isFile) JSONObject(file.readText()) else null }.getOrNull() ?: return result
        val keys = parsed.optJSONArray("keys") ?: return result
        for (i in 0 until keys.length()) {
            val key = keys.optString(i, "")
            if (key.isNotEmpty() && key.length <= 256) result.add(key)
        }
        return result
    }

    private fun trimSeen(seen: LinkedHashSet<String>) {
        while (seen.size > MAX_SEEN) {
            val iterator = seen.iterator()
            iterator.next()
            iterator.remove()
        }
    }

    private fun readMarker(file: File): JSONObject? = runCatching { if (file.isFile) JSONObject(file.readText()) else null }.getOrNull()
}
