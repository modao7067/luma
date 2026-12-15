package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.tr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.util.LruCache
import androidx.compose.ui.unit.IntSize
import com.caverock.androidsvg.SVG
import io.github.modao7067.luma.gui.runtime.SessionMediaResolver
import io.github.modao7067.luma.gui.session.ResolvedMedia
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class MediaFrame(
    val bitmap: Bitmap,
    val pageCount: Int = 1,
    val intrinsicWidth: Int = bitmap.width,
    val intrinsicHeight: Int = bitmap.height,
)

internal data class MediaFrameKey(
    val owner: String,
    val sessionId: String,
    val cwd: String,
    val source: String,
    val maxDimension: Int,
    val page: Int,
)

internal fun mediaFrameKey(
    cacheOwner: String,
    sessionId: String,
    cwd: String,
    source: String,
    maxDimension: Int,
    page: Int,
): MediaFrameKey = if (SessionMediaResolver.isRemoteHttpSource(source)) {
    MediaFrameKey("remote", "", "", source, maxDimension, page)
} else {
    MediaFrameKey(cacheOwner, sessionId, cwd, source, maxDimension, page)
}

internal const val MEDIA_GRID_DIMENSION = 256
internal const val MEDIA_CARD_DIMENSION = 768
internal const val MEDIA_VIEWER_DIMENSION = 2048

internal class InFlightCoalescer<K : Any, V>(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private class Task<V>(
        val generation: Long,
        val deferred: CompletableDeferred<V> = CompletableDeferred(),
        var waiters: Int = 1,
        @Volatile var workerJob: Job? = null,
    )

    private val lock = Any()
    private val active = HashMap<K, Task<V>>()
    private var generation = 0L

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun bumpGeneration() {
        synchronized(lock) { generation++ }
    }

    fun activeCount(): Int = synchronized(lock) { active.size }

    suspend fun getOrRun(
        key: K,
        checkCached: () -> V?,
        onCompleted: (V, Boolean) -> Unit,
        work: suspend () -> V,
    ): V {
        checkCached()?.let { return it }
        var taskToStart: Job? = null
        val task: Task<V>
        synchronized(lock) {
            checkCached()?.let { return it }
            val existing = active[key]
            if (existing != null) {
                existing.waiters++
                task = existing
            } else {
                val created = Task<V>(generation = generation)
                active[key] = created
                val job = scope.launch(start = CoroutineStart.LAZY) {
                    try {
                        val value = work()
                        val freshGen = synchronized(lock) {
                            if (active[key] === created) active.remove(key)
                            created.generation == generation
                        }
                        onCompleted(value, freshGen)
                        created.deferred.complete(value)
                    } catch (error: Throwable) {
                        synchronized(lock) {
                            if (active[key] === created) active.remove(key)
                        }
                        created.deferred.completeExceptionally(error)
                    }
                }
                created.workerJob = job
                taskToStart = job
                task = created
            }
        }
        taskToStart?.start()
        return try {
            task.deferred.await()
        } finally {
            var jobToCancel: Job? = null
            synchronized(lock) {
                task.waiters--
                if (task.waiters <= 0 && !task.deferred.isCompleted) {
                    if (active[key] === task) active.remove(key)
                    jobToCancel = task.workerJob
                }
            }
            jobToCancel?.cancel()
        }
    }
}

