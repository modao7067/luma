package io.github.modao7067.luma.gui.runtime

import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.PreviewFileReadResult
import io.github.modao7067.luma.gui.session.parsePreviewFileTarget
import io.github.modao7067.luma.gui.session.readBoundedPreviewText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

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
}
