package io.github.modao7067.luma.gui.runtime

import android.app.Application
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.res.AssetFileDescriptor
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.SessionController
import io.github.modao7067.luma.gui.ui.BoundedMediaFrameCache
import io.github.modao7067.luma.gui.ui.MediaFrame
import io.github.modao7067.luma.gui.ui.MediaFrameKey
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.shadows.ShadowContentResolver
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk=[35],application=Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SessionMediaResolverTest {
    private val app get()=RuntimeEnvironment.getApplication() as Application
    private val png="iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+kH8sAAAAASUVORK5CYII="
    private fun provider(mime:String="image/png",bytes:ByteArray=Base64.getDecoder().decode(png)):FixtureProvider {
        val file=File(app.cacheDir,"selected-image").apply { writeBytes(bytes) }
        return FixtureProvider(file,mime).also { it.attachInfo(app,ProviderInfo().apply { authority="media-fixture" });ShadowContentResolver.registerProviderInternal("media-fixture",it) }
    }
    class FixtureProvider(private val file:File,private val mime:String,private val onOpen:((Uri)->Unit)?=null):ContentProvider() {
        var opened=0
        override fun onCreate()=true
        override fun getType(uri:Uri)=mime
        override fun query(uri:Uri,projection:Array<out String>?,selection:String?,selectionArgs:Array<out String>?,sortOrder:String?):Cursor =
            MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME,OpenableColumns.SIZE)).apply { addRow(arrayOf<Any>("中文 资源.png",file.length())) }
        override fun openFile(uri:Uri,mode:String):ParcelFileDescriptor {
            if(uri.lastPathSegment=="missing")throw FileNotFoundException("附件已移除")
            onOpen?.invoke(uri)
            opened++;return ParcelFileDescriptor.open(file,ParcelFileDescriptor.MODE_READ_ONLY)
        }
        override fun insert(uri:Uri,values:ContentValues?):Uri?=null
        override fun delete(uri:Uri,selection:String?,selectionArgs:Array<out String>?)=0
        override fun update(uri:Uri,values:ContentValues?,selection:String?,selectionArgs:Array<out String>?)=0
    }
    @Test fun importResolveAndOpenCodeFileUriUseThePrivateCopyWithoutGuestIo()=runBlocking {
        provider();val runtime=AgentRuntime(app)
        val native=runtime.importImage("root",Uri.parse("content://media-fixture/image"))
        assertTrue(native.startsWith("/proc/1/root"))
        for(source in listOf(native,"file://$native")) {
            val resolved=runtime.resolveMedia("root",MediaResource(source,sessionId="original",cwd="/child"))
            assertEquals("image/png",resolved.mimeType)
            assertArrayEquals(Base64.getDecoder().decode(png),File(Uri.parse(resolved.uri).path!!).readBytes())
            assertEquals(Base64.getDecoder().decode(png).size.toLong(),resolved.sizeBytes)
        }
    }
    @Test fun inspectUsesOnlyMetadataAndDoesNotOpenTheContent()=runBlocking {
        val provider=provider();val runtime=AgentRuntime(app)
        val result=runtime.inspectMedia("root",MediaResource("content://media-fixture/image"))
        assertEquals(0,provider.opened);assertEquals("中文 资源.png",result.name)
        assertEquals("image/png",result.mimeType);assertEquals(Base64.getDecoder().decode(png).size.toLong(),result.sizeBytes)
    }
    @Test fun inlineSniffingAndSessionCacheIdentityAreReal()=runBlocking {
        val runtime=AgentRuntime(app);val source="data:application/octet-stream;base64,$png"
        val a=runtime.resolveMedia("root",MediaResource(source,sessionId="a"))
        val again=runtime.resolveMedia("root",MediaResource(source,sessionId="a"))
        val b=runtime.resolveMedia("root",MediaResource(source,sessionId="b"))
        assertEquals("image/png",a.mimeType);assertEquals(a.uri,again.uri);assertNotEquals(a.uri,b.uri)
        val svg=runtime.resolveMedia("root",MediaResource("data:image/*,%3Csvg%20xmlns='http://www.w3.org/2000/svg'/%3E"))
        assertEquals("image/svg+xml",svg.mimeType)
        val pdf=runtime.resolveMedia("root",MediaResource("data:image/*,%25PDF-1.7"))
        assertEquals("application/pdf",pdf.mimeType)
    }
    @Test fun corruptMissingAndOpaqueFileIdDoNotLeavePartialCacheFiles()=runBlocking {
        provider();val runtime=AgentRuntime(app)
        for(source in listOf("data:image/png;base64,YmFk", "content://media-fixture/missing","codex-file:file-native")) {
            val before=File(app.cacheDir,"session-media").listFiles().orEmpty().size
            try {runtime.resolveMedia("root",MediaResource(source));fail(source)} catch (_:Exception) {}
            assertEquals(before,File(app.cacheDir,"session-media").listFiles().orEmpty().size)
        }
    }
    @Test fun externalApkIsAnExplicitReadOnlyViewIntentNotInstallation()=runBlocking {
        provider("application/vnd.android.package-archive","fixture zip".toByteArray())
        AgentRuntime(app).openMediaExternally("root",MediaResource("content://media-fixture/apk",name="artifact"))
        val intent=shadowOf(app).nextStartedActivity
        assertEquals(Intent.ACTION_VIEW,intent.action)
        assertEquals("application/vnd.android.package-archive",intent.type)
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0,intent.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        assertEquals(app.packageName+".terminal-files",intent.data!!.authority)
        assertTrue(intent.data!!.pathSegments.first().startsWith("open-media-"))
        assertEquals("artifact.apk",intent.data!!.lastPathSegment)
    }
    @Test fun controllerNeverFallsBackFromAClosedOwnerToSelectedOrBlank()=runBlocking {
        val controller=SessionController(app)
        try {
            try {controller.resolveMedia(MediaResource("data:text/plain,fixture",sessionId="closed-owner"));fail("closed owner")}
            catch (error:IllegalStateException) {assertTrue(error.message!!.contains("来源会话已关闭"))}
            val resolved=controller.resolveMedia(MediaResource("data:text/plain,fixture"))
            assertEquals("fixture",File(Uri.parse(resolved.uri).path!!).readText())
        } finally {controller.disconnectAll()}
    }

    @Test fun parallelResolveDifferentResourcesAndSingleFlightCancellationSafety()=runBlocking {
        val file = File(app.cacheDir, "concurrent-img").apply { writeBytes(Base64.getDecoder().decode(png)) }
        val twoParallel = CountDownLatch(2)
        val sameEntered = CountDownLatch(1)
        val releaseSame = CountDownLatch(1)
        val provider = FixtureProvider(file, "image/png") { uri ->
            when (uri.lastPathSegment) {
                "p1", "p2" -> {
                    twoParallel.countDown()
                    assertTrue("Different resources must resolve concurrently without global lock", twoParallel.await(5, TimeUnit.SECONDS))
                }
                "sf" -> {
                    sameEntered.countDown()
                    assertTrue(releaseSame.await(5, TimeUnit.SECONDS))
                }
            }
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "media-concurrent" })
        ShadowContentResolver.registerProviderInternal("media-concurrent", provider)

        val resolver = SessionMediaResolver(app, AgentRuntime(app))
        coroutineScope {
            val d1 = async { resolver.resolve("root", MediaResource("content://media-concurrent/p1", sessionId = "s1")) }
            val d2 = async { resolver.resolve("root", MediaResource("content://media-concurrent/p2", sessionId = "s1")) }
            val (r1, r2) = awaitAll(d1, d2)
            assertNotEquals(r1.uri, r2.uri)
        }

        val beforeSf = provider.opened
        coroutineScope {
            val first = async(kotlinx.coroutines.Dispatchers.Default) { resolver.resolve("root", MediaResource("content://media-concurrent/sf", sessionId = "s1")) }
            assertTrue(sameEntered.await(5, TimeUnit.SECONDS))
            val second = async(kotlinx.coroutines.Dispatchers.Default) { resolver.resolve("root", MediaResource("content://media-concurrent/sf", sessionId = "s1")) }
            first.cancelAndJoin()
            releaseSame.countDown()
            val resolved = second.await()
            assertEquals("image/png", resolved.mimeType)
        }
        assertEquals("Single-flight must invoke underlying read exactly once even when one waiter cancels", beforeSf + 1, provider.opened)
    }

    @Test fun softTtlForceRefreshAndActivePinTrimProtection()=runBlocking {
        val provider = provider()
        var nowMs = 1_000_000_000L
        val resolver = SessionMediaResolver(app, AgentRuntime(app)) { nowMs }
        val res = MediaResource("content://media-fixture/ttl-img", sessionId = "s1")

        val first = resolver.resolve("root", res)
        assertEquals(1, provider.opened)
        nowMs += 5_000L
        val hit = resolver.resolve("root", res)
        assertEquals(first.uri, hit.uri)
        assertEquals(1, provider.opened)

        val forced = resolver.resolve("root", res, forceRefresh = true)
        assertNotEquals(first.uri, forced.uri)
        assertEquals(2, provider.opened)

        nowMs += SessionMediaResolver.SOFT_TTL_MS + 1_000L
        val expired = resolver.resolve("root", res)
        assertNotEquals(forced.uri, expired.uri)
        assertEquals(3, provider.opened)

        val mediaDir = File(app.cacheDir, "session-media").apply { mkdirs() }
        val pinnedFile = File(mediaDir, "pinned-old").apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(nowMs - 48 * 3600_000L) }
        val unpinnedFile = File(mediaDir, "unpinned-old").apply { writeBytes(byteArrayOf(1, 2, 3)); setLastModified(nowMs - 48 * 3600_000L) }
        val pin = SessionMediaResolver.pinFile(pinnedFile)
        try {
            resolver.trim()
            assertTrue("Pinned active file must not be deleted by trim()", pinnedFile.isFile)
            assertFalse("Unpinned expired file should be trimmed", unpinnedFile.isFile)
        } finally {
            SessionMediaResolver.unpinPath(pin)
            pinnedFile.delete()
        }
    }

    @Test fun thumbnailReentryReusesDecodedFrameUntilRefresh() = runBlocking {
        val provider = provider()
        var nowMs = 1_000_000_000L
        val resolver = SessionMediaResolver(app, AgentRuntime(app)) { nowMs }
        val image = MediaResource("content://media-fixture/reentry", sessionId = "s1")
        val cache = BoundedMediaFrameCache()
        var decodes = 0
        suspend fun enter(refresh: Boolean = false): MediaFrame {
            nowMs += 2_000L
            val media = resolver.resolve("root", image, forceRefresh = refresh)
            val key = MediaFrameKey("root", "s1", "", image.source, 256, 0)
            return cache.getOrDecode(key, media) {
                decodes++
                MediaFrame(requireNotNull(android.graphics.BitmapFactory.decodeFile(Uri.parse(media.uri).path)))
            }.also { assertSame(it, cache.preview(key)) }
        }
        val first = enter()
        repeat(5) { enter() }
        assertEquals(1, provider.opened)
        assertEquals(1, decodes)
        val refreshed = enter(refresh = true)
        assertNotSame(first, refreshed)
        assertSame(refreshed, enter())
        nowMs += SessionMediaResolver.SOFT_TTL_MS
        assertNotSame(refreshed, enter())
        assertEquals(3, decodes)
    }

    @Test fun boundedMediaFrameCacheEvictsByBytesWithoutRecyclingBitmaps() {
        val b1 = android.graphics.Bitmap.createBitmap(100, 100, android.graphics.Bitmap.Config.ARGB_8888)
        val b2 = android.graphics.Bitmap.createBitmap(100, 100, android.graphics.Bitmap.Config.ARGB_8888)
        val b3 = android.graphics.Bitmap.createBitmap(100, 100, android.graphics.Bitmap.Config.ARGB_8888)
        val singleBytes = b1.allocationByteCount
        val cache = BoundedMediaFrameCache(thumbnailBudgetBytes = singleBytes * 2, fullscreenBudgetBytes = singleBytes * 2)
        val k1 = MediaFrameKey("o", "s", "/w", "1.png", 256, 0)
        val k2 = MediaFrameKey("o", "s", "/w", "2.png", 256, 0)
        val k3 = MediaFrameKey("o", "s", "/w", "3.png", 256, 0)
        cache.put(k1, "v1", MediaFrame(b1))
        cache.put(k2, "v1", MediaFrame(b2))
        cache.put(k3, "v1", MediaFrame(b3))
        assertNull(cache.preview(k1))
        assertNotNull(cache.preview(k2))
        assertNotNull(cache.preview(k3))
        assertFalse("Evicted bitmap must never be recycled", b1.isRecycled)
    }

    private class SpyDownloads(
        private val directory: File,
        private val exportDir: File,
    ) : ContentProvider() {
        data class Row(val uri: Uri, val file: File, val values: ContentValues)

        val rows = linkedMapOf<Uri, Row>()
        val requested = mutableListOf<ContentValues>()
        var sequence = 0
        var inserted = 0
        var deleted = 0
        var maxExportEntriesDuringOps = 0
        var failOpen = false
        var failCommit = false
        var failDelete = false
        var interruptOpen = false
        var onOpenFile: ((Uri) -> Unit)? = null

        private fun recordExportDirState() {
            val count = exportDir.listFiles().orEmpty().count { it.name.startsWith("export-") }
            if (count > maxExportEntriesDuringOps) maxExportEntriesDuringOps = count
        }

        override fun onCreate() = true
        override fun getType(uri: Uri) = rows.getValue(uri).values.getAsString(MediaStore.MediaColumns.MIME_TYPE)
        override fun insert(uri: Uri, values: ContentValues?): Uri? {
            recordExportDirState()
            check(uri == MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY))
            val copy = ContentValues(values!!)
            requested += copy
            check(copy.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1)
            check(copy.getAsString(MediaStore.MediaColumns.RELATIVE_PATH) == "Download/Luma/")
            check(!copy.containsKey(MediaStore.MediaColumns.DATA))
            inserted++
            val result = ContentUris.withAppendedId(uri, (++sequence).toLong())
            rows[result] = Row(result, File(directory, "stream-download-$sequence"), copy)
            return result
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            recordExportDirState()
            val row = rows.getValue(uri)
            check(row.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 1)
            check(mode == "w")
            onOpenFile?.invoke(uri)
            if (failOpen) throw IOException("fixture open failure")
            val pfd = ParcelFileDescriptor.open(
                row.file,
                ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE,
            )
            if (interruptOpen) Thread.currentThread().interrupt()
            return pfd
        }

        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int {
            recordExportDirState()
            val row = rows.getValue(uri)
            check(values!!.getAsInteger(MediaStore.MediaColumns.IS_PENDING) == 0)
            if (failCommit) return 0
            row.values.putAll(values)
            return 1
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            args: Array<out String>?,
            sort: String?,
        ): Cursor {
            recordExportDirState()
            val row = rows.getValue(uri)
            return MatrixCursor(arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)).apply {
                addRow(
                    arrayOf(
                        row.values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME),
                        row.values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH),
                    ),
                )
            }
        }

        override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int {
            recordExportDirState()
            if (failDelete) return 0
            val row = rows.remove(uri) ?: return 0
            deleted++
            row.file.delete()
            return 1
        }
    }

    private class SaveSourceProvider(
        private val file: File,
        private val displayName: String?,
        private val mime: String?,
        private val reportedSize: Long?,
    ) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = mime
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>(displayName, reportedSize))
        }

        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    private fun registerDownloadsSink(): SpyDownloads {
        val exportDir = File(app.cacheDir, "session-export")
        return SpyDownloads(app.cacheDir, exportDir).also {
            it.attachInfo(app, ProviderInfo().apply { authority = MediaStore.AUTHORITY })
            ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, it)
        }
    }

    private fun registerSaveSource(
        authority: String,
        file: File,
        displayName: String?,
        mime: String?,
        reportedSize: Long? = file.length(),
    ) {
        SaveSourceProvider(file, displayName, mime, reportedSize).also {
            it.attachInfo(app, ProviderInfo().apply { this.authority = authority })
            ShadowContentResolver.registerProviderInternal(authority, it)
        }
    }

    private fun assertNoExportStaging(sink: SpyDownloads) {
        assertEquals(0, sink.maxExportEntriesDuringOps)
        assertTrue(File(app.cacheDir, "session-export").listFiles().orEmpty().none { it.name.startsWith("export-") })
    }

    @Test fun directLocalFileAndAuthorizedContentSaveStreamWithoutExportStaging() = runBlocking {
        val sink = registerDownloadsSink()
        val runtime = AgentRuntime(app)
        val resolver = SessionMediaResolver(app, runtime)
        val pngBytes = Base64.getDecoder().decode(png)

        val pngFile = File(app.cacheDir, "src-png").apply { writeBytes(pngBytes) }
        registerSaveSource("stream-png", pngFile, "中文 截图.png", "application/octet-stream")
        val savedPng = resolver.save("root", MediaResource("content://stream-png/item"))
        assertEquals("/sdcard/Download/Luma/中文 截图.png", savedPng)
        val pngRow = sink.rows.values.last()
        assertEquals("image/png", pngRow.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals("Download/Luma/", pngRow.values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals(0, pngRow.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING).toInt())
        assertArrayEquals(pngBytes, pngRow.file.readBytes())

        val svgBytes = "<svg xmlns='http://www.w3.org/2000/svg'><text>中文</text></svg>".toByteArray(Charsets.UTF_8)
        val svgFile = File(app.cacheDir, "src-svg").apply { writeBytes(svgBytes) }
        registerSaveSource("stream-svg", svgFile, "vector", "application/octet-stream")
        val savedSvg = resolver.save("root", MediaResource("content://stream-svg/item"))
        assertEquals("/sdcard/Download/Luma/vector.svg", savedSvg)
        val svgRow = sink.rows.values.last()
        assertEquals("image/svg+xml", svgRow.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertArrayEquals(svgBytes, svgRow.file.readBytes())

        val pdfBytes = "%PDF-1.7\nstreamed pdf fixture".toByteArray(Charsets.UTF_8)
        val pdfFile = File(app.cacheDir, "src-pdf").apply { writeBytes(pdfBytes) }
        registerSaveSource("stream-pdf", pdfFile, "report.pdf", "application/octet-stream")
        val savedPdf = resolver.save("root", MediaResource("content://stream-pdf/item"))
        assertEquals("/sdcard/Download/Luma/report.pdf", savedPdf)
        val pdfRow = sink.rows.values.last()
        assertEquals("application/pdf", pdfRow.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertArrayEquals(pdfBytes, pdfRow.file.readBytes())

        val javaBytes = "class Sample {}\n".toByteArray(Charsets.UTF_8)
        val javaFile = File(app.cacheDir, "src-java").apply { writeBytes(javaBytes) }
        registerSaveSource("stream-java", javaFile, "Sample.java", "text/plain")
        val savedJava = resolver.save("root", MediaResource("content://stream-java/item"))
        assertEquals("/sdcard/Download/Luma/Sample.java", savedJava)
        val expectedJavaMime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension("java")
            ?.takeIf(MediaSourcePolicy::isText) ?: "text/plain"
        assertEquals(expectedJavaMime, sink.rows.values.last().values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertArrayEquals(javaBytes, sink.rows.values.last().file.readBytes())

        val emptyContentFile = File(app.cacheDir, "src-empty").apply { writeBytes(ByteArray(0)) }
        registerSaveSource("stream-empty", emptyContentFile, "empty.txt", "text/plain")
        val savedEmpty = resolver.save("root", MediaResource("content://stream-empty/item"))
        assertEquals("/sdcard/Download/Luma/empty.txt", savedEmpty)
        assertEquals(0L, sink.rows.values.last().file.length())

        provider()
        val importedPath = runtime.importImage("root", Uri.parse("content://media-fixture/image"))
        val savedImportedRaw = resolver.save("root", MediaResource(importedPath, name = "imported-raw.png"))
        assertEquals("/sdcard/Download/Luma/imported-raw.png", savedImportedRaw)
        assertEquals("image/png", sink.rows.values.last().values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertArrayEquals(pngBytes, sink.rows.values.last().file.readBytes())

        val savedImportedUri = resolver.save("root", MediaResource("file://$importedPath", name = "imported-uri.png"))
        assertEquals("/sdcard/Download/Luma/imported-uri.png", savedImportedUri)
        assertArrayEquals(pngBytes, sink.rows.values.last().file.readBytes())

        val skillBytes = "# Skill Guide\nDirect stream test\n".toByteArray(Charsets.UTF_8)
        val norootSkill = File(app.filesDir, "runtime/agent/skills/demo/guide.md").apply {
            parentFile?.mkdirs()
            writeBytes(skillBytes)
        }
        assertTrue(norootSkill.isFile)
        val savedSkill = resolver.save("noroot", MediaResource("guide.md", cwd = "/opt/luma/agent/skills/demo"))
        assertEquals("/sdcard/Download/Luma/guide.md", savedSkill)
        assertEquals("text/markdown", sink.rows.values.last().values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertArrayEquals(skillBytes, sink.rows.values.last().file.readBytes())

        val rootEmptySkill = File(app.filesDir, "runtime/agent/root/skills/demo/zero.txt").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(0))
        }
        val savedRootEmpty = resolver.save("root", MediaResource("/proc/1/root" + rootEmptySkill.absolutePath))
        assertEquals("/sdcard/Download/Luma/zero.txt", savedRootEmpty)
        assertEquals(0L, sink.rows.values.last().file.length())

        val insertedBeforeDenied = sink.inserted
        try {
            resolver.save("root", MediaResource("content://${app.packageName}.terminal-files/open-media-1/secret.txt"))
            fail("internal provider URI must be rejected")
        } catch (_: IOException) {}
        assertEquals(insertedBeforeDenied, sink.inserted)

        assertNoExportStaging(sink)
        assertFalse(File(app.cacheDir, "session-export").exists())

        val inlineBytes = "inline-fallback-ok".toByteArray(Charsets.UTF_8)
        val inlineUri = "data:text/plain;base64,${Base64.getEncoder().encodeToString(inlineBytes)}"
        val savedInline = resolver.save("root", MediaResource(inlineUri, name = "inline.txt"))
        assertEquals("/sdcard/Download/Luma/inline.txt", savedInline)
        assertArrayEquals(inlineBytes, sink.rows.values.last().file.readBytes())
        assertTrue(File(app.cacheDir, "session-export").listFiles().orEmpty().none { it.name.startsWith("export-") })
    }

    @Test fun largeMultiChunkDirectLocalAndContentSavesMatchByteForByteWithoutExportStaging() = runBlocking {
        val sink = registerDownloadsSink()
        val runtime = AgentRuntime(app)
        val resolver = SessionMediaResolver(app, runtime)

        val totalSize = 2 * 1024 * 1024 + 512 * 1024 + 37
        val payload = ByteArray(totalSize) { index ->
            ((index * 31 + (index ushr 12)) and 0xFF).toByte()
        }
        val pngMagic = byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10)
        pngMagic.copyInto(payload, destinationOffset = 0)

        val contentFile = File(app.cacheDir, "large-content-src").apply { writeBytes(payload) }
        registerSaveSource("large-stream", contentFile, "large-stream.bin", "application/octet-stream")
        val contentSaved = resolver.save("root", MediaResource("content://large-stream/blob"))
        assertEquals("/sdcard/Download/Luma/large-stream.bin", contentSaved)
        val contentRow = sink.rows.values.last()
        assertEquals("image/png", contentRow.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(totalSize.toLong(), contentRow.file.length())
        assertArrayEquals(payload, contentRow.file.readBytes())

        val managedFile = File(app.filesDir, "runtime/agent/root/attachments/large-local.bin").apply {
            parentFile?.mkdirs()
            writeBytes(payload)
        }
        val localSaved = resolver.save(
            "root",
            MediaResource("/proc/1/root" + managedFile.absolutePath, name = "large-local.bin", mimeType = "application/octet-stream"),
        )
        assertEquals("/sdcard/Download/Luma/large-local.bin", localSaved)
        val localRow = sink.rows.values.last()
        assertEquals("image/png", localRow.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
        assertEquals(totalSize.toLong(), localRow.file.length())
        assertArrayEquals(payload, localRow.file.readBytes())

        assertNoExportStaging(sink)
        assertFalse(File(app.cacheDir, "session-export").exists())
    }

    @Test fun streamingMidStreamFailureInterruptionAndCancellationDeletePendingRowWithoutExportStaging() = runBlocking {
        val sink = registerDownloadsSink()
        val runtime = AgentRuntime(app)
        val resolver = SessionMediaResolver(app, runtime)

        var interruptedChunks = 0
        val interruptingStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                interruptedChunks++
                if (interruptedChunks <= 2) {
                    val count = minOf(len, 65536)
                    for (i in 0 until count) b[off + i] = interruptedChunks.toByte()
                    return count
                }
                Thread.currentThread().interrupt()
                return 16
            }
        }
        try {
            MediaDownloads.save(
                resolver = app.contentResolver,
                input = interruptingStream,
                originalName = "interrupted.bin",
                sourceMime = "application/octet-stream",
                headerPrefix = ByteArray(4096) { 0x2A },
                headerLength = 4096,
            )
            fail("mid-stream interruption must abort save")
        } catch (_: InterruptedException) {
        } finally {
            Thread.interrupted()
        }
        assertEquals(3, interruptedChunks)
        assertEquals(1, sink.inserted)
        assertEquals(1, sink.deleted)
        assertTrue(sink.rows.isEmpty())

        var failingChunks = 0
        val failingStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                failingChunks++
                if (failingChunks <= 2) {
                    val count = minOf(len, 65536)
                    for (i in 0 until count) b[off + i] = 0x55
                    return count
                }
                throw IOException("mid-stream broken pipe")
            }
        }
        try {
            MediaDownloads.save(
                resolver = app.contentResolver,
                input = failingStream,
                originalName = "broken.bin",
                sourceMime = "application/octet-stream",
                headerPrefix = ByteArray(4096) { 0x11 },
                headerLength = 4096,
            )
            fail("mid-stream IOException must abort save")
        } catch (error: IOException) {
            assertEquals("mid-stream broken pipe", error.message)
        }
        assertEquals(2, sink.inserted)
        assertEquals(2, sink.deleted)
        assertTrue(sink.rows.isEmpty())

        sink.failDelete = true
        val suppressedFailureStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                throw IOException("primary stream error")
            }
        }
        try {
            MediaDownloads.save(
                resolver = app.contentResolver,
                input = suppressedFailureStream,
                originalName = "cleanup-fail.bin",
                sourceMime = "application/octet-stream",
            )
            fail("expected primary stream error")
        } catch (error: IOException) {
            assertEquals("primary stream error", error.message)
            assertEquals(1, error.suppressed.size)
        } finally {
            sink.failDelete = false
            sink.rows.values.forEach { it.file.delete() }
            sink.rows.clear()
        }
        assertEquals(3, sink.inserted)

        val prefixBuffer = ByteArray(4096) { 0x7F }
        for (i in 0 until 120) prefixBuffer[i] = (i and 0xFF).toByte()
        val tailPayload = ByteArray(250) { i -> ((i + 120) and 0xFF).toByte() }
        var tailOffset = 0
        val smallChunkStream = object : InputStream() {
            override fun read(): Int = if (tailOffset < tailPayload.size) tailPayload[tailOffset++].toInt() and 0xFF else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (tailOffset >= tailPayload.size) return -1
                val count = minOf(len, 13, tailPayload.size - tailOffset)
                tailPayload.copyInto(b, destinationOffset = off, startIndex = tailOffset, endIndex = tailOffset + count)
                tailOffset += count
                return count
            }
        }
        val partialPrefixSaved = MediaDownloads.save(
            resolver = app.contentResolver,
            input = smallChunkStream,
            originalName = "partial-prefix.bin",
            sourceMime = "application/octet-stream",
            headerPrefix = prefixBuffer,
            headerLength = 120,
        )
        assertEquals("/sdcard/Download/Luma/partial-prefix.bin", partialPrefixSaved)
        assertArrayEquals(prefixBuffer.copyOf(120) + tailPayload, sink.rows.values.last().file.readBytes())
        assertEquals(1, sink.rows.size)

        val cancelPayload = ByteArray(200_000) { i -> (i and 0xFF).toByte() }
        val cancelFile = File(app.cacheDir, "cancel-stream-src").apply { writeBytes(cancelPayload) }
        registerSaveSource("cancel-stream", cancelFile, "cancel.bin", "application/octet-stream")
        val enteredOpen = CountDownLatch(1)
        val allowOpen = CountDownLatch(1)
        sink.onOpenFile = {
            enteredOpen.countDown()
            try {
                allowOpen.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val job = launch(Dispatchers.Default) {
            resolver.save("root", MediaResource("content://cancel-stream/item"))
        }
        assertTrue(enteredOpen.await(5, TimeUnit.SECONDS))
        job.cancelAndJoin()
        sink.onOpenFile = null
        assertEquals(3, sink.deleted)
        assertEquals(1, sink.rows.size)

        val managedFile = File(app.filesDir, "runtime/agent/root/attachments/fail-commit.txt").apply {
            parentFile?.mkdirs()
            writeText("commit failure fixture")
        }
        sink.failCommit = true
        try {
            resolver.save("root", MediaResource("/proc/1/root" + managedFile.absolutePath))
            fail("commit failure must abort save")
        } catch (_: IOException) {
        } finally {
            sink.failCommit = false
        }
        assertEquals(4, sink.deleted)
        assertEquals(1, sink.rows.size)

        assertNoExportStaging(sink)
        assertFalse(File(app.cacheDir, "session-export").exists())
    }

    @Test fun streamingSaveExceedingMaxBytesFailsWithSizeErrorAndDeletesPendingRow() = runBlocking {
        val sink = registerDownloadsSink()
        val runtime = AgentRuntime(app)
        val resolver = SessionMediaResolver(app, runtime)
        val oneMiB = 1L * 1024 * 1024

        val oversizedStream = object : InputStream() {
            var remaining = oneMiB + 128 * 1024
            override fun read(): Int = if (remaining-- > 0) 0 else -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (remaining <= 0L) return -1
                val count = minOf(remaining, len.toLong()).toInt()
                remaining -= count
                return count
            }
        }
        try {
            MediaDownloads.save(
                resolver = app.contentResolver,
                input = oversizedStream,
                originalName = "oversized.bin",
                sourceMime = "application/octet-stream",
                headerPrefix = ByteArray(4096) { 0x33 },
                headerLength = 4096,
                maxBytes = oneMiB,
            )
            fail("stream exceeding maxBytes must fail")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("1 MiB"))
        }
        assertEquals(1, sink.inserted)
        assertEquals(1, sink.deleted)
        assertTrue(sink.rows.isEmpty())

        try {
            MediaDownloads.save(
                resolver = app.contentResolver,
                input = ByteArrayInputStream(ByteArray(0)),
                originalName = "header-over.bin",
                sourceMime = "application/octet-stream",
                headerPrefix = ByteArray(2048),
                headerLength = 2048,
                maxBytes = 1024L,
            )
            fail("headerPrefix exceeding maxBytes must fail")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("1024"))
        }
        assertEquals(2, sink.inserted)
        assertEquals(2, sink.deleted)
        assertTrue(sink.rows.isEmpty())

        val unknownSizeFile = File(app.cacheDir, "unknown-size-over").apply {
            writeBytes(ByteArray((oneMiB + 64 * 1024).toInt()) { 0x44 })
        }
        registerSaveSource("unknown-size-over", unknownSizeFile, "unknown.bin", "application/octet-stream", reportedSize = null)
        try {
            resolver.saveWithLimit("root", MediaResource("content://unknown-size-over/blob"), maxBytes = oneMiB)
            fail("unknown-size content stream exceeding maxBytes must fail")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("1 MiB"))
        }
        assertEquals(3, sink.inserted)
        assertEquals(3, sink.deleted)
        assertTrue(sink.rows.isEmpty())

        registerSaveSource("known-size-over", unknownSizeFile, "known.bin", "application/octet-stream", reportedSize = oneMiB + 1)
        try {
            resolver.saveWithLimit("root", MediaResource("content://known-size-over/blob"), maxBytes = oneMiB)
            fail("declared oversized content URI must fail before insert")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("1 MiB"))
        }
        assertEquals(3, sink.inserted)
        assertTrue(sink.rows.isEmpty())

        val oversizedLocalFile = File(app.filesDir, "runtime/agent/root/attachments/local-over.bin").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray((oneMiB + 1).toInt()) { 0x55 })
        }
        try {
            resolver.saveWithLimit("root", MediaResource("/proc/1/root" + oversizedLocalFile.absolutePath), maxBytes = oneMiB)
            fail("oversized direct local file must fail before insert")
        } catch (error: IOException) {
            assertTrue(error.message.orEmpty().contains("1 MiB"))
        }
        assertEquals(3, sink.inserted)
        assertTrue(sink.rows.isEmpty())

        assertNoExportStaging(sink)
        assertFalse(File(app.cacheDir, "session-export").exists())
    }

    private class BlockingSourceInputStream(
        private val initialBytes: ByteArray,
        private val enteredBlock: CountDownLatch,
        private val releaseBlock: CountDownLatch,
        private val closed: AtomicBoolean,
        private val throwOnUnblock: Boolean,
    ) : InputStream() {
        private var offset = 0

        override fun read(): Int {
            val single = ByteArray(1)
            val count = read(single, 0, 1)
            return if (count < 0) -1 else single[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray): Int = read(b, 0, b.size)

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (closed.get()) return if (throwOnUnblock) throw IOException("pipe closed") else -1
            if (offset < initialBytes.size) {
                val count = minOf(len, initialBytes.size - offset)
                initialBytes.copyInto(b, destinationOffset = off, startIndex = offset, endIndex = offset + count)
                offset += count
                return count
            }
            enteredBlock.countDown()
            while (!closed.get()) {
                try {
                    if (releaseBlock.await(10, TimeUnit.SECONDS)) break
                } catch (_: InterruptedException) {
                }
            }
            return if (throwOnUnblock) throw IOException("pipe closed") else -1
        }

        override fun close() {
            closed.set(true)
            releaseBlock.countDown()
        }
    }

    @Implements(AssetFileDescriptor::class)
    class ControlledAssetStream {
        @RealObject private lateinit var asset: AssetFileDescriptor

        @Implementation
        fun createInputStream(): FileInputStream {
            val input = checkNotNull(nextStream.getAndSet(null))
            return object : ParcelFileDescriptor.AutoCloseInputStream(asset.parcelFileDescriptor) {
                override fun read(): Int = input.read()
                override fun read(b: ByteArray): Int = input.read(b)
                override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len)
                override fun close() {
                    try {
                        input.close()
                    } finally {
                        super.close()
                    }
                }
            }
        }

        companion object {
            val nextStream = AtomicReference<InputStream?>()
        }
    }

    private class DescriptorSourceProvider(
        private val displayName: String,
        private val openSource: () -> AssetFileDescriptor?,
    ) : ContentProvider() {
        val querySignalReceived = AtomicBoolean(false)
        val openSignals = mutableListOf<CancellationSignal?>()

        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>(displayName, null))
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
            cancellationSignal: CancellationSignal?,
        ): Cursor {
            querySignalReceived.set(cancellationSignal != null)
            return query(uri, projection, selection, selectionArgs, sortOrder)
        }

        override fun openTypedAssetFile(
            uri: Uri,
            mimeTypeFilter: String,
            opts: Bundle?,
            signal: CancellationSignal?,
        ): AssetFileDescriptor? {
            openSignals += signal
            return openSource()
        }

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    private fun registerDescriptorSource(
        authority: String,
        displayName: String,
        openSource: () -> AssetFileDescriptor?,
    ): DescriptorSourceProvider = DescriptorSourceProvider(displayName, openSource).also {
        it.attachInfo(app, ProviderInfo().apply { this.authority = authority })
        ShadowContentResolver.registerProviderInternal(authority, it)
    }

    private fun registerControlledStream(
        authority: String,
        displayName: String,
        input: InputStream,
    ): DescriptorSourceProvider {
        val backing = File(app.cacheDir, authority).apply { createNewFile() }
        return registerDescriptorSource(authority, displayName) {
            ControlledAssetStream.nextStream.set(input)
            AssetFileDescriptor(
                ParcelFileDescriptor.open(backing, ParcelFileDescriptor.MODE_READ_ONLY),
                0,
                AssetFileDescriptor.UNKNOWN_LENGTH,
            )
        }
    }

    private class BlockingOpenContentProvider(
        private val enteredOpen: CountDownLatch,
        private val releaseOpen: CountDownLatch,
        private val querySignalReceived: AtomicBoolean,
        private val signalCancelled: AtomicBoolean,
    ) : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri) = "application/octet-stream"
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
            addRow(arrayOf<Any?>("slow-open.bin", null))
        }

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
            cancellationSignal: CancellationSignal?,
        ): Cursor {
            if (cancellationSignal != null) querySignalReceived.set(true)
            return query(uri, projection, selection, selectionArgs, sortOrder)
        }

        override fun openAssetFile(uri: Uri, mode: String, signal: CancellationSignal?): AssetFileDescriptor {
            val activeSignal = signal ?: throw AssertionError("CancellationSignal missing")
            activeSignal.setOnCancelListener {
                signalCancelled.set(true)
                releaseOpen.countDown()
            }
            enteredOpen.countDown()
            while (!signalCancelled.get()) {
                try {
                    if (releaseOpen.await(10, TimeUnit.SECONDS)) break
                } catch (_: InterruptedException) {
                }
            }
            activeSignal.throwIfCanceled()
            throw FileNotFoundException("unexpected open return")
        }

        override fun openTypedAssetFile(
            uri: Uri,
            mimeTypeFilter: String,
            opts: Bundle?,
            signal: CancellationSignal?,
        ): AssetFileDescriptor = openAssetFile(uri, "r", signal)

        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
    }

    @Config(shadows = [ControlledAssetStream::class])
    @Test fun contentCancellationUnblocksBlockingProviderStreamDeletesPendingRowAndPreservesCancellationException() = runBlocking {
        val sink = registerDownloadsSink()
        val runtime = AgentRuntime(app)
        val resolver = SessionMediaResolver(app, runtime)
        val initialBytes = ByteArray(16 * 1024) { index -> (index and 0xFF).toByte() }
        byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10).copyInto(initialBytes, destinationOffset = 0)

        for ((index, throwOnUnblock) in listOf(true, false).withIndex()) {
            val authority = "blocking-pipe-$index"
            val uri = Uri.parse("content://$authority/item")
            val enteredBlock = CountDownLatch(1)
            val releaseBlock = CountDownLatch(1)
            val streamClosed = AtomicBoolean(false)
            val provider = registerControlledStream(
                authority,
                "pipe-$index.bin",
                BlockingSourceInputStream(
                    initialBytes = initialBytes,
                    enteredBlock = enteredBlock,
                    releaseBlock = releaseBlock,
                    closed = streamClosed,
                    throwOnUnblock = throwOnUnblock,
                ),
            )

            val caught = AtomicReference<Throwable?>(null)
            val job = launch(Dispatchers.Default) {
                try {
                    resolver.save("root", MediaResource(uri.toString()))
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            assertTrue(enteredBlock.await(5, TimeUnit.SECONDS))
            val pendingRow = sink.rows.values.single()
            assertEquals(1, pendingRow.values.getAsInteger(MediaStore.MediaColumns.IS_PENDING).toInt())
            assertEquals("image/png", pendingRow.values.getAsString(MediaStore.MediaColumns.MIME_TYPE))
            assertEquals(initialBytes.size.toLong(), pendingRow.file.length())

            withTimeout(5_000L) { job.cancelAndJoin() }

            assertTrue(provider.querySignalReceived.get())
            assertNotNull(provider.openSignals.single())
            assertTrue(streamClosed.get())
            assertEquals(index + 1, sink.inserted)
            assertEquals(index + 1, sink.deleted)
            assertTrue(sink.rows.isEmpty())
            assertTrue("Expected CancellationException, got ${caught.get()}", caught.get() is CancellationException)
        }

        val suppressedAuthority = "blocking-pipe-cleanup-fail"
        val suppressedUri = Uri.parse("content://$suppressedAuthority/item")
        val enteredSuppressed = CountDownLatch(1)
        val releaseSuppressed = CountDownLatch(1)
        val suppressedClosed = AtomicBoolean(false)
        registerControlledStream(
            suppressedAuthority,
            "pipe-cleanup-fail.bin",
            BlockingSourceInputStream(
                initialBytes = initialBytes,
                enteredBlock = enteredSuppressed,
                releaseBlock = releaseSuppressed,
                closed = suppressedClosed,
                throwOnUnblock = true,
            ),
        )
        sink.failDelete = true
        try {
            val caught = AtomicReference<Throwable?>(null)
            val job = launch(Dispatchers.Default) {
                try {
                    resolver.save("root", MediaResource(suppressedUri.toString()))
                } catch (error: Throwable) {
                    caught.set(error)
                    throw error
                }
            }
            assertTrue(enteredSuppressed.await(5, TimeUnit.SECONDS))
            withTimeout(5_000L) { job.cancelAndJoin() }
            assertTrue(suppressedClosed.get())
            val error = caught.get()
            assertTrue("Expected CancellationException, got $error", error is CancellationException)
            assertEquals(1, error!!.suppressed.size)
        } finally {
            sink.failDelete = false
            sink.rows.values.forEach { it.file.delete() }
            sink.rows.clear()
        }

        assertNoExportStaging(sink)
        assertFalse(File(app.cacheDir, "session-export").exists())
    }

    @Test fun contentCancellationPropagatesCancellationSignalDuringBlockingOpen() = runBlocking {
        val sink = registerDownloadsSink()
        val runtime = AgentRuntime(app)
        val resolver = SessionMediaResolver(app, runtime)
        val enteredOpen = CountDownLatch(1)
        val releaseOpen = CountDownLatch(1)
        val querySignalReceived = AtomicBoolean(false)
        val signalCancelled = AtomicBoolean(false)
        BlockingOpenContentProvider(
            enteredOpen = enteredOpen,
            releaseOpen = releaseOpen,
            querySignalReceived = querySignalReceived,
            signalCancelled = signalCancelled,
        ).also {
            it.attachInfo(app, ProviderInfo().apply { authority = "blocking-open-signal" })
            ShadowContentResolver.registerProviderInternal("blocking-open-signal", it)
        }

        val caught = AtomicReference<Throwable?>(null)
        val job = launch(Dispatchers.Default) {
            try {
                resolver.save("root", MediaResource("content://blocking-open-signal/item"))
            } catch (error: Throwable) {
                caught.set(error)
                throw error
            }
        }
        assertTrue(enteredOpen.await(5, TimeUnit.SECONDS))
        withTimeout(5_000L) { job.cancelAndJoin() }

        assertTrue(querySignalReceived.get())
        assertTrue(signalCancelled.get())
        assertTrue("Expected CancellationException, got ${caught.get()}", caught.get() is CancellationException)
        assertEquals(0, sink.inserted)
        assertEquals(0, sink.deleted)
        assertTrue(sink.rows.isEmpty())

        val header = "not part of attachment".toByteArray()
        val payload = "signal-aware payload\n".toByteArray()
        val okFile = File(app.cacheDir, "signal-aware-file").apply {
            writeBytes(header + payload + "not part of attachment".toByteArray())
        }
        val provider = registerDescriptorSource("signal-aware-ok", "signal-ok.txt") {
            AssetFileDescriptor(
                ParcelFileDescriptor.open(okFile, ParcelFileDescriptor.MODE_READ_ONLY),
                header.size.toLong(),
                payload.size.toLong(),
            )
        }
        val saved = resolver.save("root", MediaResource("content://signal-aware-ok/item"))
        assertEquals("/sdcard/Download/Luma/signal-ok.txt", saved)
        assertTrue(provider.querySignalReceived.get())
        assertNotNull(provider.openSignals.single())
        assertArrayEquals(payload, sink.rows.values.single().file.readBytes())

        assertNoExportStaging(sink)
        assertFalse(File(app.cacheDir, "session-export").exists())
    }

    @Test fun contentDescriptorOpenFailureIsNotRetried() = runBlocking {
        val sink = registerDownloadsSink()
        val resolver = SessionMediaResolver(app, AgentRuntime(app))
        val failures = listOf(FileNotFoundException("附件已移除"), UnsupportedOperationException("unsupported source"), null)
        for ((index, failure) in failures.withIndex()) {
            val authority = "failed-descriptor-$index"
            val provider = registerDescriptorSource(authority, "source.bin") {
                if (failure != null) throw failure
                null
            }
            try {
                resolver.save("root", MediaResource("content://$authority/item"))
                fail("opening a missing descriptor must fail")
            } catch (error: Exception) {
                assertEquals(failure?.javaClass ?: IOException::class.java, error.javaClass)
                if (failure != null) assertEquals(failure.message, error.message)
            }
            assertNotNull(provider.openSignals.single())
        }
        assertEquals(0, sink.inserted)
        assertNoExportStaging(sink)
    }

    @Config(shadows = [ControlledAssetStream::class])
    @Test fun contentDescriptorReadFailureDeletesPendingRowAndPreservesError() = runBlocking {
        val sink = registerDownloadsSink()
        val resolver = SessionMediaResolver(app, AgentRuntime(app))
        val initialBytes = ByteArray(16 * 1024)
        val failingStream = object : InputStream() {
            private val initial = ByteArrayInputStream(initialBytes)
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val count = initial.read(b, off, len)
                if (count < 0) throw IOException("real provider read failure")
                return count
            }
        }
        val provider = registerControlledStream("failed-descriptor-read", "broken.bin", failingStream)
        try {
            resolver.save("root", MediaResource("content://failed-descriptor-read/broken.bin"))
            fail("real mid-stream IOException must propagate")
        } catch (error: IOException) {
            assertEquals("real provider read failure", error.message)
        }
        assertNotNull(provider.openSignals.single())
        assertEquals(1, sink.inserted)
        assertEquals(1, sink.deleted)
        assertTrue(sink.rows.isEmpty())
        assertNoExportStaging(sink)
    }
}
