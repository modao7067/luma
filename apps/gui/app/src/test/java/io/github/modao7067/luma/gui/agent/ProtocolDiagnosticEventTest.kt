package io.github.modao7067.luma.gui.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.SocketTimeoutException

class ProtocolDiagnosticEventTest {
    @Test
    fun routesUseFixedOperationNames() {
        val paths = listOf(
            "/api/session/sensitive-session/prompt",
            "/api/session/sensitive-session/permission/private-request/reply",
            "/api/session/sensitive-session/message?cursor=private-cursor",
            "/api/model?location%5Bdirectory%5D=private-path",
        )
        val operations = paths.map(::openCodeDiagnosticOperation)
        assertEquals(listOf("sessions.action.send", "sessions.action.answer", "sessions.snapshot", "models.list"), operations)
        operations.forEach { operation ->
            assertFalse(operation.contains("sensitive"))
            assertFalse(operation.contains("private"))
        }
        assertEquals("sessions.action.send", codexDiagnosticOperation("thread/queue/add"))
        assertEquals("other", codexDiagnosticOperation("private/customMethod"))
        assertEquals("Bash", diagnosticToolCategory("bash"))
        assertEquals("MultiEdit", diagnosticToolCategory("multi_edit"))
        assertEquals("FileChange", diagnosticToolCategory("fileChange"))
        assertEquals("other", diagnosticToolCategory("custom-mcp-server"))
    }

    @Test
    fun errorsUseControlledCategories() {
        assertEquals("ETIMEDOUT", diagnosticErrorType(SocketTimeoutException("private endpoint")))
        assertEquals("IOException", diagnosticErrorType(RpcDisconnected("private transport detail")))
    }
}
