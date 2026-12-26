package io.github.modao7067.luma.gui.session

import io.github.modao7067.luma.gui.agent.ProtocolDiagnosticEvent
import io.github.modao7067.luma.gui.agent.ProtocolDiagnosticSink
import io.github.modao7067.luma.gui.diag.DiagSanitizer
import io.github.modao7067.luma.gui.diag.LumaDiag
import java.io.File

internal class DeliveryDiagnostics(
    @Suppress("unused") private val file: File,
    private val diagnosticsSink: ProtocolDiagnosticSink? = null,
) {
    private val errors = HashMap<String, String>()
    private val states = HashMap<String, String>()

    fun observe(
        sessionId: String,
        error: String?,
        messages: List<StoredSubmission>,
        dismissals: List<StoredQueueDismissal> = emptyList(),
        source: String = "live",
    ) {
        val errorType = DiagSanitizer.classifyError(error)
        val errorKey = if (error == null) "recovered" else errorType
        synchronized(this) {
            if (errors[sessionId] != errorKey) {
                errors[sessionId] = errorKey
                if (error == null) {
                    emit(
                        sessionId = sessionId,
                        module = "traces",
                        event = "submit.recovered",
                        phase = "recovered",
                        result = "recovered",
                        source = source,
                    )
                } else {
                    emit(
                        sessionId = sessionId,
                        module = "app",
                        event = "delivery.error",
                        phase = "error",
                        result = "error",
                        errorType = errorType,
                        source = source,
                    )
                }
            }
            for (message in messages) {
                val key = "$sessionId:${message.id}"
                if (states[key] != message.state) {
                    states[key] = message.state
                    emit(
                        sessionId = sessionId,
                        module = "traces",
                        event = submitEvent(message.state),
                        phase = submitPhase(message.state),
                        trace = message.id,
                        result = message.state,
                        source = source,
                    )
                }
            }
            for (intent in dismissals) {
                val key = "$sessionId:dismiss:${intent.id}"
                if (states[key] != intent.state) {
                    states[key] = intent.state
                    emit(
                        sessionId = sessionId,
                        module = "app",
                        event = "delivery.queue_dismissal",
                        phase = "dismissed",
                        trace = intent.id,
                        result = intent.state,
                        source = source,
                    )
                }
            }
        }
    }

    private fun submitEvent(state: String): String = when (state) {
        "local", "queued" -> "submit.queued"
        "pending", "unknown" -> "submit.sent"
        "accepted" -> "submit.acked"
        "rejected", "cancelled" -> "submit.rejected"
        else -> "submit.queued"
    }

    private fun submitPhase(state: String): String = when (state) {
        "local", "queued" -> "queued"
        "pending", "unknown" -> "sent"
        "accepted" -> "acked"
        "rejected", "cancelled" -> "rejected"
        else -> "queued"
    }

    private fun emit(
        sessionId: String,
        module: String,
        event: String,
        phase: String = "",
        trace: String? = null,
        result: String = "",
        errorType: String = "",
        source: String = "live",
    ) {
        val sink = diagnosticsSink
        if (sink != null) {
            sink(
                ProtocolDiagnosticEvent(
                    session = sessionId,
                    protocol = "bridge",
                    module = module,
                    event = event,
                    site = "DeliveryDiagnostics.observe",
                    phase = phase,
                    trace = trace.orEmpty(),
                    result = result,
                    errorType = errorType,
                    source = source,
                ),
            )
            return
        }
        val fields = LinkedHashMap<String, Any?>()
        fields["session"] = sessionId
        if (!trace.isNullOrEmpty()) fields["trace"] = trace
        fields["site"] = "DeliveryDiagnostics.observe"
        if (phase.isNotEmpty()) fields["phase"] = phase
        if (result.isNotEmpty()) fields["result"] = result
        if (errorType.isNotEmpty()) fields["errorType"] = errorType
        fields["source"] = source
        LumaDiag.emit(module, event, fields)
    }
}
