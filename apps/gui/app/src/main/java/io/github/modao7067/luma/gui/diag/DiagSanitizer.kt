package io.github.modao7067.luma.gui.diag

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

internal data class SanitizedDiagEvent(
    val module: String,
    val event: String,
    val originRun: String,
    val originSeq: Long,
    val fields: JSONObject,
)

internal object DiagSanitizer {
    val MODULES = setOf("app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces")
    private val SHARD_MODULES = setOf("app", "ui", "runtime", "bridge", "cli", "terminal", "network", "traces")
    private val ALLOWED_KEYS = setOf(
        "phase", "session", "trace", "span", "parent", "submission", "attempt", "source", "mode",
        "protocol", "revision", "visibility", "durationMs", "result", "errorType", "exitCode",
        "httpStatus", "bytes", "site", "tool", "decision", "incident", "dropped", "reason",
        "metrics", "frames", "carrierRevision", "diagProtocol", "sourceRun", "sourceSeq",
    )
    private val DEEP_KEYS = setOf("template", "timeoutMs", "pid", "queueDepth", "protocolEvent", "workerStacks")
    private val TOOLS = setOf(
        "Bash", "Read", "Write", "Edit", "MultiEdit", "Glob", "Grep", "WebFetch", "WebSearch",
        "Task", "TodoWrite", "ApplyPatch", "CommandExecution", "FileChange", "McpTool", "DynamicTool",
        "ImageView", "ImageGeneration", "NotebookEdit", "AskUserQuestion", "ListDir",
    )
    private val ERROR_TYPES = setOf(
        "IOException", "SecurityException", "OutOfMemoryError", "RuntimeException",
        "IllegalArgumentException", "IllegalStateException", "CancellationException",
        "NetworkOnMainThreadException", "UnknownHostException", "SocketTimeoutException",
        "InterruptedIOException", "JSONException", "EACCES", "ENOENT", "ETIMEDOUT", "ECONNREFUSED",
        "EPERM", "ENOSPC", "HTTP_400", "HTTP_401", "HTTP_403", "HTTP_404", "HTTP_409", "HTTP_429",
        "HTTP_500", "HTTP_502", "HTTP_503", "HTTP_504", "rejected", "other",
    )
    private val RESULTS = setOf(
        "ok", "error", "success", "failed", "rejected", "cancelled", "timeout", "denied", "allowed",
        "unknown", "other", "running", "pending", "queued", "sent", "acked", "accepted", "recovered",
        "dismissed", "interrupted", "closed", "started", "true", "false", "local", "dispatching",
        "cancelled", "removed", "restored", "reconciled", "waiting",
    )
    private val PHASES = setOf(
        "begin", "end", "success", "error", "failed", "waiting", "running", "queued", "sent", "acked",
        "rejected", "recovered", "dismissed", "apply", "received", "open", "close", "connect",
        "disconnect", "requested", "selected", "written", "start", "stop", "extract", "install",
        "mount", "rollback", "preflight", "chown_before", "chown_after", "foreground", "background",
        "startup", "flow", "request", "response", "stream", "snapshot", "submit", "permission",
        "tool", "fallback", "other", "stage", "prepare", "authorization", "ownership", "switch",
        "complete", "proot", "chroot", "ready",
    )
    private val DECISIONS = setOf("allow", "deny", "reject", "approve", "always", "once", "other", "unknown")
    private val SOURCES = setOf("live", "replay", "startup")
    private val VISIBILITIES = setOf("full", "client_only")
    private val MODES = setOf("noroot", "root", "debian-proot", "debian-chroot", "unknown")
    private val REASONS = setOf(
        "other", "timeout", "unreachable", "http_error", "http_400", "http_401", "http_403", "http_404",
        "http_429", "http_500", "http_502", "http_503", "http_504", "queue_full", "io_error", "disk_full",
        "overload", "dropped", "permission_revoked", "directory_unavailable", "write_failed", "cancelled",
        "disconnected", "eof", "unsupported", "invalid", "reconnect", "backpressure", "expired", "clear",
        "staging", "external_unavailable", "missing", "rejected", "denied", "unknown",
    )
    private val TEMPLATES = setOf(
        "chown -hR 0:0 <ROOTFS> <WORKSPACE>",
        "id -u",
        "stop services",
        "stage root runtime",
        "preflight chroot",
        "rollback ownership",
    )
    private val FRAME_PREFIXES = listOf(
        "io.github.modao7067.luma.", "com.termux.", "android.", "androidx.", "java.", "javax.",
        "kotlin.", "kotlinx.", "org.json.", "okhttp3.", "okio.", "dalvik.", "libcore.", "sun.",
    )
    private val EVENT_REGEX = Regex("^[a-z][a-z0-9_.-]{0,63}$")
    private val TOKEN_REGEX = Regex("^[a-z][a-z0-9_.-]{0,47}$")
    private val SITE_REGEX = Regex("^[A-Za-z][A-Za-z0-9_.$]{0,64}$")
    private val OPAQUE_REGEX = Regex("^(s|t|w|p|m)\\d{1,8}$")
    private val INCIDENT_REGEX = Regex("^[a-z0-9][a-z0-9-]{0,31}$")
    private val ORIGIN_RUN_REGEX = Regex("^[a-zA-Z0-9-]{1,32}$")
    private val METRIC_KEY_REGEX = Regex("^[a-zA-Z][A-Za-z0-9_]{0,39}$")
    private val FRAME_REGEX = Regex("^[A-Za-z0-9_.$<>]+\\.[A-Za-z0-9_$<>]+\\([A-Za-z0-9_$.-]+:\\d+\\)$")
    private val FRAME_CLASS_REGEX = Regex("^[A-Za-z0-9_.$<>]+\\.[A-Za-z0-9_$<>]+")

