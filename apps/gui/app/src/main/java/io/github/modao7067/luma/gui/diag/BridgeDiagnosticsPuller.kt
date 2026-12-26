package io.github.modao7067.luma.gui.diag

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL

internal object BridgeDiagnosticsPuller {
    private const val POLL_INTERVAL_MS = 1_500L
    private const val HEALTH_INTERVAL_MS = 5_000L
    private const val CONNECT_TIMEOUT_MS = 1_500
    private const val READ_TIMEOUT_MS = 2_000
    private const val MAX_RESPONSE_BYTES = 1024 * 1024
    private const val MAX_HEALTH_BYTES = 256 * 1024
    private const val DEFAULT_LIMIT = 128
    private const val ERROR_EMIT_INTERVAL_MS = 30_000L
    private const val MAX_ENDPOINTS = 8

    private class EndpointState(val url: String, var token: String) {
        var supported = false
        var bridgeRun = ""
        var lastSeq = 0L
        var lastReportedDropped = 0L
        var degradedSignaled = false
        val attachedSessions = HashSet<String>()
        var lastHealthAtMs = 0L
        var lastPollAtMs = 0L
        var nextRetryAtMs = 0L
        var lastErrorEmitMs = 0L
        var consecutiveFailures = 0
    }

    private val lock = Object()
    private val endpoints = LinkedHashMap<String, EndpointState>()
    private var thread: Thread? = null

    fun onHealth(url: String, token: String?, health: JSONObject?, sessionId: String? = null) {
        if (token.isNullOrBlank() || !isLoopbackHttp(url)) return
        val normalizedUrl = url.trimEnd('/')
        val diagProtocol = health?.optInt("diagProtocol", 0) ?: 0
        val advertisedRun = health?.optString("bridgeRun", "").orEmpty().takeIf { it.matches(Regex("^[A-Za-z0-9-]{1,32}$")) }.orEmpty()
        var signalDegraded = false
        val carrierRevision = health?.optString("carrierRevision", "").orEmpty()
        synchronized(lock) {
            if (!sessionId.isNullOrBlank()) {
                val iterator = endpoints.values.iterator()
                while (iterator.hasNext()) {
                    val other = iterator.next()
                    if (other.url != normalizedUrl && other.attachedSessions.remove(sessionId) && other.attachedSessions.isEmpty()) {
                        iterator.remove()
                    }
                }
            }
            var entry = endpoints[normalizedUrl]
            val endpointChanged = entry == null || entry.token != token
            if (entry == null) {
                while (endpoints.size >= MAX_ENDPOINTS) {
                    val oldest = endpoints.keys.firstOrNull() ?: break
                    endpoints.remove(oldest)
                }
                entry = EndpointState(normalizedUrl, token)
                endpoints[normalizedUrl] = entry
            } else if (endpointChanged) {
                entry.token = token
                entry.attachedSessions.clear()
                entry.bridgeRun = ""
                entry.lastSeq = 0L
                entry.lastReportedDropped = 0L
            }
            if (!sessionId.isNullOrBlank()) entry.attachedSessions.add(sessionId)
            ensureThreadLocked()
            if (diagProtocol >= 1) {
                entry.supported = true
                if (advertisedRun.isNotEmpty() && advertisedRun != entry.bridgeRun) {
                    entry.bridgeRun = advertisedRun
                    entry.lastSeq = 0L
                    entry.lastReportedDropped = 0L
                }
                if (endpointChanged || entry.degradedSignaled) {
                    entry.degradedSignaled = false
                    entry.lastErrorEmitMs = 0L
                    entry.consecutiveFailures = 0
                    entry.nextRetryAtMs = 0L
                    entry.lastHealthAtMs = System.currentTimeMillis()
                }
                lock.notifyAll()
            } else {
                entry.supported = false
                if (!entry.degradedSignaled || endpointChanged) {
                    entry.degradedSignaled = true
                    signalDegraded = true
                }
            }
        }
        if (signalDegraded) {
            val fields = LinkedHashMap<String, Any?>()
            fields["site"] = "BridgeDiagnosticsPuller.onHealth"
            fields["visibility"] = "client_only"
            fields["result"] = "unsupported"
            fields["reason"] = "unsupported"
            if (carrierRevision.isNotBlank()) fields["revision"] = carrierRevision
            LumaDiag.emit("network", "bridge.diag.degraded", fields, urgent = false)
        }
    }

