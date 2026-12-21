package io.github.modao7067.luma.gui.runtime

import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.PreviewFileReadResult
import io.github.modao7067.luma.gui.session.ResolvedMedia
import io.github.modao7067.luma.gui.session.parsePreviewFileTarget
import io.github.modao7067.luma.gui.session.readBoundedPreviewText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class SessionMediaResolverTempFileTest {
    private inline fun withTempDir(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("luma-open-temp-test").toFile()
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sanitizeFileNamePreservesRealFilenameAndExtension() {
        assertEquals(
            "SessionDialogs.kt",
            ExternalOpenTempStore.sanitizeFileName("SessionDialogs.kt", null, "text/plain"),
        )
        assertEquals(
            "report.pdf",
            ExternalOpenTempStore.sanitizeFileName("report.pdf", null, "application/pdf"),
        )
        assertEquals(
            "screenshot.png",
            ExternalOpenTempStore.sanitizeFileName("screenshot.png", null, "image/png"),
        )
        assertEquals(
            "SessionDialogs.kt",
            ExternalOpenTempStore.sanitizeFileName("", "apps/gui/src/SessionDialogs.kt", "text/plain"),
        )
        assertEquals(
            "guide.md",
            ExternalOpenTempStore.sanitizeFileName("", "file:///workspace/project/docs/guide.md?v=2#intro", "text/markdown"),
        )
        assertEquals(
            "changes.patch",
            ExternalOpenTempStore.sanitizeFileName("changes.patch", null, "text/x-diff"),
        )
    }

    @Test
    fun sanitizeFileNameNeutralizesTraversalIllegalCharsAndCapsLength() {
        assertEquals(
            "evil.pdf",
            ExternalOpenTempStore.sanitizeFileName("../../escape\\evil.pdf", null, "application/pdf"),
        )
        assertEquals(
            "passwd.txt",
            ExternalOpenTempStore.sanitizeFileName("../../etc/passwd", null, "text/plain"),
        )
        assertEquals(
            "attachment.pdf",
            ExternalOpenTempStore.sanitizeFileName("..", null, "application/pdf"),
        )
        assertEquals(
            "attachment.txt",
            ExternalOpenTempStore.sanitizeFileName(".", null, "text/plain"),
        )
        assertEquals(
            "a_b_c_d.kt",
            ExternalOpenTempStore.sanitizeFileName("a\u0000b:c*d.kt", null, "text/plain"),
        )
        assertEquals(
            "foo.bar.txt",
            ExternalOpenTempStore.sanitizeFileName("foo..bar.txt", null, "text/plain"),
        )
        val longName = ExternalOpenTempStore.sanitizeFileName(
            rawName = "中😀".repeat(80) + ".pdf",
            mimeType = "application/pdf",
        )
        assertTrue(longName.endsWith(".pdf"))
        assertTrue(longName.toByteArray(Charsets.UTF_8).size <= ExternalOpenTempStore.MAX_FILENAME_BYTES)
        assertFalse(longName.contains('\uFFFD'))
    }

    @Test
    fun sanitizeFileNameDerivesFallbackExtensionFromMimeType() {
        assertEquals("notes.txt", ExternalOpenTempStore.sanitizeFileName("notes", null, "text/plain"))
        assertEquals("README.md", ExternalOpenTempStore.sanitizeFileName("README", null, "text/markdown"))
        assertEquals("document.pdf", ExternalOpenTempStore.sanitizeFileName("document", null, "application/pdf"))
        assertEquals("photo.png", ExternalOpenTempStore.sanitizeFileName("photo", null, "image/png"))
        assertEquals("photo.jpg", ExternalOpenTempStore.sanitizeFileName("photo", null, "image/jpeg"))
        assertEquals("artifact.apk", ExternalOpenTempStore.sanitizeFileName("artifact", null, "application/vnd.android.package-archive"))
        assertEquals("changes.diff", ExternalOpenTempStore.sanitizeFileName("changes", null, "text/x-diff"))
        assertEquals("attachment.png", ExternalOpenTempStore.sanitizeFileName("", "data:image/png;base64,abc", "image/png"))
        assertEquals(
            "archive.tar",
            ExternalOpenTempStore.sanitizeFileName("archive", null, "application/x-tar") { mime ->
                if (mime == "application/x-tar") "tar" else null
            },
        )
    }

    @Test
    fun cleanupRemovesLegacyFlatFilesAndExpiredSubdirsWhileKeepingFreshAndTerminalFiles() = withTempDir { dir ->
        val now = 2_000_000_000L
        val legacyFlat = File(dir, "open-media-legacy-flat").apply {
            writeText("legacy")
            setLastModified(now - 5_000L)
        }
        val expiredDir = ExternalOpenTempStore.createEntryDirectory(dir, "expired1")
        val expiredFile = File(expiredDir, "old.pdf").apply {
            writeText("old")
            setLastModified(now - ExternalOpenTempStore.DEFAULT_TTL_MS - 1_000L)
        }
        expiredDir.setLastModified(now - ExternalOpenTempStore.DEFAULT_TTL_MS - 1_000L)

        val emptyDir = ExternalOpenTempStore.createEntryDirectory(dir, "empty001")
        emptyDir.setLastModified(now - 1_000L)

        val freshDir = ExternalOpenTempStore.createEntryDirectory(dir, "fresh001")
        val freshFile = File(freshDir, "SessionDialogs.kt").apply {
            writeText("class Fresh")
            setLastModified(now - 60_000L)
        }
        freshDir.setLastModified(now - 60_000L)

        val terminalFile = File(dir, "open-terminal-123.data").apply {
            writeText("terminal")
            setLastModified(1L)
        }

        ExternalOpenTempStore.cleanup(baseDir = dir, nowMs = now)

        assertFalse(legacyFlat.exists())
        assertFalse(expiredDir.exists())
        assertFalse(expiredFile.exists())
        assertFalse(emptyDir.exists())
        assertTrue(freshDir.isDirectory)
        assertTrue(freshFile.isFile)
        assertTrue(terminalFile.isFile)
    }

    @Test
    fun cleanupEnforcesEntryCountAndByteBudgetCapsByEvictingOldestFirst() = withTempDir { dir ->
        val now = 3_000_000_000L
        val dirsByAge = mutableListOf<File>()
        for (i in 1..6) {
            val sub = ExternalOpenTempStore.createEntryDirectory(dir, "cnt0000$i")
            val payload = File(sub, "file-$i.txt").apply {
                writeBytes(ByteArray(100))
                setLastModified(now - (10 - i) * 1_000L)
            }
            sub.setLastModified(payload.lastModified())
            dirsByAge += sub
        }

        ExternalOpenTempStore.cleanup(
            baseDir = dir,
            nowMs = now,
            maxEntries = 4,
            maxBytes = 10_000L,
        )
        assertFalse(dirsByAge[0].exists())
        assertFalse(dirsByAge[1].exists())
        assertTrue(dirsByAge[2].exists())
        assertTrue(dirsByAge[3].exists())
        assertTrue(dirsByAge[4].exists())
        assertTrue(dirsByAge[5].exists())

        ExternalOpenTempStore.cleanup(
            baseDir = dir,
            nowMs = now,
            maxEntries = 10,
            maxBytes = 250L,
            keepEntryName = dirsByAge[2].name,
        )
        assertTrue(dirsByAge[2].exists())
        assertFalse(dirsByAge[3].exists())
        assertFalse(dirsByAge[4].exists())
        assertTrue(dirsByAge[5].exists())
    }

    @Test
    fun cleanupPreservesSingleFreshLargeFileAboveByteBudgetUntilExpired() = withTempDir { dir ->
        val now = 4_000_000_000L
        val bigDir = ExternalOpenTempStore.createEntryDirectory(dir, "bigapk01")
        val bigFile = File(bigDir, "app-release.apk").apply {
            writeBytes(ByteArray(2048))
            setLastModified(now - 5_000L)
        }
        bigDir.setLastModified(now - 5_000L)

        ExternalOpenTempStore.cleanup(
            baseDir = dir,
            nowMs = now,
            maxEntries = 4,
            maxBytes = 512L,
        )
        assertTrue(bigFile.isFile)

        ExternalOpenTempStore.cleanup(
            baseDir = dir,
            nowMs = now + ExternalOpenTempStore.DEFAULT_TTL_MS + 1_000L,
            maxEntries = 4,
            maxBytes = 512L,
        )
        assertFalse(bigDir.exists())
    }

    @Test
    fun parsePreviewFileTargetAndFullFileReadKeepLineOneToEof() = withTempDir { dir ->
        assertEquals(Triple("apps/gui/Main.kt", 42, 60), parsePreviewFileTarget("apps/gui/Main.kt:42-60"))
        assertEquals(Triple("apps/gui/Main.kt", 42, null), parsePreviewFileTarget("  apps/gui/Main.kt:42:8  "))
        assertEquals(
            Triple("file:///workspace/project/Main.kt", 15, 25),
            parsePreviewFileTarget("file:///workspace/project/Main.kt#L15-L25"),
        )
        assertEquals(
            Triple("apps/gui/Main.kt", 100, 120),
            parsePreviewFileTarget("apps/gui/Main.kt:42-60", focusLine = 100, focusEndLine = 120),
        )
        assertEquals(
            Triple("https://example.com:8443/doc", null, null),
            parsePreviewFileTarget("https://example.com:8443/doc"),
        )

        val sourceFile = File(dir, "Complete.kt")
        val fullContent = (1..320).joinToString("\n") { line -> "val line$line = $line" }
        sourceFile.writeText(fullContent)
        val readResult = readBoundedPreviewText(
            file = sourceFile,
            focusLine = 200,
            focusEndLine = 220,
        ) as PreviewFileReadResult.Text
        assertEquals(1, readResult.startLineNumber)
        assertFalse(readResult.truncated)
        assertEquals(fullContent, readResult.text)
    }

    @Test
    fun remoteHttpMediaUsesSharedDeterministicDiskCacheKeyWhileLocalMediaStaysScoped() = withTempDir { dir ->
        val url = "https://cdn.example.com/images/cover.jpg"
        assertTrue(SessionMediaResolver.isRemoteHttpSource(url))
        assertTrue(SessionMediaResolver.isRemoteHttpSource("http://cdn.example.com/a.png"))
        assertFalse(SessionMediaResolver.isRemoteHttpSource("/workspace/a.png"))
        assertFalse(SessionMediaResolver.isRemoteHttpSource("data:image/png;base64,AAAA"))

        val k1 = SessionMediaResolver.resolveCacheKey("root", MediaResource(url, sessionId = "s1", cwd = "/w1"))
        val k2 = SessionMediaResolver.resolveCacheKey("noroot", MediaResource(url, sessionId = "s2", cwd = "/w2"))
        assertEquals(k1, k2)
        assertEquals(listOf("remote", url), k1)

        val local1 = SessionMediaResolver.resolveCacheKey("root", MediaResource("/workspace/a.png", sessionId = "s1", cwd = "/w1"))
        val local2 = SessionMediaResolver.resolveCacheKey("root", MediaResource("/workspace/a.png", sessionId = "s2", cwd = "/w2"))
        assertFalse(local1 == local2)

        val f1 = SessionMediaResolver.remoteCacheFile(dir, url)
        val f2 = SessionMediaResolver.remoteCacheFile(dir, url)
        val fOther = SessionMediaResolver.remoteCacheFile(dir, "https://cdn.example.com/images/other.jpg")
        assertEquals(f1, f2)
        assertTrue(f1.name.startsWith(SessionMediaResolver.REMOTE_FILE_PREFIX))
        assertFalse(f1 == fOther)
        assertTrue(SessionMediaResolver.REMOTE_DISK_TTL_MS >= 7L * 24L * 60L * 60L * 1000L)
    }

    @Test
    fun inspectionReadsOriginalAndReleasesCopyOnSuccessFailureAndDisappearance() = withTempDir { dir ->
        val source = File(dir, "sample.jpg").apply { writeText("first") }
        val cache = File(dir, "cache")
        val resolver = SessionMediaResolver.forTest(cache, System::currentTimeMillis, originalReader = { _, _, file, _ ->
            source.inputStream().use { MediaByteReader.copy(it, file) }
            ResolvedMedia(file.toURI().toString(), "image/jpeg")
        })
        val resource = MediaResource(source.path, inspectionId = "read")
        runBlocking {
            assertEquals("first", resolver.withInspectionImage("root", resource) { File(URI(it.uri)).readText() })
            assertTrue(cache.listFiles()!!.isEmpty())
            source.writeText("second")
            val failed = runCatching {
                resolver.withInspectionImage("root", resource) {
                    assertEquals("second", File(URI(it.uri)).readText())
                    throw java.io.IOException("decode failed")
                }
            }
            assertEquals("decode failed", failed.exceptionOrNull()?.message)
            assertTrue(cache.listFiles()!!.isEmpty())
            assertTrue(source.delete())
            val missing = runCatching { resolver.withInspectionImage("root", resource) { it.uri } }
            assertTrue(missing.exceptionOrNull() is java.io.FileNotFoundException)
            assertTrue(cache.listFiles()!!.isEmpty())
        }
    }

    @Test
    fun inlineKeysStaySmallAndScopedEvenForCollidingStrings() {
        val source = "data:image/png;base64," + "A".repeat(8192)
        val first = MediaResource(source + "Aa", sessionId = "s1", cwd = "/one")
        val second = first.copy(source = source + "BB")
        assertEquals(first.source.hashCode(), second.source.hashCode())
        fun key(resource: MediaResource) = SessionMediaResolver.resolveCacheKey("root", resource)
        val original = key(first)
        assertTrue(original.all { it.length < 64 })
        assertEquals(original, key(first.copy(source = String(first.source.toCharArray()))))
        assertFalse(original == key(second))
        assertFalse(original == key(first.copy(sessionId = "s2")))
        assertFalse(original == key(first.copy(cwd = "/two")))
        assertFalse(original == SessionMediaResolver.resolveCacheKey("noroot", first))
    }

    @Test
    fun asyncCleanupCoalescerDeduplicatesWithinWindowWithoutSuppressingStricterOrSeparateInstances() {
        var now = 10_000L
        val first = AsyncCleanupCoalescer(clockMs = { now }, windowMs = 5_000L)
        val second = AsyncCleanupCoalescer(clockMs = { now }, windowMs = 5_000L)

        assertTrue(first.shouldSchedule(maxAgeMs = 86_400_000L))
        assertFalse(first.shouldSchedule(maxAgeMs = 86_400_000L))
        assertTrue(second.shouldSchedule(maxAgeMs = 86_400_000L))

        now += 1_000L
        assertTrue(first.shouldSchedule(maxAgeMs = 60_000L))
        assertFalse(first.shouldSchedule(maxAgeMs = 120_000L))
        assertTrue(first.shouldSchedule(maxAgeMs = 0L))
        assertTrue(first.shouldSchedule(maxAgeMs = 0L))

        now += 5_000L
        assertTrue(first.shouldSchedule(maxAgeMs = 86_400_000L))
    }

    @Test
    fun keyCharBoundedCacheMaintainsExactCharBudgetAcrossEvictionsTouchesAndTrimRemovals() {
        val cache = KeyCharBoundedCache<String>(maxEntries = 3, maxKeyChars = 10L)
        val k1 = listOf("env", "aaaa")
        val k2 = listOf("env", "bbbb")
        val k3 = listOf("env", "cccc")

        cache.putAndEvict(k1, "v1")
        assertEquals(4L, cache.totalKeyChars)
        cache.putAndEvict(k2, "v2")
        assertEquals(8L, cache.totalKeyChars)
        cache.touch(k1, "v1")
        cache.putAndEvict(k3, "v3")
        assertEquals(2, cache.size)
        assertEquals(8L, cache.totalKeyChars)
        assertEquals("v1", cache[k1])
        assertEquals(null, cache[k2])
        assertEquals("v3", cache[k3])

        cache.putAndEvict(k1, "v1-updated")
        assertEquals(8L, cache.totalKeyChars)
        assertTrue(cache.removeIfSame(k1, "v1-updated"))
        assertEquals(4L, cache.totalKeyChars)

        val removed = cache.removeMatching { it == "v3" }
        assertEquals(1, removed)
        assertEquals(0, cache.size)
        assertEquals(0L, cache.totalKeyChars)
    }

    @Test
    fun remoteDiskTtlTracksFetchTimeSeparatelyFromAccessTimeAcrossTouchesAndRestarts() = withTempDir { dir ->
        runBlocking {
            val dayMs = 24L * 60L * 60L * 1000L
            var now = 1_700_000_000_000L
            val url = "https://cdn.example.com/images/avatar.png"
            val downloads = AtomicInteger(0)
            var currentPayload = "payload-A".toByteArray()

            fun newResolver() = SessionMediaResolver.forTest(
                directory = dir,
                clockMs = { now },
                originalReader = { _, _, file, _ ->
                    downloads.incrementAndGet()
                    val bytes = currentPayload
                    file.writeBytes(bytes)
                    ResolvedMedia(file.toURI().toString(), "image/png", "avatar.png", bytes.size.toLong())
                },
                trimTaskDispatcher = { _, _ -> null },
            )

            val firstProc = newResolver()
            val day0 = firstProc.resolve("root", MediaResource(url, sessionId = "s1", cwd = "/w1"))
            assertEquals(1, downloads.get())
            assertArrayEquals("payload-A".toByteArray(), File(URI(day0.uri)).readBytes())
            assertEquals(now + SessionMediaResolver.REMOTE_DISK_TTL_MS, day0.expiresAtMs)

            now += 6 * dayMs
            val day6Mem = firstProc.resolve("noroot", MediaResource(url, sessionId = "s2", cwd = "/w2"))
            assertEquals(1, downloads.get())
            assertEquals(day0.uri, day6Mem.uri)

            val restartedDay6 = newResolver()
            val day6Disk = restartedDay6.resolve("root", MediaResource(url, sessionId = "s3", cwd = "/w3"))
            assertEquals(1, downloads.get())
            assertEquals(day0.uri, day6Disk.uri)
            assertEquals(day0.expiresAtMs, day6Disk.expiresAtMs)

            now += 2 * dayMs
            currentPayload = "payload-B-updated".toByteArray()
            val day8MemExpired = restartedDay6.resolve("root", MediaResource(url, sessionId = "s3", cwd = "/w3"))
            assertEquals(2, downloads.get())
            assertNotEquals(day0.uri, day8MemExpired.uri)
            assertArrayEquals("payload-B-updated".toByteArray(), File(URI(day8MemExpired.uri)).readBytes())
            assertEquals("payload-B-updated".length.toLong(), day8MemExpired.sizeBytes)

            val restartedDay8 = newResolver()
            val day8Reloaded = restartedDay8.resolve("noroot", MediaResource(url, sessionId = "s4", cwd = "/w4"))
            assertEquals(2, downloads.get())
            assertEquals(day8MemExpired.uri, day8Reloaded.uri)
            assertArrayEquals("payload-B-updated".toByteArray(), File(URI(day8Reloaded.uri)).readBytes())
        }
    }

    @Test
    fun olderDownloadFinishingAfterForceRefreshCannotOverwriteNewerFileOrResult() = withTempDir { dir ->
        runBlocking {
            val now = 1_700_000_000_000L
            val url = "https://cdn.example.com/images/live.png"
            val callIndex = AtomicInteger(0)
            val startedA = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            val bytesA = "old-content-A".toByteArray()
            val bytesB = "fresh-content-B-longer-body".toByteArray()

            fun newResolver() = SessionMediaResolver.forTest(
                directory = dir,
                clockMs = { now },
                originalReader = { _, _, file, _ ->
                    val n = callIndex.incrementAndGet()
                    if (n == 1) {
                        startedA.complete(Unit)
                        runBlocking { releaseA.await() }
                        file.writeBytes(bytesA)
                        ResolvedMedia(file.toURI().toString(), "image/png", "live.png", bytesA.size.toLong())
                    } else {
                        file.writeBytes(bytesB)
                        ResolvedMedia(file.toURI().toString(), "image/png", "live.png", bytesB.size.toLong())
                    }
                },
                trimTaskDispatcher = { _, _ -> null },
            )

            val resolver = newResolver()
            val reqA = async { resolver.resolve("root", MediaResource(url, sessionId = "s1", cwd = "/w1"), forceRefresh = false) }
            startedA.await()

            val resB = resolver.resolve("root", MediaResource(url, sessionId = "s1", cwd = "/w1"), forceRefresh = true)
            assertEquals(bytesB.size.toLong(), resB.sizeBytes)
            assertArrayEquals(bytesB, File(URI(resB.uri)).readBytes())

            releaseA.complete(Unit)
            val resA = reqA.await()
            assertEquals(resB.uri, resA.uri)
            assertEquals(bytesB.size.toLong(), resA.sizeBytes)
            assertArrayEquals(bytesB, File(URI(resA.uri)).readBytes())
            assertArrayEquals(bytesB, File(URI(resB.uri)).readBytes())

            val payloadFiles = dir.listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(SessionMediaResolver.REMOTE_META_SUFFIX) }
            assertEquals(1, payloadFiles.size)
            assertArrayEquals(bytesB, payloadFiles.single().readBytes())

            val restarted = newResolver()
            val afterRestart = restarted.resolve("root", MediaResource(url, sessionId = "s2", cwd = "/w2"), forceRefresh = false)
            assertEquals(2, callIndex.get())
            assertEquals(bytesB.size.toLong(), afterRestart.sizeBytes)
            assertArrayEquals(bytesB, File(URI(afterRestart.uri)).readBytes())
        }
    }

    @Test
    fun burstWritesOverBudgetAndPinnedFilesConvergeWithinBudgetWithoutFurtherWrites() = withTempDir { dir ->
        runBlocking {
            var now = 1_700_000_000_000L
            val scheduled = CopyOnWriteArrayList<Pair<Long, Runnable>>()
            val resolver = SessionMediaResolver.forTest(
                directory = dir,
                clockMs = { now },
                cacheBudgetBytes = 192L,
                trimMinIntervalMs = 15_000L,
                trimBatchWrites = 4,
                recentWriteProtectMs = 2_000L,
                originalReader = { _, res, file, _ ->
                    val bytes = ByteArray(50) { res.name.firstOrNull()?.code?.toByte() ?: 1 }
                    file.writeBytes(bytes)
                    ResolvedMedia(file.toURI().toString(), "application/octet-stream", res.name, bytes.size.toLong())
                },
                trimTaskDispatcher = { delayMs, task ->
                    scheduled.add(delayMs to task)
                    null
                },
            )

            for (i in 1..4) {
                now += 10L
                resolver.resolve("root", MediaResource("local-$i.bin", name = "$i.bin", sessionId = "s1", cwd = "/w1"))
            }
            assertTrue(scheduled.any { it.first == 0L })
            val firstBatch = scheduled.toList()
            scheduled.clear()
            firstBatch.last().second.run()

            val bytesDuringGrace = dir.listFiles().orEmpty().sumOf { it.length() }
            assertEquals(200L, bytesDuringGrace)
            assertTrue(scheduled.isNotEmpty())
            val followUpDelay = scheduled.last().first
            assertTrue(followUpDelay > 0L)

            now += followUpDelay + 1L
            val followUpTask = scheduled.last().second
            scheduled.clear()
            followUpTask.run()

            val bytesAfterGrace = dir.listFiles().orEmpty().sumOf { it.length() }
            assertTrue(bytesAfterGrace <= 192L)

            val allPinned = mutableListOf<String>()
            for (i in 5..8) {
                now += 10L
                val resolved = resolver.resolve("root", MediaResource("local-$i.bin", name = "$i.bin", sessionId = "s1", cwd = "/w1"))
                allPinned.add(SessionMediaResolver.pinFile(File(URI(resolved.uri))))
            }
            now += 3_000L
            scheduled.clear()
            resolver.runBackgroundTrim()
            assertTrue(dir.listFiles().orEmpty().sumOf { it.length() } > 192L)

            allPinned.forEach { SessionMediaResolver.unpinPath(it) }
            assertTrue(scheduled.any { it.first == 0L })
            val unpinTask = scheduled.last().second
            scheduled.clear()
            unpinTask.run()
            assertTrue(dir.listFiles().orEmpty().sumOf { it.length() } <= 192L)
        }
    }

    @Test
    fun reachingTrimBatchWritesWithinIntervalTriggersImmediateTrimEarly() = withTempDir { dir ->
        runBlocking {
            var now = 1_700_000_000_000L
            val delays = CopyOnWriteArrayList<Long>()
            val resolver = SessionMediaResolver.forTest(
                directory = dir,
                clockMs = { now },
                cacheBudgetBytes = 10_000L,
                trimMinIntervalMs = 15_000L,
                trimBatchWrites = 16,
                recentWriteProtectMs = 0L,
                originalReader = { _, res, file, _ ->
                    file.writeBytes(byteArrayOf(1, 2, 3, 4))
                    ResolvedMedia(file.toURI().toString(), "application/octet-stream", res.name, 4L)
                },
                trimTaskDispatcher = { delayMs, _ ->
                    delays.add(delayMs)
                    null
                },
            )
            resolver.runBackgroundTrim()
            delays.clear()

            for (i in 1..15) {
                now += 10L
                resolver.resolve("root", MediaResource("batch-$i.bin", name = "$i.bin", sessionId = "s1", cwd = "/w1"))
            }
            assertEquals(1, delays.size)
            assertTrue(delays[0] > 0L)

            now += 10L
            resolver.resolve("root", MediaResource("batch-16.bin", name = "16.bin", sessionId = "s1", cwd = "/w1"))
            assertEquals(0L, delays.last())
        }
    }

    @Test fun publishedRemoteGenerationIndexStaysBoundedAndBlocksStaleConcurrentOverwrite() = runBlocking {
        withTempDir { dir ->
            var now = 1_000_000L
            val slowStarted = java.util.concurrent.CountDownLatch(1)
            val releaseSlow = java.util.concurrent.CountDownLatch(1)
            val sharedUrl = "https://cdn.example.com/concurrent-shared.bin"
            val sharedAttempt = java.util.concurrent.atomic.AtomicInteger(0)
            val resolver = SessionMediaResolver.forTest(
                directory = dir,
                clockMs = { now },
                cacheBudgetBytes = 64L * 1024L * 1024L,
                originalReader = { _, res, file, _ ->
                    if (res.source == sharedUrl) {
                        val idx = sharedAttempt.incrementAndGet()
                        if (idx == 1) {
                            slowStarted.countDown()
                            releaseSlow.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            file.writeBytes(byteArrayOf(1, 1, 1, 1))
                        } else {
                            file.writeBytes(byteArrayOf(2, 2, 2, 2))
                        }
                    } else {
                        file.writeBytes(byteArrayOf(9, 9, 9, 9))
                    }
                    ResolvedMedia(file.toURI().toString(), "application/octet-stream", res.name, 4L)
                },
            )

            val slowJob = async(kotlinx.coroutines.Dispatchers.IO) {
                resolver.resolve("root", MediaResource(sharedUrl, name = "shared.bin", sessionId = "s1", cwd = "/w1"), forceRefresh = false)
            }
            assertTrue(slowStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))

            val fresh = resolver.resolve("root", MediaResource(sharedUrl, name = "shared.bin", sessionId = "s1", cwd = "/w1"), forceRefresh = true)

            for (i in 0 until SessionMediaResolver.MEMORY_ENTRY_LIMIT + 80) {
                now += 1L
                val url = "https://cdn.example.com/evict-$i.bin?pad=" + "x".repeat(64)
                resolver.resolve("root", MediaResource(url, name = "e-$i.bin", sessionId = "s1", cwd = "/w1"))
            }

            releaseSlow.countDown()
            val slowResult = slowJob.await()
            assertEquals(fresh.uri, slowResult.uri)
            assertTrue(resolver.publishedRemoteGenerationCount <= SessionMediaResolver.MEMORY_ENTRY_LIMIT)
        }
    }
}
