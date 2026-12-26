package io.github.modao7067.luma.gui.diag

import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

internal object FreezeWatchdog {
    private const val HEARTBEAT_INTERVAL_MS = 1_000L
    private const val FREEZE_THRESHOLD_MS = 5_000L
    private const val MAX_SAMPLES = 3
    private const val MONITOR_TICK_MS = 100L

    private val lock = Object()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val started = AtomicBoolean(false)
    @Volatile private var running = false
    @Volatile private var monitorThread: Thread? = null
    @Volatile private var foreground = false
    @Volatile private var lastUiPhase = "startup"
    @Volatile private var lastUiRevision = -1L
    @Volatile private var unclosedSummary = "unknown"
    @Volatile private var snapshotBytes = 0L
    @Volatile private var messageCount = 0
    @Volatile private var maxMessageChars = 0
    private var generation = 0
    private var heartbeatInFlight = false
    private var heartbeatPostedAtMs = 0L
    private var lastPostAtMs = 0L
    private var episodeStartMs = 0L
    private var episodeSamples = 0
    private var episodeIncident = ""
    private var episodeCounter = 0
    private var recoveryPendingMs = -1L

    private data class SampleJob(val incident: String, val index: Int, val blockedMs: Long)

    fun install() {
        if (!started.compareAndSet(false, true)) return
        running = true
        val thread = Thread({ monitorLoop() }, "LumaFreezeWatchdog")
        thread.isDaemon = true
        thread.priority = Thread.MIN_PRIORITY
        monitorThread = thread
        thread.start()
    }

    fun onForeground() {
        synchronized(lock) {
            generation++
            foreground = true
            heartbeatInFlight = false
            heartbeatPostedAtMs = 0L
            lastPostAtMs = 0L
            resetEpisodeLocked()
            lock.notifyAll()
        }
    }

    fun onBackground() {
        synchronized(lock) {
            generation++
            foreground = false
            heartbeatInFlight = false
            heartbeatPostedAtMs = 0L
            resetEpisodeLocked()
            lock.notifyAll()
        }
    }

    fun isForeground(): Boolean = foreground

    fun noteUiState(phase: String, revision: Long) {
        val sanitized = phase.takeIf { it.matches(Regex("^[a-z][a-z0-9_.-]{0,31}$")) } ?: "other"
        lastUiPhase = sanitized
        if (revision >= 0L) lastUiRevision = revision
    }

    fun updateSnapshotMetrics(bytes: Long, messages: Int, maxChars: Int) {
        snapshotBytes = bytes.coerceAtLeast(0L)
        messageCount = messages.coerceAtLeast(0)
        maxMessageChars = maxChars.coerceAtLeast(0)
    }

    fun noteUnclosedOperations(summary: String) {
        val clean = summary.takeIf { it.isNotEmpty() && it.length <= 160 && it.matches(Regex("^[A-Za-z0-9_=,.: -]+$")) } ?: "unknown"
        unclosedSummary = clean
    }

    fun lastUiPhase(): String = lastUiPhase

    fun lastUiRevision(): Long = lastUiRevision

    private fun resetEpisodeLocked() {
        episodeStartMs = 0L
        episodeSamples = 0
        episodeIncident = ""
        recoveryPendingMs = -1L
    }

    private fun monitorLoop() {
        while (running) {
            var recovery: Pair<String, Long>? = null
            var sample: SampleJob? = null
            var waitMs = MONITOR_TICK_MS
            synchronized(lock) {
                if (!foreground) {
                    waitMs = 200L
                } else if (excludingDebugger()) {
                    resetEpisodeLocked()
                    heartbeatInFlight = false
                } else {
                    val now = SystemClock.uptimeMillis()
                    if (recoveryPendingMs >= 0L && episodeIncident.isNotEmpty()) {
                        recovery = episodeIncident to recoveryPendingMs
                        resetEpisodeLocked()
                    } else {
                        if (!heartbeatInFlight && now - lastPostAtMs >= HEARTBEAT_INTERVAL_MS) {
                            heartbeatInFlight = true
                            heartbeatPostedAtMs = now
                            lastPostAtMs = now
                            val token = generation
                            mainHandler.post { onHeartbeat(token) }
                        }
                        if (heartbeatInFlight) {
                            val elapsed = now - heartbeatPostedAtMs
                            if (elapsed >= FREEZE_THRESHOLD_MS) {
                                val index = ((elapsed / FREEZE_THRESHOLD_MS).toInt()).coerceIn(1, MAX_SAMPLES)
                                if (index > episodeSamples) {
                                    if (episodeStartMs == 0L) {
                                        episodeStartMs = heartbeatPostedAtMs
                                        episodeCounter++
                                        episodeIncident = "${LumaDiag.currentRunId()}-$episodeCounter"
                                    }
                                    episodeSamples = index
                                    sample = SampleJob(episodeIncident, index, elapsed)
                                }
                            }
                        }
                    }
                }
            }
            if (recovery != null) writeRecovery(recovery.first, recovery.second)
            if (sample != null) writeSample(sample)
            try {
                Thread.sleep(waitMs)
            } catch (_: InterruptedException) {
                if (!running) break
            }
        }
    }

