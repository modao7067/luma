package io.github.modao7067.luma.gui.ui

import io.github.modao7067.luma.gui.i18n.tr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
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
    val inlineId: Long? = null,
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
    val inlineId = SessionMediaResolver.inlineCacheId(source)
    MediaFrameKey(cacheOwner, sessionId, cwd, if (inlineId == null) source else "", maxDimension, page, inlineId)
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

internal class ByteBoundedLruPool<K : Any, V>(
    budgetBytes: Int,
    private val sizeOf: (K, V) -> Int,
    private val onAdded: ((K) -> Unit)? = null,
    private val onRemoved: ((K) -> Unit)? = null,
) {
    private val maxBytes = budgetBytes.coerceAtLeast(1).toLong()
    private val lock = Any()
    private val map = LinkedHashMap<K, V>(16, 0.75f, true)
    private val sizes = HashMap<K, Long>()
    private var currentBytes = 0L

    fun get(key: K): V? = synchronized(lock) { map[key] }

    fun put(key: K, value: V): Boolean {
        val entrySize = sizeOf(key, value).coerceAtLeast(1).toLong()
        synchronized(lock) {
            val prevSize = sizes.remove(key)
            if (prevSize != null) {
                map.remove(key)
                currentBytes = (currentBytes - prevSize).coerceAtLeast(0L)
            }
            if (entrySize > maxBytes) {
                if (prevSize != null) onRemoved?.invoke(key)
                return false
            }
            map[key] = value
            sizes[key] = entrySize
            currentBytes += entrySize
            if (prevSize == null) onAdded?.invoke(key)
            while (currentBytes > maxBytes && map.isNotEmpty()) {
                val eldest = map.keys.first()
                map.remove(eldest)
                val removedSize = sizes.remove(eldest) ?: 0L
                currentBytes = (currentBytes - removedSize).coerceAtLeast(0L)
                onRemoved?.invoke(eldest)
            }
            return true
        }
    }

    fun remove(key: K): V? = synchronized(lock) {
        val value = map.remove(key)
        val prevSize = sizes.remove(key)
        if (prevSize != null) {
            currentBytes = (currentBytes - prevSize).coerceAtLeast(0L)
        }
        if (value != null) onRemoved?.invoke(key)
        value
    }

    fun removeMatching(predicate: (K, V) -> Boolean): Int = synchronized(lock) {
        var removed = 0
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (predicate(entry.key, entry.value)) {
                val key = entry.key
                iter.remove()
                val prevSize = sizes.remove(key) ?: 0L
                currentBytes = (currentBytes - prevSize).coerceAtLeast(0L)
                onRemoved?.invoke(key)
                removed++
            }
        }
        removed
    }

    fun evictAll() {
        synchronized(lock) {
            val keys = map.keys.toList()
            map.clear()
            sizes.clear()
            currentBytes = 0L
            if (onRemoved != null) {
                for (k in keys) onRemoved.invoke(k)
            }
        }
    }

    internal fun keysSnapshot(): Set<K> = synchronized(lock) { map.keys.toSet() }

    internal val size: Int get() = synchronized(lock) { map.size }
    internal val usedBytes: Long get() = synchronized(lock) { currentBytes }
}

