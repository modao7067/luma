package io.github.modao7067.luma.gui.session

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong

internal class CoalescingAtomicFileWriter<T>(
    private val threadName: String,
    private val pathNotWritableMessage: (File) -> String,
    private val writeFailedFallback: () -> String,
    private val verifyInWorker: Boolean,
    private val serialize: (T) -> ByteArray,
) {
    internal class BatchState {
        var done = false
        var failure: Throwable? = null
        val callbacks = mutableListOf<() -> Unit>()
    }

    private data class PendingWrite<T>(
        val target: File,
        val payload: T,
        val writer: (File, ByteArray) -> Unit,
        val batch: BatchState,
        val snapshotSeq: Long?,
    )

    private val writeLock = Object()
    private val snapshotSeqCounter = AtomicLong(0L)
    private val pendingWrites = LinkedHashMap<String, PendingWrite<T>>()
    private val activeByKey = HashMap<String, Int>()
    private val latestEnqueuedSeqByKey = HashMap<String, Long>()
    private val latestBatchByKey = HashMap<String, BatchState>()
    private val lastAsyncBatch = HashMap<String, BatchState>()
    private var workerStarted = false

    fun nextSnapshotSeq(): Long = snapshotSeqCounter.incrementAndGet()

    fun verifyWritableTarget(file: File) {
        val parent = file.parentFile
        if (file.isDirectory || (parent != null && (parent.isFile || (!parent.exists() && !parent.mkdirs()) || !parent.canWrite()))) {
            throw IOException(pathNotWritableMessage(file))
        }
    }

    private fun asIoException(failure: Throwable): IOException =
        failure as? IOException ?: IOException(failure.message ?: writeFailedFallback(), failure)

    private fun ensureWorkerLocked() {
        if (workerStarted) return
        workerStarted = true
        Thread({
            while (true) {
                val (key, next) = synchronized(writeLock) {
                    while (pendingWrites.isEmpty()) {
                        writeLock.wait()
                    }
                    val firstKey = pendingWrites.keys.first()
                    activeByKey[firstKey] = (activeByKey[firstKey] ?: 0) + 1
                    firstKey to pendingWrites.remove(firstKey)!!
                }
                var writeFailure: Throwable? = null
                try {
                    if (verifyInWorker) {
                        verifyWritableTarget(next.target)
                    }
                    next.writer(next.target, serialize(next.payload))
                } catch (failure: Throwable) {
                    writeFailure = failure
                } finally {
                    val callbacksToRun = synchronized(writeLock) {
                        next.batch.failure = writeFailure
                        next.batch.done = true
                        val drained = if (writeFailure == null && next.batch.callbacks.isNotEmpty()) {
                            next.batch.callbacks.toList().also { next.batch.callbacks.clear() }
                        } else {
                            next.batch.callbacks.clear()
                            emptyList()
                        }
                        if (writeFailure == null) {
                            val tracked = lastAsyncBatch[key]
                            if (tracked != null && tracked.done) {
                                lastAsyncBatch.remove(key)
                            }
                        }
                        val rem = (activeByKey[key] ?: 1) - 1
                        if (rem <= 0) activeByKey.remove(key) else activeByKey[key] = rem
                        writeLock.notifyAll()
                        drained
                    }
                    callbacksToRun.forEach { callback -> runCatching { callback() } }
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }

    fun enqueueWrite(
        target: File,
        payload: T,
        writer: (File, ByteArray) -> Unit,
        onCommitted: (() -> Unit)? = null,
        trackForFlush: Boolean,
        snapshotSeq: Long? = null,
    ): BatchState {
        var invokeImmediately: (() -> Unit)? = null
        val batch = synchronized(writeLock) {
            ensureWorkerLocked()
            val key = target.absolutePath
            val existing = pendingWrites[key]
            if (snapshotSeq != null) {
                val latestSeq = latestEnqueuedSeqByKey[key] ?: 0L
                if (snapshotSeq < latestSeq) {
                    val latestBatch = existing?.batch ?: latestBatchByKey[key]
                    if (latestBatch != null) {
                        if (onCommitted != null) {
                            if (!latestBatch.done) {
                                latestBatch.callbacks.add(onCommitted)
                            } else if (latestBatch.failure == null) {
                                invokeImmediately = onCommitted
                            }
                        }
                        if (trackForFlush && !latestBatch.done) {
                            lastAsyncBatch[key] = latestBatch
                        }
                        return@synchronized latestBatch
                    }
                }
            }
            val targetBatch = existing?.batch ?: BatchState()
            if (onCommitted != null) {
                targetBatch.callbacks.add(onCommitted)
            }
            if (snapshotSeq != null) {
                latestEnqueuedSeqByKey[key] = snapshotSeq
                latestBatchByKey[key] = targetBatch
            }
            pendingWrites[key] = PendingWrite(target, payload, writer, targetBatch, snapshotSeq)
            if (trackForFlush) {
                lastAsyncBatch[key] = targetBatch
            }
            writeLock.notifyAll()
            targetBatch
        }
        invokeImmediately?.let { runCatching { it() } }
        return batch
    }

    fun awaitBatch(batch: BatchState) {
        synchronized(writeLock) {
            while (!batch.done) {
                writeLock.wait()
            }
            batch.failure?.let { throw asIoException(it) }
        }
    }

    fun drainWrites(key: String, rethrowError: Boolean) {
        synchronized(writeLock) {
            while (pendingWrites.containsKey(key) || (activeByKey[key] ?: 0) > 0) {
                writeLock.wait()
            }
            val batch = lastAsyncBatch.remove(key)
            if (rethrowError && batch?.failure != null) {
                throw asIoException(batch.failure!!)
            }
        }
    }

    companion object {
        fun defaultWriteAtomic(target: File, bytes: ByteArray) {
            val atomic = AtomicFile(target)
            val output = atomic.startWrite()
            try {
                output.write(bytes)
                atomic.finishWrite(output)
            } catch (failure: Throwable) {
                atomic.failWrite(output)
                throw failure
            }
        }
    }
}
