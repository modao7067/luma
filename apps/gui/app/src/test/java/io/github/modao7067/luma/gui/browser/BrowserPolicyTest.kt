package io.github.modao7067.luma.gui.browser
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
class BrowserPolicyTest {
    @Test fun addressBarAddsSchemeWithoutGuessingDomainsOrLosingComponents() {
        mapOf(
            " example.com " to "https://example.com/",
            "example.com:8443/a?q=1#part" to "https://example.com:8443/a?q=1#part",
            "//example.com/path" to "https://example.com/path",
            "203.0.113.10:8443/a" to "https://203.0.113.10:8443/a",
            "[2001:db8::1]:8443/a" to "https://[2001:db8::1]:8443/a",
            "localhost:3000/a?q=1" to "http://localhost:3000/a?q=1",
            "localhost:443/a" to "http://localhost:443/a",
            "127.0.0.1:8000" to "http://127.0.0.1:8000/",
            "[::1]:3000" to "http://[::1]:3000/",
            "https://localhost:3000/a" to "https://localhost:3000/a",
            "http://127.0.0.1:8000/a" to "http://127.0.0.1:8000/a",
            "HTTPS://EXAMPLE.COM/a%20b" to "https://example.com/a%20b",
            "例子.测试/路径" to "https://xn--fsqu00a.xn--0zwm56d/%E8%B7%AF%E5%BE%84",
        ).forEach { (input, expected) -> assertEquals(input, expected, BrowserPolicy.addressUrl(input)) }
    }

