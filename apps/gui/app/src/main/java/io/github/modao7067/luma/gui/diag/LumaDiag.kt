package io.github.modao7067.luma.gui.diag

import io.github.modao7067.luma.gui.agent.ProtocolDiagnosticEvent
import io.github.modao7067.luma.diag.DiagEpoch
import io.github.modao7067.luma.diag.LumaDiagCore
import io.github.modao7067.luma.gui.agent.ProtocolDiagnosticSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class LumaDiagState(
    val logPath: String = "",
    val staging: Boolean = false,
    val externalAvailable: Boolean = true,
    val usedBytes: Long = 0L,
    val lastWriteMs: Long = 0L,
    val deepUntilMs: Long = 0L,
    val loaded: Boolean = false,
    val readFailed: Boolean = false,
)

internal object LumaDiag {
    private const val MAX_QUEUE_EVENTS = 512
    private const val MAX_QUEUE_BYTES = 1024 * 1024L
    private const val FLUSH_BYTES = 32 * 1024L
    private const val SHARD_LIMIT = 1024 * 1024L
    private const val ORDINARY_BUDGET = 25L * 1024 * 1024
    private const val FAULT_BUDGET = 5L * 1024 * 1024
    private const val RETENTION_MS = 7L * 24 * 60 * 60 * 1000
    private const val DEEP_DURATION_MS = 15L * 60 * 1000
    private val FAULT_DIRS = setOf("crash", "freeze", "exit")
    private val ORDINARY_MODULES = listOf("app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces")

    private data class Queued(val module: String, val bytes: ByteArray, val urgent: Boolean)
    private data class ShardInfo(val root: File, val file: File, val date: String, val seq: Int, var size: Long)

    private val lock = Object()
    private val queue = ArrayDeque<Queued>()
    private var queueBytes = 0L
    private var seqCounter = 0L
    private var controls = ArrayList<() -> Unit>()
    private var flushRequested = false
    private var writingBatch = false
    private var lastFlushAttemptMs = 0L
    private var droppedCount = 0L
    private var dropWindowStartMs = 0L
    private var snapshotDirty = true
    private var deepWritePending = false
    private var reconcileRequested = true
    private var lastReconcileMs = 0L
    private var lastCleanupMs = 0L
    private var lastStateScanMs = 0L

    private val ids = DiagIdMapper()
    @Volatile private var initialized = false
    @Volatile private var writerRunning = false
    @Volatile private var writerThread: Thread? = null
    @Volatile private var externalProvider: (() -> File?)? = null
    @Volatile private var stagingRoot: File = File("diag-staging")
    @Volatile private var stateDir: File = File("diag-state")
    @Volatile private var procLabel = "main"
    @Volatile private var runId = DiagFiles.runId()
    @Volatile private var buildIdValue = "unknown"
    @Volatile private var localEpoch = 0L
    @Volatile private var lastWriteMs = 0L
    @Volatile private var deepUntilMs = 0L
    @Volatile private var stagingActive = false
    @Volatile private var deviceSnapshot: JSONObject? = null
    @Volatile private var versionSnapshot: JSONObject? = null
    @Volatile private var environmentSnapshot: JSONObject? = null
    @Volatile private var pendingEnvironment: JSONObject? = null
    private val shards = HashMap<String, ShardInfo>()
    private val shardSeq = HashMap<String, Int>()
    private val faultLock = Any()
    private val state = MutableStateFlow(LumaDiagState())
    val uiState: StateFlow<LumaDiagState> = state.asStateFlow()

    fun initialize(
        externalRoot: (() -> File?)?,
        stagingRoot: File,
        stateDir: File,
        proc: String,
        runId: String = DiagFiles.runId(),
        buildId: String = "unknown",
        device: JSONObject? = null,
        version: JSONObject? = null,
        environment: JSONObject? = null,
    ) {
        synchronized(lock) {
            if (initialized) return
            externalProvider = externalRoot
            this.stagingRoot = stagingRoot
            this.stateDir = stateDir
            procLabel = if (proc in setOf("main", "root", "bridge")) proc else "main"
            this.runId = runId
            buildIdValue = buildId
            deviceSnapshot = device
            versionSnapshot = version
            environmentSnapshot = environment
            seqCounter = 0L
            localEpoch = readEpochFile(stateDir)
            deepUntilMs = 0L
            lastWriteMs = 0L
            stagingActive = false
            initialized = true
            writerRunning = true
            val thread = Thread({ writerLoop() }, "LumaDiagWriter")
            thread.isDaemon = true
            thread.priority = Thread.MIN_PRIORITY
            writerThread = thread
            thread.start()
        }
    }