    private fun excludingDebugger(): Boolean = runCatching { Debug.isDebuggerConnected() }.getOrDefault(false)

    private fun onHeartbeat(token: Int) {
        synchronized(lock) {
            if (token != generation) return
            val now = SystemClock.uptimeMillis()
            heartbeatInFlight = false
            if (!foreground) {
                resetEpisodeLocked()
                return
            }
            if (episodeSamples > 0 && episodeIncident.isNotEmpty() && episodeStartMs > 0L) {
                recoveryPendingMs = (now - episodeStartMs).coerceAtLeast(0L)
            } else {
                resetEpisodeLocked()
            }
        }
    }

    private fun writeSample(job: SampleJob) {
        try {
            val mainThread = Looper.getMainLooper().thread
            val mainFrames = DiagSanitizer.throwableFrames(mainThread.stackTrace, 64)
            val workers = workerStacks(mainThread)
            val memory = memorySnapshot()
            val json = JSONObject().apply {
                put("schema", 1)
                put("capturedAt", DiagFiles.isoUtc(System.currentTimeMillis()))
                put("incident", job.incident)
                put("state", "suspected_freeze")
                put("blockedMs", job.blockedMs)
                put("build", LumaDiag.currentBuildId())
                put("run", LumaDiag.currentRunId())
                put("lastUiPhase", lastUiPhase)
                put("lastUiRevision", lastUiRevision)
                put("frames", JSONArray(mainFrames))
                put("mainThread", JSONObject().put("label", "main").put("frames", JSONArray(mainFrames)))
                put("workerStacks", workers)
                put("unclosedOps", unclosedSummary)
                put("queueDepth", LumaDiag.queueDepth())
                put("memory", memory)
                put("snapshot", JSONObject().apply {
                    put("snapshotBytes", snapshotBytes)
                    put("messageCount", messageCount)
                    put("maxMessageChars", maxMessageChars)
                })
            }
            val name = "f${job.incident}.${job.index.toString().padStart(2, '0')}.json"
            LumaDiag.faultWrite("freeze", name, json)
        } catch (_: Throwable) {
        }
    }

    private fun writeRecovery(incident: String, blockedMs: Long) {
        try {
            val json = JSONObject().apply {
                put("schema", 1)
                put("capturedAt", DiagFiles.isoUtc(System.currentTimeMillis()))
                put("incident", incident)
                put("state", "recovered")
                put("blockedMs", blockedMs)
                put("build", LumaDiag.currentBuildId())
                put("run", LumaDiag.currentRunId())
            }
            LumaDiag.faultWrite("freeze", "f$incident.recovered.json", json)
        } catch (_: Throwable) {
        }
    }

    private fun workerStacks(mainThread: Thread): JSONArray {
        val out = JSONArray()
        val self = Thread.currentThread()
        val monitorName = monitorThread?.name ?: "LumaFreezeWatchdog"
        val all = runCatching { Thread.getAllStackTraces() }.getOrNull() ?: return out
        var index = 0
        for ((thread, stack) in all) {
            if (index >= 6) break
            if (thread === mainThread || thread === self) continue
            if (thread.name == monitorName || thread.name == "LumaDiagWriter") continue
            val frames = DiagSanitizer.throwableFrames(stack, 24)
            if (frames.none { it.startsWith("io.github.modao7067.luma.") || it.startsWith("com.termux.") }) continue
            index++
            out.put(JSONObject().put("label", "worker-$index").put("frames", JSONArray(frames)))
        }
        return out
    }

    private fun memorySnapshot(): JSONObject = JSONObject().apply {
        put("gcCount", runtimeStat("art.gc.gc-count"))
        put("gcTimeMs", runtimeStat("art.gc.gc-time"))
        put("blockingGcCount", runtimeStat("art.gc.blocking-gc-count"))
        put("blockingGcTimeMs", runtimeStat("art.gc.blocking-gc-time"))
        val runtime = Runtime.getRuntime()
        put("javaHeapUsed", runtime.totalMemory() - runtime.freeMemory())
        put("javaHeapTotal", runtime.totalMemory())
        put("javaHeapMax", runtime.maxMemory())
        put("nativeHeapAllocated", runCatching { Debug.getNativeHeapAllocatedSize() }.getOrDefault(-1L))
    }

    private fun runtimeStat(key: String): Long = runCatching { Debug.getRuntimeStat(key)?.toLongOrNull() }.getOrNull() ?: -1L
}
