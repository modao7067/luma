package io.github.modao7067.luma.gui.ui

import androidx.compose.ui.unit.IntSize
import io.github.modao7067.luma.gui.session.ResolvedMedia
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class MediaCardLayoutTest {
    @Test fun smallBadgesAndIconsKeepIntrinsicSizeWithoutCropping() {
        val badge = mediaImageCardLayout(136, 20)
        assertEquals(136f, badge.widthDp, 0.01f)
        assertEquals(20f, badge.heightDp, 0.01f)
        assertEquals(5f, badge.cornerDp, 0.01f)
        assertFalse(badge.crop)

        val icon = mediaImageCardLayout(48, 48)
        assertEquals(48f, icon.widthDp, 0.01f)
        assertEquals(48f, icon.heightDp, 0.01f)
        assertEquals(12f, icon.cornerDp, 0.01f)
        assertFalse(icon.crop)

        val favicon = mediaImageCardLayout(16, 16)
        assertEquals(16f, favicon.widthDp, 0.01f)
        assertEquals(16f, favicon.heightDp, 0.01f)
        assertEquals(4f, favicon.cornerDp, 0.01f)
        assertFalse(favicon.crop)
    }

    @Test fun wideBannersFitFullWidthWithoutCropping() {
        val banner = mediaImageCardLayout(800, 120)
        assertEquals(280f, banner.widthDp, 0.01f)
        assertEquals(42f, banner.heightDp, 0.01f)
        assertFalse(banner.crop)

        val strip = mediaImageCardLayout(1200, 20)
        assertEquals(280f, strip.widthDp, 0.01f)
        assertEquals(20f, strip.heightDp, 0.01f)
        assertFalse(strip.crop)
    }

    @Test fun standardPhotosAndUltraTallScreenshotsPreserveExpectedBounds() {
        val photo = mediaImageCardLayout(1200, 800)
        assertEquals(280f, photo.widthDp, 0.01f)
        assertEquals(186.67f, photo.heightDp, 0.1f)
        assertEquals(12f, photo.cornerDp, 0.01f)
        assertFalse(photo.crop)

        val portrait = mediaImageCardLayout(600, 1200)
        assertEquals(180f, portrait.widthDp, 0.01f)
        assertEquals(360f, portrait.heightDp, 0.01f)
        assertFalse(portrait.crop)

        val receipt = mediaImageCardLayout(400, 3000)
        assertEquals(144f, receipt.widthDp, 0.01f)
        assertEquals(360f, receipt.heightDp, 0.01f)
        assertTrue(receipt.crop)
    }

    @Test fun vectorDecoderScalesSmallSvgsByDisplayDensityUpToLimit() {
        assertEquals(IntSize(408, 60), decodedVectorSize(136, 20, 768, density = 3f))
        assertEquals(IntSize(768, 614), decodedVectorSize(1000, 800, 768, density = 3f))
        assertEquals(IntSize(136, 20), decodedVectorSize(136, 20, 768, density = 1f))
    }

    @Test fun remoteFrameKeysShareAcrossSessionsAndKeepDimensionCache() {
        val url = "https://cdn.example.com/pics/sample.jpg"
        val r1 = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_CARD_DIMENSION, 0)
        val r2 = mediaFrameKey("root:s2", "s2", "/w2", url, MEDIA_CARD_DIMENSION, 0)
        assertEquals(r1, r2)
        val l1 = mediaFrameKey("root:s1", "s1", "/w1", "/w1/a.png", MEDIA_CARD_DIMENSION, 0)
        val l2 = mediaFrameKey("root:s2", "s2", "/w2", "/w1/a.png", MEDIA_CARD_DIMENSION, 0)
        assertFalse(l1 == l2)
        assertTrue(BoundedMediaFrameCache.THUMBNAIL_BUDGET_BYTES >= 64 * 1024 * 1024)
        val cache = BoundedMediaFrameCache(thumbnailBudgetBytes = 1024, fullscreenBudgetBytes = 1024)
        cache.recordDimensions(r1, 800, 538)
        assertEquals(IntSize(800, 538), cache.dimensions(r2))
        assertEquals(IntSize(800, 538), cache.dimensions(r2.copy(maxDimension = MEDIA_GRID_DIMENSION)))
    }

    @Test fun inFlightCoalescerDeduplicatesConcurrentCallsAndSurvivesSingleWaiterCancel() = runBlocking {
        val coalescer = InFlightCoalescer<String, String>()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val runs = AtomicInteger(0)

        val callerA = async {
            coalescer.getOrRun(
                key = "k1",
                checkCached = { null },
                onCompleted = { _, _ -> },
                work = {
                    runs.incrementAndGet()
                    started.complete(Unit)
                    gate.await()
                    "frame-1"
                },
            )
        }
        started.await()
        val callerB = async {
            coalescer.getOrRun(
                key = "k1",
                checkCached = { null },
                onCompleted = { _, _ -> },
                work = {
                    runs.incrementAndGet()
                    "duplicate"
                },
            )
        }
        val callerC = async {
            coalescer.getOrRun(
                key = "k1",
                checkCached = { null },
                onCompleted = { _, _ -> },
                work = {
                    runs.incrementAndGet()
                    "duplicate-2"
                },
            )
        }
        callerA.cancelAndJoin()
        gate.complete(Unit)
        assertEquals(listOf("frame-1", "frame-1"), awaitAll(callerB, callerC))
        assertEquals(1, runs.get())
        assertEquals(0, coalescer.activeCount())
    }

    @Test fun inFlightCoalescerCancelsWhenAllWaitersCancelCleansUpOnErrorAndRespectsGenerationBump() = runBlocking {
        val coalescer = InFlightCoalescer<String, String>()
        val started = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val job = async {
            coalescer.getOrRun(
                key = "k-cancel",
                checkCached = { null },
                onCompleted = { _, _ -> },
                work = {
                    started.complete(Unit)
                    try {
                        CompletableDeferred<String>().await()
                    } catch (e: CancellationException) {
                        cancelled.complete(Unit)
                        throw e
                    }
                },
            )
        }
        started.await()
        job.cancelAndJoin()
        cancelled.await()
        assertEquals(0, coalescer.activeCount())

        var failed = false
        try {
            coalescer.getOrRun(
                key = "k-err",
                checkCached = { null },
                onCompleted = { _, _ -> },
                work = { error("decode boom") },
            )
        } catch (_: IllegalStateException) {
            failed = true
        }
        assertTrue(failed)
        assertEquals(0, coalescer.activeCount())
        val retried = coalescer.getOrRun(
            key = "k-err",
            checkCached = { null },
            onCompleted = { _, _ -> },
            work = { "recovered" },
        )
        assertEquals("recovered", retried)

        val genStarted = CompletableDeferred<Unit>()
        val genGate = CompletableDeferred<Unit>()
        var wasFresh = true
        val genCaller = async {
            coalescer.getOrRun(
                key = "k-gen",
                checkCached = { null },
                onCompleted = { _, fresh -> wasFresh = fresh },
                work = {
                    genStarted.complete(Unit)
                    genGate.await()
                    "stale-result"
                },
            )
        }
        genStarted.await()
        coalescer.bumpGeneration()
        genGate.complete(Unit)
        assertEquals("stale-result", genCaller.await())
        assertFalse(wasFresh)
    }

    private data class FakeFrame(val tag: String, val width: Int, val height: Int, val bytes: Int = 64)

    @Test fun remoteFrameStoreExpiresByTtlAndInvalidatesAllSizesAndPagesOnRefresh() = runBlocking {
        val dayMs = 24L * 60L * 60L * 1000L
        var now = 1_000_000L
        val invalidated = mutableListOf<String>()
        val store = BoundedFrameStore<FakeFrame>(
            thumbnailBudgetBytes = 4096,
            fullscreenBudgetBytes = 4096,
            clockMs = { now },
            onRemoteInvalidated = { invalidated.add(it) },
            frameSizeBytes = { it.bytes },
            isFrameValid = { true },
            intrinsicSizeOf = { IntSize(it.width, it.height) },
        )

        val url = "https://cdn.example.com/pics/banner.png"
        val thumbKey = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_CARD_DIMENSION, 0)
        val gridKey = mediaFrameKey("root:s2", "s2", "/w2", url, MEDIA_GRID_DIMENSION, 0)
        val page1Key = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_CARD_DIMENSION, 1)
        val fullKey = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_VIEWER_DIMENSION, 0)

        val mediaA = ResolvedMedia("file:///cache/remote-h-v1", "image/png", "banner.png", 100, expiresAtMs = now + 7 * dayMs, version = 1L)
        store.getOrDecode(thumbKey, mediaA) { FakeFrame("A-thumb", 800, 400) }
        store.getOrDecode(gridKey, mediaA) { FakeFrame("A-grid", 800, 400) }
        store.getOrDecode(page1Key, mediaA) { FakeFrame("A-page1", 800, 400) }
        store.getOrDecode(fullKey, mediaA) { FakeFrame("A-full", 800, 400) }
        assertEquals("A-thumb", store.preview(thumbKey)?.tag)
        assertEquals("A-full", store.preview(fullKey)?.tag)
        assertEquals(IntSize(800, 400), store.dimensions(thumbKey))

        val mediaB = ResolvedMedia("file:///cache/remote-h-v2", "image/png", "banner.png", 200, expiresAtMs = now + 7 * dayMs, version = 2L)
        store.getOrDecode(fullKey, mediaB, forceDecode = true) { FakeFrame("B-full", 1200, 900) }
        assertEquals("B-full", store.preview(fullKey)?.tag)
        assertNull(store.preview(thumbKey))
        assertNull(store.preview(gridKey))
        assertNull(store.preview(page1Key))
        assertEquals(IntSize(1200, 900), store.dimensions(thumbKey))
        assertEquals(listOf(url), invalidated)

        val mediaC = ResolvedMedia("file:///cache/remote-h-v3", "image/png", "banner.png", 300, expiresAtMs = now + 7 * dayMs, version = 3L)
        store.getOrDecode(thumbKey, mediaC, forceDecode = true) { FakeFrame("C-thumb", 640, 480) }
        assertEquals("C-thumb", store.preview(thumbKey)?.tag)
        assertNull(store.preview(fullKey))
        assertEquals(IntSize(640, 480), store.dimensions(fullKey))

        now += 6 * dayMs
        assertEquals("C-thumb", store.preview(thumbKey)?.tag)
        now += 2 * dayMs
        assertNull(store.preview(thumbKey))
    }

    @Test fun largeInlineGridReusesThumbnailsAcrossFullHistoryPasses() = runBlocking {
        val store = BoundedFrameStore<FakeFrame>(
            frameSizeBytes = { it.bytes },
            isFrameValid = { true },
            intrinsicSizeOf = { IntSize(it.width, it.height) },
        )
        val sources = List(120) { "data:image/jpeg;base64," + it.toString().padStart(4, '0') + "A".repeat(600_000) }
        fun key(source: String) = mediaFrameKey("root:s", "s", "/work", source, MEDIA_GRID_DIMENSION, 0)
        var decodes = 0
        for (indices in listOf(sources.indices, sources.indices.reversed(), sources.indices)) {
            for (i in indices) {
                val frameKey = key(sources[i])
                assertTrue(frameKey.source.isEmpty())
                val frame = store.preview(frameKey) ?: store.getOrDecode(frameKey, ResolvedMedia("file:///cache/$i", "image/jpeg")) {
                    decodes++
                    FakeFrame("frame-$i", 256, 256, 256 * 256 * 4)
                }
                assertEquals("frame-$i", frame.tag)
            }
            assertEquals(sources.size, decodes)
        }
        val a = key(sources.first())
        assertEquals(a, key(String(sources.first().toCharArray())))
        assertNull(store.preview(a.copy(sessionId = "other")))
        assertNull(store.preview(a.copy(maxDimension = MEDIA_VIEWER_DIMENSION)))
        assertNull(store.preview(a.copy(page = 1)))
        store.clear()
        assertNull(store.preview(a))
    }

    @Test fun dimensionCacheSkipsLargeDataUrisEnforcesCharBudgetAndClearsOnLowMemory() {
        val store = BoundedFrameStore<FakeFrame>(
            thumbnailBudgetBytes = 4096,
            fullscreenBudgetBytes = 4096,
            maxDimensionEntries = 1024,
            maxDimensionKeyChars = 200L,
            maxInlineDataDimensionChars = 512,
            frameSizeBytes = { it.bytes },
            isFrameValid = { true },
            intrinsicSizeOf = { IntSize(it.width, it.height) },
        )

        val smallUrl = mediaFrameKey("root:s1", "s1", "/w1", "https://cdn.example.com/a.png", MEDIA_CARD_DIMENSION, 0)
        store.recordDimensions(smallUrl, 320, 240)
        assertEquals(IntSize(320, 240), store.dimensions(smallUrl))
        assertTrue(store.dimensionKeyChars > 0L)

        store.clear()
        assertNull(store.dimensions(smallUrl))
        assertEquals(0, store.dimensionEntryCount)
        assertEquals(0L, store.dimensionKeyChars)

        for (i in 0 until 100) {
            val largeDataUri = "data:image/png;base64," + "$i".padStart(4, '0') + "A".repeat(4096)
            val dataKey = mediaFrameKey("root:s1", "s1", "/w1", largeDataUri, MEDIA_CARD_DIMENSION, 0)
            store.put(dataKey, "file:///tmp/d-$i", FakeFrame("d-$i", 100, 100, bytes = 64))
            assertNull(store.dimensions(dataKey))
        }
        assertEquals(0, store.dimensionEntryCount)
        assertEquals(0L, store.dimensionKeyChars)

        val inserted = mutableListOf<MediaFrameKey>()
        for (i in 0 until 10) {
            val k = mediaFrameKey("root:s1", "s1", "/w1", "https://cdn.example.com/item-${i.toString().padStart(20, '0')}.png", MEDIA_CARD_DIMENSION, 0)
            inserted.add(k)
            store.recordDimensions(k, 100 + i, 200 + i)
            assertTrue(store.dimensionKeyChars <= 200L)
        }
        assertNull(store.dimensions(inserted.first()))
        assertEquals(IntSize(109, 209), store.dimensions(inserted.last()))

        store.clear()
        assertNull(store.dimensions(inserted.last()))
        assertEquals(0, store.dimensionEntryCount)
        assertEquals(0L, store.dimensionKeyChars)
    }

    @Test fun remoteLatestIndexEvictsWithPoolAndStillBlocksStaleConcurrentDecode() = runBlocking {
        val store = BoundedFrameStore<FakeFrame>(
            thumbnailBudgetBytes = 256,
            fullscreenBudgetBytes = 256,
            frameSizeBytes = { it.bytes },
            isFrameValid = { true },
            intrinsicSizeOf = { IntSize(it.width, it.height) },
        )

        for (i in 0 until 40) {
            val url = "https://cdn.example.com/unique-$i.png"
            val key = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_CARD_DIMENSION, 0)
            val media = ResolvedMedia("file:///cache/u-$i", "image/png", "u-$i.png", 64, version = i.toLong() + 1L)
            store.getOrDecode(key, media) { FakeFrame("u-$i", 100, 100, bytes = 64) }
        }
        assertTrue(store.remoteLatestEntryCount <= 4)

        val sharedUrl = "https://cdn.example.com/shared-race.png"
        val sharedKey = mediaFrameKey("root:s1", "s1", "/w1", sharedUrl, MEDIA_CARD_DIMENSION, 0)
        val startedSlow = java.util.concurrent.CountDownLatch(1)
        val releaseSlow = java.util.concurrent.CountDownLatch(1)

        val slowJob = async(kotlinx.coroutines.Dispatchers.IO) {
            store.getOrDecode(
                sharedKey,
                ResolvedMedia("file:///cache/shared-v1", "image/png", "shared.png", 64, version = 1L),
            ) {
                startedSlow.countDown()
                releaseSlow.await(5, java.util.concurrent.TimeUnit.SECONDS)
                FakeFrame("stale-v1", 100, 100, bytes = 64)
            }
        }
        assertTrue(startedSlow.await(5, java.util.concurrent.TimeUnit.SECONDS))

        store.getOrDecode(
            sharedKey,
            ResolvedMedia("file:///cache/shared-v2", "image/png", "shared.png", 64, version = 2L),
            forceDecode = true,
        ) {
            FakeFrame("fresh-v2", 120, 120, bytes = 64)
        }
        assertEquals("fresh-v2", store.preview(sharedKey)?.tag)

        releaseSlow.countDown()
        slowJob.await()
        assertEquals("fresh-v2", store.preview(sharedKey)?.tag)

        for (i in 0 until 10) {
            val url = "https://cdn.example.com/after-$i.png"
            val key = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_CARD_DIMENSION, 0)
            val media = ResolvedMedia("file:///cache/a-$i", "image/png", "a-$i.png", 64, version = 100L + i)
            store.getOrDecode(key, media) { FakeFrame("a-$i", 100, 100, bytes = 64) }
        }
        assertNull(store.preview(sharedKey))
        assertTrue(store.remoteLatestEntryCount <= 4)
        assertEquals(store.cachedRemoteSources(), store.remoteLatestKeys())
    }

    @Test fun singleSlotPoolSerializesAddAndEvictionCallbacksAcrossConcurrentThreads() {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val enteredAddA = java.util.concurrent.CountDownLatch(1)
        val releaseAddA = java.util.concurrent.CountDownLatch(1)
        val pool = ByteBoundedLruPool<String, Int>(
            budgetBytes = 64,
            sizeOf = { _, _ -> 64 },
            onAdded = { k ->
                if (k == "K") {
                    enteredAddA.countDown()
                    assertTrue(releaseAddA.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                events.add("add:$k")
            },
            onRemoved = { k ->
                events.add("remove:$k")
            },
        )
        val threadA = Thread { pool.put("K", 1) }
        val threadBStarted = java.util.concurrent.CountDownLatch(1)
        val threadB = Thread {
            threadBStarted.countDown()
            pool.put("B", 2)
        }
        threadA.start()
        assertTrue(enteredAddA.await(5, java.util.concurrent.TimeUnit.SECONDS))
        threadB.start()
        assertTrue(threadBStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))
        Thread.sleep(30)
        assertTrue(events.isEmpty())
        releaseAddA.countDown()
        threadA.join(5000)
        threadB.join(5000)
        assertEquals(listOf("add:K", "add:B", "remove:K"), events)
    }

    @Test fun singleSlotFrameStoreRemoteIndexMatchesLiveCacheAfterConcurrentEvictions() = runBlocking {
        val store = BoundedFrameStore<FakeFrame>(
            thumbnailBudgetBytes = 64,
            fullscreenBudgetBytes = 64,
            frameSizeBytes = { it.bytes },
            isFrameValid = { true },
            intrinsicSizeOf = { IntSize(it.width, it.height) },
        )
        val workers = (0 until 8).map { worker ->
            async(kotlinx.coroutines.Dispatchers.IO) {
                for (i in 0 until 40) {
                    val url = "https://cdn.example.com/race-$worker-$i.png"
                    val key = mediaFrameKey("root:s1", "s1", "/w1", url, MEDIA_CARD_DIMENSION, 0)
                    val media = ResolvedMedia("file:///cache/r-$worker-$i", "image/png", "r.png", 64, version = (worker * 100 + i + 1).toLong())
                    store.getOrDecode(key, media) { FakeFrame("r-$worker-$i", 64, 64, bytes = 64) }
                }
            }
        }
        workers.forEach { it.await() }
        val cached = store.cachedRemoteSources()
        assertEquals(1, cached.size)
        assertEquals(cached, store.remoteLatestKeys())
    }
}
