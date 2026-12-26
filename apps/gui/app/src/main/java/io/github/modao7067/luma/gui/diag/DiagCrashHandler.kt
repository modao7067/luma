package io.github.modao7067.luma.gui.diag

import android.os.Debug
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

internal object DiagCrashHandler {
    private val counter = AtomicInteger(0)
    @Volatile private var installed = false
    @Volatile private var previousHandler: Thread.UncaughtExceptionHandler? = null

    fun install() {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val existing = Thread.getDefaultUncaughtExceptionHandler()
            if (existing is ChainedHandler) {
                installed = true
                return
            }
            previousHandler = existing
            Thread.setDefaultUncaughtExceptionHandler(ChainedHandler(existing))
            installed = true
        }
    }

    internal fun record(throwable: Throwable, thread: Thread): Boolean {
        if (!LumaDiag.isInitialized()) return false
        val started = System.nanoTime()
        return try {
            val run = LumaDiag.currentRunId()
            val n = counter.incrementAndGet()
            val incident = "$run-$n"
            val frames = DiagSanitizer.framesOf(throwable).take(64)
            val causes = ArrayList<String>()
            var cause = throwable.cause
            var hops = 0
            while (cause != null && hops < 4) {
                causes.add(safeTypeName(cause))
                val next = cause.cause
                if (next === cause) break
                cause = next
                hops++
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            if (elapsedMs > 500L) return false
            val memory = JSONObject().apply {
                val runtime = Runtime.getRuntime()
                put("javaHeapUsed", runtime.totalMemory() - runtime.freeMemory())
                put("javaHeapTotal", runtime.totalMemory())
                put("javaHeapMax", runtime.maxMemory())
                put("nativeHeapAllocated", runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(-1L))
                put("gcCount", runtimeStat("art.gc.gc-count"))
                put("gcTimeMs", runtimeStat("art.gc.gc-time"))
                put("blockingGcCount", runtimeStat("art.gc.blocking-gc-count"))
                put("blockingGcTimeMs", runtimeStat("art.gc.blocking-gc-time"))
            }
            val isMain = runCatching { thread === Looper.getMainLooper().thread }.getOrDefault(false)
            val json = JSONObject().apply {
                put("schema", 1)
                put("capturedAt", DiagFiles.isoUtc(System.currentTimeMillis()))
                put("incident", incident)
                put("state", "uncaught_exception")
                put("exceptionType", safeTypeName(throwable))
                put("causes", JSONArray(causes))
                put("frames", JSONArray(frames))
                put("thread", if (isMain) "main" else "other")
                put("memory", memory)
                put("lastUiPhase", FreezeWatchdog.lastUiPhase())
                put("lastUiRevision", FreezeWatchdog.lastUiRevision())
                put("build", LumaDiag.currentBuildId())
                put("run", run)
            }
            LumaDiag.faultWrite("crash", "c$incident.json", json)
        } catch (_: Throwable) {
            false
        }
    }

    private fun safeTypeName(throwable: Throwable): String {
        val raw = throwable.javaClass.simpleName.takeIf { it.isNotBlank() } ?: throwable.javaClass.name.substringAfterLast('.')
        return raw.takeIf { it.length <= 80 && Regex("^[A-Za-z0-9_$]+$").matches(it) } ?: "unknown"
    }

    private fun runtimeStat(key: String): Long = runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull() ?: -1L

    private class ChainedHandler(private val previous: Thread.UncaughtExceptionHandler?) : Thread.UncaughtExceptionHandler {
        override fun uncaughtException(t: Thread, e: Throwable) {
            try {
                DiagCrashHandler.record(e, t)
            } catch (_: Throwable) {
            }
            val target = previous
            if (target != null && target !== this) {
                target.uncaughtException(t, e)
            } else {
                runCatching { android.os.Process.killProcess(android.os.Process.myPid()) }
            }
        }
    }
}