    fun detach(url: String?, sessionId: String? = null) {
        val normalizedUrl = url?.trimEnd('/')
        synchronized(lock) {
            val iterator = endpoints.values.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                if (normalizedUrl != null && entry.url != normalizedUrl) continue
                if (!sessionId.isNullOrBlank()) entry.attachedSessions.remove(sessionId)
                if (sessionId == null || entry.attachedSessions.isEmpty()) iterator.remove()
            }
            lock.notifyAll()
        }
    }

    fun isSupported(): Boolean = synchronized(lock) { endpoints.values.any { it.supported } }

    fun isSupported(url: String): Boolean = synchronized(lock) { endpoints[url.trimEnd('/')]?.supported == true }

    private fun ensureThreadLocked() {
        if (thread?.isAlive == true) {
            lock.notifyAll()
            return
        }
        val created = Thread({ pollLoop() }, "LumaBridgeDiagPuller")
        created.isDaemon = true
        created.priority = Thread.MIN_PRIORITY
        thread = created
        created.start()
    }

    private fun isLoopbackHttp(url: String): Boolean = runCatching {
        val uri = URI(url)
        if (!uri.scheme.equals("http", ignoreCase = true)) return false
        val host = uri.host?.lowercase() ?: return false
        host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
    }.getOrDefault(false)

    private fun pollLoop() {
        while (true) {
            val now = System.currentTimeMillis()
            val healthDue = ArrayList<Pair<String, String>>()
            val pullDue = ArrayList<Pair<String, String>>()
            var waitMs = 5_000L
            synchronized(lock) {
                if (endpoints.isEmpty()) {
                    runCatching { lock.wait(5_000L) }
                    return@synchronized
                }
                for (entry in endpoints.values) {
                    if (!entry.supported) continue
                    if (now < entry.nextRetryAtMs) {
                        waitMs = minOf(waitMs, (entry.nextRetryAtMs - now).coerceAtLeast(100L))
                        continue
                    }
                    if (now - entry.lastHealthAtMs >= HEALTH_INTERVAL_MS) {
                        entry.lastHealthAtMs = now
                        healthDue.add(entry.url to entry.token)
                    }
                    if (now - entry.lastPollAtMs >= POLL_INTERVAL_MS) {
                        entry.lastPollAtMs = now
                        pullDue.add(entry.url to entry.token)
                    } else {
                        val until = POLL_INTERVAL_MS - (now - entry.lastPollAtMs)
                        waitMs = minOf(waitMs, until.coerceAtLeast(100L))
                    }
                }
                if (healthDue.isEmpty() && pullDue.isEmpty()) {
                    runCatching { lock.wait(waitMs.coerceAtMost(POLL_INTERVAL_MS)) }
                }
            }
            for ((url, token) in healthDue) checkHealth(url, token)
            for ((url, token) in pullDue) {
                val ok = pullOnce(url, token)
                if (!ok) {
                    synchronized(lock) {
                        val entry = endpoints[url]
                        if (entry != null && entry.token == token) {
                            val backoff = minOf(POLL_INTERVAL_MS * (1L + entry.consecutiveFailures), 10_000L)
                            entry.nextRetryAtMs = System.currentTimeMillis() + backoff
                        }
                    }
                }
            }
        }
    }

    private fun checkHealth(url: String, token: String) {
        val response = request(url, token, "/health", MAX_HEALTH_BYTES) ?: return
        if (response.code !in 200..299) return
        val json = runCatching { JSONObject(response.body) }.getOrNull() ?: return
        val diagProtocol = json.optInt("diagProtocol", 0)
        val run = json.optString("bridgeRun", "").orEmpty().takeIf { it.matches(Regex("^[A-Za-z0-9-]{1,32}$")) }.orEmpty()
        var degrade = false
        synchronized(lock) {
            val entry = endpoints[url] ?: return
            if (entry.token != token) return
            if (diagProtocol < 1) {
                entry.supported = false
                if (!entry.degradedSignaled) {
                    entry.degradedSignaled = true
                    degrade = true
                }
            } else {
                entry.supported = true
                if (run.isNotEmpty() && run != entry.bridgeRun) {
                    entry.bridgeRun = run
                    entry.lastSeq = 0L
                    entry.lastReportedDropped = 0L
                }
                lock.notifyAll()
            }
        }
        if (degrade) {
            val fields = LinkedHashMap<String, Any?>()
            fields["site"] = "BridgeDiagnosticsPuller.checkHealth"
            fields["visibility"] = "client_only"
            fields["result"] = "unsupported"
            fields["reason"] = "unsupported"
            LumaDiag.emit("network", "bridge.diag.degraded", fields)
        }
    }

    private fun pullOnce(url: String, token: String): Boolean {
        var after = 0L
        var run = ""
        synchronized(lock) {
            val entry = endpoints[url] ?: return true
            if (entry.token != token || !entry.supported) return true
            after = entry.lastSeq
            run = entry.bridgeRun
        }
        val response = request(url, token, "/diagnostics/events?after=$after&limit=$DEFAULT_LIMIT", MAX_RESPONSE_BYTES)
        if (response == null) {
            recordFailure(url, token, "unreachable")
            return false
        }
        if (response.code == 404 || response.code == 405 || response.code == 501) {
            synchronized(lock) {
                val entry = endpoints[url]
                if (entry != null && entry.token == token) {
                    entry.supported = false
                    if (!entry.degradedSignaled) entry.degradedSignaled = true
                }
            }
            val fields = LinkedHashMap<String, Any?>()
            fields["site"] = "BridgeDiagnosticsPuller.pull"
            fields["visibility"] = "client_only"
            fields["result"] = "unsupported"
            fields["reason"] = "unsupported"
            LumaDiag.emit("network", "bridge.diag.degraded", fields)
            return false
        }
        if (response.code !in 200..299) {
            val reason = when (response.code) {
                401 -> "http_401"
                403 -> "http_403"
                else -> "http_error"
            }
            recordFailure(url, token, reason)
            return false
        }
        val json = runCatching { JSONObject(response.body) }.getOrNull()
        if (json == null) {
            recordFailure(url, token, "invalid")
            return false
        }
        val responseRun = json.optString("bridgeRun", "").orEmpty().takeIf { it.matches(Regex("^[A-Za-z0-9-]{1,32}$")) }.orEmpty()
        var effectiveAfter = after
        if (responseRun.isNotEmpty() && responseRun != run) {
            synchronized(lock) {
                val entry = endpoints[url]
                if (entry != null && entry.token == token) {
                    entry.bridgeRun = responseRun
                    entry.lastSeq = 0L
                    entry.lastReportedDropped = 0L
                }
            }
            if (after > 0L) return true
            effectiveAfter = 0L
            run = responseRun
        }
        val latestSeq = json.optLong("latestSeq", -1L)
        val reportedDropped = json.optLong("dropped", 0L).coerceAtLeast(0L)
        val events = json.optJSONArray("events")
        var maxSeen = effectiveAfter
        var emitted = 0
        if (events != null) {
            for (i in 0 until events.length()) {
                val raw = events.optJSONObject(i) ?: continue
                val sanitized = DiagSanitizer.sanitizeIncoming(raw, LumaDiag.deepActive()) ?: continue
                if (sanitized.originRun != "unknown" && run.isNotEmpty() && sanitized.originRun != run) {
                    if (sanitized.originRun != responseRun && responseRun.isNotEmpty()) continue
                }
                LumaDiag.recordBridgeEvent(sanitized)
                if (sanitized.originSeq > maxSeen) maxSeen = sanitized.originSeq
                emitted++
            }
        }
        var gap = 0L
        synchronized(lock) {
            val entry = endpoints[url] ?: return true
            if (entry.token != token) return true
            if (emitted == 0 && latestSeq > entry.lastSeq) {
                gap = latestSeq - entry.lastSeq
                entry.lastSeq = latestSeq
            } else if (maxSeen > entry.lastSeq) {
                entry.lastSeq = maxSeen
            }
            if (reportedDropped > entry.lastReportedDropped) {
                val extra = reportedDropped - entry.lastReportedDropped
                if (extra > gap) gap = extra
                entry.lastReportedDropped = reportedDropped
            }
            entry.consecutiveFailures = 0
            entry.nextRetryAtMs = 0L
        }
        if (gap > 0L) {
            val fields = LinkedHashMap<String, Any?>()
            fields["dropped"] = gap
            fields["reason"] = "dropped"
            fields["site"] = "BridgeDiagnosticsPuller.pull"
            fields["visibility"] = "client_only"
            fields["revision"] = run
            LumaDiag.emit("network", "bridge.pull.gap", fields)
        }
        return true
    }

    private fun recordFailure(url: String, token: String, reason: String) {
        val now = System.currentTimeMillis()
        val shouldEmit = synchronized(lock) {
            val entry = endpoints[url] ?: return
            if (entry.token != token) return
            entry.consecutiveFailures++
            if (now - entry.lastErrorEmitMs < ERROR_EMIT_INTERVAL_MS) false else {
                entry.lastErrorEmitMs = now
                true
            }
        }
        if (!shouldEmit) return
        val fields = LinkedHashMap<String, Any?>()
        fields["site"] = "BridgeDiagnosticsPuller.pull"
        fields["reason"] = reason
        fields["result"] = "error"
        fields["errorType"] = when (reason) {
            "invalid" -> "JSONException"
            "http_401" -> "HTTP_401"
            "http_403" -> "HTTP_403"
            else -> "ETIMEDOUT"
        }
        LumaDiag.emit("network", "bridge.pull.error", fields)
    }

    private data class Response(val code: Int, val body: String)

    private fun request(url: String, token: String, path: String, limit: Int): Response? {
        var connection: HttpURLConnection? = null
        return try {
            val target = URL(url.trimEnd('/') + path)
            if (!isLoopbackHttp(url)) return null
            connection = target.openConnection(Proxy.NO_PROXY) as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.setRequestProperty("Authorization", "Bearer $token")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("X-Luma-Lang", "en")
            val code = connection.responseCode
            val stream: InputStream? = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { readLimited(it, limit) } ?: ""
            Response(code, body)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readLimited(stream: InputStream, limit: Int): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (total < limit) {
            val read = stream.read(buffer, 0, minOf(buffer.size, limit - total))
            if (read <= 0) break
            out.write(buffer, 0, read)
            total += read
        }
        return out.toString("UTF-8")
    }
}