    fun isInitialized(): Boolean = initialized

    fun currentRunId(): String = runId

    fun currentBuildId(): String = buildIdValue

    fun deepActive(): Boolean {
        val until = deepUntilMs
        if (until <= 0L) return false
        if (System.currentTimeMillis() >= until) {
            deepUntilMs = 0L
            synchronized(lock) { deepWritePending = true; lock.notifyAll() }
            return false
        }
        return true
    }

    fun deepUntilMs(): Long = deepUntilMs

    fun setDeepMode(enabled: Boolean) {
        deepUntilMs = if (enabled) System.currentTimeMillis() + DEEP_DURATION_MS else 0L
        runCatching {
            val core = LumaDiagCore.get()
            if (core != null) {
                if (enabled) core.enableDeepMode(DEEP_DURATION_MS) else core.disableDeepMode()
            }
        }
        synchronized(lock) { deepWritePending = true; lock.notifyAll() }
        state.value = state.value.copy(deepUntilMs = deepUntilMs)
    }

    fun queueDepth(): Int = synchronized(lock) { queue.size }

    fun session(raw: String?): String? = ids.session(raw)
    fun trace(raw: String?): String? = ids.trace(raw)
    fun span(raw: String?): String? = ids.span(raw)
    fun parent(raw: String?): String? = ids.parent(raw)
    fun submission(raw: String?): String? = ids.submission(raw)

    fun emit(module: String, event: String, fields: Map<String, Any?> = emptyMap(), urgent: Boolean = false) {
        if (!initialized) return
        val deep = deepActive()
        val sanitized = DiagSanitizer.sanitizeFields(module, event, fields, deep) ?: return
        enqueueInternal(module, event, sanitized, urgent, allowDrop = true)
    }

