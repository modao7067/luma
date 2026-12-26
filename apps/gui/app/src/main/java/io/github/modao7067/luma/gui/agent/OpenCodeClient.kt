package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.i18n.tr

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.util.concurrent.TimeUnit

class OpenCodeClient(
    private val url: String,
    password: String,
    private val diagnosticSessionId: String = "",
    private val diagnosticSink: ProtocolDiagnosticSink = {},
) {
    private val authorization = Credentials.basic("opencode", password)
    private val httpClient = client.newBuilder().connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS)).build()
    private val eventClient = httpClient.newBuilder().readTimeout(0, TimeUnit.SECONDS).build()
    private val streamLock = Any()
    private val calls = java.util.concurrent.ConcurrentHashMap.newKeySet<Call>()
    @Volatile private var stream: Call? = null
    @Volatile private var closed = false
    @Volatile var connected = false; private set
    private fun diagnostic(event: ProtocolDiagnosticEvent) {
        if (diagnosticSessionId.isBlank()) return
        runCatching { diagnosticSink(event) }
    }
    private fun diagnostic(event: String, site: String, phase: String, durationMs: Long = -1L, result: String = "", errorType: String = "", httpStatus: Int = -1, bytes: Long = -1L) {
        diagnostic(ProtocolDiagnosticEvent(diagnosticSessionId, "opencode-http", "network", event, site, phase = phase, durationMs = durationMs, result = result, errorType = errorType, httpStatus = httpStatus, bytes = bytes))
    }
    private fun request(path: String) = Request.Builder().url(url + path).header("Authorization", authorization)
    suspend fun call(path: String, method: String = "GET", body: JSONObject? = null): JSONObject = execute(path, method, body, null)
    suspend fun probe(path: String = "/api/info", timeoutMillis: Long = 3_000L): JSONObject = execute(path, "GET", null, timeoutMillis)
    private suspend fun execute(path: String, method: String, body: JSONObject?, timeoutMillis: Long?): JSONObject = coroutineScope {
        check(!closed) { tr("OpenCode 界面连接已关闭", "OpenCode UI connection closed") }
        val payload = if (method in listOf("GET", "DELETE")) null else (body ?: JSONObject()).toString().toRequestBody("application/json".toMediaType())
        val runner = if (timeoutMillis == null) httpClient else httpClient.newBuilder()
            .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
            .build()
        val call = runner.newCall(request(path).method(method, payload).build())
        val operation = openCodeDiagnosticOperation(path)
        val started = System.nanoTime()
        var httpStatus = -1
        var responseBytes = -1L
        diagnostic("network.rpc.begin", operation, "begin", bytes = runCatching { payload?.contentLength() ?: 0L }.getOrDefault(-1L))
        calls.add(call)
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
        }
        try {
            val value = withContext(Dispatchers.IO) {
                coroutineContext.ensureActive()
                if (closed) error(tr("OpenCode 界面连接已关闭", "OpenCode UI connection closed"))
                call.execute().use { response ->
                    httpStatus = response.code
                    if (response.code == 401 || response.code == 403) throw OpenCodeRejected(response.code, tr("OpenCode 服务认证失败：HTTP ${response.code}", "OpenCode authentication failed: HTTP ${response.code}"))
                    val source = response.body.source()
                    require(!source.request(8L * 1024 * 1024 + 1)) { tr("OpenCode 响应超过 8 MiB，请在终端查看", "OpenCode response exceeds 8 MiB; inspect it in terminal") }
                    val text = source.readUtf8()
                    responseBytes = text.toByteArray(Charsets.UTF_8).size.toLong()
                    if (!response.isSuccessful) throw OpenCodeRejected(response.code, runCatching { JSONObject(text).optString("message") }.getOrNull()?.takeIf { it.isNotBlank() } ?: "OpenCode HTTP ${response.code}")
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                }
            }
            diagnostic("network.rpc.end", operation, "end", (System.nanoTime() - started) / 1_000_000L, "ok", httpStatus = httpStatus, bytes = responseBytes)
            value
        } catch (e: IOException) {
            diagnostic("network.rpc.end", operation, "end", (System.nanoTime() - started) / 1_000_000L, "failed", diagnosticErrorType(e), httpStatus, responseBytes)
            coroutineContext.ensureActive()
            throw e
        } catch (e: Throwable) {
            diagnostic("network.rpc.end", operation, "end", (System.nanoTime() - started) / 1_000_000L, "failed", diagnosticErrorType(e), httpStatus, responseBytes)
            throw e
        } finally {
            finished.set(true)
            watcher.cancel()
            if (closed || !isActive) call.cancel()
            calls.remove(call)
        }
    }
    suspend fun subscribe(scope: CoroutineScope, onEvent: (JSONObject) -> Unit, onDisconnect: (Throwable) -> Unit) {
        val ready = CompletableDeferred<Unit>()
        diagnostic("network.stream.begin", "events.subscribe", "begin")
        val call = eventClient.newCall(request("/api/event").build())
        synchronized(streamLock) {
            check(!closed) { tr("OpenCode 界面连接已关闭", "OpenCode UI connection closed") }
            stream?.cancel(); stream = call; connected = false
        }
        scope.launch(Dispatchers.IO) {
            var streamOpened = false
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { if (!finished.get()) call.cancel() }
            }
            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) throw OpenCodeRejected(response.code, tr("OpenCode 事件连接失败：HTTP ${response.code}", "OpenCode event stream failed: HTTP ${response.code}"))
                    synchronized(streamLock) {
                        if (closed || stream !== call) throw CancellationException(tr("OpenCode 事件连接已替换", "OpenCode event stream replaced"))
                        connected = true
                    }
                    diagnostic("network.stream.connected", "events.subscribe", "end", result = "ok", httpStatus = response.code)
                    ready.complete(Unit)
                    streamOpened = true
                    val source = response.body.source()
                    val data = StringBuilder()
                    while (isActive && !closed && stream === call) {
                        val line = try {
                            source.readUtf8LineStrict(MAX_SSE_BYTES)
                        } catch (_: java.io.EOFException) {
                            throw IOException(tr("OpenCode 事件连接已断开，请重新连接核对", "OpenCode event stream disconnected; reconnect to verify"))
                        }
                        if (line.isEmpty()) {
                            if (data.isNotEmpty()) {
                                val raw = JSONTokener(data.toString()).nextValue()
                                onEvent(if (raw is JSONObject) raw else JSONObject(raw.toString()))
                                data.setLength(0)
                            }
                        } else if (line.startsWith("data:")) {
                            val chunk = line.removePrefix("data:").trimStart()
                            val nextBytes = data.length.toLong() + (if (data.isNotEmpty()) 1L else 0L) + chunk.length.toLong()
                            if (nextBytes > MAX_SSE_BYTES) {
                                throw IOException(tr("OpenCode 事件超过 8 MiB，已断开连接", "OpenCode event exceeds 8 MiB; stream disconnected"))
                            }
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(chunk)
                        }
                    }
                }
            } catch (e: Exception) {
                val current = synchronized(streamLock) {
                    (stream === call).also {
                        if (it) {
                            connected = false
                            stream = null
                        }
                    }
                }
                ready.completeExceptionally(e)
                diagnostic("network.stream.disconnected", "events.subscribe", "end", result = if (e is CancellationException) "cancelled" else "failed", errorType = diagnosticErrorType(e))
                if (streamOpened && current && !closed && isActive && e !is CancellationException) onDisconnect(e)
            } finally {
                finished.set(true)
                watcher.cancel()
            }
        }
        try {
            withTimeout(20000) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            synchronized(streamLock) {
                if (stream === call) {
                    stream = null
                    connected = false
                }
            }
            call.cancel()
            currentCoroutineContext().ensureActive()
            throw java.net.SocketTimeoutException(tr("OpenCode 事件连接超时", "OpenCode event stream timed out"))
        } catch (e: Exception) {
            synchronized(streamLock) {
                if (stream === call) {
                    stream = null
                    connected = false
                }
            }
            call.cancel()
            throw e
        }
    }
    fun close() {
        synchronized(streamLock) { closed = true; connected = false; stream?.cancel(); stream = null }
        diagnostic("network.stream.disconnected", "events.subscribe", "end", result = "closed")
        calls.forEach { it.cancel() }; calls.clear()
        httpClient.connectionPool.evictAll()
    }
    companion object {
        private const val MAX_SSE_BYTES = 8L * 1024L * 1024L
        private val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .followRedirects(false).connectTimeout(10, TimeUnit.SECONDS).readTimeout(45, TimeUnit.SECONDS).build()
    }
}
class OpenCodeRejected(val status: Int, message: String) : IOException(message)
