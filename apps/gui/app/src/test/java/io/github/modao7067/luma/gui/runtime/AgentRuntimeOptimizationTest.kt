package io.github.modao7067.luma.gui.runtime

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicReference

class AgentRuntimeOptimizationTest {
    @Test fun perServiceLocksIsolateDifferentServicesAndEnvironments() {
        val codexRoot = AgentRuntime.serviceLockFor("root", "codex")
        val opencodeRoot = AgentRuntime.serviceLockFor("root", "opencode")
        val agyRoot = AgentRuntime.serviceLockFor("root", NativeCliRuntimePolicy.task("Antigravity"))
        val claudeRoot = AgentRuntime.serviceLockFor("root", NativeCliRuntimePolicy.task("Claude Code"))
        val codexNoRoot = AgentRuntime.serviceLockFor("noroot", "codex")

        assertSame(codexRoot, AgentRuntime.serviceLockFor("root", "codex"))
        assertSame(agyRoot, AgentRuntime.serviceLockFor("root", NativeCliRuntimePolicy.task("Antigravity")))
        assertNotSame(codexRoot, opencodeRoot)
        assertNotSame(codexRoot, agyRoot)
        assertNotSame(agyRoot, claudeRoot)
        assertNotSame(codexRoot, codexNoRoot)
    }

    @Test fun runtimeEndpointInitialHealthDefaultsNullAndIsExcludedFromToString() {
        val base = RuntimeEndpoint("http://127.0.0.1:41234", "secret-token", "root")
        assertNull(base.initialHealth)
        assertEquals("RuntimeEndpoint(environment=root, url=http://127.0.0.1:41234)", base.toString())

        val health = JSONObject().put("protocol", 1).put("deliveryProtocol", 2)
        val warm = RuntimeEndpoint("http://127.0.0.1:41234", "secret-token", "root", initialHealth = health)
        assertSame(health, warm.initialHealth)
        assertFalse(warm.toString().contains("secret-token"))
        assertFalse(warm.toString().contains("deliveryProtocol"))
    }