    private fun enqueueInternal(module: String, event: String, sanitized: JSONObject, urgent: Boolean, allowDrop: Boolean) {
        synchronized(lock) {
            if (!initialized || !writerRunning) return
            if (allowDrop && (queue.size >= MAX_QUEUE_EVENTS || queueBytes >= MAX_QUEUE_BYTES)) {
                droppedCount++
                if (dropWindowStartMs == 0L) dropWindowStartMs = System.currentTimeMillis()
                return
            }
            val seq = ++seqCounter
            val line = JSONObject().apply {
                put("v", 1)
                put("ts", DiagFiles.isoUtc(System.currentTimeMillis()))
                put("monoMs", System.nanoTime() / 1_000_000L)
                put("run", runId)
                put("seq", seq)
                put("module", module)
                put("event", event)
                val keys = sanitized.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, sanitized.get(key))
                }
            }.toString().toByteArray(Charsets.UTF_8)
            val bytes = ByteArray(line.size + 1)
            System.arraycopy(line, 0, bytes, 0, line.size)
            bytes[line.size] = '\n'.code.toByte()
            if (allowDrop && queueBytes + bytes.size > MAX_QUEUE_BYTES) {
                droppedCount++
                if (dropWindowStartMs == 0L) dropWindowStartMs = System.currentTimeMillis()
                return
            }
            queue.addLast(Queued(module, bytes, urgent))
            queueBytes += bytes.size
            lock.notifyAll()
        }
    }

    fun recordBridgeEvent(event: SanitizedDiagEvent) {
        if (!DiagSanitizer.isModule(event.module)) return
        val fields = LinkedHashMap<String, Any?>()
        fields["sourceRun"] = event.originRun
        fields["sourceSeq"] = event.originSeq
        val keys = event.fields.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = event.fields.opt(key)
            if (value != null && value != JSONObject.NULL) fields[key] = value
        }
        val core = runCatching { LumaDiagCore.get() }.getOrNull()
        if (core != null) {
            val imported = LinkedHashMap<String, Any?>()
            val importedKeys = event.fields.keys()
            while (importedKeys.hasNext()) {
                val key = importedKeys.next()
                val value = event.fields.opt(key)
                if (value != null && value != JSONObject.NULL) imported[key] = value
            }
            if (runCatching { core.recordImported(event.module, event.event, imported, event.originRun, event.originSeq) }.getOrDefault(false)) return
        }
        emit(event.module, event.event, fields)
    }

    fun recordBridgeHealth(
        health: JSONObject?,
        sessionId: String? = null,
        url: String? = null,
        token: String? = null,
        protocolTag: String? = null,
    ) {
        val source = health ?: return
        val fields = LinkedHashMap<String, Any?>()
        ids.session(sessionId)?.let { fields["session"] = it }
        fields["site"] = "NativeCliSession.connectClient"
        fields["result"] = "ok"
        source.optString("carrierRevision").takeIf { it.isNotBlank() }?.let { fields["revision"] = it }
        source.optString("carrierRevision").takeIf { it.isNotBlank() }?.let { fields["carrierRevision"] = it }
        val protocol = protocolTag?.takeIf { it.isNotBlank() }
            ?: source.optString("nativeProtocol").takeIf { it.isNotBlank() }
            ?: source.optString("protocol").takeIf { it.isNotBlank() }
        if (protocol != null) fields["protocol"] = protocol
        val diag = source.optInt("diagProtocol", -1)
        if (diag >= 0) fields["diagProtocol"] = diag
        emit("bridge", "bridge.health", fields, urgent = false)
        if (url != null && sessionId != null) BridgeDiagnosticsPuller.onHealth(url, token, source, sessionId)
    }

    fun recordProtocolEvent(event: ProtocolDiagnosticEvent) {
        val module = event.module
        if (!DiagSanitizer.isModule(module)) return
        val fields = LinkedHashMap<String, Any?>()
        ids.session(event.session)?.let { fields["session"] = it }
        ids.trace(event.trace)?.let { fields["trace"] = it }
        ids.span(event.span)?.let { fields["span"] = it }
        if (event.protocol.isNotBlank()) fields["protocol"] = event.protocol
        if (event.site.isNotBlank()) fields["site"] = event.site
        if (event.phase.isNotBlank()) fields["phase"] = event.phase
        if (event.attempt > 0) fields["attempt"] = event.attempt
        if (event.durationMs >= 0L) fields["durationMs"] = event.durationMs
        if (event.result.isNotBlank()) fields["result"] = event.result
        if (event.errorType.isNotBlank()) fields["errorType"] = event.errorType
        if (event.httpStatus > 0) fields["httpStatus"] = event.httpStatus
        if (event.bytes >= 0L) fields["bytes"] = event.bytes
        if (event.tool.isNotBlank()) fields["tool"] = event.tool
        if (event.decision.isNotBlank()) fields["decision"] = event.decision
        if (event.revision.isNotBlank()) fields["revision"] = event.revision
        fields["source"] = event.source
        emit(module, event.event, fields, urgent = false)
    }

    fun protocolDiagnosticSink(): ProtocolDiagnosticSink = { event -> recordProtocolEvent(event) }

    fun snapshotApplyBegin(sessionId: String, revision: Long, traceId: String? = null, attempt: Int = 0, source: String = "live") {
        val fields = LinkedHashMap<String, Any?>()
        ids.session(sessionId)?.let { fields["session"] = it }
        ids.trace(traceId)?.let { fields["trace"] = it }
        if (revision >= 0L) fields["revision"] = revision
        if (attempt > 0) fields["attempt"] = attempt
        fields["source"] = source
        fields["phase"] = "begin"
        emit("ui", "snapshot.apply.begin", fields, urgent = false)
    }

    fun snapshotApplyEnd(
        sessionId: String,
        revision: Long,
        durationMs: Long,
        snapshotBytes: Long,
        messageCount: Int,
        maxMessageChars: Int,
        traceId: String? = null,
        attempt: Int = 0,
        source: String = "live",
    ) {
        val fields = LinkedHashMap<String, Any?>()
        ids.session(sessionId)?.let { fields["session"] = it }
        ids.trace(traceId)?.let { fields["trace"] = it }
        if (revision >= 0L) fields["revision"] = revision
        if (attempt > 0) fields["attempt"] = attempt
        fields["source"] = source
        fields["phase"] = "end"
        if (durationMs >= 0L) fields["durationMs"] = durationMs
        if (snapshotBytes >= 0L) fields["bytes"] = snapshotBytes
        fields["metrics"] = linkedMapOf(
            "snapshotBytes" to snapshotBytes.coerceAtLeast(0L),
            "messageCount" to messageCount.coerceAtLeast(0),
            "maxMessageChars" to maxMessageChars.coerceAtLeast(0),
        )
        emit("ui", "snapshot.apply.end", fields, urgent = false)
        updateSnapshotMetrics(snapshotBytes, messageCount, maxMessageChars)
        noteUiPhase("snapshot", revision)
    }

    fun updateSnapshotMetrics(snapshotBytes: Long, messageCount: Int, maxMessageChars: Int) {
        FreezeWatchdog.updateSnapshotMetrics(snapshotBytes, messageCount, maxMessageChars)
    }

    fun noteUiPhase(phase: String, revision: Long) {
        FreezeWatchdog.noteUiState(phase, revision)
    }

    fun updateEnvironmentSnapshot(mode: String, installed: Boolean?, rootReachable: Boolean?) {
        val snapshot = buildSnapshot(
            mapOf(
                "mode" to (mode.takeIf { it.isNotBlank() } ?: "unknown"),
                "installed" to (installed?.toString() ?: "unknown"),
                "rootReachable" to (rootReachable?.toString() ?: "unknown"),
            ),
        )
        pendingEnvironment = snapshot
        synchronized(lock) { snapshotDirty = true; lock.notifyAll() }
    }

    fun observeBridgeEndpoint(url: String, token: String?, health: JSONObject?) {
        BridgeDiagnosticsPuller.onHealth(url, token, health)
    }

    fun detachBridgeEndpoint(url: String?, sessionId: String? = null) {
        BridgeDiagnosticsPuller.detach(url, sessionId)
    }

    fun faultWrite(category: String, name: String, json: JSONObject): Boolean {
        if (category !in FAULT_DIRS) return false
        if (!name.matches(Regex("^[A-Za-z0-9._-]{1,96}$"))) return false
        val payload = (json.toString() + "\n").toByteArray(Charsets.UTF_8)
        val external = resolveExternalRoot()
        synchronized(faultLock) {
            if (external != null) {
                val target = File(File(external, category), name)
                if (DiagFiles.writeDirect(target, payload)) return true
            }
            val staged = File(File(stagingRoot, category), name)
            return DiagFiles.writeDirect(staged, payload)
        }
    }

    fun managedRootsForExport(): List<Pair<String, File>> {
        val result = ArrayList<Pair<String, File>>()
        val ext = externalRoot()
        if (ext != null) result.add("log" to ext)
        result.add("staging" to stagingRoot)
        return result
    }

    fun flushForExport(timeoutMs: Long = 500L): Boolean {
        val coreOk = runCatching { LumaDiagCore.get()?.flushForExport(timeoutMs) ?: true }.getOrDefault(false)
        if (!initialized || !writerRunning) return coreOk
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.coerceAtLeast(0L))
        synchronized(lock) {
            flushRequested = true
            lock.notifyAll()
            while ((queue.isNotEmpty() || writingBatch) && writerRunning) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                val millis = remaining / 1_000_000L
                val nanos = (remaining % 1_000_000L).toInt()
                try {
                    lock.wait(millis, nanos)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            val incomplete = queue.isNotEmpty() || writingBatch
            flushRequested = false
            return !incomplete && coreOk
        }
    }

    fun clearLogs(): Boolean {
        if (!initialized) return false
        val done = CountDownLatch(1)
        val result = AtomicBoolean(false)
        val action = {
            try {
                result.set(clearLogsOnWriter())
            } finally {
                done.countDown()
            }
        }
        if (Thread.currentThread() === writerThread) {
            action()
            return result.get()
        }
        synchronized(lock) {
            controls.add(action)
            lock.notifyAll()
        }
        return try {
            done.await(5, TimeUnit.SECONDS) && result.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun refreshState() {
        if (!initialized) return
        try {
            val ext = resolveExternalRoot()
            val stagingHasFiles = DiagFiles.walkManagedFiles(stagingRoot, 1).isNotEmpty()
            var used = 0L
            var newest = lastWriteMs
            if (ext != null) {
                used += DiagFiles.dirSize(ext)
                newest = maxOf(newest, newestModified(ext))
            }
            if (stagingRoot.isDirectory) {
                used += DiagFiles.dirSize(stagingRoot)
                newest = maxOf(newest, newestModified(stagingRoot))
            }
            val activeUntil = deepUntilMs.takeIf { it > System.currentTimeMillis() } ?: 0L
            if (activeUntil == 0L && deepUntilMs > 0L) deepUntilMs = 0L
            val displayPath = ext?.absolutePath ?: stagingRoot.absolutePath
            state.value = LumaDiagState(
                logPath = displayPath,
                staging = ext == null || stagingHasFiles,
                externalAvailable = ext != null,
                usedBytes = used,
                lastWriteMs = newest,
                deepUntilMs = activeUntil,
                loaded = true,
                readFailed = false,
            )
            lastWriteMs = newest
        } catch (_: Exception) {
            state.value = state.value.copy(loaded = true, readFailed = true)
        }
    }

    fun shutdownForTesting() {
        val thread = synchronized(lock) {
            if (!initialized) return
            writerRunning = false
            lock.notifyAll()
            writerThread
        }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(1500L) }
        }
        synchronized(lock) {
            queue.clear()
            queueBytes = 0L
            controls.clear()
            seqCounter = 0L
            droppedCount = 0L
            dropWindowStartMs = 0L
            flushRequested = false
            writingBatch = false
            shards.clear()
            shardSeq.clear()
            initialized = false
            writerRunning = false
            writerThread = null
            externalProvider = null
            pendingEnvironment = null
            deepUntilMs = 0L
            stagingActive = false
            lastWriteMs = 0L
            snapshotDirty = true
            deepWritePending = false
            reconcileRequested = true
            ids.clear()
        }
        state.value = LumaDiagState()
    }

    private fun externalRoot(): File? = runCatching { externalProvider?.invoke() }.getOrNull()

    private fun resolveExternalRoot(): File? {
        val root = externalRoot() ?: return null
        return try {
            if (root.isDirectory || root.mkdirs()) {
                if (root.canWrite()) root else null
            } else null
        } catch (_: Exception) {
            null
        }
    }

    private fun writeRoot(): File {
        val ext = resolveExternalRoot()
        if (ext != null) {
            stagingActive = false
            return ext
        }
        stagingActive = true
        runCatching { stagingRoot.mkdirs() }
        return stagingRoot
    }

    private fun writerLoop() {
        try {
            initializeWriterState()
            while (writerRunning) {
                val pendingControls = synchronized(lock) {
                    if (controls.isEmpty()) null else controls.toList().also { controls.clear() }
                }
                if (pendingControls != null) {
                    for (control in pendingControls) {
                        runCatching { control() }
                    }
                    continue
                }
                processAuxiliaryWork()
                val batch = drainDueBatch()
                if (batch != null) {
                    synchronized(lock) { writingBatch = true }
                    try {
                        flushBatch(batch)
                    } finally {
                        synchronized(lock) {
                            writingBatch = false
                            if (queue.isEmpty() && flushRequested) flushRequested = false
                            lock.notifyAll()
                        }
                    }
                    continue
                }
                synchronized(lock) {
                    if (!writerRunning) return
                    if (controls.isNotEmpty() || flushRequested) continue
                    val hasDue = queue.isNotEmpty() && (queue.any { it.urgent } || queueBytes >= FLUSH_BYTES || queue.size >= 128 || System.currentTimeMillis() - lastFlushAttemptMs >= 1000L)
                    if (hasDue) continue
                    try {
                        lock.wait(200L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun initializeWriterState() {
        runCatching { stateDir.mkdirs() }
        localEpoch = readEpochFile(stateDir)
        val deepFile = File(stateDir, "deep-until")
        runCatching { if (deepFile.exists()) deepFile.delete() }
        deepUntilMs = 0L
        writeSnapshots()
        performReconcile()
        lastReconcileMs = System.currentTimeMillis()
        lastCleanupMs = System.currentTimeMillis()
    }

    private fun processAuxiliaryWork() {
        var env: JSONObject? = null
        var writeSnapshots = false
        var deepPending = false
        val now = System.currentTimeMillis()
        var doReconcile = false
        var doCleanup = false
        synchronized(lock) {
            if (snapshotDirty) {
                snapshotDirty = false
                writeSnapshots = true
                env = pendingEnvironment
                pendingEnvironment = null
            }
            if (deepWritePending) {
                deepWritePending = false
                deepPending = true
            }
            if (reconcileRequested || (writerRunning && now - lastReconcileMs >= 30_000L)) {
                reconcileRequested = false
                lastReconcileMs = now
                doReconcile = true
            }
            if (now - lastCleanupMs >= 60_000L) {
                lastCleanupMs = now
                doCleanup = true
            }
        }
        if (env != null) environmentSnapshot = env
        if (deepPending) writeDeepModeMarker()
        if (writeSnapshots) writeSnapshots()
        if (doReconcile) performReconcile()
        if (doCleanup) cleanupStorage()
        maybeWriteDroppedSummary()
        val scanNow = System.currentTimeMillis()
        if (scanNow - lastStateScanMs >= 1000L) {
            lastStateScanMs = scanNow
            refreshState()
        }
    }

    private fun writeDeepModeMarker() {
        runCatching {
            stateDir.mkdirs()
            val file = File(stateDir, "deep-until")
            val until = deepUntilMs
            if (until > System.currentTimeMillis()) {
                DiagFiles.atomicWriteText(file, "$until\n")
            } else if (file.exists()) {
                file.delete()
            }
        }
    }

    private fun drainDueBatch(): List<Queued>? = synchronized(lock) {
        if (queue.isEmpty()) {
            if (flushRequested) {
                flushRequested = false
                lock.notifyAll()
            }
            return null
        }
        val now = System.currentTimeMillis()
        val urgent = queue.any { it.urgent }
        val due = flushRequested || urgent || queueBytes >= FLUSH_BYTES || queue.size >= 128 || now - lastFlushAttemptMs >= 1000L
        if (!due) return null
        lastFlushAttemptMs = now
        val drained = ArrayList<Queued>(queue.size)
        while (queue.isNotEmpty()) drained.add(queue.removeFirst())
        queueBytes = 0L
        drained
    }

    private fun flushBatch(batch: List<Queued>) {
        if (batch.isEmpty()) return
        val epoch = readEpochFile(stateDir)
        if (epoch > localEpoch) {
            localEpoch = epoch
            resetShards()
            return
        }
        val grouped = LinkedHashMap<String, MutableList<ByteArray>>()
        for (item in batch) grouped.getOrPut(item.module) { ArrayList() }.add(item.bytes)
        var root = writeRoot()
        var totalBytes = 0L
        for ((module, lines) in grouped) {
            var bytes = ByteArray(lines.sumOf { it.size })
            var offset = 0
            for (line in lines) {
                System.arraycopy(line, 0, bytes, offset, line.size)
                offset += line.size
            }
            var written = appendShard(root, module, bytes)
            if (!written && root != stagingRoot) {
                resetShards()
                root = writeRoot()
                written = appendShard(root, module, bytes)
            }
            if (written) {
                totalBytes += bytes.size
            } else {
                val dropNow = lines.size.toLong()
                synchronized(lock) {
                    droppedCount += dropNow
                    if (dropWindowStartMs == 0L) dropWindowStartMs = System.currentTimeMillis()
                }
            }
        }
        if (totalBytes > 0L) {
            val now = System.currentTimeMillis()
            lastWriteMs = now
            state.value = state.value.copy(
                logPath = root.absolutePath,
                staging = stagingActive,
                externalAvailable = !stagingActive,
                lastWriteMs = now,
            )
        }
    }

    private fun appendShard(root: File, module: String, bytes: ByteArray): Boolean {
        val now = System.currentTimeMillis()
        val date = DiagFiles.utcDate(now)
        val info = shardFor(root, module, date, bytes.size)
        return try {
            val dir = info.file.parentFile ?: return false
            if (!dir.isDirectory && !dir.mkdirs()) return false
            FileOutputStream(info.file, true).use { out ->
                out.write(bytes)
                out.flush()
            }
            info.size += bytes.size
            true
        } catch (_: Exception) {
            shards.remove(module)
            false
        }
    }

    private fun shardFor(root: File, module: String, date: String, incoming: Int): ShardInfo {
        val current = shards[module]
        if (current != null && current.root == root && current.date == date && current.size + incoming <= SHARD_LIMIT) return current
        val seq = (shardSeq[module] ?: 0) + 1
        shardSeq[module] = seq
        val file = File(File(root, module), DiagFiles.shardName(date, procLabel, runId, seq))
        val existing = runCatching { file.length() }.getOrDefault(0L)
        val info = ShardInfo(root, file, date, seq, existing)
        shards[module] = info
        return info
    }

    private fun resetShards() {
        shards.clear()
    }

    private fun maybeWriteDroppedSummary() {
        val summary = synchronized(lock) {
            if (droppedCount <= 0L || queue.size > MAX_QUEUE_EVENTS / 2) return
            val count = droppedCount
            val start = dropWindowStartMs
            droppedCount = 0L
            dropWindowStartMs = 0L
            count to start
        }
        val (count, start) = summary
        val window = if (start > 0L) (System.currentTimeMillis() - start).coerceAtLeast(0L) else 0L
        val fields = LinkedHashMap<String, Any?>()
        fields["dropped"] = count
        fields["reason"] = "overload"
        fields["durationMs"] = window
        val sanitized = DiagSanitizer.sanitizeFields("app", "write.dropped", fields, deepActive()) ?: return
        enqueueInternal("app", "write.dropped", sanitized, urgent = true, allowDrop = true)
    }

    private fun performReconcile() {
        val ext = resolveExternalRoot() ?: return
        if (shards.values.any { it.root == stagingRoot }) resetShards()
        val pendingClear = File(stateDir, "pending-clear")
        if (pendingClear.exists()) {
            if (DiagFiles.deleteTree(ext)) runCatching { pendingClear.delete() }
        }
        val staged = DiagFiles.walkManagedFiles(stagingRoot, 4096)
        if (staged.isEmpty()) {
            if (!stagingRoot.isDirectory || DiagFiles.walkManagedFiles(stagingRoot, 1).isEmpty()) {
                stagingActive = false
            }
            return
        }
        var moved = false
        for (source in staged) {
            if (!DiagFiles.isWithin(stagingRoot, source) || DiagFiles.isSymbolicLink(source)) continue
            val relative = DiagFiles.canonical(source).relativeTo(DiagFiles.canonical(stagingRoot))
            val target = File(ext, relative.path)
            if (!DiagFiles.isWithin(ext, target)) continue
            if (target.exists()) {
                if (target.length() >= source.length()) {
                    runCatching { source.delete() }
                } else {
                    runCatching { target.delete() }
                    if (DiagFiles.copyVerified(source, target)) runCatching { source.delete() }
                }
                moved = true
            } else if (DiagFiles.copyVerified(source, target)) {
                runCatching { source.delete() }
                moved = true
            }
        }
        if (moved) {
            stagingActive = false
            var dir: File? = stagingRoot
            val emptyDirs = ArrayList<File>()
            for (file in DiagFiles.walkManagedFiles(stagingRoot, 4096)) {
                var parent = file.parentFile
                while (parent != null && parent != stagingRoot && DiagFiles.isWithin(stagingRoot, parent)) {
                    if (!emptyDirs.contains(parent)) emptyDirs.add(parent)
                    parent = parent.parentFile
                }
            }
            for (candidate in emptyDirs.sortedByDescending { it.absolutePath.length }) {
                runCatching { if (candidate.list()?.isEmpty() == true) candidate.delete() }
            }
            if (dir == null) dir = stagingRoot
        }
    }

    private fun cleanupStorage() {
        val now = System.currentTimeMillis()
        val roots = listOfNotNull(resolveExternalRoot(), stagingRoot.takeIf { it.isDirectory })
        val active = shards.values.map { DiagFiles.canonical(it.file).path }.toSet()
        val ordinary = ArrayList<File>()
        val faults = ArrayList<File>()
        for (root in roots) {
            for (file in DiagFiles.walkManagedFiles(root, 8192)) {
                val rel = runCatching { DiagFiles.canonical(file).relativeTo(DiagFiles.canonical(root)).path }.getOrNull() ?: continue
                val top = rel.substringBefore(File.separatorChar)
                if (top in FAULT_DIRS) faults.add(file) else ordinary.add(file)
            }
        }
        val kept = ArrayList<File>()
        var retainedBytes = 0L
        for (file in ordinary.filter { DiagFiles.canonical(it).path !in active }.sortedByDescending { it.lastModified() }) {
            val expired = now - file.lastModified() > RETENTION_MS
            val overBudget = retainedBytes + file.length() > ORDINARY_BUDGET
            if (expired || overBudget) {
                runCatching { file.delete() }
            } else {
                kept.add(file)
                retainedBytes += file.length()
            }
        }
        var faultBytes = faults.sumOf { it.length() }
        if (faultBytes > FAULT_BUDGET) {
            for (file in faults.sortedBy { it.lastModified() }) {
                if (faultBytes <= FAULT_BUDGET) break
                val size = file.length()
                if (runCatching { file.delete() }.getOrDefault(false)) faultBytes -= size
            }
        }
    }

    private fun clearLogsOnWriter(): Boolean {
        shards.clear()
        shardSeq.clear()
        synchronized(lock) {
            queue.clear()
            queueBytes = 0L
            seqCounter = 0L
            droppedCount = 0L
            dropWindowStartMs = 0L
            flushRequested = false
            lock.notifyAll()
        }
        val core = runCatching { LumaDiagCore.get() }.getOrNull()
        val coreOk = if (core != null) runCatching { core.clearLogs() }.getOrDefault(false) else true
        val incremented = if (core != null) DiagEpoch.read(stateDir) else DiagEpoch.increment(stateDir)
        val nextEpoch = maxOf(incremented, readEpochFile(stateDir), localEpoch + 1L)
        if (incremented <= 0L) {
            runCatching { stateDir.mkdirs() }
            DiagFiles.atomicWriteText(File(stateDir, "epoch"), "$nextEpoch\n")
        }
        localEpoch = nextEpoch
        runCatching { pendingEnvironment = null }
        synchronized(lock) { snapshotDirty = false }
        var ok = coreOk && DiagFiles.deleteTree(stagingRoot)
        val ext = resolveExternalRoot()
        if (ext != null) {
            if (!DiagFiles.deleteTree(ext)) {
                DiagEpoch.writePendingClear(stateDir, nextEpoch)
                ok = false
            } else {
                DiagEpoch.clearPendingClear(stateDir)
            }
        } else {
            DiagEpoch.writePendingClear(stateDir, nextEpoch)
        }
        runCatching { DiagFiles.deleteTree(stagingRoot) }
        lastWriteMs = 0L
        refreshState()
        return ok
    }

    private fun readEpochFile(dir: File): Long = DiagEpoch.read(dir)

    private fun buildSnapshot(extra: Map<String, Any?>): JSONObject {
        val now = System.currentTimeMillis()
        val obj = JSONObject()
        obj.put("schema", 1)
        obj.put("capturedAt", DiagFiles.isoUtc(now))
        obj.put("run", runId)
        obj.put("build", buildIdValue)
        for ((key, value) in extra) {
            obj.put(key, value ?: "unknown")
        }
        return obj
    }

    private fun writeSnapshots() {
        val root = writeRoot()
        val README = listOf(
            "Luma diagnostics",
            "Directories: app, ui, runtime, bridge, cli, terminal, network, traces, crash, freeze, exit.",
            "Time: UTC ISO-8601; durations in milliseconds; monoMs is a monotonic millisecond counter.",
            "Events are allowlisted at write time. No prompts, code, terminal output, URLs, paths or credentials are recorded.",
            "Version: build, run and schema are recorded in version.json, device.json and environment.json.",
        ).joinToString("\n", postfix = "\n")
        runCatching { DiagFiles.atomicWriteText(File(root, "README.txt"), README) }
        val deviceBase = buildSnapshot(
            mapOf(
                "api" to "unknown", "release" to "unknown", "model" to "unknown",
                "abi" to "unknown", "memoryClass" to "unknown",
            ),
        )
        val versionBase = buildSnapshot(
            mapOf(
                "appVersionName" to "unknown", "appVersionCode" to "unknown",
                "cliBridgeRevision" to "unknown", "packagedBridgeRevision" to "unknown",
                "handshakeBridgeRevision" to "unknown", "knownCliVersions" to "unknown",
            ),
        )
        val envBase = buildSnapshot(
            mapOf("mode" to "unknown", "installed" to "unknown", "rootReachable" to "unknown"),
        )
        val device = mergeSnapshot(deviceBase, deviceSnapshot)
        val version = mergeSnapshot(versionBase, versionSnapshot)
        val environment = mergeSnapshot(envBase, environmentSnapshot)
        runCatching { DiagFiles.atomicWriteText(File(root, "device.json"), device.toString(2) + "\n") }
        runCatching { DiagFiles.atomicWriteText(File(root, "version.json"), version.toString(2) + "\n") }
        runCatching { DiagFiles.atomicWriteText(File(root, "environment.json"), environment.toString(2) + "\n") }
    }

    private fun mergeSnapshot(base: JSONObject, override: JSONObject?): JSONObject {
        if (override == null) return base
        val keys = override.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val value = override.opt(key)
            if (value != null && value != JSONObject.NULL) base.put(key, value)
        }
        return base
    }

    private fun newestModified(root: File): Long {
        var newest = 0L
        for (file in DiagFiles.walkManagedFiles(root, 4096)) {
            val modified = runCatching { file.lastModified() }.getOrDefault(0L)
            if (modified > newest) newest = modified
        }
        return newest
    }
}
