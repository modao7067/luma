package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.diag.DiagSanitizer
import io.github.modao7067.luma.gui.diag.LumaDiag
import io.github.modao7067.luma.gui.i18n.LumaI18n
import io.github.modao7067.luma.gui.i18n.tr
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

class NativeCliClient(private val url: String, private val token: String) {
    private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var closed = false
    @Volatile internal var sessionRawId: String? = null
    @Volatile internal var protocolTag: String? = null

    private fun baseFields(site: String): LinkedHashMap<String, Any?> {
        val fields = LinkedHashMap<String, Any?>()
        fields["site"] = site
        LumaDiag.session(sessionRawId)?.let { fields["session"] = it }
        protocolTag?.takeIf { it.isNotBlank() }?.let { fields["protocol"] = it }
        return fields
    }

    private fun emitCall(operation: String, startedNs: Long, status: Int, bytes: Long, result: String, errorType: String) {
        val fields = baseFields("NativeCliClient.call")
        fields["durationMs"] = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        if (status > 0) fields["httpStatus"] = status
        if (bytes >= 0L) fields["bytes"] = bytes
        fields["result"] = result
        if (errorType.isNotEmpty()) fields["errorType"] = errorType
        LumaDiag.emit("network", "http.$operation", fields, urgent = false)
    }

    private fun emitSse(event: String, startedNs: Long, status: Int, result: String, errorType: String = "", reason: String = "") {
        val fields = baseFields("NativeCliClient.watchEvents")
        fields["durationMs"] = ((System.nanoTime() - startedNs) / 1_000_000L).coerceAtLeast(0L)
        if (status > 0) fields["httpStatus"] = status
        fields["result"] = result
        if (errorType.isNotEmpty()) fields["errorType"] = errorType
        if (reason.isNotEmpty()) fields["reason"] = reason
        LumaDiag.emit("network", event, fields, urgent = false)
    }

    private fun operationName(path: String): String {
        val clean = path.substringBefore('?')
        if (clean == "/health") return "health"
        if (clean == "/prewarm") return "prewarm"
        val parts = clean.split('/').filter { it.isNotEmpty() }
        return when {
            parts.isEmpty() -> "other"
            parts[0] != "sessions" -> if (parts[0].matches(Regex("[a-z][a-z0-9_-]{0,24}"))) parts[0] else "other"
            parts.size == 1 -> "sessions.connect"
            parts.size == 2 -> "sessions.snapshot"
            parts[2] == "subagents" -> "sessions.subagents"
            parts[2] == "submit" || parts[2] == "send" -> "sessions.action.send"
            parts[2] == "answer" -> "sessions.action.answer"
            parts[2] == "terminal" -> "sessions.terminal"
            parts[2] == "release" -> "sessions.release"
            parts[2] == "destroy" -> "sessions.destroy"
            parts[2] == "cancel" || parts[2] == "stop" -> "sessions.action.cancel"
            parts[2] == "permission" -> "permissions.update"
            parts[2] == "agent" -> "sessions.agent.update"
            else -> "sessions.other"
        }
    }

