package io.github.modao7067.luma.gui.runtime

import io.github.modao7067.luma.gui.i18n.tr

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.Process
import android.provider.OpenableColumns
import android.system.Os
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import io.github.modao7067.luma.gui.session.BoundedTextPreview
import io.github.modao7067.luma.gui.session.MAX_FILE_PREVIEW_BYTES
import io.github.modao7067.luma.gui.session.MediaResource
import io.github.modao7067.luma.gui.session.PreviewFileReadResult
import io.github.modao7067.luma.gui.session.ResolvedMedia
import io.github.modao7067.luma.gui.session.readBoundedPreviewStream
import okhttp3.Dns
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.lang.ref.WeakReference
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal object ExternalOpenTempStore {
    const val OPEN_DIR_NAME = "terminal-open"
    const val ENTRY_PREFIX = "open-media-"
    const val DEFAULT_TTL_MS = 24L * 60L * 60L * 1000L
    const val DEFAULT_MAX_ENTRIES = 24
    const val DEFAULT_MAX_BYTES = 96L * 1024L * 1024L
    const val MAX_FILENAME_BYTES = 180
    private const val FALLBACK_STEM = "attachment"

    private data class EntryStats(
        val file: File,
        val lastTouchedMs: Long,
        val sizeBytes: Long,
    )

    fun newShortId(): String = UUID.randomUUID().toString().replace("-", "").take(8)

    fun createEntryDirectory(baseDir: File, shortId: String = newShortId()): File {
        baseDir.mkdirs()
        val safeId = shortId.filter { it.isLetterOrDigit() }.lowercase(Locale.ROOT).take(16).ifEmpty { newShortId() }
        val candidate = File(baseDir, "$ENTRY_PREFIX$safeId")
        val target = if (candidate.exists()) File(baseDir, "$ENTRY_PREFIX${newShortId()}") else candidate
        if (!target.mkdirs() && !target.isDirectory) {
            throw IOException("Failed to create external-open entry directory")
        }
        return target
    }

    fun fallbackExtensionForMime(mimeType: String): String? {
        val normalized = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        return when (normalized) {
            "text/plain" -> "txt"
            "text/markdown", "text/x-markdown" -> "md"
            "text/x-diff", "text/diff", "text/x-patch" -> "diff"
            "application/pdf" -> "pdf"
            "image/png" -> "png"
            "image/jpeg" -> "jpg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp" -> "bmp"
            "image/svg+xml" -> "svg"
            "image/avif" -> "avif"
            "image/heif", "image/heic" -> "heic"
            "application/vnd.android.package-archive" -> "apk"
            "application/json" -> "json"
            "application/xml", "text/xml" -> "xml"
            "text/html" -> "html"
            "text/csv" -> "csv"
            "application/zip" -> "zip"
            "application/gzip" -> "gz"
            "audio/mpeg" -> "mp3"
            "audio/wav" -> "wav"
            "audio/ogg" -> "ogg"
            "audio/mp4" -> "m4a"
            "video/mp4" -> "mp4"
            "video/webm" -> "webm"
            else -> null
        }
    }

    private fun extractCandidateName(rawName: String?, fallbackSource: String?): String {
        val explicit = rawName?.trim().orEmpty()
        if (explicit.isNotEmpty()) return explicit
        val source = fallbackSource?.trim().orEmpty()
        if (source.isEmpty() || source.startsWith("data:", ignoreCase = true)) return ""
        val decodedPath = if (source.contains("://") || source.startsWith("file:", ignoreCase = true) || source.startsWith("sandbox:", ignoreCase = true)) {
            runCatching { URI(source.replace(" ", "%20")).path.orEmpty() }.getOrDefault(source)
        } else {
            source
        }
        return decodedPath.substringBefore('?').substringBefore('#')
    }

    fun sanitizeFileName(
        rawName: String?,
        fallbackSource: String? = null,
        mimeType: String = "application/octet-stream",
        mimeExtensionLookup: (String) -> String? = ::fallbackExtensionForMime,
    ): String {
        val candidate = extractCandidateName(rawName, fallbackSource)
        var sanitized = candidate
            .replace('\\', '/')
            .substringAfterLast('/')
            .trim()
            .map { ch ->
                if (ch.code < 32 || ch.code == 127 || ch in ":*?\"<>|/\\") '_' else ch
            }
            .joinToString("")
            .trim()
        while (sanitized.contains("..")) {
            sanitized = sanitized.replace("..", ".")
        }
        if (sanitized.isBlank() || sanitized.all { it == '.' || it == '_' || it == ' ' }) {
            sanitized = FALLBACK_STEM
        }
        val normalizedMime = mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
        val dot = sanitized.lastIndexOf('.')
        val existingExtension = if (dot > 0 && dot < sanitized.length - 1) {
            sanitized.substring(dot + 1).lowercase(Locale.ROOT)
        } else {
            ""
        }
        if (normalizedMime == "application/vnd.android.package-archive") {
            if (existingExtension != "apk") {
                sanitized = sanitized.trimEnd('.').ifBlank { FALLBACK_STEM } + ".apk"
            }
        } else if (existingExtension.isEmpty()) {
            val derived = fallbackExtensionForMime(normalizedMime)
                ?: mimeExtensionLookup(normalizedMime)?.trim()?.trimStart('.')?.lowercase(Locale.ROOT)
                    ?.takeIf { it.isNotEmpty() && it.all { c -> c.isLetterOrDigit() } }
            val stem = sanitized.trimEnd('.').ifBlank { FALLBACK_STEM }
            sanitized = if (derived != null) "$stem.$derived" else stem
        }
        if (sanitized.toByteArray(Charsets.UTF_8).size > MAX_FILENAME_BYTES) {
            val extDot = sanitized.lastIndexOf('.')
            val suffix = if (extDot > 0 && sanitized.length - extDot <= 20) sanitized.substring(extDot) else ""
            val stem = sanitized.removeSuffix(suffix)
            val budget = (MAX_FILENAME_BYTES - suffix.toByteArray(Charsets.UTF_8).size).coerceAtLeast(1)
            val kept = StringBuilder()
            var usedBytes = 0
            var index = 0
            while (index < stem.length) {
                val cpLen = Character.charCount(stem.codePointAt(index))
                val next = stem.substring(index, index + cpLen)
                val nextBytes = next.toByteArray(Charsets.UTF_8).size
                if (usedBytes + nextBytes > budget) break
                kept.append(next)
                usedBytes += nextBytes
                index += cpLen
            }
            val finalStem = kept.toString().trimEnd('.').ifBlank { FALLBACK_STEM }
            sanitized = finalStem + suffix
        }
        return sanitized
    }

    private fun measureDirectory(dir: File): Pair<Long, Long> {
        var totalSize = 0L
        var latestModified = dir.lastModified()
        var hasRegularFile = false
        val stack = ArrayDeque<File>()
        stack.addLast(dir)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            for (child in current.listFiles().orEmpty()) {
                if (child.isDirectory) {
                    if (child.lastModified() > latestModified) latestModified = child.lastModified()
                    stack.addLast(child)
                } else if (child.isFile) {
                    hasRegularFile = true
                    totalSize += child.length().coerceAtLeast(0L)
                    if (child.lastModified() > latestModified) latestModified = child.lastModified()
                }
            }
        }
        return (if (hasRegularFile) latestModified else -1L) to totalSize
    }

    fun cleanup(
        baseDir: File,
        nowMs: Long,
        maxAgeMs: Long = DEFAULT_TTL_MS,
        maxEntries: Int = DEFAULT_MAX_ENTRIES,
        maxBytes: Long = DEFAULT_MAX_BYTES,
        keepEntryName: String? = null,
    ) {
        if (!baseDir.isDirectory) return
        val entries = baseDir.listFiles().orEmpty().filter { it.name.startsWith(ENTRY_PREFIX) }
        if (entries.isEmpty()) return
        if (maxAgeMs <= 0L) {
            entries.forEach { entry ->
                if (entry.name != keepEntryName) {
                    entry.deleteRecursively()
                }
            }
            return
        }
        val survivors = mutableListOf<EntryStats>()
        for (entry in entries) {
            val isKept = entry.name == keepEntryName
            if (!entry.isDirectory) {
                if (!isKept) entry.delete()
                continue
            }
            val (latestModified, sizeBytes) = measureDirectory(entry)
            val emptyOrExpired = latestModified <= 0L || nowMs - latestModified >= maxAgeMs
            if (!isKept && emptyOrExpired) {
                entry.deleteRecursively()
                continue
            }
            survivors += EntryStats(entry, latestModified.coerceAtLeast(0L), sizeBytes)
        }
        var totalEntries = survivors.size
        var totalBytes = survivors.sumOf { it.sizeBytes }
        val evictable = survivors
            .filter { it.file.name != keepEntryName }
            .sortedWith(compareBy<EntryStats> { it.lastTouchedMs }.thenBy { it.file.name })
        for (candidate in evictable) {
            if (totalEntries <= maxEntries && (totalBytes <= maxBytes || totalEntries <= 1)) break
            if (candidate.file.deleteRecursively()) {
                totalEntries--
                totalBytes -= candidate.sizeBytes
            }
        }
    }
}

internal class AsyncCleanupCoalescer(
    private val clockMs: () -> Long,
    private val windowMs: Long = SessionMediaResolver.ASYNC_CLEAN_COALESCE_MS,
) {
    private val lock = Any()
    private var lastSubmittedAtMs = Long.MIN_VALUE
    private var lastMaxAgeMs = Long.MAX_VALUE

    fun shouldSchedule(maxAgeMs: Long): Boolean {
        val now = clockMs()
        return synchronized(lock) {
            val withinWindow = lastSubmittedAtMs != Long.MIN_VALUE &&
                now >= lastSubmittedAtMs &&
                now - lastSubmittedAtMs < windowMs
            if (maxAgeMs > 0L && withinWindow && maxAgeMs >= lastMaxAgeMs) {
                false
            } else {
                lastSubmittedAtMs = now
                lastMaxAgeMs = maxAgeMs
                true
            }
        }
    }
}