    fun isModule(value: String?): Boolean = value != null && value in SHARD_MODULES

    fun sanitizeFields(module: String, event: String, fields: Map<String, Any?>, deep: Boolean): JSONObject? {
        if (module !in SHARD_MODULES) return null
        if (!EVENT_REGEX.matches(event)) return null
        val out = JSONObject()
        for ((key, value) in fields) {
            if (value == null) continue
            if (key in ALLOWED_KEYS) {
                sanitizeField(key, value, deep)?.let { (name, sanitized) -> out.put(name, sanitized) }
            } else if (deep && key in DEEP_KEYS) {
                sanitizeDeepField(key, value)?.let { (name, sanitized) -> out.put(name, sanitized) }
            }
        }
        return out
    }

    fun sanitizeIncoming(raw: JSONObject, deep: Boolean): SanitizedDiagEvent? {
        val module = raw.optString("module", "")
        if (module !in SHARD_MODULES) return null
        val event = raw.optString("event", "")
        if (!EVENT_REGEX.matches(event)) return null
        val originRun = raw.optString("run", raw.optString("bridgeRun", "unknown")).takeIf { ORIGIN_RUN_REGEX.matches(it) } ?: "unknown"
        val originSeq = raw.optLong("seq", -1L)
        if (originSeq < 0L) return null
        val fields = JSONObject()
        val keys = raw.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == "module" || key == "event" || key == "run" || key == "seq" || key == "bridgeRun" || key == "v" || key == "ts" || key == "monoMs") continue
            val value = raw.opt(key) ?: continue
            if (key in ALLOWED_KEYS) {
                sanitizeField(key, value, deep)?.let { (name, sanitized) -> fields.put(name, sanitized) }
            } else if (deep && key in DEEP_KEYS) {
                sanitizeDeepField(key, value)?.let { (name, sanitized) -> fields.put(name, sanitized) }
            }
        }
        return SanitizedDiagEvent(module, event, originRun, originSeq, fields)
    }

    private fun sanitizeField(key: String, value: Any, deep: Boolean): Pair<String, Any>? = when (key) {
        "phase" -> tokenOr(value, PHASES, "other")?.let { key to it }
        "result" -> tokenOr(value, RESULTS, "other")?.let { key to it }
        "decision" -> tokenOr(value, DECISIONS, "other")?.let { key to it }
        "errorType" -> controlledErrorType(value)?.let { key to it }
        "source" -> tokenOr(value, SOURCES, "live")?.let { key to it }
        "visibility" -> tokenOr(value, VISIBILITIES, "full")?.let { key to it }
        "mode" -> tokenOr(value, MODES, "unknown")?.let { key to it }
        "reason" -> tokenOr(value, REASONS, "other")?.let { key to it }
        "tool" -> key to toolCategory(value)
        "session", "trace", "span", "parent", "submission" -> {
            val text = value as? String ?: return null
            if (OPAQUE_REGEX.matches(text)) key to text else null
        }
        "incident" -> {
            val text = value as? String ?: return null
            if (INCIDENT_REGEX.matches(text)) key to text else null
        }
        "sourceRun" -> {
            val text = value as? String ?: return null
            if (ORIGIN_RUN_REGEX.matches(text)) key to text else null
        }
        "sourceSeq" -> (value as? Number)?.toLong()?.takeIf { it >= 0L }?.let { key to it }
        "site" -> {
            val text = value as? String ?: return null
            key to (if (SITE_REGEX.matches(text)) text else "other")
        }
        "protocol" -> {
            val text = value as? String ?: return null
            key to (if (TOKEN_REGEX.matches(text)) text else "unknown")
        }
        "revision" -> revisionToken(value)?.let { key to it }
        "carrierRevision" -> revisionToken(value)?.let { key to it }
        "diagProtocol" -> (value as? Number)?.toInt()?.takeIf { it >= 0 && it <= 999 }?.let { key to it }
        "attempt" -> (value as? Number)?.toLong()?.takeIf { it in 0L..9999L }?.let { key to it }
        "durationMs" -> (value as? Number)?.toLong()?.takeIf { it >= 0L }?.let { key to it }
        "exitCode" -> (value as? Number)?.toInt()?.let { key to it }
        "httpStatus" -> (value as? Number)?.toInt()?.takeIf { it in 100..599 }?.let { key to it }
        "bytes" -> (value as? Number)?.toLong()?.takeIf { it >= 0L }?.let { key to it }
        "dropped" -> (value as? Number)?.toLong()?.takeIf { it >= 0L }?.let { key to it }
        "metrics" -> sanitizeMetrics(value)?.let { key to it }
        "frames" -> sanitizeFrames(value)?.let { key to it }
        else -> null
    }

    private fun sanitizeDeepField(key: String, value: Any): Pair<String, Any>? = when (key) {
        "template" -> {
            val text = value as? String ?: return null
            if (text in TEMPLATES) key to text else null
        }
        "timeoutMs" -> (value as? Number)?.toLong()?.takeIf { it in 0L..86_400_000L }?.let { key to it }
        "pid" -> (value as? Number)?.toInt()?.takeIf { it >= 0 }?.let { key to it }
        "queueDepth" -> (value as? Number)?.toInt()?.takeIf { it in 0..100_000 }?.let { key to it }
        "protocolEvent" -> {
            val text = value as? String ?: return null
            if (TOKEN_REGEX.matches(text)) key to text else null
        }
        "workerStacks" -> sanitizeWorkerStacks(value)?.let { key to it }
        else -> null
    }

    private fun sanitizeWorkerStacks(value: Any): JSONArray? {
        val source = when (value) {
            is JSONArray -> value
            is List<*> -> JSONArray(value)
            else -> return null
        }
        val out = JSONArray()
        val maxThreads = minOf(source.length(), 6)
        for (i in 0 until maxThreads) {
            val item = source.optJSONObject(i) ?: continue
            val label = item.optString("label", "worker-${i + 1}")
            val safeLabel = if (Regex("^worker-[1-9]\\d?$").matches(label)) label else "worker-${i + 1}"
            val frames = sanitizeFrames(item.opt("frames") ?: continue) ?: continue
            out.put(JSONObject().put("label", safeLabel).put("frames", frames))
        }
        return out
    }

    private fun sanitizeFrames(value: Any): JSONArray? {
        val source = when (value) {
            is JSONArray -> value
            is List<*> -> JSONArray(value)
            else -> return null
        }
        val out = JSONArray()
        for (i in 0 until minOf(source.length(), 64)) {
            val raw = source.optString(i, "")
            val sanitized = sanitizeFrameText(raw) ?: "other"
            out.put(sanitized)
        }
        return out
    }

    private fun sanitizeMetrics(value: Any): JSONObject? {
        val map: Map<*, *> = when (value) {
            is JSONObject -> {
                val keys = value.keys()
                val result = LinkedHashMap<String, Any?>()
                while (keys.hasNext()) { val key = keys.next(); result[key] = value.opt(key) }
                result
            }
            is Map<*, *> -> value
            else -> return null
        }
        val out = JSONObject()
        var count = 0
        for ((rawKey, rawValue) in map) {
            val key = rawKey as? String ?: continue
            if (!METRIC_KEY_REGEX.matches(key)) continue
            val sanitized: Any? = when (rawValue) {
                is Boolean -> rawValue
                is Number -> {
                    val d = rawValue.toDouble()
                    if (!d.isFinite()) continue
                    when (rawValue) {
                        is Float -> rawValue.toDouble()
                        is Double -> rawValue.toDouble()
                        else -> rawValue.toLong()
                    }
                }
                else -> continue
            } ?: continue
            out.put(key, sanitized)
            count++
            if (count >= 32) break
        }
        return out
    }

    private fun tokenOr(value: Any, allowed: Set<String>, fallback: String): String? {
        val text = (value as? String)?.trim()?.lowercase(Locale.ROOT) ?: return fallback
        return if (text in allowed) text else fallback
    }

    private fun controlledErrorType(value: Any): String? {
        val text = (value as? String)?.trim() ?: return "other"
        if (text in ERROR_TYPES) return text
        val normalized = text.replace(Regex("[^A-Za-z0-9_]"), "")
        return if (normalized in ERROR_TYPES) normalized else "other"
    }

    private fun revisionToken(value: Any): String? = when (value) {
        is Number -> value.toLong().takeIf { it >= 0L }?.toString()
        is String -> {
            val trimmed = value.trim()
            when {
                trimmed.isEmpty() -> null
                trimmed.length <= 48 && Regex("^[A-Za-z0-9_.-]+$").matches(trimmed) -> trimmed
                else -> "unknown"
            }
        }
        else -> null
    }

    fun toolCategory(value: Any?): String {
        val text = (value as? String)?.trim() ?: return "other"
        return if (text in TOOLS) text else "other"
    }

    fun classifyError(message: String?): String {
        if (message.isNullOrBlank()) return "other"
        val lower = message.lowercase(Locale.ROOT)
        Regex("http[ _-]?(\\d{3})").find(lower)?.groupValues?.getOrNull(1)?.let { code ->
            val type = "HTTP_$code"
            if (type in ERROR_TYPES) return type
        }
        return when {
            "eacces" in lower || "permission denied" in lower -> "EACCES"
            "enoent" in lower || "no such file" in lower -> "ENOENT"
            "etimedout" in lower || "timed out" in lower || "timeout" in lower -> "ETIMEDOUT"
            "econnrefused" in lower || "connection refused" in lower -> "ECONNREFUSED"
            "outofmemory" in lower || "out of memory" in lower -> "OutOfMemoryError"
            "ioexception" in lower || "i/o" in lower -> "IOException"
            else -> "other"
        }
    }

    fun errorTypeOf(failure: Throwable): String = when (failure) {
        is java.net.SocketTimeoutException -> "ETIMEDOUT"
        is java.net.UnknownHostException -> "UnknownHostException"
        is java.io.IOException -> "IOException"
        is SecurityException -> "SecurityException"
        is OutOfMemoryError -> "OutOfMemoryError"
        is IllegalArgumentException -> "IllegalArgumentException"
        is IllegalStateException -> "IllegalStateException"
        else -> "other"
    }

    fun errnoOf(exitCode: Int): String = when (exitCode) {
        1 -> "EACCES"
        2 -> "ENOENT"
        126 -> "EACCES"
        127 -> "ENOENT"
        else -> "other"
    }

    fun sanitizeFrame(thread: Thread, depth: Int): String? = throwableFrames(thread.stackTrace, depth).firstOrNull()

    fun framesOf(throwable: Throwable): List<String> {
        val frames = ArrayList<String>()
        var current: Throwable? = throwable
        var hops = 0
        while (current != null && hops < 4 && frames.size < 64) {
            val stack = current.stackTrace
            frames.addAll(throwableFrames(stack, 64 - frames.size))
            val next = current.cause
            if (next === current) break
            current = next
            hops++
        }
        return frames
    }

    fun throwableFrames(stack: Array<StackTraceElement>?, limit: Int): List<String> {
        if (stack == null || limit <= 0) return emptyList()
        val out = ArrayList<String>(minOf(stack.size, limit))
        for (element in stack) {
            if (out.size >= limit) break
            out.add(sanitizeElement(element))
        }
        return out
    }

    fun sanitizeElement(element: StackTraceElement): String {
        val rawClass = element.className ?: "other"
        val cls = if (FRAME_PREFIXES.any { rawClass.startsWith(it) }) rawClass else "other"
        val method = element.methodName?.takeIf { Regex("^[A-Za-z0-9_$<>]{1,128}$").matches(it) } ?: "unknown"
        val file = element.fileName?.let { name ->
            val simple = name.substringAfterLast('/').substringAfterLast('\\')
            if (Regex("^[A-Za-z0-9_$.-]{1,64}$").matches(simple)) simple else "SourceFile"
        } ?: "SourceFile"
        val line = element.lineNumber.coerceAtLeast(0)
        return "$cls.$method($file:$line)"
    }

    fun sanitizeFrameText(raw: String): String? {
        if (!FRAME_REGEX.matches(raw)) return null
        val classPart = FRAME_CLASS_REGEX.find(raw)?.value ?: return null
        val pkg = classPart.substringBeforeLast('.')
        if (FRAME_PREFIXES.none { pkg.startsWith(it) || pkg == it.trimEnd('.') }) return "other"
        return raw
    }
}
