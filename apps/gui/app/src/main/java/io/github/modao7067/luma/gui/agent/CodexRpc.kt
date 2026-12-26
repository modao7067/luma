package io.github.modao7067.luma.gui.agent

import io.github.modao7067.luma.gui.i18n.tr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class RpcRejected(val code: Int, message: String) : IOException(message)
class RpcDisconnected(message: String = tr("连接已断开；已提交操作的结果需要重新核对", "Disconnected; verify results of submitted actions after reconnecting")) : IOException(message)

class CodexRpc(
    url: String,
    token: String?,
    private val onEvent: (JSONObject) -> Unit,
    private val onDisconnect: (Throwable) -> Unit,
    transport: CodexTransport? = null,
    private val diagnosticSessionId: String = "",
    private val diagnosticSink: ProtocolDiagnosticSink = {},
) {
    private val transport = transport ?: CodexWebSocketTransport(url, token)
    init { this.transport.attachDiagnostics(diagnosticSessionId, diagnosticSink) }
    private val sequence = AtomicLong()
    private val failed = AtomicBoolean()
    private val pending = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val serverRequests = ConcurrentHashMap<String, String>()
    private val opened = CompletableDeferred<Unit>()
    @Volatile var connected = false
        private set
    @Volatile private var closed = false

    private fun diagnostic(event: ProtocolDiagnosticEvent) {
        if (diagnosticSessionId.isBlank()) return
        runCatching { diagnosticSink(event) }
    }

    private fun diagnostic(event: String, site: String, phase: String = "", durationMs: Long = -1L, result: String = "", errorType: String = "", bytes: Long = -1L) {
        diagnostic(ProtocolDiagnosticEvent(diagnosticSessionId, "codex-app-server", "network", event, site, phase = phase, durationMs = durationMs, result = result, errorType = errorType, bytes = bytes))
    }

    private fun observeNotification(message: JSONObject) {
        val method = message.optString("method")
        val params = message.optJSONObject("params") ?: JSONObject()
        if (message.has("id") && method.endsWith("requestApproval")) {
            val id = message.get("id").toString()
            serverRequests[id] = method
            diagnostic(ProtocolDiagnosticEvent(diagnosticSessionId, "codex-app-server", "cli", "permission.requested", "permission.request", phase = "waiting", trace = params.optString("turnId"), span = id, tool = if (method.contains("fileChange")) "FileChange" else "CommandExecution"))
            return
        }
        if (method != "item/started" && method != "item/completed") return
        val item = params.optJSONObject("item") ?: return
        val tool = when (item.optString("type")) {
            "commandExecution" -> "CommandExecution"
            "fileChange" -> "FileChange"
            "imageView" -> "ImageView"
            else -> return
        }
        val completed = method == "item/completed"
        val failed = item.optString("status") in setOf("failed", "cancelled", "declined")
        diagnostic(ProtocolDiagnosticEvent(diagnosticSessionId, "codex-app-server", "cli", if (completed) "tool.result" else "tool.started", "item.${item.optString("type")}", phase = if (completed) "end" else "begin", trace = params.optString("turnId"), span = item.optString("id"), result = if (!completed) "" else if (failed) "failed" else "ok", tool = tool))
    }

    suspend fun connect() {
        diagnostic("network.stream.begin", "codex.connect", phase = "begin")
        transport.connect(opened = {
            if (!closed && !failed.get()) {
                connected = true
                diagnostic("network.stream.connected", "codex.connect", phase = "end", result = "ok")
                opened.complete(Unit)
            } else transport.close()
        }, message = { text ->
            try {
                val message = JSONObject(text)
                if (message.has("id") && !message.has("method")) {
                    pending.remove(message.get("id").toString())?.complete(message)
                } else {
                    observeNotification(message)
                    onEvent(message)
                }
            } catch (failure: Exception) {
                fail(IOException(tr("收到无法解析的 Codex 协议消息", "Received unparseable Codex protocol message"), failure))
            }
        }, failed = ::fail)
        try {
            withTimeout(20_000) { opened.await() }
            request("initialize", obj("clientInfo" to obj("name" to "luma_gui", "title" to "Luma", "version" to "0.6.0"), "capabilities" to obj("experimentalApi" to true)))
            notify("initialized")
        } catch (_: TimeoutCancellationException) {
            close()
            currentCoroutineContext().ensureActive()
            throw RpcDisconnected(tr("连接 Codex 服务超时", "Timed out connecting to Codex service"))
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    suspend fun request(method: String, params: JSONObject = JSONObject()): JSONObject {
        if (!connected) throw RpcDisconnected()
        val id = sequence.incrementAndGet().toString()
        val result = CompletableDeferred<JSONObject>()
        val started = System.nanoTime()
        val operation = codexDiagnosticOperation(method)
        diagnostic("network.rpc.begin", operation, phase = "begin", bytes = params.toString().toByteArray(Charsets.UTF_8).size.toLong())
        pending[id] = result
        try {
            if (!transport.send(obj("id" to id, "method" to method, "params" to params).toString())) {
                pending.remove(id)
                throw RpcDisconnected()
            }
            val message = try { withTimeout(45_000) { result.await() } } catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); throw RpcDisconnected(tr("Codex 响应超时；请重新连接核对操作结果", "Codex response timed out; reconnect to verify action status")) } finally { pending.remove(id) }
            val error = message.optJSONObject("error")
            val duration = (System.nanoTime() - started) / 1_000_000L
            if (error != null) {
                diagnostic("network.rpc.end", operation, phase = "end", durationMs = duration, result = "rejected", errorType = "RpcRejected")
                throw RpcRejected(error.optInt("code"), CodexProjection.error(error))
            }
            val value = message.optJSONObject("result") ?: JSONObject()
            diagnostic("network.rpc.end", operation, phase = "end", durationMs = duration, result = "ok", bytes = value.toString().toByteArray(Charsets.UTF_8).size.toLong())
            return value
        } catch (failure: Throwable) {
            if (failure !is RpcRejected) diagnostic("network.rpc.end", operation, phase = "end", durationMs = (System.nanoTime() - started) / 1_000_000L, result = "failed", errorType = diagnosticErrorType(failure))
            throw failure
        }
    }

    fun respond(id: Any, result: JSONObject) {
        if (!connected || !transport.send(obj("id" to id, "result" to result).toString())) throw RpcDisconnected()
        val key = id.toString()
        val method = serverRequests.remove(key)
        if (method != null) diagnostic(ProtocolDiagnosticEvent(diagnosticSessionId, "codex-app-server", "cli", "permission.written", "permission.response", phase = "end", span = key, result = "ok"))
        else diagnostic("network.rpc.response", "server.response", phase = "end", result = "ok")
    }

    private fun notify(method: String) {
        if (!transport.send(obj("method" to method).toString())) throw RpcDisconnected()
    }
    private fun fail(failure: Throwable) {
        if (!failed.compareAndSet(false, true)) return
        connected = false
        diagnostic("network.stream.disconnected", "codex.disconnect", phase = "end", result = if (closed) "closed" else "failed", errorType = if (closed) "" else diagnosticErrorType(failure))
        serverRequests.clear()
        transport.close()
        opened.completeExceptionally(failure)
        pending.values.forEach { it.completeExceptionally(failure) }
        pending.clear()
        if (!closed) onDisconnect(failure)
    }
    fun close() {
        closed = true
        fail(RpcDisconnected())
    }

}
fun obj(vararg fields: Pair<String, Any?>) = JSONObject().apply {
    fields.forEach { (key, value) -> if (value != null) put(key, value) }
}
fun JSONObject.stringOrNull(key: String): String? = if (isNull(key)) null else optString(key).takeIf { it.isNotEmpty() }