internal class KeyCharBoundedCache<V>(
    private val maxEntries: Int,
    private val maxKeyChars: Long,
    private val onRemoved: ((List<String>) -> Unit)? = null,
) {
    private val map = linkedMapOf<List<String>, V>()
    var totalKeyChars: Long = 0L
        private set

    val size: Int get() = map.size

    private fun keyChars(key: List<String>): Long = key.lastOrNull()?.length?.toLong() ?: 0L

    operator fun get(key: List<String>): V? = map[key]

    fun touch(key: List<String>, expected: V) {
        if (map[key] === expected) {
            map.remove(key)
            map[key] = expected
        }
    }

    fun putAndEvict(key: List<String>, value: V) {
        val existing = map.remove(key)
        if (existing != null) {
            totalKeyChars = (totalKeyChars - keyChars(key)).coerceAtLeast(0L)
        }
        map[key] = value
        totalKeyChars += keyChars(key)
        while (map.size > maxEntries || totalKeyChars > maxKeyChars) {
            val oldest = map.keys.first()
            map.remove(oldest)
            totalKeyChars = (totalKeyChars - keyChars(oldest)).coerceAtLeast(0L)
            onRemoved?.invoke(oldest)
        }
    }

    fun removeIfSame(key: List<String>, expected: V): Boolean {
        if (map[key] !== expected) return false
        map.remove(key)
        totalKeyChars = (totalKeyChars - keyChars(key)).coerceAtLeast(0L)
        onRemoved?.invoke(key)
        return true
    }

    fun removeMatching(predicate: (V) -> Boolean): Int {
        var removed = 0
        val removedKeys = mutableListOf<List<String>>()
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (predicate(entry.value)) {
                iterator.remove()
                totalKeyChars = (totalKeyChars - keyChars(entry.key)).coerceAtLeast(0L)
                removedKeys.add(entry.key)
                removed++
            }
        }
        if (onRemoved != null) {
            removedKeys.forEach(onRemoved)
        }
        return removed
    }
}