    @Test fun addressBarKeepsNavigationRestrictionsAndRejectsInvalidInput() {
        listOf("", "   ", "not a domain", "example.com:99999", "http://example.com", "http://localhost.evil.test",
            "https://user:secret@example.com", "file:///etc/passwd", "content://provider/a", "javascript:alert(1)",
            "data:text/html,hi", "intent://example", "https://").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { BrowserPolicy.addressUrl(it) }
        }
    }
    @Test fun onlyHttpsAndExplicitLoopbackHttp() {
        listOf("https://example.com/a?q=1", "http://localhost:3000", "http://127.0.0.1:8000", "http://[::1]:3000").forEach { assertTrue(it, BrowserPolicy.allowedUrl(it)) }
        listOf("http://example.com", "http://localhost.example.com", "https://user:secret@example.com", "file:///etc/passwd", "content://provider/a", "javascript:alert(1)", "data:text/html,hi", "intent://example", "https://", "http://127.0.0.1@evil.test").forEach { assertFalse(it, BrowserPolicy.allowedUrl(it)) }
    }
    @Test fun sessionOwnershipIsExplicit() { BrowserPolicy.requireOwner("a", "a"); assertThrows(IllegalArgumentException::class.java) { BrowserPolicy.requireOwner("a", "b") } }

    @Test fun telemetryUrlsRedactQuerySecretsAndStripFragments() {
        assertEquals(
            "https://example.com/oauth/callback?code=REDACTED&state=REDACTED",
            BrowserPolicy.sanitizeTelemetryUrl("https://user:pass@example.com/oauth/callback?code=secret123&state=xyz#tok=999"),
        )
        assertEquals("http://localhost:3000/api/items?empty=", BrowserPolicy.sanitizeTelemetryUrl("http://localhost:3000/api/items?empty="))
        assertEquals("blob:...", BrowserPolicy.sanitizeTelemetryUrl("blob:https://example.com/1234"))
    }

    @Test fun agentDownloadsBlockExecutableAndActiveMarkupTypes() {
        listOf(
            "app-release.apk" to "application/octet-stream",
            "payload.sh" to "text/plain",
            "installer.exe" to null,
            "xss.svg" to "image/svg+xml",
            "page.html" to "text/html",
            "module.wasm" to "application/wasm",
            "script.sh.gz" to "application/gzip",
        ).forEach { (name, mime) ->
            assertTrue("$name ($mime)", BrowserPolicy.isBlockedAgentDownload(name, mime))
        }
        listOf(
            "report.pdf" to "application/pdf",
            "export.csv" to "text/csv",
            "photo.png" to "image/png",
            "data.json" to "application/json",
            "bundle.zip" to "application/zip",
        ).forEach { (name, mime) ->
            assertFalse("$name ($mime)", BrowserPolicy.isBlockedAgentDownload(name, mime))
        }
    }

    @Test fun snapshotDiffReportsMinimalAddedRemovedAndUnchangedCounts() {
        val prev = listOf("Demo — https://example.com", "@1 <button> \"Save\"", "Old line")
        val curr = listOf("Demo — https://example.com", "@1 <button> \"Save\" [disabled]", "New line")
        val diff = BrowserPolicy.computeSnapshotDiff(prev, curr)
        assertEquals(1, diff.unchanged)
        assertEquals(2, diff.added)
        assertEquals(2, diff.removed)
        assertTrue(diff.lines.contains("- @1 <button> \"Save\""))
        assertTrue(diff.lines.contains("+ @1 <button> \"Save\" [disabled]"))
    }

    @Test fun subresourceAndSubframePolicyBlocksExternalToLoopbackAndMixedContentWhileAllowingOAuthMainFrame() {
        assertTrue(BrowserPolicy.isLoopbackUrl("http://127.0.0.1:45678/callback"))
        assertTrue(BrowserPolicy.isLoopbackUrl("https://localhost:3000/app"))
        assertTrue(BrowserPolicy.isLoopbackUrl("http://[::1]:8080/"))
        assertFalse(BrowserPolicy.isLoopbackUrl("https://example.com/"))
        assertFalse(BrowserPolicy.isLoopbackUrl("http://127.0.0.1@evil.test/"))

        assertTrue(BrowserPolicy.isAllowedNavigation("http://127.0.0.1:45678/callback?code=1", "https://accounts.google.com/o/oauth2/auth", true))
        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("http://127.0.0.1:45678/callback?code=1", "https://accounts.google.com/o/oauth2/auth", true))

        assertFalse(BrowserPolicy.isAllowedNavigation("http://127.0.0.1:8080/api", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedNavigation("https://127.0.0.1:8080/api", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedNavigation("http://localhost:3000/", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("http://127.0.0.1:8080/api", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("https://localhost:3000/api", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("http://example.com/a.js", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("http://localhost:3000/a.js", "https://localhost:3000/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("file:///etc/passwd", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("content://provider/item", "https://example.com/", false))

        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("https://cdn.example.com/app.js", "https://example.com/", false))
        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("http://localhost:3000/app.js", "http://localhost:3000/", false))
        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("http://127.0.0.1:3001/api", "http://localhost:3000/", false))
        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("https://cdn.example.com/lib.js", "http://localhost:3000/", false))
        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("data:image/png;base64,AA==", "https://example.com/", false))
        assertTrue(BrowserPolicy.isAllowedSubresourceRequest("blob:https://example.com/abc", "https://example.com/", false))
        assertFalse(BrowserPolicy.isAllowedSubresourceRequest("data:text/html,hi", "https://example.com/", true))
    }

    @Test fun validatedDownloadComputesCookiesPerHopAndBlocksDisallowedRedirect() {
        val observedCookies = CopyOnWriteArrayList<Pair<String, String?>>()
        val targetServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val startServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val t1 = Thread {
            runCatching {
                startServer.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    var cookie: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Cookie:", ignoreCase = true)) cookie = line.substringAfter(':').trim()
                    }
                    observedCookies.add("hop1" to cookie)
                    val loc = "http://localhost:${targetServer.localPort}/report.pdf"
                    val resp = "HTTP/1.1 302 Found\r\nLocation: $loc\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray())
                }
            }
        }
        val t2 = Thread {
            runCatching {
                targetServer.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    var cookie: String? = null
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Cookie:", ignoreCase = true)) cookie = line.substringAfter(':').trim()
                    }
                    observedCookies.add("hop2" to cookie)
                    val body = "PDFDATA".toByteArray()
                    val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/pdf\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray() + body)
                }
            }
        }
        t1.start(); t2.start()
        val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        val out = File.createTempFile("luma-dl-test-", ".bin")
        try {
            val result = downloadWithValidatedRedirects(
                client = client,
                initialUrl = "http://127.0.0.1:${startServer.localPort}/start",
                userAgent = "LumaTest",
                fallbackFileName = "fallback.bin",
                fallbackMimeType = "application/octet-stream",
                cookieForUrl = { url -> if (url.contains("127.0.0.1")) "sid=origin-secret" else null },
                outputFile = out,
                maxBytes = 1024L * 1024L,
                guessFileName = { _, _, _ -> "report.pdf" },
            )
            assertEquals("report.pdf", result.fileName)
            assertEquals("application/pdf", result.mimeType)
            assertEquals("PDFDATA", out.readText())
            assertEquals(listOf("hop1" to "sid=origin-secret", "hop2" to null), observedCookies.toList())
        } finally {
            out.delete()
            runCatching { startServer.close() }
            runCatching { targetServer.close() }
            t1.join(2000); t2.join(2000)
        }

        val badRedirectServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val t3 = Thread {
            runCatching {
                badRedirectServer.accept().use { sock ->
                    val reader = sock.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 302 Found\r\nLocation: http://evil.example.com/steal\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray())
                }
            }
        }
        t3.start()
        val out2 = File.createTempFile("luma-dl-bad-", ".bin")
        try {
            assertThrows(IOException::class.java) {
                downloadWithValidatedRedirects(
                    client = client,
                    initialUrl = "http://127.0.0.1:${badRedirectServer.localPort}/start",
                    userAgent = null,
                    fallbackFileName = "bad.bin",
                    fallbackMimeType = null,
                    cookieForUrl = { "sid=secret" },
                    outputFile = out2,
                    maxBytes = 1024L,
                )
            }
        } finally {
            out2.delete()
            runCatching { badRedirectServer.close() }
            t3.join(2000)
        }
    }
}