internal class BoundedFrameStore<V>(
    thumbnailBudgetBytes: Int = BoundedMediaFrameCache.THUMBNAIL_BUDGET_BYTES,
    fullscreenBudgetBytes: Int = BoundedMediaFrameCache.FULLSCREEN_BUDGET_BYTES,
    private val maxDimensionEntries: Int = BoundedMediaFrameCache.DIMENSION_CACHE_LIMIT,
    private val maxDimensionKeyChars: Long = BoundedMediaFrameCache.MAX_DIMENSION_KEY_CHARS,
    private val maxInlineDataDimensionChars: Int = BoundedMediaFrameCache.MAX_INLINE_DATA_DIMENSION_CHARS,
    private val maxSingleDimensionKeyChars: Int = BoundedMediaFrameCache.MAX_SINGLE_DIMENSION_KEY_CHARS,
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val onRemoteInvalidated: ((String) -> Unit)? = null,
    private val onCleared: (() -> Unit)? = null,
    private val frameSizeBytes: (V) -> Int,
    private val isFrameValid: (V) -> Boolean,
    private val intrinsicSizeOf: (V) -> IntSize,
) {
    private data class Entry<V>(val resolvedUri: String, val frame: V, val expiresAtMs: Long)
    private data class InFlightKey(val frameKey: MediaFrameKey, val resolvedUri: String)
    private data class RemoteVersion(val uri: String, val version: Long)

    private fun entrySizeBytes(key: MediaFrameKey, entry: Entry<V>): Int {
        val base = frameSizeBytes(entry.frame).coerceAtLeast(1).toLong()
        val keyBytes = if (key.source.startsWith("data:", ignoreCase = true) && key.source.length > maxInlineDataDimensionChars) {
            key.source.length.toLong() * 2L
        } else {
            0L
        }
        return (base + keyBytes).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private val remoteLock = Any()
    private val remoteLatest = HashMap<String, RemoteVersion>()
    private val remotePoolRefs = HashMap<String, Int>()
    private val remoteInFlightRefs = HashMap<String, Int>()
    private val thumbnailPool = ByteBoundedLruPool<MediaFrameKey, Entry<V>>(
        thumbnailBudgetBytes,
        ::entrySizeBytes,
        onAdded = ::onPoolEntryAdded,
        onRemoved = ::onPoolEntryRemoved,
    )
    private val fullscreenPool = ByteBoundedLruPool<MediaFrameKey, Entry<V>>(
        fullscreenBudgetBytes,
        ::entrySizeBytes,
        onAdded = ::onPoolEntryAdded,
        onRemoved = ::onPoolEntryRemoved,
    )
    private val coalescer = InFlightCoalescer<InFlightKey, V>()
    private val dimensionsLock = Any()
    private val dimensionsMap = LinkedHashMap<String, IntSize>(128, 0.75f, true)
    internal var dimensionKeyChars: Long = 0L
        private set

    internal val dimensionEntryCount: Int
        get() = synchronized(dimensionsLock) { dimensionsMap.size }

    internal val remoteLatestEntryCount: Int
        get() = synchronized(remoteLock) { remoteLatest.size }

    internal fun remoteLatestKeys(): Set<String> = synchronized(remoteLock) { remoteLatest.keys.toSet() }

    internal fun cachedRemoteSources(): Set<String> =
        (thumbnailPool.keysSnapshot().asSequence() + fullscreenPool.keysSnapshot().asSequence())
            .map { it.source }
            .filter(SessionMediaResolver::isRemoteHttpSource)
            .toSet()

    private fun pruneRemoteLatestLocked(source: String) {
        if ((remotePoolRefs[source] ?: 0) <= 0 && (remoteInFlightRefs[source] ?: 0) <= 0) {
            remotePoolRefs.remove(source)
            remoteInFlightRefs.remove(source)
            remoteLatest.remove(source)
        }
    }

    private fun onPoolEntryAdded(key: MediaFrameKey) {
        if (!SessionMediaResolver.isRemoteHttpSource(key.source)) return
        synchronized(remoteLock) {
            remotePoolRefs[key.source] = (remotePoolRefs[key.source] ?: 0) + 1
        }
    }

    private fun onPoolEntryRemoved(key: MediaFrameKey) {
        if (!SessionMediaResolver.isRemoteHttpSource(key.source)) return
        synchronized(remoteLock) {
            val left = (remotePoolRefs[key.source] ?: 0) - 1
            if (left <= 0) remotePoolRefs.remove(key.source) else remotePoolRefs[key.source] = left
            pruneRemoteLatestLocked(key.source)
        }
    }

    private fun poolFor(key: MediaFrameKey): ByteBoundedLruPool<MediaFrameKey, Entry<V>> =
        if (key.maxDimension >= MEDIA_VIEWER_DIMENSION) fullscreenPool else thumbnailPool

    private fun dimensionKey(key: MediaFrameKey): String? {
        if (key.inlineId != null) return null
        if (SessionMediaResolver.isRemoteHttpSource(key.source)) {
            return key.source.takeIf { it.length <= maxSingleDimensionKeyChars }
        }
        if (key.source.startsWith("data:", ignoreCase = true) && key.source.length > maxInlineDataDimensionChars) {
            return null
        }
        val estimated = key.owner.length + key.sessionId.length + key.cwd.length + key.source.length + 16
        if (estimated > maxSingleDimensionKeyChars) return null
        return "${key.owner}|${key.sessionId}|${key.cwd}|${key.source}|${key.page}"
    }

    private fun removeDimensionKey(dimKey: String) {
        synchronized(dimensionsLock) {
            if (dimensionsMap.remove(dimKey) != null) {
                dimensionKeyChars = (dimensionKeyChars - dimKey.length.toLong()).coerceAtLeast(0L)
            }
        }
    }

    private fun recordRemoteResolved(
        source: String,
        resolvedUri: String,
        version: Long,
        forceInvalidate: Boolean,
    ): Boolean {
        val shouldInvalidate: Boolean
        synchronized(remoteLock) {
            val prev = remoteLatest[source]
            if (prev != null && version > 0L && prev.version > version && prev.uri != resolvedUri) {
                return false
            }
            shouldInvalidate = forceInvalidate || (prev != null && prev.uri != resolvedUri)
            remoteLatest[source] = RemoteVersion(resolvedUri, max(prev?.version ?: 0L, version))
        }
        if (shouldInvalidate) {
            thumbnailPool.removeMatching { k, v -> k.source == source && (forceInvalidate || v.resolvedUri != resolvedUri) }
            fullscreenPool.removeMatching { k, v -> k.source == source && (forceInvalidate || v.resolvedUri != resolvedUri) }
            removeDimensionKey(source)
            onRemoteInvalidated?.invoke(source)
        }
        return true
    }

    private fun entry(key: MediaFrameKey): Entry<V>? {
        val pool = poolFor(key)
        val candidate = pool.get(key) ?: return null
        if (!isFrameValid(candidate.frame) || clockMs() > candidate.expiresAtMs) {
            pool.remove(key)
            return null
        }
        if (SessionMediaResolver.isRemoteHttpSource(key.source)) {
            val latest = synchronized(remoteLock) { remoteLatest[key.source] }
            if (latest != null && latest.uri != candidate.resolvedUri) {
                pool.remove(key)
                return null
            }
        }
        return candidate
    }

    fun preview(key: MediaFrameKey): V? = entry(key)?.frame

    fun dimensions(key: MediaFrameKey): IntSize? {
        val dimKey = dimensionKey(key) ?: return null
        return synchronized(dimensionsLock) { dimensionsMap[dimKey] }
    }

    internal fun recordDimensions(key: MediaFrameKey, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val dimKey = dimensionKey(key) ?: return
        val keyLen = dimKey.length.toLong()
        if (keyLen > maxDimensionKeyChars) return
        synchronized(dimensionsLock) {
            if (dimensionsMap.remove(dimKey) != null) {
                dimensionKeyChars = (dimensionKeyChars - keyLen).coerceAtLeast(0L)
            }
            dimensionsMap[dimKey] = IntSize(width, height)
            dimensionKeyChars += keyLen
            while (dimensionsMap.size > maxDimensionEntries || dimensionKeyChars > maxDimensionKeyChars) {
                val eldest = dimensionsMap.keys.first()
                dimensionsMap.remove(eldest)
                dimensionKeyChars = (dimensionKeyChars - eldest.length.toLong()).coerceAtLeast(0L)
            }
        }
    }

    fun put(
        key: MediaFrameKey,
        resolvedUri: String,
        frame: V,
        expiresAtMs: Long = Long.MAX_VALUE,
        version: Long = 0L,
    ) {
        val isRemote = SessionMediaResolver.isRemoteHttpSource(key.source)
        if (isRemote) {
            synchronized(remoteLock) {
                remoteInFlightRefs[key.source] = (remoteInFlightRefs[key.source] ?: 0) + 1
            }
        }
        try {
            if (isRemote && !recordRemoteResolved(key.source, resolvedUri, version, forceInvalidate = false)) {
                return
            }
            val size = intrinsicSizeOf(frame)
            recordDimensions(key, size.width, size.height)
            if (isFrameValid(frame) && clockMs() <= expiresAtMs) {
                poolFor(key).put(key, Entry(resolvedUri, frame, expiresAtMs))
            }
        } finally {
            if (isRemote) {
                synchronized(remoteLock) {
                    val left = (remoteInFlightRefs[key.source] ?: 0) - 1
                    if (left <= 0) remoteInFlightRefs.remove(key.source) else remoteInFlightRefs[key.source] = left
                    pruneRemoteLatestLocked(key.source)
                }
            }
        }
    }

    suspend fun getOrDecode(
        key: MediaFrameKey,
        media: ResolvedMedia,
        forceDecode: Boolean = false,
        decode: () -> V,
    ): V {
        val isRemote = SessionMediaResolver.isRemoteHttpSource(key.source)
        if (isRemote) {
            synchronized(remoteLock) {
                remoteInFlightRefs[key.source] = (remoteInFlightRefs[key.source] ?: 0) + 1
            }
        }
        return try {
            val accept = if (isRemote) {
                recordRemoteResolved(key.source, media.uri, media.version, forceInvalidate = forceDecode)
            } else {
                true
            }
            if (forceDecode) {
                val gen = coalescer.currentGeneration()
                withContext(Dispatchers.IO) {
                    decode().also { frame ->
                        if (accept && coalescer.currentGeneration() == gen) {
                            put(key, media.uri, frame, media.expiresAtMs, media.version)
                        }
                    }
                }
            } else {
                coalescer.getOrRun(
                    key = InFlightKey(key, media.uri),
                    checkCached = { entry(key)?.takeIf { it.resolvedUri == media.uri }?.frame },
                    onCompleted = { frame, freshGen ->
                        if (freshGen && accept) {
                            put(key, media.uri, frame, media.expiresAtMs, media.version)
                        }
                    },
                    work = { decode() },
                )
            }
        } finally {
            if (isRemote) {
                synchronized(remoteLock) {
                    val left = (remoteInFlightRefs[key.source] ?: 0) - 1
                    if (left <= 0) remoteInFlightRefs.remove(key.source) else remoteInFlightRefs[key.source] = left
                    pruneRemoteLatestLocked(key.source)
                }
            }
        }
    }

    fun clear() {
        coalescer.bumpGeneration()
        thumbnailPool.evictAll()
        fullscreenPool.evictAll()
        synchronized(dimensionsLock) {
            dimensionsMap.clear()
            dimensionKeyChars = 0L
        }
        synchronized(remoteLock) {
            remotePoolRefs.clear()
            remoteLatest.clear()
        }
        onCleared?.invoke()
    }
}

internal class BoundedMediaFrameCache(
    thumbnailBudgetBytes: Int = THUMBNAIL_BUDGET_BYTES,
    fullscreenBudgetBytes: Int = FULLSCREEN_BUDGET_BYTES,
    clockMs: () -> Long = System::currentTimeMillis,
    onRemoteInvalidated: ((String) -> Unit)? = null,
    onCleared: (() -> Unit)? = null,
) {
    private val store = BoundedFrameStore<MediaFrame>(
        thumbnailBudgetBytes = thumbnailBudgetBytes,
        fullscreenBudgetBytes = fullscreenBudgetBytes,
        clockMs = clockMs,
        onRemoteInvalidated = onRemoteInvalidated,
        onCleared = onCleared,
        frameSizeBytes = { it.bitmap.allocationByteCount.coerceAtLeast(1) },
        isFrameValid = { !it.bitmap.isRecycled },
        intrinsicSizeOf = { IntSize(it.intrinsicWidth, it.intrinsicHeight) },
    )

    internal val dimensionKeyChars: Long get() = store.dimensionKeyChars
    internal val dimensionEntryCount: Int get() = store.dimensionEntryCount
    internal val remoteLatestEntryCount: Int get() = store.remoteLatestEntryCount

    fun preview(key: MediaFrameKey): MediaFrame? = store.preview(key)

    fun dimensions(key: MediaFrameKey): IntSize? = store.dimensions(key)

    internal fun recordDimensions(key: MediaFrameKey, width: Int, height: Int) =
        store.recordDimensions(key, width, height)

    fun put(
        key: MediaFrameKey,
        resolvedUri: String,
        frame: MediaFrame,
        expiresAtMs: Long = Long.MAX_VALUE,
        version: Long = 0L,
    ) = store.put(key, resolvedUri, frame, expiresAtMs, version)

    suspend fun getOrDecode(
        key: MediaFrameKey,
        media: ResolvedMedia,
        forceDecode: Boolean = false,
        decode: () -> MediaFrame,
    ): MediaFrame = store.getOrDecode(key, media, forceDecode, decode)

    fun clear() = store.clear()

    companion object {
        internal const val THUMBNAIL_BUDGET_BYTES = 64 * 1024 * 1024
        internal const val FULLSCREEN_BUDGET_BYTES = 64 * 1024 * 1024
        internal const val DIMENSION_CACHE_LIMIT = 1024
        internal const val MAX_DIMENSION_KEY_CHARS = 256L * 1024L
        internal const val MAX_INLINE_DATA_DIMENSION_CHARS = 512
        internal const val MAX_SINGLE_DIMENSION_KEY_CHARS = 4096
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