    suspend fun call(path: String, body: JSONObject? = null): JSONObject = coroutineScope {
        check(!closed) { tr("界面连接已关闭", "UI connection closed") }
        val request = Request.Builder().url(url + path)
            .header("Authorization", "Bearer $token")
            .header("X-Luma-Lang", LumaI18n.langCode())
        if (body != null) request.post(body.toString().toRequestBody("application/json".toMediaType()))
        val call = http.newCall(request.build()); calls.add(call)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
        }
        val operation = operationName(path)
        val startedNs = System.nanoTime()
        var status = 0
        var byteCount = -1L
        try {
            val result = withContext(Dispatchers.IO) {
                coroutineContext.ensureActive()
                if (closed) error(tr("界面连接已关闭", "UI connection closed"))
                call.execute().use { response ->
                    status = response.code
                    val source = response.body.source()
                    check(!source.request(64L * 1024 * 1024 + 1)) { tr("会话响应超过 64 MiB，请在原生 CLI 查看", "Session response exceeds 64 MiB; inspect it in native CLI") }
                    byteCount = source.buffer.size
                    val result = JSONObject(source.readUtf8())
                    if (!response.isSuccessful) {
                        val message = result.optString("message", "CLI HTTP ${response.code}")
                        if (result.optBoolean("rejected")) throw NativeCliRejected(message)
                        throw IOException(message)
                    }
                    result
                }
            }
            emitCall(operation, startedNs, status, byteCount, "ok", "")
            result
        } catch (e: CancellationException) {
            emitCall(operation, startedNs, status, byteCount, "cancelled", "CancellationException")
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            val errorType = when {
                status >= 400 -> "HTTP_$status"
                e is NativeCliRejected -> "rejected"
                else -> DiagSanitizer.errorTypeOf(e)
            }
            emitCall(operation, startedNs, status, byteCount, if (e is NativeCliRejected) "rejected" else "error", errorType)
            throw e
        } finally {
            finished.set(true)
            watcher.cancel()
            if (closed || !isActive) call.cancel()
            calls.remove(call)
        }
    }

    suspend fun watchEvents(sessionId: String? = null, onConnected: () -> Unit, onEvent: () -> Unit): Boolean = coroutineScope {
        check(!closed) { tr("界面连接已关闭", "UI connection closed") }
        val watchUrl = if (sessionId.isNullOrBlank()) {
            url + "/watch/events"
        } else {
            url + "/watch/events?session=" + java.net.URLEncoder.encode(sessionId, "UTF-8").replace("+", "%20")
        }
        val request = Request.Builder().url(watchUrl)
            .header("Authorization", "Bearer $token")
            .header("X-Luma-Lang", LumaI18n.langCode())
            .apply { if (sessionId.isNullOrBlank()) header("X-Luma-Watch", "1") }
            .build()
        val call = streamHttp.newCall(request); calls.add(call)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
        }
        val startedNs = System.nanoTime()
        var status = 0
        var connected = false
        try {
            val result = withContext(Dispatchers.IO) {
                coroutineContext.ensureActive()
                if (closed) error(tr("界面连接已关闭", "UI connection closed"))
                call.execute().use { response ->
                    status = response.code
                    val contentType = response.header("Content-Type").orEmpty().lowercase()
                    if (!response.isSuccessful || !contentType.contains("text/event-stream")) {
                        emitSse("sse.unsupported", startedNs, status, "unsupported", reason = "unsupported")
                        return@withContext false
                    }
                    connected = true
                    emitSse("sse.connect", startedNs, status, "ok")
                    onConnected()
                    val source = response.body.source()
                    while (!closed && coroutineContext.isActive) {
                        val line = source.readUtf8Line() ?: break
                        if (line.startsWith("data:")) {
                            onEvent()
                        }
                    }
                    true
                }
            }
            if (result) emitSse("sse.disconnect", startedNs, status, "ok")
            result
        } catch (e: CancellationException) {
            emitSse("sse.disconnect", startedNs, status, "cancelled")
            throw e
        } catch (e: IOException) {
            coroutineContext.ensureActive()
            emitSse("sse.error", startedNs, status, if (connected) "error" else "failed", DiagSanitizer.errorTypeOf(e), "reconnect")
            throw e
        } finally {
            finished.set(true)
            watcher.cancel()
            if (closed || !isActive) call.cancel()
            calls.remove(call)
        }
    }

    fun close() { closed = true; calls.forEach { it.cancel() } }
    companion object {
        private val http = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).connectTimeout(10, TimeUnit.SECONDS).readTimeout(310, TimeUnit.SECONDS).build()
        private val streamHttp = http.newBuilder().readTimeout(0, TimeUnit.SECONDS).build()
    }
}
class NativeCliRejected(message: String) : IOException(message)
