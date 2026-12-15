package io.github.modao7067.luma.gui.session

import io.github.modao7067.luma.gui.i18n.tr

import android.util.AtomicFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal class SessionCommandStore internal constructor(
    private val baseFile: File,
    private val reader: (File) -> ByteArray? = ::defaultReadAtomic,
    private val writer: (File, ByteArray) -> Unit = CoalescingAtomicFileWriter.Companion::defaultWriteAtomic,
) {
    constructor(file: File) : this(file, ::defaultReadAtomic, CoalescingAtomicFileWriter.Companion::defaultWriteAtomic)
    data class Entry(val requestId: String, val payload: String, val sessionId: String, val submissionId: String?,
                     var state: String = "reserved", var error: String? = null)
    val entries = linkedMapOf<String, Entry>()
    var error: String? = null; private set
    init {
        fileWriter.drainWrites(baseFile.absolutePath, rethrowError = false)
        try {
            val bytes = reader(baseFile)
            if (bytes != null) {
                val root = JSONObject(String(bytes, Charsets.UTF_8))
                require(root.getInt("version") == 1)
                val rows = root.getJSONArray("commands")
                repeat(rows.length()) { index ->
                    val row = rows.getJSONObject(index)
                    val entry = Entry(row.getString("requestId"), row.getString("payload"), row.getString("sessionId"),
                        row.optString("submissionId").takeIf { !row.isNull("submissionId") }, row.getString("state"),
                        row.optString("error").takeIf { !row.isNull("error") })
                    check(entries.put(entry.requestId, entry) == null)
                }
            }
        } catch (_: Exception) {
            error = tr("命令账本无法读取，原文件已保留；create/send 已停止以免重复执行", "Command ledger unreadable (original file kept); create/send halted to prevent duplicate execution")
            entries.clear()
        }
    }
    fun reserve(request: JSONObject, sessionId: String, submissionId: String? = null): Entry {
        check(error == null) { error!! }
        val key = request.getString("requestId")
        check(key !in entries) { tr("requestId 已存在", "requestId already exists") }
        val entry = Entry(key, SessionManagementProtocol.canonical(request), sessionId, submissionId)
        entries[key] = entry
        try { saveDurable() } catch (e: Exception) { entries.remove(key); throw e }
        return entry
    }
    suspend fun reserveDurable(
        request: JSONObject,
        sessionId: String,
        submissionId: String? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ): Entry {
        check(error == null) { error!! }
        val key = request.getString("requestId")
        check(key !in entries) { tr("requestId 已存在", "requestId already exists") }
        val entry = Entry(key, SessionManagementProtocol.canonical(request), sessionId, submissionId)
        entries[key] = entry
        val batch = try {
            enqueueSnapshot(trackForFlush = false)
        } catch (e: Exception) {
            entries.remove(key)
            throw e
        }
        try {
            withContext(dispatcher) { fileWriter.awaitBatch(batch) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            entries.remove(key)
            throw e
        }
        return entry
    }
    fun existing(request: JSONObject): Entry? {
        check(error == null) { error!! }
        return entries[request.getString("requestId")]?.also {
            require(it.payload == SessionManagementProtocol.canonical(request)) { tr("requestId 已用于另一份请求；不会执行不同负载", "requestId already used for a different payload") }
        }
    }
    fun update(entry: Entry, state: String, error: String? = null) {
        if (entry.state == state && entry.error == error) return
        val previous = entry.state; val previousError = entry.error
        entry.state = state; entry.error = error
        try { saveDurable() } catch (e: Exception) { entry.state = previous; entry.error = previousError; throw e }
    }
    fun updateAsync(entry: Entry, state: String, error: String? = null) {
        if (entry.state == state && entry.error == error) return
        val previous = entry.state; val previousError = entry.error
        entry.state = state; entry.error = error
        try { enqueueSnapshot(trackForFlush = true) } catch (e: Exception) { entry.state = previous; entry.error = previousError; throw e }
    }
    suspend fun updateDurable(
        entry: Entry,
        state: String,
        error: String? = null,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) {
        if (entry.state == state && entry.error == error) return
        val previous = entry.state; val previousError = entry.error
        entry.state = state; entry.error = error
        val batch = try {
            enqueueSnapshot(trackForFlush = false)
        } catch (e: Exception) {
            if (entry.state == state && entry.error == error) {
                entry.state = previous; entry.error = previousError
            }
            throw e
        }
        try {
            withContext(dispatcher) { fileWriter.awaitBatch(batch) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (entry.state == state && entry.error == error) {
                entry.state = previous; entry.error = previousError
            }
            throw e
        }
    }
    fun flush() = fileWriter.drainWrites(baseFile.absolutePath, rethrowError = true)
    private fun enqueueSnapshot(trackForFlush: Boolean): CoalescingAtomicFileWriter.BatchState {
        fileWriter.verifyWritableTarget(baseFile)
        return fileWriter.enqueueWrite(
            target = baseFile,
            payload = entries.values.map { it.copy() },
            writer = writer,
            trackForFlush = trackForFlush,
        )
    }
    private fun saveDurable() {
        val batch = enqueueSnapshot(trackForFlush = false)
        fileWriter.awaitBatch(batch)
    }
    private companion object {
        private val fileWriter = CoalescingAtomicFileWriter<List<Entry>>(
            threadName = "LumaCommandStore",
            pathNotWritableMessage = { file -> tr("命令账本路径不可写: ${file.path}", "Command store path is not writable: ${file.path}") },
            writeFailedFallback = { tr("无法写入命令账本", "Failed to write command store") },
            verifyInWorker = false,
            serialize = { items ->
                val root = JSONObject().put("version", 1).put("commands", JSONArray(items.map { entry ->
                    JSONObject().put("requestId", entry.requestId).put("payload", entry.payload).put("sessionId", entry.sessionId)
                        .put("submissionId", entry.submissionId ?: JSONObject.NULL).put("state", entry.state).put("error", entry.error ?: JSONObject.NULL)
                }))
                root.toString().toByteArray(Charsets.UTF_8)
            },
        )
        private fun defaultReadAtomic(target: File): ByteArray? {
            if (!target.exists() && !File("${target.path}.bak").exists()) return null
            val atomic = AtomicFile(target)
            return atomic.readFully()
        }
    }
}
