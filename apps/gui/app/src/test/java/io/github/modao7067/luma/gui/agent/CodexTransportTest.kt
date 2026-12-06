package io.github.modao7067.luma.gui.agent

import org.junit.Assert.*
import org.junit.Test
import java.net.Proxy

class CodexTransportTest {
    @Test fun defaultClientDisablesProxyRedirectsRetriesAndBackgroundPings() {
        val client = CodexWebSocketTransport.defaultClient
        assertEquals(Proxy.NO_PROXY, client.proxy)
        assertFalse(client.followRedirects)
        assertFalse(client.retryOnConnectionFailure)
        assertEquals(0, client.pingIntervalMillis)
    }

    @Test fun bearerTokenRequiresLoopbackEndpoint() {
        listOf(
            "ws://127.0.0.1:8080/ws",
            "ws://localhost:8080/ws",
            "ws://[::1]:8080/ws",
            "wss://127.0.0.1:8443/ws",
        ).forEach { assertTrue(it, CodexWebSocketTransport.isLoopbackUrl(it)) }
        listOf(
            "ws://example.com:8080/ws",
            "wss://127.0.0.1.evil.test/ws",
            "ws://127.0.0.1@evil.test/ws",
            "file:///etc/passwd",
        ).forEach { assertFalse(it, CodexWebSocketTransport.isLoopbackUrl(it)) }
        assertThrows(IllegalArgumentException::class.java) {
            CodexWebSocketTransport("ws://example.com:8080/ws", "secret-token").connect({}, {}, {})
        }
    }
}