internal class BoundedMediaFrameCache(
    thumbnailBudgetBytes: Int = THUMBNAIL_BUDGET_BYTES,
    fullscreenBudgetBytes: Int = FULLSCREEN_BUDGET_BYTES,
) {
    private data class Entry(val resolvedUri: String, val frame: MediaFrame)
    private data class InFlightKey(val frameKey: MediaFrameKey, val resolvedUri: String)

    private fun createCache(budgetBytes: Int) =
        object : LruCache<MediaFrameKey, Entry>(budgetBytes.coerceAtLeast(1)) {
            override fun sizeOf(key: MediaFrameKey, value: Entry): Int =
                value.frame.bitmap.allocationByteCount.coerceAtLeast(1)
        }

    private val thumbnailPool = createCache(thumbnailBudgetBytes)
    private val fullscreenPool = createCache(fullscreenBudgetBytes)
    private val coalescer = InFlightCoalescer<InFlightKey, MediaFrame>()
    private val dimensionsLock = Any()
    private val dimensionsMap = object : LinkedHashMap<String, IntSize>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, IntSize>?): Boolean =
            size > DIMENSION_CACHE_LIMIT
    }

    private fun poolFor(key: MediaFrameKey): LruCache<MediaFrameKey, Entry> =
        if (key.maxDimension >= MEDIA_VIEWER_DIMENSION) fullscreenPool else thumbnailPool

    private fun dimensionKey(key: MediaFrameKey): String =
        if (SessionMediaResolver.isRemoteHttpSource(key.source)) key.source
        else "${key.owner}|${key.sessionId}|${key.cwd}|${key.source}|${key.page}"

    private fun entry(key: MediaFrameKey): Entry? =
        poolFor(key).get(key)?.takeUnless { it.frame.bitmap.isRecycled }

    fun preview(key: MediaFrameKey): MediaFrame? = entry(key)?.frame

    fun dimensions(key: MediaFrameKey): IntSize? = synchronized(dimensionsLock) {
        dimensionsMap[dimensionKey(key)]
    }

    internal fun recordDimensions(key: MediaFrameKey, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        synchronized(dimensionsLock) {
            dimensionsMap[dimensionKey(key)] = IntSize(width, height)
        }
    }

    fun put(key: MediaFrameKey, resolvedUri: String, frame: MediaFrame) {
        recordDimensions(key, frame.intrinsicWidth, frame.intrinsicHeight)
        if (!frame.bitmap.isRecycled) poolFor(key).put(key, Entry(resolvedUri, frame))
    }

    suspend fun getOrDecode(
        key: MediaFrameKey,
        media: ResolvedMedia,
        forceDecode: Boolean = false,
        decode: () -> MediaFrame,
    ): MediaFrame {
        if (forceDecode) {
            val gen = coalescer.currentGeneration()
            return withContext(Dispatchers.IO) {
                decode().also { frame ->
                    if (coalescer.currentGeneration() == gen) {
                        put(key, media.uri, frame)
                    }
                }
            }
        }
        return coalescer.getOrRun(
            key = InFlightKey(key, media.uri),
            checkCached = { entry(key)?.takeIf { it.resolvedUri == media.uri }?.frame },
            onCompleted = { frame, freshGen -> if (freshGen) put(key, media.uri, frame) },
            work = { decode() },
        )
    }

    fun clear() {
        coalescer.bumpGeneration()
        thumbnailPool.evictAll()
        fullscreenPool.evictAll()
    }

    companion object {
        internal const val THUMBNAIL_BUDGET_BYTES = 64 * 1024 * 1024
        internal const val FULLSCREEN_BUDGET_BYTES = 64 * 1024 * 1024
        internal const val DIMENSION_CACHE_LIMIT = 1024
    }
}

internal const val MAX_SVG_BYTES = 4L * 1024 * 1024

