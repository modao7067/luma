package io.github.modao7067.luma.gui.diag

import java.util.concurrent.atomic.AtomicInteger

internal class DiagIdMapper {
    private val sessionIds = HashMap<String, String>()
    private val traceIds = HashMap<String, String>()
    private val spanIds = HashMap<String, String>()
    private val parentIds = HashMap<String, String>()
    private val submissionIds = HashMap<String, String>()
    private val sessionCount = AtomicInteger(0)
    private val traceCount = AtomicInteger(0)
    private val spanCount = AtomicInteger(0)
    private val parentCount = AtomicInteger(0)
    private val submissionCount = AtomicInteger(0)

    fun session(raw: String?): String? = map(sessionIds, sessionCount, 's', raw)
    fun trace(raw: String?): String? = map(traceIds, traceCount, 't', raw)
    fun span(raw: String?): String? = map(spanIds, spanCount, 'w', raw)
    fun parent(raw: String?): String? = map(parentIds, parentCount, 'p', raw)
    fun submission(raw: String?): String? = map(submissionIds, submissionCount, 'm', raw)

    fun clear() {
        synchronized(sessionIds) {
            sessionIds.clear()
            traceIds.clear()
            spanIds.clear()
            parentIds.clear()
            submissionIds.clear()
            sessionCount.set(0)
            traceCount.set(0)
            spanCount.set(0)
            parentCount.set(0)
            submissionCount.set(0)
        }
    }

    private fun map(table: HashMap<String, String>, counter: AtomicInteger, prefix: Char, raw: String?): String? {
        if (raw.isNullOrEmpty()) return null
        if (raw.length > 256) return null
        synchronized(table) {
            table[raw]?.let { return it }
            val next = "$prefix${counter.incrementAndGet()}"
            table[raw] = next
            return next
        }
    }
}