internal class SessionMediaResolver internal constructor(
    private val context: Context?,
    private val runtime: AgentRuntime?,
    private val clockMs: () -> Long,
    private val cacheDirectoryOverride: File?,
    private val cacheBudgetBytes: Long,
    private val trimMinIntervalMs: Long,
    private val trimBatchWrites: Int,
    private val recentWriteProtectMs: Long,
    private val originalReader: ((String, MediaResource, File, Long) -> ResolvedMedia)?,
    private val imageValidator: ((File, String) -> String)?,
    private val fileUriOf: (File) -> String,
    private val chmodFile: (File) -> Unit,
    private val trimTaskDispatcher: ((Long, Runnable) -> ScheduledFuture<*>?)?,
    initCleanup: Boolean,
) {
    constructor(context: Context, runtime: AgentRuntime, clockMs: () -> Long) : this(
        context = context,
        runtime = runtime,
        clockMs = clockMs,
        cacheDirectoryOverride = null,
        cacheBudgetBytes = MediaSourcePolicy.CACHE_BYTES,
        trimMinIntervalMs = TRIM_MIN_INTERVAL_MS,
        trimBatchWrites = TRIM_BATCH_WRITES,
        recentWriteProtectMs = RECENT_WRITE_PROTECT_MS,
        originalReader = null,
        imageValidator = null,
        fileUriOf = { Uri.fromFile(it).toString() },
        chmodFile = { Os.chmod(it.absolutePath, 0x180) },
        trimTaskDispatcher = null,
        initCleanup = true,
    )

    constructor(context: Context, runtime: AgentRuntime) : this(context, runtime, System::currentTimeMillis)

    private fun requireContext(): Context = requireNotNull(context)
    private fun requireRuntime(): AgentRuntime = requireNotNull(runtime)

    private data class RemoteCacheMeta(
        val fileName: String,
        val fetchedAtMs: Long,
        val mimeType: String,
    )

    private data class RemoteDiskHit(
        val file: File,
        val media: ResolvedMedia,
        val fetchedAtMs: Long,
    )

    private data class CachedEntry(
        val media: ResolvedMedia,
        val file: File,
        val cachedAtMs: Long,
        val sourceLength: Long?,
        val sourceLastModified: Long?,
        val generation: Long,
        @Volatile var lastTouchedMs: Long = cachedAtMs,
    )

    private class InFlightTask(
        val generation: Long,
        val forceRefresh: Boolean,
        val deferred: CompletableDeferred<ResolvedMedia> = CompletableDeferred(),
        var waiters: Int = 1,
        @Volatile var workerJob: Job? = null,
    )

    private val stateLock = Any()
    private val remotePublishLock = Any()
    private val asyncCleanCoalescer = AsyncCleanupCoalescer(clockMs)
    private val openLock = Mutex()
    private val remoteFetchPermits = Semaphore(REMOTE_FETCH_CONCURRENCY)
    private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cached = KeyCharBoundedCache<CachedEntry>(MEMORY_ENTRY_LIMIT, MAX_CACHED_KEY_CHARS) { removedKey ->
        if (removedKey.size == 2 && removedKey[0] == "remote") {
            prunePublishedRemoteGenerationLocked(removedKey[1])
        }
    }
    private val inFlight = hashMapOf<List<String>, InFlightTask>()
    private val publishedRemoteGeneration = hashMapOf<String, Long>()
    private val activeRemoteFetches = hashMapOf<String, Int>()
    private val writingFiles = hashMapOf<String, Int>()
    internal val publishedRemoteGenerationCount: Int
        get() = synchronized(stateLock) { publishedRemoteGeneration.size }

    private fun prunePublishedRemoteGenerationLocked(source: String) {
        if (cached[listOf("remote", source)] == null && (activeRemoteFetches[source] ?: 0) <= 0) {
            publishedRemoteGeneration.remove(source)
        }
    }

    private fun releaseActiveRemoteFetchLocked(source: String) {
        val left = (activeRemoteFetches[source] ?: 0) - 1
        if (left <= 0) activeRemoteFetches.remove(source) else activeRemoteFetches[source] = left
        prunePublishedRemoteGenerationLocked(source)
    }
    private val recentWriteProtectedUntil = hashMapOf<String, Long>()
    private var writesSinceLastTrim = 0
    private var lastTrimAtMs = Long.MIN_VALUE
    private var trimScheduled = false
    private var trimImmediateDispatched = false
    private var scheduledTrimDelayMs = Long.MAX_VALUE
    private var scheduledTrimFuture: ScheduledFuture<*>? = null
    private var trimNeededOnWriteComplete = false
    private var nextGeneration = 0L
    private val directory get() = (cacheDirectoryOverride ?: File(requireContext().cacheDir, "session-media")).apply { mkdirs() }

    init {
        if (initCleanup) {
            cleanOpenCacheAsync(maxAgeMs = OPEN_TEMP_TTL_MS)
        }
    }

    fun cleanOpenCache(maxAgeMs: Long = 0L) {
        val ctx = context ?: return
        val now = clockMs()
        ExternalOpenTempStore.cleanup(
            baseDir = File(ctx.cacheDir, ExternalOpenTempStore.OPEN_DIR_NAME),
            nowMs = now,
            maxAgeMs = maxAgeMs,
        )
        File(ctx.cacheDir, "session-export").listFiles().orEmpty()
            .filter { it.name.startsWith("export-") && (maxAgeMs <= 0L || now - it.lastModified() >= maxAgeMs) }
            .forEach { it.delete() }
    }

    private fun hasOpenCacheDirs(): Boolean {
        val ctx = context ?: return false
        return File(ctx.cacheDir, ExternalOpenTempStore.OPEN_DIR_NAME).isDirectory ||
            File(ctx.cacheDir, "session-export").isDirectory
    }

    fun cleanOpenCacheAsync(maxAgeMs: Long = OPEN_TEMP_TTL_MS) {
        if (!hasOpenCacheDirs()) return
        if (asyncCleanCoalescer.shouldSchedule(maxAgeMs)) {
            cleanupExecutor.execute { runCatching { cleanOpenCache(maxAgeMs = maxAgeMs) } }
        }
    }

    fun scheduleOpenCacheCleanup(delayMs: Long = AUTO_CLEAN_DELAY_MS) {
        val scheduledDelay = delayMs.coerceIn(1_000L, AUTO_CLEAN_DELAY_MS)
        cleanupExecutor.schedule({ runCatching { cleanOpenCache(maxAgeMs = OPEN_TEMP_TTL_MS) } }, scheduledDelay, TimeUnit.MILLISECONDS)
    }

    private fun verifyExternalContentUri(uri: Uri) {
        val ctx = requireContext()
        val authority = uri.authority?.trim().orEmpty()
        if (authority.isEmpty() || authority == ctx.packageName || authority.startsWith("${ctx.packageName}.")) {
            throw IOException(tr("不允许读取内部附件地址", "Reading internal attachment URI is not allowed"))
        }
        if (ctx.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw IOException(tr("未获得该文件的读取授权，请重新选择", "Read permission not granted for this file; please select it again"))
        }
    }

    private fun resolveMediaNameAndMime(resource: MediaResource, effectiveSource: String = resource.source): Pair<String, String> {
        val name = resource.name.ifBlank { MediaSourcePolicy.name(effectiveSource) }
        val mime = resource.mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
            .takeIf { it.isNotBlank() && !it.endsWith("/*") } ?: MediaSourcePolicy.mime(name)
        return name to mime
    }

    private fun cacheResolvedEntryLocked(
        key: List<String>,
        created: InFlightTask,
        media: ResolvedMedia,
        file: File,
        now: Long,
        sourceLength: Long?,
        sourceLastModified: Long?,
    ) {
        val current = cached[key]
        if (current == null || current.generation <= created.generation) {
            cached.putAndEvict(key, CachedEntry(media, file, now, sourceLength, sourceLastModified, created.generation))
        }
        if (inFlight[key] === created) inFlight.remove(key)
    }

    private fun isSizeLimitExceededError(error: IOException, budget: Long): Boolean =
        error.message in setOf(
            "附件超过 ${budget / (1024 * 1024)} MiB",
            "Attachment exceeds ${budget / (1024 * 1024)} MiB",
            "文件超过预览大小限制",
            "File exceeds preview size limit",
            "文件过大",
            "File is too large",
        )

    private fun readLocalFileBoundedTextPreview(
        file: File,
        fallbackName: String,
        fallbackMime: String,
        maxBytes: Int,
        focusLine: Int?,
        focusEndLine: Int?,
    ): BoundedTextPreview {
        if (file.isDirectory) return BoundedTextPreview.Directory
        val sample = file.inputStream().use { input ->
            readBoundedPreviewStream(
                input = input,
                maxBytes = maxBytes,
                focusLine = focusLine,
                focusEndLine = focusEndLine,
                totalBytesHint = file.length().coerceAtLeast(0L),
            )
        }
        val sniffedMime = MediaSourcePolicy.sniff(sample.headerBytes, fallbackMime)
        return BoundedTextPreview.Loaded(fallbackName, sniffedMime, sample.result)
    }

    suspend fun readBoundedTextPreview(
        environment: String,
        resource: MediaResource,
        maxBytes: Int = MAX_FILE_PREVIEW_BYTES,
        focusLine: Int? = null,
        focusEndLine: Int? = null,
    ): BoundedTextPreview {
        val effectiveSource = MediaSourcePolicy.relativeHttp(resource.source, resource.cwd)
        var (name, mime) = resolveMediaNameAndMime(resource, effectiveSource)
        return when {
            effectiveSource.startsWith("content:") -> runInterruptible(Dispatchers.IO) {
                val ctx = requireContext()
                val uri = Uri.parse(effectiveSource)
                verifyExternalContentUri(uri)
                ctx.contentResolver.getType(uri)
                    ?.takeIf { it.isNotBlank() && it != "application/octet-stream" && !it.endsWith("/*") }
                    ?.let { mime = it }
                var sizeHint: Long? = null
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        if (resource.name.isBlank() && !cursor.isNull(0)) name = cursor.getString(0)
                        if (!cursor.isNull(1)) sizeHint = cursor.getLong(1).takeIf { it >= 0L }
                    }
                }
                if (sizeHint == null) {
                    sizeHint = runCatching {
                        ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length.takeIf { len -> len >= 0L } }
                    }.getOrNull()
                }
                if (mime == "application/octet-stream") mime = MediaSourcePolicy.mime(name)
                val stream = ctx.contentResolver.openInputStream(uri)
                    ?: throw IOException(tr("无法读取附件，请重新选择", "Unable to read attachment; please select it again"))
                val sample = stream.use { input ->
                    readBoundedPreviewStream(
                        input = input,
                        maxBytes = maxBytes,
                        focusLine = focusLine,
                        focusEndLine = focusEndLine,
                        totalBytesHint = sizeHint,
                    )
                }
                val sniffedMime = MediaSourcePolicy.sniff(sample.headerBytes, mime)
                BoundedTextPreview.Loaded(name, sniffedMime, sample.result)
            }
            effectiveSource.startsWith("data:") -> runInterruptible(Dispatchers.IO) {
                val comma = effectiveSource.indexOf(',')
                if (comma < 0) throw IOException(tr("内嵌资源格式不完整", "Incomplete inline data URI"))
                val descriptor = effectiveSource.substring(5, comma)
                mime = descriptor.substringBefore(';').ifBlank { mime }
                val base64 = descriptor.split(';').any { it.equals("base64", true) }
                val raw = MediaByteReader.DataInput(effectiveSource, comma + 1, base64)
                val sample = if (base64) {
                    try {
                        Base64.getDecoder().wrap(raw).use { decoded ->
                            val read = readBoundedPreviewStream(
                                input = decoded,
                                maxBytes = maxBytes,
                                focusLine = focusLine,
                                focusEndLine = focusEndLine,
                                totalBytesHint = null,
                            )
                            val truncated = (read.result as? PreviewFileReadResult.Text)?.truncated == true
                            if (!truncated && read.result is PreviewFileReadResult.Text && raw.read() != -1) {
                                throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding"))
                            }
                            read
                        }
                    } catch (_: IllegalArgumentException) {
                        throw IOException(tr("内嵌资源编码损坏", "Corrupted inline resource encoding"))
                    }
                } else {
                    raw.use { input ->
                        readBoundedPreviewStream(
                            input = input,
                            maxBytes = maxBytes,
                            focusLine = focusLine,
                            focusEndLine = focusEndLine,
                            totalBytesHint = null,
                        )
                    }
                }
                val sniffedMime = MediaSourcePolicy.sniff(sample.headerBytes, mime)
                BoundedTextPreview.Loaded(name, sniffedMime, sample.result)
            }
            effectiveSource.startsWith("https:") || effectiveSource.startsWith("http:") -> runInterruptible(Dispatchers.IO) {
                readBoundedHttpTextPreview(
                    source = effectiveSource,
                    cwd = resource.cwd,
                    fallbackName = name,
                    fallbackMime = mime,
                    maxBytes = maxBytes,
                    focusLine = focusLine,
                    focusEndLine = focusEndLine,
                )
            }
            effectiveSource.startsWith("codex-file:") ->
                throw IOException(tr("此 Codex 附件仅提供文件 ID，原生接口未提供可读取地址", "This Codex attachment only provides a file ID without a readable path"))
            effectiveSource.startsWith("luma-error:") ->
                throw IOException(effectiveSource.removePrefix("luma-error:"))
            else -> {
                val rt = requireRuntime()
                val imported = rt.importedImageFile(environment, effectiveSource)
                if (imported != null) {
                    runInterruptible(Dispatchers.IO) {
                        readLocalFileBoundedTextPreview(imported, name, mime, maxBytes, focusLine, focusEndLine)
                    }
                } else {
                    val protectedTarget = rt.managedRootProtectedTarget(environment, effectiveSource)
                    if (protectedTarget != null) {
                        rt.readGuestBoundedTextPreview(
                            environment = environment,
                            path = protectedTarget.guestPath,
                            allowedPrefix = protectedTarget.allowedPrefix,
                            fallbackName = name,
                            fallbackMime = mime,
                            maxBytes = maxBytes,
                            focusLine = focusLine,
                            focusEndLine = focusEndLine,
                        )
                    } else {
                        val guestPath = MediaSourcePolicy.guestPath(
                            effectiveSource,
                            resource.cwd ?: throw IOException(tr("资源缺少所属工作目录", "Resource is missing working directory")),
                        )
                        val managedSkill = rt.managedSkillEntry(environment, guestPath)?.first
                        if (managedSkill != null) {
                            runInterruptible(Dispatchers.IO) {
                                readLocalFileBoundedTextPreview(managedSkill, name, mime, maxBytes, focusLine, focusEndLine)
                            }
                        } else {
                            rt.readGuestBoundedTextPreview(
                                environment = environment,
                                path = guestPath,
                                allowedPrefix = null,
                                fallbackName = name,
                                fallbackMime = mime,
                                maxBytes = maxBytes,
                                focusLine = focusLine,
                                focusEndLine = focusEndLine,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun readOriginal(environment: String, resource: MediaResource, file: File, limit: Long): ResolvedMedia {
        originalReader?.let { reader ->
            return reader(environment, resource, file, limit)
        }
        val ctx = requireContext()
        val rt = requireRuntime()
        var (name, mime) = resolveMediaNameAndMime(resource)
        if (resource.source.startsWith("content:")) {
            val uri = Uri.parse(resource.source)
            verifyExternalContentUri(uri)
            ctx.contentResolver.getType(uri)?.takeIf { it.isNotBlank() && it != "application/octet-stream" && !it.endsWith("/*") }?.let { mime = it }
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    if (resource.name.isBlank() && !cursor.isNull(0)) name = cursor.getString(0)
                    if (!cursor.isNull(1) && cursor.getLong(1) > limit) throw IOException(tr("附件超过 ${limit / (1024 * 1024)} MiB", "Attachment exceeds ${limit / (1024 * 1024)} MiB"))
                }
            }
            if (mime == "application/octet-stream") mime = MediaSourcePolicy.mime(name)
            (ctx.contentResolver.openInputStream(uri) ?: throw IOException(tr("无法读取附件，请重新选择", "Unable to read attachment; please select it again"))).use { MediaByteReader.copy(it, file, limit) }
        } else mime = MediaByteReader.read(resource.source, resource.cwd, file, mime,
            imported = { rt.importedImageFile(environment, resource.source) },
            guest = { path, target, maximum -> rt.copyMediaFile(environment, path, target, maximum) },
            allowHttp = { false }, limit = limit,
            managedRootProtected = { rt.managedRootProtectedPath(environment, resource.source) })
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        val header = file.inputStream().use { input -> ByteArray(4096).let { bytes -> val count = input.read(bytes); bytes.copyOf(count.coerceAtLeast(0)) } }
        mime = MediaSourcePolicy.sniff(header, mime)
        chmodFile(file)
        return ResolvedMedia(fileUriOf(file), mime, name, file.length())
    }

    private fun validateImageBounds(file: File, mime: String, requireSniffable: Boolean): String {
        if (!mime.startsWith("image/") || mime == "image/svg+xml") return mime
        imageValidator?.let { validator -> return validator(file, mime) }
        if (requireSniffable) {
            val header = file.inputStream().use { input -> ByteArray(4096).let { bytes -> val count = input.read(bytes); bytes.copyOf(count.coerceAtLeast(0)) } }
            if (mime in SNIFFABLE_IMAGE_MIMES &&
                MediaSourcePolicy.sniff(header, "application/octet-stream") == "application/octet-stream") {
                throw IOException(tr("图片数据损坏", "Corrupted image data"))
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) throw IOException(tr("图片损坏或系统不支持此格式", "Corrupted image or unsupported format"))
        if (options.outWidth.toLong() * options.outHeight > 64_000_000L) throw IOException(tr("图片像素过大，请缩小后查看", "Image dimensions are too large to preview"))
        return options.outMimeType ?: mime
    }

    private fun readRemoteMeta(metaFile: File): RemoteCacheMeta? {
        if (!metaFile.isFile) return null
        return runCatching {
            val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
            val fileName = obj.optString("file").trim()
            val fetchedAtMs = obj.optLong("fetchedAtMs", Long.MIN_VALUE)
            val mimeType = obj.optString("mimeType").trim()
            if (fileName.isEmpty() ||
                !fileName.startsWith(REMOTE_FILE_PREFIX) ||
                fileName.contains('/') ||
                fileName.contains('\\') ||
                fileName.contains("..") ||
                fetchedAtMs == Long.MIN_VALUE
            ) {
                null
            } else {
                RemoteCacheMeta(fileName, fetchedAtMs, mimeType)
            }
        }.getOrNull()
    }

    private fun writeRemoteMetaAtomic(metaFile: File, meta: RemoteCacheMeta, touchAtMs: Long) {
        val parent = metaFile.parentFile ?: directory
        val tmp = File(parent, "${metaFile.name}$REMOTE_META_TMP_INFIX${UUID.randomUUID()}")
        val tmpPath = canonicalOrAbsolute(tmp)
        synchronized(stateLock) { addWritingPathLocked(tmpPath) }
        try {
            val payload = JSONObject()
                .put("file", meta.fileName)
                .put("fetchedAtMs", meta.fetchedAtMs)
                .put("mimeType", meta.mimeType)
                .toString()
            tmp.writeText(payload, Charsets.UTF_8)
            runCatching { chmodFile(tmp) }
            runCatching { tmp.setLastModified(touchAtMs) }
            if (!tmp.renameTo(metaFile)) {
                metaFile.writeText(payload, Charsets.UTF_8)
                runCatching { chmodFile(metaFile) }
                tmp.delete()
            }
            runCatching { metaFile.setLastModified(touchAtMs) }
        } catch (error: Throwable) {
            tmp.delete()
            throw error
        } finally {
            val triggerTrim = synchronized(stateLock) { removeWritingPathLocked(tmpPath) }
            if (triggerTrim) scheduleFollowUpTrim(0L)
        }
    }

    private fun addWritingPathLocked(path: String) {
        writingFiles[path] = (writingFiles[path] ?: 0) + 1
    }

    private fun removeWritingPathLocked(path: String): Boolean {
        val count = writingFiles[path] ?: 0
        val released = count <= 1
        if (released) writingFiles.remove(path) else writingFiles[path] = count - 1
        if (released && trimNeededOnWriteComplete) {
            trimNeededOnWriteComplete = false
            return true
        }
        return false
    }

    private fun isCacheEntryFresh(environment: String, effectiveSource: String, entry: CachedEntry): Boolean {
        if (!entry.file.isFile) return false
        if (effectiveSource.startsWith("data:")) return true
        if (isRemoteHttpSource(effectiveSource)) {
            return clockMs() - entry.cachedAtMs <= REMOTE_DISK_TTL_MS
        }
        val imported = runtime?.importedImageFile(environment, effectiveSource)
        if (imported != null) {
            return imported.isFile &&
                entry.sourceLength == imported.length() &&
                entry.sourceLastModified == imported.lastModified()
        }
        return clockMs() - entry.cachedAtMs <= SOFT_TTL_MS
    }

    private fun readRemoteDiskCachedMedia(effectiveSource: String, resource: MediaResource): RemoteDiskHit? {
        val metaFile = remoteCacheMetaFile(directory, effectiveSource)
        val meta = readRemoteMeta(metaFile)
        val diskFile: File
        val fetchedAtMs: Long
        val migratedFromLegacy: Boolean
        if (meta != null) {
            diskFile = File(directory, meta.fileName)
            fetchedAtMs = meta.fetchedAtMs
            migratedFromLegacy = false
        } else {
            val legacyFile = remoteCacheFile(directory, effectiveSource)
            if (!legacyFile.isFile) return null
            diskFile = legacyFile
            fetchedAtMs = legacyFile.lastModified()
            migratedFromLegacy = true
        }
        val pin = pinFile(diskFile)
        try {
            if (!diskFile.isFile) return null
            val len = diskFile.length()
            if (len <= 0L) return null
            val now = clockMs()
            if (now - fetchedAtMs > REMOTE_DISK_TTL_MS) return null
            val name = resource.name.ifBlank { MediaSourcePolicy.name(effectiveSource) }
            val fallbackMime = resource.mimeType.substringBefore(';').trim().lowercase(Locale.ROOT)
                .takeIf { it.isNotBlank() && !it.endsWith("/*") }
                ?: meta?.mimeType?.takeIf { it.isNotBlank() }
                ?: MediaSourcePolicy.mime(name)
            val header = diskFile.inputStream().use { input ->
                ByteArray(4096).let { bytes ->
                    val count = input.read(bytes)
                    bytes.copyOf(count.coerceAtLeast(0))
                }
            }
            var mime = MediaSourcePolicy.sniff(header, fallbackMime)
            mime = validateImageBounds(diskFile, mime, requireSniffable = false)
            if (migratedFromLegacy) {
                synchronized(remotePublishLock) {
                    if (!metaFile.isFile) {
                        runCatching {
                            writeRemoteMetaAtomic(metaFile, RemoteCacheMeta(diskFile.name, fetchedAtMs, mime), now)
                        }
                    }
                }
            } else {
                runCatching { metaFile.setLastModified(now) }
            }
            runCatching { diskFile.setLastModified(now) }
            val media = ResolvedMedia(
                uri = fileUriOf(diskFile),
                mimeType = mime,
                name = name,
                sizeBytes = len,
                expiresAtMs = fetchedAtMs + REMOTE_DISK_TTL_MS,
            )
            return RemoteDiskHit(diskFile, media, fetchedAtMs)
        } catch (_: Exception) {
            return null
        } finally {
            unpinPath(pin)
        }
    }

    suspend fun <T> withInspectionImage(
        environment: String,
        resource: MediaResource,
        decode: (ResolvedMedia) -> T,
    ): T = runInterruptible(Dispatchers.IO) {
        val file = File(directory, "media-${UUID.randomUUID()}")
        val pin = pinFile(file)
        try {
            val media = readOriginal(environment, resource, file, MediaSourcePolicy.MAX_BYTES)
            val mime = validateImageBounds(file, media.mimeType, requireSniffable = true)
            decode(media.copy(uri = fileUriOf(file), mimeType = mime, sizeBytes = file.length()))
        } finally {
            file.delete()
            unpinPath(pin)
        }
    }

    suspend fun resolve(environment: String, resource: MediaResource, forceRefresh: Boolean = false): ResolvedMedia {
        val effectiveSource = MediaSourcePolicy.relativeHttp(resource.source, resource.cwd)
        val isRemote = isRemoteHttpSource(effectiveSource)
        val key = resolveCacheKey(environment, resource, effectiveSource)
        if (!forceRefresh) {
            val candidate = synchronized(stateLock) { cached[key] }
            if (candidate != null) {
                val fresh = withContext(Dispatchers.IO) {
                    isCacheEntryFresh(environment, effectiveSource, candidate)
                }
                if (fresh) {
                    synchronized(stateLock) {
                        cached.touch(key, candidate)
                    }
                    val now = clockMs()
                    if (now - candidate.lastTouchedMs >= TOUCH_THROTTLE_MS) {
                        candidate.lastTouchedMs = now
                        withContext(Dispatchers.IO) {
                            runCatching { candidate.file.setLastModified(now) }
                            if (isRemote) {
                                val metaFile = remoteCacheMetaFile(directory, effectiveSource)
                                if (metaFile.isFile) runCatching { metaFile.setLastModified(now) }
                            }
                        }
                    }
                    return candidate.media
                }
                synchronized(stateLock) {
                    cached.removeIfSame(key, candidate)
                }
            }
        }
        var taskToStart: Job? = null
        val task: InFlightTask
        synchronized(stateLock) {
            val existing = inFlight[key]
            if (existing != null && (!forceRefresh || existing.forceRefresh)) {
                existing.waiters++
                task = existing
            } else {
                val created = InFlightTask(generation = ++nextGeneration, forceRefresh = forceRefresh)
                inFlight[key] = created
                if (isRemote) {
                    activeRemoteFetches[effectiveSource] = (activeRemoteFetches[effectiveSource] ?: 0) + 1
                }
                val job = resolverScope.launch(start = CoroutineStart.LAZY) {
                    if (isRemote && !forceRefresh) {
                        val diskHit = runCatching {
                            runInterruptible(Dispatchers.IO) { readRemoteDiskCachedMedia(effectiveSource, resource) }
                        }.getOrNull()
                        if (diskHit != null) {
                            val versionedDiskMedia = diskHit.media.copy(version = created.generation)
                            val resolved = synchronized(stateLock) {
                                val current = cached[key]
                                if (current != null && current.generation > created.generation && current.file.isFile) {
                                    if (inFlight[key] === created) inFlight.remove(key)
                                    current.media
                                } else {
                                    cacheResolvedEntryLocked(
                                        key, created, versionedDiskMedia, diskHit.file, diskHit.fetchedAtMs, null, null,
                                    )
                                    versionedDiskMedia
                                }
                            }
                            created.deferred.complete(resolved)
                            return@launch
                        }
                    }
                    val file = if (isRemote) {
                        remoteVersionFile(directory, effectiveSource, created.generation)
                    } else {
                        File(directory, "media-${UUID.randomUUID()}")
                    }
                    val filePath = canonicalOrAbsolute(file)
                    synchronized(stateLock) {
                        addWritingPathLocked(filePath)
                    }
                    try {
                        val fetchAction: suspend () -> Triple<ResolvedMedia, Pair<Long?, Long?>, Long> = {
                            runInterruptible(Dispatchers.IO) {
                                val importedBefore = if (isRemote || effectiveSource.startsWith("data:")) null else runtime?.importedImageFile(environment, resource.source)
                                val sourceLength = importedBefore?.length()
                                val sourceLastModified = importedBefore?.lastModified()
                                val result = readOriginal(environment, resource, file, MediaSourcePolicy.MAX_BYTES)
                                if (file.length() == 0L) throw IOException(tr("附件为空", "Attachment is empty"))
                                val validatedMime = validateImageBounds(file, result.mimeType, requireSniffable = true)
                                val finalMedia = result.copy(
                                    uri = fileUriOf(file),
                                    mimeType = validatedMime,
                                    sizeBytes = file.length(),
                                )
                                runCatching { chmodFile(file) }
                                val now = clockMs()
                                runCatching { file.setLastModified(now) }
                                Triple(finalMedia, sourceLength to sourceLastModified, now)
                            }
                        }
                        val resolvedTuple = if (isRemote) remoteFetchPermits.withPermit { fetchAction() } else fetchAction()
                        val (finalMedia, stamp, now) = resolvedTuple
                        if (isRemote) {
                            val metaFile = remoteCacheMetaFile(directory, effectiveSource)
                            val metaPath = canonicalOrAbsolute(metaFile)
                            var supersededOldFile: File? = null
                            var staleDiscardSelf = false
                            val publishedMedia = runInterruptible(Dispatchers.IO) {
                                synchronized(remotePublishLock) {
                                    val currentRemoteGen = synchronized(stateLock) {
                                        publishedRemoteGeneration[effectiveSource] ?: 0L
                                    }
                                    if (created.generation < currentRemoteGen) {
                                        staleDiscardSelf = true
                                        val newer = synchronized(stateLock) {
                                            if (inFlight[key] === created) inFlight.remove(key)
                                            cached[key]?.takeIf { it.file.isFile }?.media
                                        } ?: readRemoteDiskCachedMedia(effectiveSource, resource)?.media
                                        newer ?: finalMedia.copy(
                                            expiresAtMs = now + REMOTE_DISK_TTL_MS,
                                            version = created.generation,
                                        ).also { staleDiscardSelf = false }
                                    } else {
                                        val prevMeta = readRemoteMeta(metaFile)
                                        if (prevMeta != null && prevMeta.fileName != file.name) {
                                            supersededOldFile = File(directory, prevMeta.fileName)
                                        } else if (prevMeta == null) {
                                            val legacy = remoteCacheFile(directory, effectiveSource)
                                            if (legacy.isFile && legacy.name != file.name) {
                                                supersededOldFile = legacy
                                            }
                                        }
                                        val versionedMedia = finalMedia.copy(
                                            expiresAtMs = now + REMOTE_DISK_TTL_MS,
                                            version = created.generation,
                                        )
                                        synchronized(stateLock) { addWritingPathLocked(metaPath) }
                                        try {
                                            writeRemoteMetaAtomic(
                                                metaFile,
                                                RemoteCacheMeta(file.name, now, versionedMedia.mimeType),
                                                now,
                                            )
                                        } finally {
                                            synchronized(stateLock) { removeWritingPathLocked(metaPath) }
                                        }
                                        synchronized(stateLock) {
                                            publishedRemoteGeneration[effectiveSource] = created.generation
                                            cacheResolvedEntryLocked(key, created, versionedMedia, file, now, null, null)
                                        }
                                        versionedMedia
                                    }
                                }
                            }
                            if (staleDiscardSelf) {
                                runCatching { file.delete() }
                            } else {
                                supersededOldFile?.let { oldFile ->
                                    val oldPath = canonicalOrAbsolute(oldFile)
                                    val canDelete = !isPinned(oldFile) && synchronized(stateLock) { (writingFiles[oldPath] ?: 0) == 0 }
                                    if (canDelete) runCatching { oldFile.delete() }
                                }
                                scheduleBackgroundTrim(file)
                            }
                            created.deferred.complete(publishedMedia)
                        } else {
                            var staleDiscardSelf = false
                            val publishedMedia = synchronized(stateLock) {
                                val current = cached[key]
                                if (current != null && current.generation > created.generation && current.file.isFile) {
                                    staleDiscardSelf = true
                                    if (inFlight[key] === created) inFlight.remove(key)
                                    current.media
                                } else {
                                    cacheResolvedEntryLocked(key, created, finalMedia, file, now, stamp.first, stamp.second)
                                    finalMedia
                                }
                            }
                            if (staleDiscardSelf) {
                                runCatching { file.delete() }
                            } else {
                                scheduleBackgroundTrim(file)
                            }
                            created.deferred.complete(publishedMedia)
                        }
                    } catch (error: Throwable) {
                        file.delete()
                        synchronized(stateLock) {
                            if (inFlight[key] === created) inFlight.remove(key)
                        }
                        created.deferred.completeExceptionally(error)
                    } finally {
                        val triggerTrim = synchronized(stateLock) { removeWritingPathLocked(filePath) }
                        if (triggerTrim) scheduleFollowUpTrim(0L)
                    }
                }
                if (isRemote) {
                    job.invokeOnCompletion {
                        synchronized(stateLock) {
                            releaseActiveRemoteFetchLocked(effectiveSource)
                        }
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
            synchronized(stateLock) {
                task.waiters--
                if (task.waiters <= 0 && !task.deferred.isCompleted) {
                    if (inFlight[key] === task) inFlight.remove(key)
                    jobToCancel = task.workerJob
                }
            }
            jobToCancel?.cancel()
        }
    }
    private class HeaderPrefix(
        val bytes: ByteArray,
        val length: Int,
        val reachedEof: Boolean,
    )

    private fun readHeaderPrefix(input: InputStream, maxBytes: Int = 4096): HeaderPrefix {
        val buffer = ByteArray(maxBytes)
        var total = 0
        var eof = false
        while (total < maxBytes) {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            val count = input.read(buffer, total, maxBytes - total)
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (count < 0) {
                eof = true
                break
            }
            total += count
        }
        return HeaderPrefix(buffer, total, eof)
    }

    private fun resolveDirectLocalFile(environment: String, resource: MediaResource): File? {
        val effectiveSource = MediaSourcePolicy.relativeHttp(resource.source, resource.cwd)
        if (effectiveSource.startsWith("content:") ||
            effectiveSource.startsWith("data:") ||
            effectiveSource.startsWith("https:") ||
            effectiveSource.startsWith("http:") ||
            effectiveSource.startsWith("codex-file:") ||
            effectiveSource.startsWith("luma-error:")
        ) {
            return null
        }
        if (effectiveSource.startsWith("file:")) {
            val uri = runCatching { URI(effectiveSource.replace(" ", "%20")) }.getOrNull() ?: return null
            if (!uri.authority.isNullOrEmpty() && uri.authority != "localhost") return null
        }
        val rt = requireRuntime()
        rt.importedImageFile(environment, effectiveSource)?.let { return it }
        if (rt.managedRootProtectedPath(environment, effectiveSource) != null) return null
        val cwd = resource.cwd ?: return null
        val guestPath = runCatching { MediaSourcePolicy.guestPath(effectiveSource, cwd) }.getOrNull() ?: return null
        if (guestPath.any { it.isISOControl() }) return null
        return rt.importedImageFile(environment, guestPath)
    }

    private class DirectSaveCancellation {
        val signal = CancellationSignal()
        private val cancelled = AtomicBoolean(false)
        private val activeDescriptor = AtomicReference<Closeable?>(null)
        private val activeStream = AtomicReference<Closeable?>(null)

        val isCancelled: Boolean get() = cancelled.get()

        fun throwIfCancelled() {
            if (cancelled.get()) throw CancellationException("Save cancelled")
        }

        fun cancel() {
            if (!cancelled.compareAndSet(false, true)) return
            runCatching { signal.cancel() }
            runCatching { activeStream.getAndSet(null)?.close() }
            runCatching { activeDescriptor.getAndSet(null)?.close() }
        }

        fun registerDescriptor(descriptor: Closeable) {
            activeDescriptor.set(descriptor)
            if (cancelled.get()) {
                runCatching { activeDescriptor.getAndSet(null)?.close() }
                throw CancellationException("Save cancelled")
            }
        }

        fun clearDescriptor(descriptor: Closeable) {
            activeDescriptor.compareAndSet(descriptor, null)
        }

        fun registerStream(stream: Closeable) {
            activeStream.set(stream)
            if (cancelled.get()) {
                runCatching { activeStream.getAndSet(null)?.close() }
                throw CancellationException("Save cancelled")
            }
        }

        fun clearStream(stream: Closeable) {
            activeStream.compareAndSet(stream, null)
        }
    }

    private class CancellableInputStream(
        private val delegate: InputStream,
        private val cancellation: DirectSaveCancellation,
    ) : InputStream() {
        override fun read(): Int {
            cancellation.throwIfCancelled()
            val value = delegate.read()
            cancellation.throwIfCancelled()
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            cancellation.throwIfCancelled()
            val count = delegate.read(b, off, len)
            cancellation.throwIfCancelled()
            return count
        }

        override fun close() {
            delegate.close()
        }
    }

    private fun saveDirectStream(
        input: InputStream,
        name: String,
        fallbackMime: String,
        maxBytes: Long,
        cancellation: DirectSaveCancellation,
    ): String {
        val cancellableInput = CancellableInputStream(input, cancellation)
        val header = readHeaderPrefix(cancellableInput)
        cancellation.throwIfCancelled()
        val sniffedMime = MediaSourcePolicy.sniff(header.bytes.copyOf(header.length), fallbackMime)
        val remainder = if (header.reachedEof) {
            CancellableInputStream(ByteArrayInputStream(ByteArray(0)), cancellation)
        } else {
            cancellableInput
        }
        return MediaDownloads.save(
            resolver = requireContext().contentResolver,
            input = remainder,
            originalName = name,
            sourceMime = sniffedMime,
            headerPrefix = header.bytes,
            headerLength = header.length,
            maxBytes = maxBytes,
        )
    }

    private fun saveDirectContent(
        resource: MediaResource,
        maxBytes: Long,
        cancellation: DirectSaveCancellation,
    ): String {
        val ctx = requireContext()
        cancellation.throwIfCancelled()
        var (name, mime) = resolveMediaNameAndMime(resource)
        val uri = Uri.parse(resource.source)
        verifyExternalContentUri(uri)
        ctx.contentResolver.getType(uri)
            ?.takeIf { it.isNotBlank() && it != "application/octet-stream" && !it.endsWith("/*") }
            ?.let { mime = it }
        cancellation.throwIfCancelled()
        ctx.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
            cancellation.signal,
        )?.use { cursor ->
            cancellation.throwIfCancelled()
            if (cursor.moveToFirst()) {
                if (resource.name.isBlank() && !cursor.isNull(0)) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
                if (!cursor.isNull(1) && cursor.getLong(1) > maxBytes) {
                    throw IOException(MediaDownloads.limitMessage(maxBytes))
                }
            }
        }
        if (mime == "application/octet-stream") mime = MediaSourcePolicy.mime(name)
        cancellation.throwIfCancelled()
        val opened = ctx.contentResolver.openAssetFileDescriptor(uri, "r", cancellation.signal)
            ?: throw IOException(tr("无法读取附件，请重新选择", "Unable to read attachment; please select it again"))
        return opened.use { descriptor ->
            try {
                cancellation.registerDescriptor(descriptor)
                descriptor.createInputStream().use { stream ->
                    try {
                        cancellation.registerStream(stream)
                        saveDirectStream(stream, name, mime, maxBytes, cancellation)
                    } finally {
                        cancellation.clearStream(stream)
                    }
                }
            } finally {
                cancellation.clearDescriptor(descriptor)
            }
        }
    }

    private fun saveDirectLocalFile(
        file: File,
        resource: MediaResource,
        maxBytes: Long,
        cancellation: DirectSaveCancellation,
    ): String {
        cancellation.throwIfCancelled()
        if (!file.isFile) throw IOException(tr("原始文件已不可读", "Source file is no longer readable"))
        if (file.length() > maxBytes) throw IOException(MediaDownloads.limitMessage(maxBytes))
        val (name, mime) = resolveMediaNameAndMime(resource)
        return file.inputStream().use { stream ->
            try {
                cancellation.registerStream(stream)
                saveDirectStream(stream, name, mime, maxBytes, cancellation)
            } finally {
                cancellation.clearStream(stream)
            }
        }
    }

    suspend fun save(environment: String, resource: MediaResource): String =
        saveWithLimit(environment, resource, MediaDownloads.MAX_BYTES)

    internal suspend fun saveWithLimit(environment: String, resource: MediaResource, maxBytes: Long): String {
        val cancellation = DirectSaveCancellation()
        val ioFailure = AtomicReference<Throwable?>(null)
        return try {
            coroutineScope {
                val finished = AtomicBoolean(false)
                val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (!finished.get()) cancellation.cancel()
                    }
                }
                try {
                    runInterruptible(Dispatchers.IO) {
                        try {
                            cancellation.throwIfCancelled()
                            if (resource.source.startsWith("content:")) {
                                return@runInterruptible saveDirectContent(resource, maxBytes, cancellation)
                            }
                            resolveDirectLocalFile(environment, resource)?.let { localFile ->
                                return@runInterruptible saveDirectLocalFile(localFile, resource, maxBytes, cancellation)
                            }
                            val ctx = requireContext()
                            val exports = File(ctx.cacheDir, "session-export").apply { mkdirs() }
                            val available = exports.usableSpace.takeIf { it > 0L } ?: maxBytes
                            val budget = minOf(maxBytes, available)
                            val file = File(exports, "export-${UUID.randomUUID()}")
                            try {
                                val original = try {
                                    readOriginal(environment, resource, file, budget)
                                } catch (error: IOException) {
                                    if (isSizeLimitExceededError(error, budget)) {
                                        val msg = if (available < maxBytes) tr("可用缓存空间不足，无法保存文件", "Insufficient cache space to save file")
                                        else MediaDownloads.limitMessage(maxBytes)
                                        throw IOException(msg, error)
                                    }
                                    throw error
                                }
                                MediaDownloads.save(ctx.contentResolver, file, original.name, original.mimeType)
                            } finally { file.delete() }
                        } catch (error: Throwable) {
                            ioFailure.set(error)
                            throw error
                        }
                    }
                } finally {
                    finished.set(true)
                    watcher.cancel()
                }
            }
        } catch (error: Throwable) {
            val captured = ioFailure.get()
            if (captured != null && captured !== error) {
                for (suppressed in captured.suppressed) {
                    if (error.suppressed.none { it === suppressed }) {
                        error.addSuppressed(suppressed)
                    }
                }
            }
            if (error is CancellationException) throw error
            if ((error is IOException || error is OperationCanceledException || error is InterruptedException) && (cancellation.isCancelled || !currentCoroutineContext().isActive)) {
                throw CancellationException("Save cancelled").apply {
                    initCause(error)
                    for (suppressed in error.suppressed) addSuppressed(suppressed)
                }
            }
            throw error
        }
    }
    suspend fun open(environment: String, resource: MediaResource, chooseApp: Boolean = false) {
        val ctx = requireContext()
        var stagedDir: File? = null
        var launched = false
        try {
            val (entryDir, finalFile, mime) = openLock.withLock {
                runInterruptible(Dispatchers.IO) {
                    val directory = File(ctx.cacheDir, ExternalOpenTempStore.OPEN_DIR_NAME).apply { mkdirs() }
                    if (!directory.isDirectory) throw IOException(tr("无法创建外部打开缓存目录", "Failed to create external-open cache directory"))
                    ExternalOpenTempStore.cleanup(directory, nowMs = clockMs(), maxAgeMs = OPEN_TEMP_TTL_MS)
                    val freeBudget = (directory.usableSpace - MIN_FREE_RESERVE_BYTES).coerceAtLeast(0L)
                    if (freeBudget <= 0L) throw IOException(tr("可用缓存空间不足", "Insufficient cache space"))
                    val budget = minOf(OPEN_MAX_BYTES, freeBudget)
                    val createdDir = ExternalOpenTempStore.createEntryDirectory(directory)
                    stagedDir = createdDir
                    runCatching { Os.chmod(createdDir.absolutePath, 0x1C0) }
                    val stagingFile = File(createdDir, ".luma-open-staging-${ExternalOpenTempStore.newShortId()}")
                    val resolved = try {
                        readOriginal(environment, resource, stagingFile, budget)
                    } catch (error: IOException) {
                        if (isSizeLimitExceededError(error, budget)) {
                            val msg = if (freeBudget < OPEN_MAX_BYTES) tr("可用缓存空间不足", "Insufficient cache space") else tr("外部打开文件超过 512 MiB，请先保存到下载处理", "File exceeds 512 MiB for external open; save to Downloads first")
                            throw IOException(msg, error)
                        }
                        throw error
                    }
                    val types = android.webkit.MimeTypeMap.getSingleton()
                    val candidateName = resolved.name.ifBlank { resource.name }
                    val finalMime = if (candidateName.endsWith(".apk", true) || MediaSourcePolicy.name(resource.source).endsWith(".apk", true)) {
                        "application/vnd.android.package-archive"
                    } else {
                        resolved.mimeType
                    }
                    val safeName = ExternalOpenTempStore.sanitizeFileName(
                        rawName = candidateName,
                        fallbackSource = resource.source,
                        mimeType = finalMime,
                        mimeExtensionLookup = { m -> types.getExtensionFromMimeType(m) },
                    )
                    val destination = File(createdDir, safeName)
                    if (stagingFile != destination && !stagingFile.renameTo(destination)) {
                        throw IOException(tr("无法准备外部打开文件", "Failed to prepare file for external open"))
                    }
                    val now = clockMs()
                    runCatching { Os.chmod(destination.absolutePath, 0x180) }
                    runCatching { destination.setLastModified(now) }
                    runCatching { createdDir.setLastModified(now) }
                    ExternalOpenTempStore.cleanup(
                        baseDir = directory,
                        nowMs = now,
                        maxAgeMs = OPEN_TEMP_TTL_MS,
                        keepEntryName = createdDir.name,
                    )
                    Triple(createdDir, destination, finalMime)
                }
            }
            currentCoroutineContext().ensureActive()
            val name = finalFile.name
            val uri = Uri.Builder()
                .scheme("content")
                .authority(ctx.packageName + ".terminal-files")
                .appendPath(entryDir.name)
                .appendPath(name)
                .build()
            val intent = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            intent.clipData = ClipData.newRawUri(name, uri)
            val launchIntent = if (!chooseApp) intent else Intent.createChooser(intent, null).apply {
                clipData = intent.clipData
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try { ctx.startActivity(launchIntent) }
            catch (error: ActivityNotFoundException) { throw IOException(tr("没有可打开此文件的应用", "No app available to open this file"), error) }
            catch (error: SecurityException) { throw IOException(tr("系统未允许打开此文件：${error.message ?: "访问被拒绝"}", "System blocked opening this file: ${error.message ?: "Access denied"}"), error) }
            launched = true
            scheduleOpenCacheCleanup(AUTO_CLEAN_DELAY_MS)
        } finally {
            if (!launched) stagedDir?.deleteRecursively()
        }
    }
    private fun dispatchTrimTask(delayMs: Long?) {
        if (delayMs == null) return
        val task = Runnable { runBackgroundTrim() }
        val custom = trimTaskDispatcher
        if (custom != null) {
            val future = custom(delayMs, task)
            if (future != null) {
                synchronized(stateLock) {
                    if (trimScheduled && !trimImmediateDispatched) {
                        scheduledTrimFuture = future
                    }
                }
            }
            return
        }
        if (delayMs <= 0L) {
            cleanupExecutor.execute(task)
        } else {
            val future = cleanupExecutor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
            synchronized(stateLock) {
                if (trimScheduled && !trimImmediateDispatched) {
                    scheduledTrimFuture = future
                }
            }
        }
    }

    private fun scheduleBackgroundTrim(keep: File) {
        val keepPath = canonicalOrAbsolute(keep)
        val now = clockMs()
        var futureToCancel: ScheduledFuture<*>? = null
        val delayMs: Long? = synchronized(stateLock) {
            if (recentWriteProtectMs > 0L) {
                recentWriteProtectedUntil[keepPath] = now + recentWriteProtectMs
            }
            writesSinceLastTrim++
            if (trimScheduled) {
                if (writesSinceLastTrim >= trimBatchWrites && !trimImmediateDispatched) {
                    futureToCancel = scheduledTrimFuture
                    scheduledTrimFuture = null
                    trimImmediateDispatched = true
                    scheduledTrimDelayMs = 0L
                    0L
                } else {
                    null
                }
            } else {
                val elapsed = if (lastTrimAtMs == Long.MIN_VALUE) Long.MAX_VALUE else (now - lastTrimAtMs).coerceAtLeast(0L)
                trimScheduled = true
                if (writesSinceLastTrim >= trimBatchWrites || elapsed >= trimMinIntervalMs) {
                    trimImmediateDispatched = true
                    scheduledTrimDelayMs = 0L
                    0L
                } else {
                    val delay = (trimMinIntervalMs - elapsed).coerceAtLeast(1L)
                    trimImmediateDispatched = false
                    scheduledTrimDelayMs = delay
                    delay
                }
            }
        }
        futureToCancel?.cancel(false)
        dispatchTrimTask(delayMs)
    }

    internal fun scheduleFollowUpTrim(delayMs: Long) {
        val clamped = delayMs.coerceAtLeast(0L)
        var futureToCancel: ScheduledFuture<*>? = null
        val effectiveDelay: Long? = synchronized(stateLock) {
            if (trimScheduled) {
                if (clamped == 0L && !trimImmediateDispatched) {
                    futureToCancel = scheduledTrimFuture
                    scheduledTrimFuture = null
                    trimImmediateDispatched = true
                    scheduledTrimDelayMs = 0L
                    0L
                } else if (clamped > 0L && !trimImmediateDispatched && clamped < scheduledTrimDelayMs) {
                    futureToCancel = scheduledTrimFuture
                    scheduledTrimFuture = null
                    scheduledTrimDelayMs = clamped
                    clamped
                } else {
                    null
                }
            } else {
                trimScheduled = true
                trimImmediateDispatched = clamped == 0L
                scheduledTrimDelayMs = clamped
                clamped
            }
        }
        futureToCancel?.cancel(false)
        dispatchTrimTask(effectiveDelay)
    }

    internal fun onWatchedFileUnpinned() {
        scheduleFollowUpTrim(0L)
    }

    internal fun runBackgroundTrim() {
        synchronized(stateLock) {
            trimScheduled = false
            trimImmediateDispatched = false
            scheduledTrimFuture = null
            scheduledTrimDelayMs = Long.MAX_VALUE
            writesSinceLastTrim = 0
            lastTrimAtMs = clockMs()
        }
        runCatching { trim(keep = null, extraKeepPaths = emptySet(), scheduleFollowUp = true) }
    }

    internal fun trim(
        keep: File? = null,
        extraKeepPaths: Set<String> = emptySet(),
        scheduleFollowUp: Boolean = false,
    ) {
        val keepPath = keep?.let(::canonicalOrAbsolute)
        val now = clockMs()
        val (activeWrites, activeGrace) = synchronized(stateLock) {
            val graceIter = recentWriteProtectedUntil.entries.iterator()
            while (graceIter.hasNext()) {
                if (graceIter.next().value <= now) graceIter.remove()
            }
            writingFiles.keys.toSet() to HashMap(recentWriteProtectedUntil)
        }
        val entries = directory.listFiles().orEmpty()
        val metaFiles = mutableListOf<File>()
        val payloadFiles = mutableListOf<File>()
        for (entry in entries) {
            if (!entry.isFile) continue
            val name = entry.name
            when {
                name.contains(REMOTE_META_TMP_INFIX) -> {
                    val path = canonicalOrAbsolute(entry)
                    if (path !in activeWrites && now - entry.lastModified() > 60_000L) {
                        entry.delete()
                    }
                }
                name.endsWith(REMOTE_META_SUFFIX) -> metaFiles.add(entry)
                else -> payloadFiles.add(entry)
            }
        }
        val referencedByMeta = hashMapOf<String, Pair<File, RemoteCacheMeta>>()
        var metaBytes = 0L
        for (metaFile in metaFiles) {
            val metaPath = canonicalOrAbsolute(metaFile)
            val meta = readRemoteMeta(metaFile)
            val target = meta?.let { File(directory, it.fileName) }
            if (meta == null || target == null || !target.isFile) {
                if (metaPath !in activeWrites) {
                    synchronized(remotePublishLock) {
                        val recheck = readRemoteMeta(metaFile)
                        if (recheck == null || !File(directory, recheck.fileName).isFile) {
                            metaFile.delete()
                        }
                    }
                }
            } else {
                referencedByMeta[canonicalOrAbsolute(target)] = metaFile to meta
                metaBytes += metaFile.length()
            }
        }
        val sortedPayloads = payloadFiles.sortedBy { it.lastModified() }
        var bytes = sortedPayloads.sumOf { it.length() } + metaBytes
        val deletedPaths = hashSetOf<String>()
        var skippedForBudget = false
        var earliestGraceExpiry = Long.MAX_VALUE
        val skippedWritePaths = hashSetOf<String>()
        val skippedPinnedPaths = hashSetOf<String>()

        for (file in sortedPayloads) {
            val filePath = canonicalOrAbsolute(file)
            val metaPair = referencedByMeta[filePath]
            val isVersionedRemote = isVersionedRemoteFileName(file.name)
            val isOrphanedRemote = isVersionedRemote && metaPair == null
            val expired = when {
                metaPair != null -> now - metaPair.second.fetchedAtMs > REMOTE_DISK_TTL_MS
                isOrphanedRemote -> true
                file.name.startsWith(REMOTE_FILE_PREFIX) -> now - file.lastModified() > REMOTE_DISK_TTL_MS
                else -> now - file.lastModified() > LOCAL_DISK_TTL_MS
            }
            val overBudget = bytes > cacheBudgetBytes
            if (!overBudget && !expired) continue

            val isExplicitKeep = filePath == keepPath || filePath in extraKeepPaths
            val isWriting = filePath in activeWrites
            val graceUntil = activeGrace[filePath]?.takeIf { it > now }
            val pinned = isPinned(file)
            if (isExplicitKeep || isWriting || graceUntil != null || pinned) {
                if (overBudget) {
                    skippedForBudget = true
                    if (graceUntil != null && graceUntil < earliestGraceExpiry) {
                        earliestGraceExpiry = graceUntil
                    }
                    if (isWriting) skippedWritePaths.add(filePath)
                    if (pinned) skippedPinnedPaths.add(filePath)
                }
                continue
            }

            val size = file.length()
            if (metaPair != null) {
                val (metaFile, _) = metaPair
                val metaSize = metaFile.length()
                val deleted = synchronized(remotePublishLock) {
                    val currentMeta = readRemoteMeta(metaFile)
                    if (currentMeta != null && currentMeta.fileName == file.name) {
                        if (file.delete()) {
                            metaFile.delete()
                            true
                        } else {
                            false
                        }
                    } else if (file.delete()) {
                        true
                    } else {
                        false
                    }
                }
                if (deleted) {
                    bytes -= size
                    if (!metaFile.exists()) bytes -= metaSize
                    deletedPaths.add(filePath)
                }
            } else if (file.delete()) {
                bytes -= size
                deletedPaths.add(filePath)
            }
        }
        if (deletedPaths.isNotEmpty()) {
            synchronized(stateLock) {
                cached.removeMatching { canonicalOrAbsolute(it.file) in deletedPaths }
            }
        }
        if (scheduleFollowUp && bytes > cacheBudgetBytes && skippedForBudget) {
            if (earliestGraceExpiry < Long.MAX_VALUE) {
                scheduleFollowUpTrim((earliestGraceExpiry - now).coerceAtLeast(1L))
            }
            if (skippedWritePaths.isNotEmpty()) {
                val alreadyFinished = synchronized(stateLock) {
                    val stillWriting = skippedWritePaths.any { (writingFiles[it] ?: 0) > 0 }
                    if (stillWriting) {
                        trimNeededOnWriteComplete = true
                        false
                    } else {
                        true
                    }
                }
                if (alreadyFinished) scheduleFollowUpTrim(0L)
            }
            if (skippedPinnedPaths.isNotEmpty()) {
                val alreadyUnpinned = watchUnpinForTrim(skippedPinnedPaths, this)
                if (alreadyUnpinned) scheduleFollowUpTrim(0L)
            }
        }
    }

    companion object {
        internal const val SOFT_TTL_MS = 20_000L
        internal const val LOCAL_DISK_TTL_MS = 24L * 60L * 60L * 1000L
        internal const val REMOTE_DISK_TTL_MS = 7L * 24L * 60L * 60L * 1000L
        internal const val REMOTE_FETCH_CONCURRENCY = 4
        internal const val MEMORY_ENTRY_LIMIT = 512
        internal const val MAX_CACHED_KEY_CHARS = 4L * 1024 * 1024
        internal const val ASYNC_CLEAN_COALESCE_MS = 5_000L
        internal const val TOUCH_THROTTLE_MS = 60_000L
        internal const val TRIM_BATCH_WRITES = 16
        internal const val TRIM_MIN_INTERVAL_MS = 15_000L
        internal const val RECENT_WRITE_PROTECT_MS = 2_000L
        private val SNIFFABLE_IMAGE_MIMES = setOf("image/png", "image/jpeg", "image/gif", "image/webp", "image/bmp")
        internal const val REMOTE_FILE_PREFIX = "remote-"
        internal const val REMOTE_META_SUFFIX = ".meta"
        private const val REMOTE_META_TMP_INFIX = ".meta.tmp-"
        internal const val OPEN_MAX_BYTES = 512L * 1024 * 1024
        internal const val MIN_FREE_RESERVE_BYTES = 256L * 1024 * 1024
        internal const val OPEN_TEMP_TTL_MS = ExternalOpenTempStore.DEFAULT_TTL_MS
        internal const val FOREGROUND_CLEAN_GRACE_MS = OPEN_TEMP_TTL_MS
        internal const val AUTO_CLEAN_DELAY_MS = 3 * 60_000L
        internal const val REMOTE_FOCUS_SCAN_MAX_BYTES = 8L * 1024 * 1024

        internal fun forTest(
            directory: File,
            clockMs: () -> Long,
            cacheBudgetBytes: Long = MediaSourcePolicy.CACHE_BYTES,
            trimMinIntervalMs: Long = TRIM_MIN_INTERVAL_MS,
            trimBatchWrites: Int = TRIM_BATCH_WRITES,
            recentWriteProtectMs: Long = RECENT_WRITE_PROTECT_MS,
            originalReader: (String, MediaResource, File, Long) -> ResolvedMedia,
            imageValidator: (File, String) -> String = { _, mime -> mime },
            trimTaskDispatcher: ((Long, Runnable) -> ScheduledFuture<*>?)? = null,
        ): SessionMediaResolver = SessionMediaResolver(
            context = null,
            runtime = null,
            clockMs = clockMs,
            cacheDirectoryOverride = directory,
            cacheBudgetBytes = cacheBudgetBytes,
            trimMinIntervalMs = trimMinIntervalMs,
            trimBatchWrites = trimBatchWrites,
            recentWriteProtectMs = recentWriteProtectMs,
            originalReader = originalReader,
            imageValidator = imageValidator,
            fileUriOf = { it.toURI().toString() },
            chmodFile = {},
            trimTaskDispatcher = trimTaskDispatcher,
            initCleanup = false,
        )

        internal fun isRemoteHttpSource(source: String): Boolean =
            source.startsWith("https:", ignoreCase = true) || source.startsWith("http:", ignoreCase = true)

        private val inlineIds = WeakHashMap<String, Long>()
        private var nextInlineId = 0L

        internal fun inlineCacheId(source: String): Long? {
            if (source.length <= 512 || !source.startsWith("data:")) return null
            return synchronized(inlineIds) { inlineIds.getOrPut(source) { ++nextInlineId } }
        }

        internal fun resolveCacheKey(
            environment: String,
            resource: MediaResource,
            effectiveSource: String = MediaSourcePolicy.relativeHttp(resource.source, resource.cwd),
        ): List<String> = if (isRemoteHttpSource(effectiveSource)) {
            listOf("remote", effectiveSource)
        } else {
            val id = inlineCacheId(resource.source)
            if (id == null) listOf(environment, resource.sessionId.orEmpty(), resource.cwd.orEmpty(), resource.source)
            else listOf(environment, resource.sessionId.orEmpty(), resource.cwd.orEmpty(), "inline", id.toString())
        }

        internal fun remoteCacheFile(directory: File, normalizedUrl: String): File {
            val digest = MessageDigest.getInstance("SHA-256").digest(normalizedUrl.toByteArray(Charsets.UTF_8))
            val hex = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                hex.append("0123456789abcdef"[v ushr 4])
                hex.append("0123456789abcdef"[v and 0x0F])
            }
            return File(directory, REMOTE_FILE_PREFIX + hex.toString())
        }

        internal fun remoteCacheMetaFile(directory: File, normalizedUrl: String): File =
            File(directory, remoteCacheFile(directory, normalizedUrl).name + REMOTE_META_SUFFIX)

        private fun remoteVersionFile(directory: File, normalizedUrl: String, generation: Long): File =
            File(directory, "${remoteCacheFile(directory, normalizedUrl).name}-g$generation-${ExternalOpenTempStore.newShortId()}")

        private fun isVersionedRemoteFileName(name: String): Boolean =
            name.startsWith(REMOTE_FILE_PREFIX) &&
                !name.endsWith(REMOTE_META_SUFFIX) &&
                name.length > REMOTE_FILE_PREFIX.length + 64 &&
                name[REMOTE_FILE_PREFIX.length + 64] == '-'

        private val cleanupExecutor by lazy {
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "LumaOpenCacheCleaner").apply { isDaemon = true }
            }
        }
        private val activePinLock = Any()
        private val activePins = hashMapOf<String, Int>()
        private val unpinWatchers = hashMapOf<String, MutableList<WeakReference<SessionMediaResolver>>>()

        private fun watchUnpinForTrim(paths: Set<String>, resolver: SessionMediaResolver): Boolean {
            synchronized(activePinLock) {
                if (paths.any { (activePins[it] ?: 0) <= 0 }) return true
                for (path in paths) {
                    val list = unpinWatchers.getOrPut(path) { mutableListOf() }
                    list.removeAll { it.get() == null || it.get() === resolver }
                    list.add(WeakReference(resolver))
                }
                return false
            }
        }

        private fun canonicalOrAbsolute(file: File): String =
            runCatching { file.canonicalPath }.getOrElse { file.absolutePath }

        internal fun pinUri(uri: String): String? {
            val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
            if (parsed.scheme != "file") return null
            val path = parsed.path?.takeIf { it.isNotBlank() } ?: return null
            return pinFile(File(path))
        }

        internal fun pinFile(file: File): String {
            val key = canonicalOrAbsolute(file)
            synchronized(activePinLock) {
                activePins[key] = (activePins[key] ?: 0) + 1
            }
            return key
        }

        internal fun unpinPath(key: String?) {
            if (key == null) return
            val notifyResolvers: List<SessionMediaResolver> = synchronized(activePinLock) {
                val count = activePins[key] ?: return
                if (count <= 1) {
                    activePins.remove(key)
                    unpinWatchers.remove(key).orEmpty().mapNotNull { it.get() }
                } else {
                    activePins[key] = count - 1
                    emptyList()
                }
            }
            for (resolver in notifyResolvers) {
                resolver.onWatchedFileUnpinned()
            }
        }

        internal fun isPinned(file: File): Boolean {
            val key = canonicalOrAbsolute(file)
            return synchronized(activePinLock) { (activePins[key] ?: 0) > 0 }
        }

        internal fun readBoundedHttpTextPreview(
            source: String,
            cwd: String?,
            fallbackName: String,
            fallbackMime: String,
            maxBytes: Int = MAX_FILE_PREVIEW_BYTES,
            focusLine: Int? = null,
            focusEndLine: Int? = null,
            maxScanBytes: Long = REMOTE_FOCUS_SCAN_MAX_BYTES,
            allowHttp: (String) -> Boolean = { false },
            allowPrivateNetwork: Boolean = false,
            dns: Dns = Dns.SYSTEM,
            proxySelector: ProxySelector? = null,
            onValidatedConnect: ((InetSocketAddress) -> Unit)? = null,
        ): BoundedTextPreview = MediaByteReader.readHttpStreamWithNetworkHooks(
            reference = source,
            cwd = cwd,
            fallbackMime = fallbackMime,
            allowHttp = allowHttp,
            allowPrivateNetwork = allowPrivateNetwork,
            dns = dns,
            proxySelector = proxySelector,
            onValidatedConnect = onValidatedConnect,
        ) { response ->
            val sample = readBoundedPreviewStream(
                input = response.input,
                maxBytes = maxBytes,
                focusLine = focusLine,
                focusEndLine = focusEndLine,
                totalBytesHint = response.contentLength,
                maxScanBytes = maxScanBytes,
            )
            val sniffedMime = MediaSourcePolicy.sniff(sample.headerBytes, response.mimeType)
            BoundedTextPreview.Loaded(fallbackName, sniffedMime, sample.result)
        }
    }
}