internal fun readBoundedSvgBytes(input: InputStream, maxBytes: Long = MAX_SVG_BYTES): ByteArray {
    require(maxBytes > 0L)
    val out = ByteArrayOutputStream()
    val buf = ByteArray(8192)
    var total = 0L
    var magic0 = -1
    var magic1 = -1
    while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        if (magic0 < 0) {
            magic0 = buf[0].toInt() and 0xFF
            if (n >= 2) magic1 = buf[1].toInt() and 0xFF
        } else if (magic1 < 0) {
            magic1 = buf[0].toInt() and 0xFF
        }
        if (magic0 == 0x1F && magic1 == 0x8B) {
            throw IOException("Compressed SVGZ stream is not supported")
        }
        total += n
        if (total > maxBytes) {
            throw IOException("SVG exceeds size limit")
        }
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

internal fun decodeMediaFrame(context: Context, media: ResolvedMedia, maxDimension: Int, page: Int): MediaFrame {
    val pin = SessionMediaResolver.pinUri(media.uri)
    try {
        val uri = Uri.parse(media.uri)
        val limit = maxDimension.coerceIn(64, 2048)
        if (media.mimeType == "application/pdf") {
            val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: error(tr("无法读取 PDF", "Unable to read PDF"))
            descriptor.use { fd -> PdfRenderer(fd).use { pdf ->
                require(pdf.pageCount > 0) { tr("PDF 没有页面", "PDF has no pages") }
                pdf.openPage(page.coerceIn(0, pdf.pageCount - 1)).use { sheet ->
                    val size = decodedVectorSize(sheet.width, sheet.height, limit)
                    val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(android.graphics.Color.WHITE)
                    sheet.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return MediaFrame(bitmap, pdf.pageCount)
                }
            } }
        }
        if (media.mimeType == "image/svg+xml") {
            if (media.sizeBytes > MAX_SVG_BYTES) error(tr("SVG 文件过大", "SVG file is too large"))
            val localFile = uri.path?.takeIf { uri.scheme == "file" }?.let(::File)
            if (localFile != null && localFile.isFile && localFile.length() > MAX_SVG_BYTES) {
                error(tr("SVG 文件过大", "SVG file is too large"))
            }
            SVG.setInternalEntitiesEnabled(false)
            val svgBytes = context.contentResolver.openInputStream(uri)?.use { readBoundedSvgBytes(it) }
                ?: error(tr("无法读取 SVG", "Unable to read SVG"))
            val svg = SVG.getFromInputStream(ByteArrayInputStream(svgBytes))
            val box = svg.documentViewBox
            val width = svg.documentWidth.takeIf { it > 0f } ?: box?.width() ?: 512f
            val height = svg.documentHeight.takeIf { it > 0f } ?: box?.height() ?: 512f
            val intrinsicW = width.roundToInt().coerceAtLeast(1)
            val intrinsicH = height.roundToInt().coerceAtLeast(1)
            val density = context.resources.displayMetrics.density.coerceAtLeast(1f)
            val size = decodedVectorSize(intrinsicW, intrinsicH, limit, density)
            val bitmap = Bitmap.createBitmap(size.width, size.height, Bitmap.Config.ARGB_8888)
            if (box == null) svg.setDocumentViewBox(0f, 0f, width, height)
            svg.setDocumentWidth(size.width.toFloat()); svg.setDocumentHeight(size.height.toFloat())
            svg.renderToCanvas(android.graphics.Canvas(bitmap))
            return MediaFrame(bitmap, intrinsicWidth = intrinsicW, intrinsicHeight = intrinsicH)
        }
        var rawW = 0
        var rawH = 0
        val lowRamThumbnail = limit < MEDIA_VIEWER_DIMENSION && media.mimeType.equals("image/jpeg", ignoreCase = true)
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
            rawW = info.size.width
            rawH = info.size.height
            val size = decodedMediaSize(info.size.width, info.size.height, limit)
            decoder.setTargetSize(size.width, size.height)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            if (lowRamThumbnail) {
                decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
            }
            decoder.setTargetColorSpace(android.graphics.ColorSpace.get(android.graphics.ColorSpace.Named.SRGB))
        }
        return MediaFrame(
            bitmap,
            intrinsicWidth = if (rawW > 0) rawW else bitmap.width,
            intrinsicHeight = if (rawH > 0) rawH else bitmap.height,
        )
    } finally {
        SessionMediaResolver.unpinPath(pin)
    }
}

internal fun boundedMediaSize(width: Int, height: Int, limit: Int): IntSize {
    require(width > 0 && height > 0)
    val scale = min(1f, limit.toFloat() / max(width, height))
    return IntSize(max(1, (width * scale).roundToInt()), max(1, (height * scale).roundToInt()))
}

internal fun decodedMediaSize(width: Int, height: Int, requestedEdge: Int): IntSize {
    if (requestedEdge < 2048) return boundedMediaSize(width, height, requestedEdge)
    require(width > 0 && height > 0)
    val factor = minOf(1.0, sqrt(8_388_608.0 / (width.toDouble() * height)), 16_384.0 / max(width, height))
    return IntSize(max(1, (width * factor).toInt()), max(1, (height * factor).toInt()))
}
internal fun decodedVectorSize(width: Int, height: Int, requestedEdge: Int, density: Float = 1f): IntSize {
    if (requestedEdge < 2048) {
        val factor = density.coerceAtLeast(1f)
        val scaledW = (width * factor).roundToInt().coerceAtLeast(1)
        val scaledH = (height * factor).roundToInt().coerceAtLeast(1)
        return boundedMediaSize(scaledW, scaledH, requestedEdge)
    }
    val up = max(1.0, requestedEdge.toDouble() / max(width, height))
    return decodedMediaSize((width * up).toInt(), (height * up).toInt(), requestedEdge)
}

