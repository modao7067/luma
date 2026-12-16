package io.github.modao7067.luma.gui.runtime

import com.termux.terminal.TerminalFileTypes
import com.termux.terminal.TerminalLinks
import okhttp3.Dns
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.SocketAddress
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MediaByteReaderTest {
    private fun temp() = Files.createTempDirectory("luma-media-test").toFile()
    private fun read(source: String, cwd: String = "/child 中文", destination: File, guest: (String, File, Long) -> Unit = { _, _, _ -> error("Unexpected guest IO") }): String =
        MediaByteReader.read(source, cwd, destination, "application/octet-stream", { null }, guest)
    @Test fun localPathsNeverBecomeAndroidPathsAndRelativePathsUseTheirOwner() {
        val dir = temp()
        try {
            val paths = listOf("/tmp/图 像.png", "file:///tmp/%E5%9B%BE%20%E5%83%8F.png", "sandbox:/tmp/图 像.png", "../out/图 像.png")
            val expected = listOf("/tmp/图 像.png", "/tmp/图 像.png", "/tmp/图 像.png", "/out/图 像.png")
            paths.forEachIndexed { i, source ->
                val file = File(dir, "$i")
                read(source, destination = file) { path, target, limit ->
                    assertEquals(expected[i], path); assertEquals(MediaSourcePolicy.MAX_BYTES, limit); target.writeText("guest bytes")
                }
                assertEquals("guest bytes", file.readText())
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun fileAuthorityAndUnknownSchemesAreNotReadAsLocalFiles() {
        listOf("file://remote/tmp/a", "mcp-resource:private", "codex-file:file-anything", "luma-error:附件不可读取").forEach { source ->
            val dir=temp()
            try { try { read(source, destination=File(dir,"out")); fail(source) } catch (_: Exception) {} }
            finally { dir.deleteRecursively() }
        }
    }
    @Test fun inlineBase64AndPercentBytesPreserveBinaryAndChinese() {
        val dir = temp()
        try {
            val first = File(dir,"base64")
            assertEquals("image/png", read("data:image/png;base64,AAECA/8=", destination=first))
            assertArrayEquals(byteArrayOf(0,1,2,3,-1),first.readBytes())
            val second=File(dir,"text")
            read("data:text/plain,%E4%B8%AD%E6%96%87+%20text", destination=second)
            assertEquals("中文+ text",second.readText())
            listOf("data:image/png;base64,bad!@", "data:text/plain,%GG", "data:image/png").forEach { bad ->
                try { read(bad,destination=File(dir,"bad")); fail(bad) } catch (_: Exception) {}
            }
        } finally { dir.deleteRecursively() }
    }
    @Test fun localHttpHasNoCliAuthorizationAndFollowsOnlyBoundedHttpRedirects() {
        val seen=AtomicReference<String?>();val pathSeen=AtomicReference<String?>()
        val server=ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        val serving=Thread {
            while (!server.isClosed) {
                try { server.accept().use { socket ->
                    socket.soTimeout=5000
                    val input=socket.getInputStream().bufferedReader()
                    val request=input.readLine().split(' ')[1]
                    val headers=mutableListOf<String>()
                    while (true) { val header=input.readLine() ?: break; if (header.isEmpty()) break; headers+=header }
                    seen.set(headers.firstOrNull { it.startsWith("Authorization:",true) })
                    val path=URI(request).path;pathSeen.set(path)
                    val response=when(path) {
                        "/redirect" -> "HTTP/1.1 302 Found\r\nLocation: /%E5%9B%BE%20%E5%83%8F.pdf\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        "/short" -> "HTTP/1.1 200 OK\r\nContent-Length: 40\r\nConnection: close\r\n\r\nshort"
                        "/loop" -> "HTTP/1.1 302 Found\r\nLocation: /loop\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        else -> "HTTP/1.1 200 OK\r\nContent-Type: application/pdf\r\nContent-Length: 12\r\nConnection: close\r\n\r\n%PDF-fixture"
                    }
                    socket.getOutputStream().write(response.toByteArray())
                } } catch (_: java.io.IOException) { if (server.isClosed) break }
            }
        }.apply { isDaemon=true;start() }
        val dir=temp()
        try {
            val address="http://127.0.0.1:${server.localPort}"
            try { read("$address/redirect",destination=File(dir,"blocked-ssrf"));fail("private network allowed by default") } catch (_: java.io.IOException) {}
            assertEquals("application/pdf",MediaByteReader.read("$address/redirect","/child 中文",File(dir,"pdf"),"application/octet-stream",{ null },{ _,_,_ -> error("Unexpected guest IO") },allowPrivateNetwork=true))
            assertNull(seen.get());assertEquals("/图 像.pdf",pathSeen.get())
            try { MediaByteReader.read("$address/loop","/child 中文",File(dir,"loop"),"application/octet-stream",{ null },{ _,_,_ -> error("Unexpected guest IO") },allowPrivateNetwork=true);fail("redirect loop") } catch (_: java.io.IOException) {}
            try { MediaByteReader.read("$address/short","/child 中文",File(dir,"short"),"application/octet-stream",{ null },{ _,_,_ -> error("Unexpected guest IO") },allowPrivateNetwork=true);fail("truncated response accepted") } catch (_: java.io.IOException) {}
        } finally { server.close();serving.join(1000);dir.deleteRecursively() }
    }
    @Test fun privateAddressesAndHttpsDowngradesAndGzipSvgAreBlocked() {
        for (privateIp in listOf("127.0.0.1", "10.0.0.1", "100.64.0.1", "169.254.169.254", "172.16.0.1", "192.168.1.1", "0.0.0.0", "224.0.0.1", "::1", "fc00::1", "fe80::1", "::ffff:127.0.0.1", "::ffff:10.0.0.1", "64:ff9b::127.0.0.1")) {
            assertTrue(privateIp, MediaByteReader.isPrivateOrReservedAddress(java.net.InetAddress.getByName(privateIp)))
        }
        for (publicIp in listOf("1.1.1.1", "8.8.8.8", "93.184.216.34", "2606:4700:4700::1111")) {
            assertFalse(publicIp, MediaByteReader.isPrivateOrReservedAddress(java.net.InetAddress.getByName(publicIp)))
        }
        try {
            MediaByteReader.checkRedirectAllowed("https", "http")
            fail("https->http downgrade allowed")
        } catch (_: java.io.IOException) {}
        MediaByteReader.checkRedirectAllowed("https", "https")
        val dir = temp()
        try {
            for (target in listOf("https://127.0.0.1/secret", "https://169.254.169.254/latest/meta-data", "https://[::1]/secret", "https://[fc00::1]/secret")) {
                try {
                    read(target, destination = File(dir, "blocked"))
                    fail("Expected private address block for $target")
                } catch (_: java.io.IOException) {}
            }
        } finally { dir.deleteRecursively() }
        assertEquals("application/gzip", MediaSourcePolicy.sniff(byteArrayOf(0x1F, 0x8B.toByte(), 0x08, 0x00), "image/svg+xml"))
    }
    @Test fun documentContextAndHttpPolicyArePreservedWithoutNetworkFallback() {
        assertEquals("/child/docs",MediaSourcePolicy.documentDirectory("docs/readme.md","/child"))
        assertEquals("https://example.test/docs/",MediaSourcePolicy.documentDirectory("https://example.test/docs/readme.md","/child"))
        assertEquals("https://example.test/docs/",MediaSourcePolicy.documentDirectory("docs/readme.md","https://example.test/"))
        assertEquals("中文 file.pdf",MediaSourcePolicy.name("file:/tmp/中文%20file.pdf"))
        assertEquals("docs",MediaSourcePolicy.name("/tmp/docs/"))
        assertEquals("docs",MediaSourcePolicy.name("file:///tmp/docs/"))
        assertEquals("https://example.test/docs/image%20one.png",MediaSourcePolicy.relativeHttp("image one.png","https://example.test/docs/"))
        val dir=temp()
        try {
            try {
                MediaByteReader.read("http://example.invalid/file.pdf",null,File(dir,"blocked"),"application/pdf",{ null },{_,_,_->fail("guest fallback")},allowHttp={ false })
                fail("cleartext policy bypassed")
            } catch (error:java.io.IOException) { assertTrue(error.message!!.contains("HTTP 明文地址被应用安全策略阻止")) }
            assertFalse(File(dir,"blocked").exists())
        } finally {dir.deleteRecursively()}
    }
    @Test fun boundedCopyRejectsGrowthAndInterruption() {
        val dir=temp()
        val stream=object:InputStream(){ var remaining=MediaSourcePolicy.MAX_BYTES+1
            override fun read()=if(remaining-->0)0 else -1
            override fun read(b:ByteArray,off:Int,len:Int):Int {if(remaining==0L)return -1;val n=minOf(remaining,len.toLong()).toInt();remaining-=n;return n}
        }
        try {
            try { MediaByteReader.copy(stream,File(dir,"big"));fail("oversized") } catch (_: java.io.IOException) {}
            Thread.currentThread().interrupt()
            try { MediaByteReader.copy("bytes".byteInputStream(),File(dir,"cancel"));fail("interruption") } catch (_: InterruptedException) {}
            finally { Thread.interrupted() }
        } finally { dir.deleteRecursively() }
    }
    @Test fun mimeIsDetectedFromBytesAndUnknownDoesNotBecomeText() {
        assertEquals("image/png",MediaSourcePolicy.sniff(byteArrayOf(-119,80,78,71,13,10,26,10),"image/*"))
        assertEquals("image/svg+xml",MediaSourcePolicy.sniff("<?xml version='1.0'?><svg xmlns='http://www.w3.org/2000/svg'/>".toByteArray(),"image/*"))
        assertEquals("application/pdf",MediaSourcePolicy.sniff("%PDF-1.7".toByteArray(),"image/*"))
        assertEquals("application/octet-stream",MediaSourcePolicy.mime("unknown.binary"))
        assertFalse(MediaSourcePolicy.isText(MediaSourcePolicy.mime("unknown.binary")))
        assertTrue(MediaSourcePolicy.isText(MediaSourcePolicy.mime("source.kt")))
    }
    @Test fun terminalFileTypesAndMediaSourcePolicyStayInSync() {
        val sharedTextSamples = listOf(
            "MainActivity.kt", "build.gradle.kts", "build.gradle", "settings.gradle", "gradle.properties",
            "App.tsx", "luma.zig", "kernel.c", "header.hpp", "module.rs", "script.py", "page.vue", "ui.svelte",
            "site.astro", "schema.graphql", "service.proto", "Android.bp", "schema.avsc", "changes.diff", "fix.patch",
            "trace.jsonl", "events.ndjson", "config.json5", "notebook.ipynb", "doc.mdx", "report.qmd",
            "Makefile", "Makefile.local", "Dockerfile", "Dockerfile.dev", "Containerfile.prod",
            "CMakeLists.txt", "LICENSE", "gradlew", "CODEOWNERS", "BUILD", "WORKSPACE",
            ".env", ".env.local", ".gitignore", ".editorconfig", ".clang-format", ".zshrc",
            "/workspace/project/apps/gui/app/MainActivity.kt:42:5",
        )
        for (sample in sharedTextSamples) {
            assertTrue(sample, TerminalFileTypes.isTextName(sample))
            assertTrue(sample, MediaSourcePolicy.isTextName(sample))
            assertTrue(sample, MediaSourcePolicy.isText(MediaSourcePolicy.mime(sample)))
            assertTrue(sample, TerminalFileTypes.isTerminalTextPreviewable(sample))
        }
        val nonTextSamples = listOf(
            "a.png", "photo.heif", "photo.heic", "a.pdf", "a.zip", "a.apk", "a.mp4", "lib.so", "blob.bin", "noext", "/workspace/build/",
        )
        for (sample in nonTextSamples) {
            assertFalse(sample, TerminalFileTypes.isTextName(sample))
            assertFalse(sample, MediaSourcePolicy.isTextName(sample))
            assertFalse(sample, MediaSourcePolicy.isText(MediaSourcePolicy.mime(sample)))
            assertFalse(sample, TerminalFileTypes.isTerminalTextPreviewable(sample))
        }
        assertFalse(TerminalFileTypes.isTextName("icon.svg"))
        assertFalse(MediaSourcePolicy.isTextName("icon.svg"))
        assertEquals("image/svg+xml", MediaSourcePolicy.mime("icon.svg"))
        assertFalse(MediaSourcePolicy.isText(MediaSourcePolicy.mime("icon.svg")))
        assertTrue(TerminalFileTypes.isTerminalTextPreviewable("icon.svg"))
        assertTrue(TerminalFileTypes.isRasterImageName("photo.heif"))
        assertTrue(TerminalFileTypes.isMarkdownName("doc.mdx"))

        for (openable in listOf("MainActivity.kt:42:5", "build.gradle.kts#L10-L20", "luma.zig", "Makefile", "Dockerfile.dev", ".env.local", "photo.heif", "changes.patch", "icon.svg", "app.apk")) {
            assertTrue(openable, TerminalLinks.isOpenable(openable))
        }
        for (unsafe in listOf("javascript:fake.kt", "data:text/x.md", "content://a/b.kt", "blob:https://example.test/1", "vbscript:x", "noext")) {
            assertFalse(unsafe, TerminalLinks.isOpenable(unsafe))
        }

        val textPayloads = listOf(
            "#!/usr/bin/env python3\nprint('ok')\n".toByteArray(),
            "中文日志\nline 2\r\n".toByteArray(),
            byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()) + "hello=world\n".toByteArray(),
            "\u001b[32mPASS\u001b[0m\n".toByteArray(),
        )
        for (payload in textPayloads) {
            assertTrue(TerminalFileTypes.looksLikeText(payload, payload.size))
        }
        val binaryPayloads = listOf(
            byteArrayOf(),
            byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte()),
            byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 2, 1, 1, 0),
            byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0d, 0x0a, 0x1a, 0x0a),
            "%PDF-1.7\n".toByteArray(),
            byteArrayOf('P'.code.toByte(), 'K'.code.toByte(), 3, 4, 20, 0),
            byteArrayOf(0x1f, 0x8b.toByte(), 8, 0),
            "SQLite format 3\u0000xxxx".toByteArray(),
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0xfd.toByte()),
        )
        for (payload in binaryPayloads) {
            assertFalse(TerminalFileTypes.looksLikeText(payload, payload.size))
        }
    }
    @Test fun streamingInlineDataPreservesUnicodeAndRejectsTrailingBase64Garbage() {
        val dir=temp()
        try {
            val output=File(dir,"unicode")
            read("data:text/plain,中文😀+%20end",destination=output)
            assertEquals("中文😀+ end",output.readText())
            try{read("data:application/octet-stream;base64,QQ==garbage",destination=File(dir,"invalid"));fail("trailing bytes accepted")}catch(_:java.io.IOException){}
        }finally{dir.deleteRecursively()}
    }
    @Test fun exportLimitIsForwardedToGuestWithoutChangingTheDefaultPreviewLimit() {
        val dir=temp()
        try {
            MediaByteReader.read("asset.apk","/child",File(dir,"export"),"application/vnd.android.package-archive",{null},{path,file,limit->
                assertEquals("/child/asset.apk",path);assertEquals(MediaDownloads.MAX_BYTES,limit);file.writeText("opaque bytes")
            },limit=MediaDownloads.MAX_BYTES)
        }finally{dir.deleteRecursively()}
    }

    @Test fun dnsResolutionIsBoundToActualConnectAndExplicitProxyIsRespected() {
        val dir = temp()
        val directSelector = object : ProxySelector() {
            override fun select(uri: URI?): List<Proxy> = listOf(Proxy.NO_PROXY)
            override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
        }
        try {
            val lookupCalls = AtomicInteger(0)
            val dialed = mutableListOf<String>()
            val rebindingDns = Dns {
                if (lookupCalls.incrementAndGet() == 1) listOf(InetAddress.getByName("93.184.216.34"))
                else listOf(InetAddress.getByName("127.0.0.1"))
            }
            try {
                MediaByteReader.readWithNetworkHooks(
                    "https://rebind.example.test/img.png",
                    null,
                    File(dir, "rebind"),
                    "image/png",
                    { null },
                    { _, _, _ -> error("Unexpected guest IO") },
                    allowPrivateNetwork = false,
                    dns = rebindingDns,
                    proxySelector = directSelector,
                    onValidatedConnect = { endpoint ->
                        dialed += endpoint.address.hostAddress
                        throw IOException("probe-stop")
                    },
                )
                fail("expected probe-stop")
            } catch (exc: IOException) {
                assertEquals("probe-stop", exc.message)
            }
            assertEquals(1, lookupCalls.get())
            assertEquals(listOf("93.184.216.34"), dialed)

            dialed.clear()
            val mixedDns = Dns { listOf(InetAddress.getByName("93.184.216.34"), InetAddress.getByName("127.0.0.1")) }
            try {
                MediaByteReader.readWithNetworkHooks(
                    "https://mixed.example.test/img.png",
                    null,
                    File(dir, "mixed"),
                    "image/png",
                    { null },
                    { _, _, _ -> error("Unexpected guest IO") },
                    allowPrivateNetwork = false,
                    dns = mixedDns,
                    proxySelector = directSelector,
                    onValidatedConnect = { endpoint ->
                        dialed += endpoint.address.hostAddress
                        throw IOException("should-not-connect")
                    },
                )
                fail("mixed private DNS allowed")
            } catch (_: IOException) {}
            assertTrue(dialed.isEmpty())

            for (blocked in listOf("https://127.0.0.1/secret", "https://0x7f000001/secret", "https://2130706433/secret", "https://0177.0.0.1/secret", "https://127.1/secret", "https://[::1]/secret", "https://localhost/secret")) {
                try {
                    MediaByteReader.readWithNetworkHooks(
                        blocked,
                        null,
                        File(dir, "lit"),
                        "image/png",
                        { null },
                        { _, _, _ -> error("Unexpected guest IO") },
                        allowPrivateNetwork = false,
                        dns = Dns { error("DNS should not run for $blocked") },
                        proxySelector = directSelector,
                        onValidatedConnect = { error("Connect should not run for $blocked") },
                    )
                    fail("Expected block for $blocked")
                } catch (_: IOException) {}
            }

            val proxyHits = AtomicInteger(0)
            val proxyServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
            val proxyThread = Thread {
                while (!proxyServer.isClosed) {
                    try {
                        proxyServer.accept().use { socket ->
                            socket.soTimeout = 5000
                            val reader = socket.getInputStream().bufferedReader()
                            reader.readLine()
                            while (true) {
                                val line = reader.readLine() ?: break
                                if (line.isEmpty()) break
                            }
                            proxyHits.incrementAndGet()
                            val body = "%PDF-proxied"
                            val resp = "HTTP/1.1 200 OK\r\nContent-Type: application/pdf\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                            socket.getOutputStream().write(resp.toByteArray())
                        }
                    } catch (_: IOException) {
                        if (proxyServer.isClosed) break
                    }
                }
            }.apply { isDaemon = true; start() }
            val proxySelector = object : ProxySelector() {
                override fun select(uri: URI?): List<Proxy> =
                    listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyServer.localPort)))
                override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {}
            }
            try {
                val out = File(dir, "proxied.pdf")
                val mime = MediaByteReader.readWithNetworkHooks(
                    "http://public.example.test/doc.pdf",
                    null,
                    out,
                    "application/octet-stream",
                    { null },
                    { _, _, _ -> error("Unexpected guest IO") },
                    allowPrivateNetwork = false,
                    dns = Dns { throw UnknownHostException("remote-dns-only") },
                    proxySelector = proxySelector,
                )
                assertEquals("application/pdf", mime)
                assertEquals("%PDF-proxied", out.readText())
                assertEquals(1, proxyHits.get())

                for (blockedViaProxy in listOf("http://127.0.0.1/secret", "http://localhost/secret")) {
                    try {
                        MediaByteReader.readWithNetworkHooks(
                            blockedViaProxy,
                            null,
                            File(dir, "proxy-blocked"),
                            "application/octet-stream",
                            { null },
                            { _, _, _ -> error("Unexpected guest IO") },
                            allowPrivateNetwork = false,
                            dns = Dns { throw UnknownHostException("remote-dns-only") },
                            proxySelector = proxySelector,
                        )
                        fail("Expected block via proxy for $blockedViaProxy")
                    } catch (_: IOException) {}
                }
                try {
                    MediaByteReader.readWithNetworkHooks(
                        "http://lan.example.test/secret",
                        null,
                        File(dir, "proxy-lan-blocked"),
                        "application/octet-stream",
                        { null },
                        { _, _, _ -> error("Unexpected guest IO") },
                        allowPrivateNetwork = false,
                        dns = Dns { listOf(InetAddress.getByName("192.168.1.5")) },
                        proxySelector = proxySelector,
                    )
                    fail("Expected LAN block via proxy")
                } catch (_: IOException) {}
                assertEquals(1, proxyHits.get())
            } finally {
                proxyServer.close()
                proxyThread.join(1000)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

}
