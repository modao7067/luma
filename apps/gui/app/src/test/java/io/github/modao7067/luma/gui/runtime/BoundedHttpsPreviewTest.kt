package io.github.modao7067.luma.gui.runtime

import io.github.modao7067.luma.gui.session.BoundedTextPreview
import io.github.modao7067.luma.gui.session.MAX_FILE_PREVIEW_BYTES
import io.github.modao7067.luma.gui.session.PreviewFileReadResult
import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class BoundedHttpsPreviewTest {
    private fun withLocalHttpServer(
        handler: (String, OutputStream) -> Unit,
        block: (String) -> Unit,
    ) {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serving = Thread {
            while (!server.isClosed) {
                try {
                    server.accept().use { socket ->
                        socket.soTimeout = 5000
                        socket.sendBufferSize = 32_768
                        val reader = socket.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: return@use
                        val parts = requestLine.split(' ')
                        if (parts.size < 2) return@use
                        while (true) {
                            val header = reader.readLine() ?: break
                            if (header.isEmpty()) break
                        }
                        val path = URI(parts[1]).path
                        handler(path, socket.getOutputStream())
                    }
                } catch (_: IOException) {
                    if (server.isClosed) break
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            block("http://127.0.0.1:${server.localPort}")
        } finally {
            server.close()
            serving.join(2000)
        }
    }

    @Test
    fun largeRemoteTextOver64MiBStreamsBoundedPrefixWithoutDownloadingFullBody() {
        val totalLength = 70L * 1024 * 1024
        assertTrue(totalLength > MediaSourcePolicy.MAX_BYTES)
        val line = "中文日志验证远程有界预览0123456789abcdef\n"
        val chunk = line.repeat(256).toByteArray(Charsets.UTF_8)
        val bytesWritten = AtomicLong(0L)
        val handlerDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/huge.log", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: $totalLength\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    var remaining = totalLength
                    while (remaining > 0L) {
                        val toWrite = minOf(chunk.size.toLong(), remaining).toInt()
                        output.write(chunk, 0, toWrite)
                        bytesWritten.addAndGet(toWrite.toLong())
                        remaining -= toWrite
                    }
                } finally {
                    handlerDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/huge.log",
                cwd = null,
                fallbackName = "huge.log",
                fallbackMime = "text/plain",
                maxBytes = MAX_FILE_PREVIEW_BYTES,
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            assertEquals("huge.log", preview.name)
            assertEquals("text/plain", preview.mimeType)
            val textResult = preview.result as PreviewFileReadResult.Text
            assertTrue(textResult.truncated)
            assertEquals(1, textResult.startLineNumber)
            assertEquals(totalLength, textResult.totalBytes)
            assertTrue(textResult.text.startsWith(line))
            assertFalse(textResult.text.contains('\uFFFD'))
            val encodedSize = textResult.text.toByteArray(Charsets.UTF_8).size
            assertTrue(encodedSize <= MAX_FILE_PREVIEW_BYTES)
            assertTrue(encodedSize >= MAX_FILE_PREVIEW_BYTES - 4)
            assertTrue(handlerDone.await(5, TimeUnit.SECONDS))
            assertTrue("Expected early stream stop well below 64 MiB, server wrote ${bytesWritten.get()}", bytesWritten.get() < 16L * 1024 * 1024)
        }
    }

    @Test
    fun largeRemoteTextSupportsFocusLineWindowBeyondPrefixWithoutDownloadingFullBody() {
        val lineFormat = "L%07d payload-line-padding-0123456789abcdef\n"
        val lineLength = String.format(Locale.ROOT, lineFormat, 1).toByteArray(Charsets.US_ASCII).size
        val totalLines = 1_500_000
        val totalLength = totalLines.toLong() * lineLength.toLong()
        assertTrue(totalLength > MediaSourcePolicy.MAX_BYTES)
        val bytesWritten = AtomicLong(0L)
        val handlerDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/window.log", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: $totalLength\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    val batch = StringBuilder(8192)
                    var lineNum = 1
                    while (lineNum <= totalLines) {
                        batch.setLength(0)
                        repeat(128) {
                            if (lineNum <= totalLines) {
                                batch.append(String.format(Locale.ROOT, lineFormat, lineNum++))
                            }
                        }
                        val bytes = batch.toString().toByteArray(Charsets.US_ASCII)
                        output.write(bytes)
                        bytesWritten.addAndGet(bytes.size.toLong())
                    }
                } finally {
                    handlerDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/window.log",
                cwd = null,
                fallbackName = "window.log",
                fallbackMime = "text/plain",
                maxBytes = 4096,
                focusLine = 500,
                focusEndLine = 505,
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            val textResult = preview.result as PreviewFileReadResult.Text
            assertTrue(textResult.truncated)
            assertFalse(textResult.focusLineUnloaded)
            assertEquals(totalLength, textResult.totalBytes)
            assertTrue(textResult.startLineNumber > 1)
            assertTrue(textResult.startLineNumber <= 500)
            assertTrue(textResult.text.toByteArray(Charsets.UTF_8).size <= 4096)
            val lines = textResult.text.lines()
            assertTrue(lines[500 - textResult.startLineNumber].startsWith("L0000500 "))
            assertTrue(lines[505 - textResult.startLineNumber].startsWith("L0000505 "))
            assertTrue(handlerDone.await(5, TimeUnit.SECONDS))
            assertTrue("Expected early stream stop after focus window, server wrote ${bytesWritten.get()}", bytesWritten.get() < 16L * 1024 * 1024)
        }
    }

    @Test
    fun remoteDeepFocusLineExceedingScanBudgetCancelsStreamAndReturnsPrefixWithUnloadedFlag() {
        assertEquals(8L * 1024 * 1024, SessionMediaResolver.REMOTE_FOCUS_SCAN_MAX_BYTES)
        val lineFormat = "L%07d payload-line-padding-0123456789abcdef\n"
        val lineLength = String.format(Locale.ROOT, lineFormat, 1).toByteArray(Charsets.US_ASCII).size
        val totalLines = 1_600_000
        val totalLength = totalLines.toLong() * lineLength.toLong()
        assertTrue(totalLength > MediaSourcePolicy.MAX_BYTES)
        val bytesWritten = AtomicLong(0L)
        val serverWriteAborted = AtomicBoolean(false)
        val handlerDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/deep.log", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: $totalLength\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    val batch = StringBuilder(8192)
                    var lineNum = 1
                    while (lineNum <= totalLines) {
                        batch.setLength(0)
                        repeat(128) {
                            if (lineNum <= totalLines) {
                                batch.append(String.format(Locale.ROOT, lineFormat, lineNum++))
                            }
                        }
                        val bytes = batch.toString().toByteArray(Charsets.US_ASCII)
                        output.write(bytes)
                        bytesWritten.addAndGet(bytes.size.toLong())
                    }
                } catch (_: IOException) {
                    serverWriteAborted.set(true)
                } finally {
                    handlerDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/deep.log",
                cwd = null,
                fallbackName = "deep.log",
                fallbackMime = "text/plain",
                maxBytes = 4096,
                focusLine = 1_200_000,
                focusEndLine = 1_200_005,
                maxScanBytes = 64L * 1024,
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            val textResult = preview.result as PreviewFileReadResult.Text
            assertTrue(textResult.truncated)
            assertTrue(textResult.focusLineUnloaded)
            assertEquals(1, textResult.startLineNumber)
            assertEquals(totalLength, textResult.totalBytes)
            assertTrue(textResult.text.startsWith("L0000001 "))
            assertFalse(textResult.text.contains('\uFFFD'))
            val encodedSize = textResult.text.toByteArray(Charsets.UTF_8).size
            assertTrue(encodedSize <= 4096)
            assertTrue(encodedSize >= 4096 - 4)
            assertTrue(handlerDone.await(5, TimeUnit.SECONDS))
            assertTrue(serverWriteAborted.get())
            assertTrue("Expected remote deep-line scan to cancel stream early, server wrote ${bytesWritten.get()}", bytesWritten.get() < 16L * 1024 * 1024)
        }

        val chunkedPayload = "chunked-deep-line-0123456789abcdef\n".repeat(128).toByteArray(Charsets.UTF_8)
        val chunkedFrame = "${chunkedPayload.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII) + chunkedPayload + "\r\n".toByteArray(Charsets.US_ASCII)
        val chunkedBytesWritten = AtomicLong(0L)
        val chunkedAborted = AtomicBoolean(false)
        val chunkedDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/deep-chunked.log", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    while (chunkedBytesWritten.get() < 70L * 1024 * 1024) {
                        output.write(chunkedFrame)
                        chunkedBytesWritten.addAndGet(chunkedPayload.size.toLong())
                    }
                    output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                } catch (_: IOException) {
                    chunkedAborted.set(true)
                } finally {
                    chunkedDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/deep-chunked.log",
                cwd = null,
                fallbackName = "deep-chunked.log",
                fallbackMime = "text/plain",
                maxBytes = 4096,
                focusLine = 1_200_000,
                maxScanBytes = 64L * 1024,
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            val textResult = preview.result as PreviewFileReadResult.Text
            assertTrue(textResult.truncated)
            assertTrue(textResult.focusLineUnloaded)
            assertEquals(1, textResult.startLineNumber)
            assertNull(textResult.totalBytes)
            assertTrue(textResult.text.startsWith("chunked-deep-line-0123456789abcdef\n"))
            assertTrue(chunkedDone.await(5, TimeUnit.SECONDS))
            assertTrue(chunkedAborted.get())
            assertTrue("Expected chunked deep-line scan to cancel early, server wrote ${chunkedBytesWritten.get()}", chunkedBytesWritten.get() < 16L * 1024 * 1024)
        }
    }

    @Test
    fun remoteFocusLineWithinExplicitScanBudgetLandsOnTargetWindow() {
        val lineFormat = "L%07d payload-line-padding-0123456789abcdef\n"
        val lineLength = String.format(Locale.ROOT, lineFormat, 1).toByteArray(Charsets.US_ASCII).size
        val totalLines = 1_600_000
        val totalLength = totalLines.toLong() * lineLength.toLong()
        val bytesWritten = AtomicLong(0L)
        val handlerDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/within-budget.log", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: $totalLength\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    val batch = StringBuilder(8192)
                    var lineNum = 1
                    while (lineNum <= totalLines) {
                        batch.setLength(0)
                        repeat(128) {
                            if (lineNum <= totalLines) {
                                batch.append(String.format(Locale.ROOT, lineFormat, lineNum++))
                            }
                        }
                        val bytes = batch.toString().toByteArray(Charsets.US_ASCII)
                        output.write(bytes)
                        bytesWritten.addAndGet(bytes.size.toLong())
                    }
                } finally {
                    handlerDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/within-budget.log",
                cwd = null,
                fallbackName = "within-budget.log",
                fallbackMime = "text/plain",
                maxBytes = 4096,
                focusLine = 500,
                focusEndLine = 505,
                maxScanBytes = 64L * 1024,
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            val textResult = preview.result as PreviewFileReadResult.Text
            assertTrue(textResult.truncated)
            assertFalse(textResult.focusLineUnloaded)
            assertEquals(totalLength, textResult.totalBytes)
            assertTrue(textResult.startLineNumber > 1)
            assertTrue(textResult.startLineNumber <= 500)
            val lines = textResult.text.lines()
            assertTrue(lines[500 - textResult.startLineNumber].startsWith("L0000500 "))
            assertTrue(lines[505 - textResult.startLineNumber].startsWith("L0000505 "))
            assertTrue(handlerDone.await(5, TimeUnit.SECONDS))
            assertTrue("Expected in-budget focus window to stop early, server wrote ${bytesWritten.get()}", bytesWritten.get() < 16L * 1024 * 1024)
        }
    }

    @Test
    fun zeroByteRemoteTextResponseReturnsCleanEmptyLoadedPreview() {
        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/empty.txt", path)
                val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                output.write(headers.toByteArray(Charsets.US_ASCII))
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/empty.txt",
                cwd = null,
                fallbackName = "empty.txt",
                fallbackMime = "text/plain",
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            assertEquals("empty.txt", preview.name)
            assertEquals("text/plain", preview.mimeType)
            val textResult = preview.result as PreviewFileReadResult.Text
            assertEquals("", textResult.text)
            assertEquals(1, textResult.startLineNumber)
            assertFalse(textResult.truncated)
            assertEquals(0L, textResult.totalBytes)
        }
    }

    @Test
    fun binaryRemoteResponseSniffsMimeAndStopsEarlyWithoutFullDownload() {
        val totalLength = 70L * 1024 * 1024
        val pngHeader = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10, 0, 0, 0, 13)
        val firstChunk = ByteArray(16_384).also { buf ->
            System.arraycopy(pngHeader, 0, buf, 0, pngHeader.size)
        }
        val zeroChunk = ByteArray(16_384)
        val bytesWritten = AtomicLong(0L)
        val handlerDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/fake.txt", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: $totalLength\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    output.write(firstChunk)
                    bytesWritten.addAndGet(firstChunk.size.toLong())
                    var remaining = totalLength - firstChunk.size
                    while (remaining > 0L) {
                        val toWrite = minOf(zeroChunk.size.toLong(), remaining).toInt()
                        output.write(zeroChunk, 0, toWrite)
                        bytesWritten.addAndGet(toWrite.toLong())
                        remaining -= toWrite
                    }
                } finally {
                    handlerDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/fake.txt",
                cwd = null,
                fallbackName = "fake.txt",
                fallbackMime = "text/plain",
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            assertEquals("fake.txt", preview.name)
            assertEquals("image/png", preview.mimeType)
            val binaryResult = preview.result as PreviewFileReadResult.Binary
            assertEquals(totalLength, binaryResult.totalBytes)
            assertTrue(handlerDone.await(5, TimeUnit.SECONDS))
            assertTrue("Expected binary stream to stop early, server wrote ${bytesWritten.get()}", bytesWritten.get() < 16L * 1024 * 1024)
        }
    }

    @Test
    fun chunkedRemoteTextResponseStreamsBoundedPrefixWithoutContentLength() {
        val payload = "chunked-line-0123456789abcdef\n".repeat(128).toByteArray(Charsets.UTF_8)
        val frame = "${payload.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII) + payload + "\r\n".toByteArray(Charsets.US_ASCII)
        val bytesWritten = AtomicLong(0L)
        val handlerDone = CountDownLatch(1)

        withLocalHttpServer(
            handler = { path, output ->
                assertEquals("/chunked.log", path)
                try {
                    val headers = "HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
                    output.write(headers.toByteArray(Charsets.US_ASCII))
                    while (bytesWritten.get() < 70L * 1024 * 1024) {
                        output.write(frame)
                        bytesWritten.addAndGet(payload.size.toLong())
                    }
                    output.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                } finally {
                    handlerDone.countDown()
                }
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/chunked.log",
                cwd = null,
                fallbackName = "chunked.log",
                fallbackMime = "text/plain",
                maxBytes = 8192,
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            val textResult = preview.result as PreviewFileReadResult.Text
            assertTrue(textResult.truncated)
            assertNull(textResult.totalBytes)
            assertEquals(1, textResult.startLineNumber)
            assertEquals(8192, textResult.text.toByteArray(Charsets.UTF_8).size)
            assertTrue(handlerDone.await(5, TimeUnit.SECONDS))
            assertTrue("Expected chunked stream to stop early, server wrote ${bytesWritten.get()}", bytesWritten.get() < 16L * 1024 * 1024)
        }
    }

    @Test
    fun httpsPreviewPreservesCleartextPrivateNetworkAndRedirectSecurityPolicies() {
        try {
            SessionMediaResolver.readBoundedHttpTextPreview(
                source = "http://example.invalid/doc.txt",
                cwd = null,
                fallbackName = "doc.txt",
                fallbackMime = "text/plain",
            )
            fail("cleartext HTTP allowed by default")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("HTTP 明文地址被应用安全策略阻止"))
        }

        val directSelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
        }
        for (blocked in listOf("https://127.0.0.1/secret.txt", "https://localhost/secret.txt", "https://[::1]/secret.txt")) {
            try {
                SessionMediaResolver.readBoundedHttpTextPreview(
                    source = blocked,
                    cwd = null,
                    fallbackName = "secret.txt",
                    fallbackMime = "text/plain",
                    dns = Dns { error("DNS should not run for $blocked") },
                    proxySelector = directSelector,
                )
                fail("private host allowed: $blocked")
            } catch (_: IOException) {}
        }

        try {
            SessionMediaResolver.readBoundedHttpTextPreview(
                source = "https://mixed.example.test/doc.txt",
                cwd = null,
                fallbackName = "doc.txt",
                fallbackMime = "text/plain",
                dns = Dns { listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1")) },
                proxySelector = directSelector,
                onValidatedConnect = { error("Should not connect when DNS includes private IP") },
            )
            fail("mixed private DNS allowed")
        } catch (_: IOException) {}

        withLocalHttpServer(
            handler = { path, output ->
                val response = when (path) {
                    "/redirect.md" -> "HTTP/1.1 302 Found\r\nLocation: /target.md\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    "/target.md" -> {
                        val body = "# Redirected Heading\n"
                        "HTTP/1.1 200 OK\r\nContent-Type: text/markdown; charset=utf-8\r\nContent-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\nConnection: close\r\n\r\n$body"
                    }
                    else -> "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                }
                output.write(response.toByteArray(Charsets.UTF_8))
            },
        ) { baseUrl ->
            val preview = SessionMediaResolver.readBoundedHttpTextPreview(
                source = "$baseUrl/redirect.md",
                cwd = null,
                fallbackName = "redirect.md",
                fallbackMime = "text/plain",
                allowHttp = { true },
                allowPrivateNetwork = true,
            ) as BoundedTextPreview.Loaded
            assertEquals("text/markdown", preview.mimeType)
            val textResult = preview.result as PreviewFileReadResult.Text
            assertEquals("# Redirected Heading\n", textResult.text)
            assertFalse(textResult.truncated)
        }
    }
}