    @Test fun readSavedLoopbackUrlValidatesPrefixHostAndPort() {
        val dir = Files.createTempDirectory("luma-loopback-url-").toFile()
        try {
            val validHttp = File(dir, "ok-http.json").apply { writeText("""{"url":"http://127.0.0.1:39123"}""") }
            val validWs = File(dir, "ok-ws.json").apply { writeText("""{"url":"ws://127.0.0.1:39124"}""") }
            val wrongHost = File(dir, "remote.json").apply { writeText("""{"url":"http://127.0.0.2:39123"}""") }
            val badPort = File(dir, "badport.json").apply { writeText("""{"url":"http://127.0.0.1:99999"}""") }
            val corrupt = File(dir, "corrupt.json").apply { writeText("not-json") }

            assertEquals("http://127.0.0.1:39123", AgentRuntime.readSavedLoopbackUrl(validHttp, "http://127.0.0.1:"))
            assertNull(AgentRuntime.readSavedLoopbackUrl(validHttp, "ws://127.0.0.1:"))
            assertEquals("ws://127.0.0.1:39124", AgentRuntime.readSavedLoopbackUrl(validWs, "ws://127.0.0.1:"))
            assertNull(AgentRuntime.readSavedLoopbackUrl(wrongHost, "http://127.0.0.1:"))
            assertNull(AgentRuntime.readSavedLoopbackUrl(badPort, "http://127.0.0.1:"))
            assertNull(AgentRuntime.readSavedLoopbackUrl(corrupt, "http://127.0.0.1:"))
            assertNull(AgentRuntime.readSavedLoopbackUrl(File(dir, "missing.json"), "http://127.0.0.1:"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun stageNativeBinarySkipsWhenUnchangedAndUpdatesAtomicallyOnChange() {
        val dir = Files.createTempDirectory("luma-stage-bin-").toFile()
        try {
            val source = File(dir, "libluma_service_launch.so").apply {
                writeBytes(byteArrayOf(1, 2, 3, 4))
                setLastModified(1_700_000_000_000L)
            }
            val target = File(dir, "luma-service-launch")

            assertTrue(AgentRuntime.stageNativeBinaryIfNeeded(source, target) { it.setExecutable(true, true) })
            assertTrue(target.isFile && target.canExecute())
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), target.readBytes())

            assertFalse(AgentRuntime.stageNativeBinaryIfNeeded(source, target) { it.setExecutable(true, true) })

            source.writeBytes(byteArrayOf(5, 6, 7, 8, 9))
            source.setLastModified(1_700_000_010_000L)
            assertTrue(AgentRuntime.stageNativeBinaryIfNeeded(source, target) { it.setExecutable(true, true) })
            assertArrayEquals(byteArrayOf(5, 6, 7, 8, 9), target.readBytes())
            assertFalse(AgentRuntime.stageNativeBinaryIfNeeded(source, target) { it.setExecutable(true, true) })
            assertEquals(emptyList<String>(), dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.map { it.name })

            source.writeBytes(byteArrayOf(9, 8, 7, 6, 5))
            source.setLastModified(1_700_000_010_000L)
            assertTrue(AgentRuntime.stageNativeBinaryIfNeeded(source, target) { it.setExecutable(true, true) })
            assertArrayEquals(byteArrayOf(9, 8, 7, 6, 5), target.readBytes())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun probeNativeCliHealthFastValidatesBearerAuthAndFallsBackOnError() = runBlocking {
        val seenAuth = AtomicReference<String?>()
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = Thread {
                repeat(2) { idx ->
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        var line = reader.readLine()
                        var auth: String? = null
                        while (!line.isNullOrEmpty()) {
                            if (line.startsWith("Authorization:", ignoreCase = true)) {
                                auth = line.substringAfter(':').trim()
                            }
                            line = reader.readLine()
                        }
                        if (idx == 0) {
                            seenAuth.set(auth)
                            val body = """{"protocol":1,"clis":["Antigravity"],"deliveryProtocol":2}"""
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        } else {
                            val resp = "HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
                        }
                        sock.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            val url = "http://127.0.0.1:${server.localPort}"
            val ok = AgentRuntime.probeNativeCliHealthFast(url, "tok-abc", "en")
            assertNotNull(ok)
            assertEquals(1, ok!!.getInt("protocol"))
            assertEquals("Bearer tok-abc", seenAuth.get())

            val unauthorized = AgentRuntime.probeNativeCliHealthFast(url, "wrong", "en")
            assertNull(unauthorized)
            worker.join(2_000)
        }
        val deadPort = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        assertNull(AgentRuntime.probeNativeCliHealthFast("http://127.0.0.1:$deadPort", "tok-abc", "en"))
    }

    @Test fun verifyAuthenticatedUpgradeDirectAccepts101AndRejects401() {
        ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = Thread {
                repeat(2) { idx ->
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        var line = reader.readLine()
                        var auth = ""
                        while (!line.isNullOrEmpty()) {
                            if (line.startsWith("Authorization:", ignoreCase = true)) auth = line.substringAfter(':').trim()
                            line = reader.readLine()
                        }
                        val status = if (idx == 0 && auth == "Bearer codex-tok") {
                            "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
                        } else {
                            "HTTP/1.1 401 Unauthorized\r\nConnection: close\r\n\r\n"
                        }
                        sock.getOutputStream().write(status.toByteArray(Charsets.US_ASCII))
                        sock.getOutputStream().flush()
                    }
                }
            }.apply { isDaemon = true; start() }

            val url = "ws://127.0.0.1:${server.localPort}"
            AgentRuntime.verifyAuthenticatedUpgradeDirect(url, "codex-tok", 1_500)
            try {
                AgentRuntime.verifyAuthenticatedUpgradeDirect(url, "bad-tok", 1_500)
                fail("Expected IOException for 401 response")
            } catch (_: IOException) {
            }
            worker.join(2_000)
        }
    }

    @Test fun awaitProcessOutputDestroysProcessPromptlyOnCoroutineCancellation() = runBlocking {
        val process = ProcessBuilder("/bin/sh", "-c", "exec sleep 30").redirectErrorStream(true).start()
        val output = ByteArrayOutputStream()
        val reader = Thread({
            runCatching { process.inputStream.use { it.copyTo(output) } }
        }, "LumaCancelTestIO").apply { isDaemon = true; start() }

        val started = System.nanoTime()
        var cancelled = false
        val job = launch(Dispatchers.IO) {
            try {
                AgentRuntime.awaitProcessOutput(process, reader, output, 35_000L) {
                    throw IOException("timeout")
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        delay(120)
        job.cancel()
        job.join()
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertTrue("Expected CancellationException", cancelled)
        assertTrue("Expected child process to terminate promptly", process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse("Expected child process to be forcibly terminated", process.isAlive)
        assertTrue("Expected cancellation well under 2s, took ${elapsedMs}ms", elapsedMs < 2_000L)
    }
}
