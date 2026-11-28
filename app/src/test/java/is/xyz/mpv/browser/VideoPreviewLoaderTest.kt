package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.cache.VideoDurationCache
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.ui.FolderCountLoader
import `is`.xyz.mpv.browser.ui.FolderListingSource
import `is`.xyz.mpv.browser.ui.FolderScanResult
import `is`.xyz.mpv.browser.ui.GeneratedVideoThumb
import `is`.xyz.mpv.browser.ui.ThumbnailFetcher
import `is`.xyz.mpv.browser.ui.ThumbnailLoader
import `is`.xyz.mpv.browser.ui.ThumbnailPrefetcher
import `is`.xyz.mpv.browser.ui.VideoPreviewLoader
import `is`.xyz.mpv.browser.ui.VideoThumbnailGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoPreviewLoaderTest {
    @get:Rule
    val tmp = TemporaryFolder()
    private fun videoItem(id: String): BrowseItem = BrowseItem(
        id = id,
        name = "$id.mkv",
        kind = ItemKind.VIDEO,
        playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/$id.mkv", "$id.mkv"),
    )

    @Test
    fun queuesFiveFramesPerVideoAndWaitsForHigherPriorityIdle() = runBlocking {
        val higherPriorityIdle = MutableStateFlow(false)
        val cached = ConcurrentHashMap.newKeySet<String>()
        val generated = Collections.synchronizedList(mutableListOf<String>())
        val allDone = CompletableDeferred<Unit>()

        fun keyOf(ref: ThumbnailRef.VideoFrame): String {
            val url = (ref.target as PlaybackTarget.DirectUrl).url
            return "$url@${(ref.seekFraction * 100f).toInt()}"
        }

        // Pre-cache the default 0.10f frame for v1 (as if primary thumb already generated it).
        val v1 = videoItem("v1")
        val v2 = videoItem("v2")
        val audio = BrowseItem(id = "a1", name = "song.flac", kind = ItemKind.AUDIO)
        cached.add(keyOf(v1.previewVideoThumbnails().first()))

        val loader = VideoPreviewLoader(
            generateFrame = { ref, _ ->
                val k = keyOf(ref)
                cached.add(k)
                generated.add(k)
                if (generated.size == 9) {
                    allDone.complete(Unit)
                }
                true
            },
            isFrameCached = { keyOf(it) in cached },
            isHigherPriorityIdle = { higherPriorityIdle.value },
            awaitHigherPriorityIdle = { higherPriorityIdle.first { it } },
            settleMs = 0L,
            focusPreemptDelayMs = 0L,
            workerDispatcher = Dispatchers.Default,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        loader.setFolderItems(listOf(v1, audio, v2))
        delay(80L)
        assertEquals("Preview loader must not run while higher priority work is active", 0, generated.size)

        higherPriorityIdle.value = true
        withTimeout(3_000L) { allDone.await() }

        // v1 needed 4 remaining frames (0.10 was already cached), v2 needed all 5, audio needed 0.
        assertEquals(9, generated.size)
        assertEquals(4, generated.count { it.contains("/v1.mkv@") })
        assertEquals(5, generated.count { it.contains("/v2.mkv@") })
        loader.cancelPending()
    }

    @Test
    fun focusedItemJumpsPriorityQueueAndPreemptsBackgroundItem() = runBlocking {
        val cached = ConcurrentHashMap.newKeySet<String>()
        val generatedOrder = Collections.synchronizedList(mutableListOf<String>())
        val v1Started = CompletableDeferred<Unit>()
        val v3AllDone = CompletableDeferred<Unit>()

        fun keyOf(ref: ThumbnailRef.VideoFrame): String {
            val url = (ref.target as PlaybackTarget.DirectUrl).url
            return "$url@${(ref.seekFraction * 100f).toInt()}"
        }

        val loader = VideoPreviewLoader(
            generateFrame = { ref, cancelFlag ->
                val url = (ref.target as PlaybackTarget.DirectUrl).url
                if (url.endsWith("/v1.mkv") && !v1Started.isCompleted) {
                    v1Started.complete(Unit)
                    var waited = 0
                    while (!cancelFlag.get() && waited < 200) {
                        delay(10L)
                        waited++
                    }
                    if (cancelFlag.get()) return@VideoPreviewLoader false
                }
                val k = keyOf(ref)
                cached.add(k)
                generatedOrder.add(k)
                if (generatedOrder.count { it.contains("/v3.mkv@") } == 5) {
                    v3AllDone.complete(Unit)
                }
                true
            },
            isFrameCached = { keyOf(it) in cached },
            isHigherPriorityIdle = { true },
            awaitHigherPriorityIdle = { },
            settleMs = 0L,
            focusPreemptDelayMs = 20L,
            workerDispatcher = Dispatchers.Default,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        loader.setFolderItems(listOf(videoItem("v1"), videoItem("v2"), videoItem("v3")))
        withTimeout(2_000L) { v1Started.await() }

        // Focus jumps to v3 while v1 is in-flight.
        loader.prioritize("v3")
        withTimeout(3_000L) { v3AllDone.await() }

        // The first 5 completed frames must all belong to focused item v3.
        val firstFive = synchronized(generatedOrder) { generatedOrder.take(5) }
        assertEquals(5, firstFive.size)
        assertTrue("Expected focused v3 to jump ahead of v1/v2, got $firstFive", firstFive.all { it.contains("/v3.mkv@") })
        loader.cancelPending()
    }

    @Test
    fun backgroundPrefetcherAndFolderCountsRunWhenIdleAfterVisibleItems() = runBlocking {
        val srv = RemoteServer("s1", "NAS", Protocol.SMB, "127.0.0.1", 445)
        val root = BrowseLocation.SmbFolder(srv, "Share", "", "Share")
        val bgFolder = root.child("Offscreen")
        val visFolder = root.child("Visible")

        val order = Collections.synchronizedList(mutableListOf<String>())
        val bgDone = CompletableDeferred<Unit>()

        val countLoader = FolderCountLoader(
            listingSource = FolderListingSource { loc, _ ->
                order.add("count:${loc.label}")
                if (loc.pathKey == bgFolder.pathKey) bgDone.complete(Unit)
                FolderScanResult(1, emptyList())
            },
            isThumbsIdle = { true },
            awaitThumbsIdle = { },
            settleMs = 0L,
            workerDispatcher = Dispatchers.Default,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        countLoader.setBackgroundLocations(listOf(bgFolder))
        countLoader.request(visFolder)
        withTimeout(3_000L) { bgDone.await() }
        assertEquals(listOf("count:Visible", "count:Offscreen"), synchronized(order) { order.toList() })
        countLoader.cancelPending()

        val idle = MutableStateFlow(false)
        val prefetched = Collections.synchronizedList(mutableListOf<String>())
        val prefetchDone = CompletableDeferred<Unit>()
        val prefetcher = ThumbnailPrefetcher(
            prefetchItem = { _, fallback, _ ->
                val url = (fallback?.target as? PlaybackTarget.DirectUrl)?.url.orEmpty()
                prefetched.add(url)
                if (prefetched.size == 2) prefetchDone.complete(Unit)
                true
            },
            isAlreadyCachedOrDone = { _, _ -> false },
            isHigherPriorityIdle = { idle.value },
            awaitHigherPriorityIdle = { idle.first { it } },
            settleMs = 0L,
            workerDispatcher = Dispatchers.Default,
        )
        prefetcher.setFolderItems(listOf(videoItem("off1"), videoItem("off2")))
        delay(60L)
        assertEquals(0, prefetched.size)
        idle.value = true
        withTimeout(3_000L) { prefetchDone.await() }
        assertEquals(2, prefetched.size)
        prefetcher.cancelPending()
    }

    @Test
    fun videoDurationCacheFormatsHhMmRoundingSubMinuteUpAndPersists() = runBlocking {
        assertEquals("", VideoDurationCache.formatDuration(0))
        assertEquals("00:01", VideoDurationCache.formatDuration(1))
        assertEquals("00:01", VideoDurationCache.formatDuration(59))
        assertEquals("00:01", VideoDurationCache.formatDuration(60))
        assertEquals("00:02", VideoDurationCache.formatDuration(90))
        assertEquals("01:00", VideoDurationCache.formatDuration(3600))
        assertEquals("02:15", VideoDurationCache.formatDuration(2 * 3600 + 15 * 60))

        val kv = InMemoryKeyValueStore()
        val cache = VideoDurationCache(kv, callbackDispatcher = Dispatchers.Unconfined)
        val target = PlaybackTarget.LocalFile("/storage/emulated/0/a.mkv", "a.mkv", sizeBytes = 42L)
        cache.put(target, 5400)
        assertEquals(5400, VideoDurationCache(kv, callbackDispatcher = Dispatchers.Unconfined).get(target))

        cache.removeTargets(listOf(target))
        assertEquals(null, VideoDurationCache(kv, callbackDispatcher = Dispatchers.Unconfined).get(target))
    }

    @Test
    fun backfillsMissingDurationForPreCachedThumbsWithoutRecomputingUnavailableOnes() = runBlocking {
        val kv = InMemoryKeyValueStore()
        val durationCache = VideoDurationCache(kv, callbackDispatcher = Dispatchers.Unconfined)
        val genCalls = AtomicInteger(0)
        val generator = object : VideoThumbnailGenerator {
            override suspend fun generateJpeg(
                target: PlaybackTarget,
                maxWidth: Int,
                maxHeight: Int,
                cancelFlag: AtomicBoolean,
            ): ByteArray? = "JPEG".toByteArray()

            override suspend fun generate(
                target: PlaybackTarget,
                maxWidth: Int,
                maxHeight: Int,
                seekFraction: Float,
                cancelFlag: AtomicBoolean,
            ): GeneratedVideoThumb {
                genCalls.incrementAndGet()
                val dur = if ((target as PlaybackTarget.DirectUrl).url.endsWith("has_dur.mkv")) 3720 else null
                return GeneratedVideoThumb("JPEG-NEW".toByteArray(), dur)
            }
        }
        val fetcher = ThumbnailFetcher(SmbClient()) { null }
        val loader = ThumbnailLoader(
            fetcher = fetcher,
            diskCacheDir = tmp.newFolder("backfill"),
            videoGenerator = generator,
            videoDurationCache = durationCache,
        )

        val withDur = videoItem("has_dur")
        val noDur = videoItem("no_dur")
        val refWithDur = withDur.fallbackVideoThumbnail()!!
        val refNoDur = noDur.fallbackVideoThumbnail()!!

        // Simulate legacy thumbs already present on disk before duration caching existed.
        loader.diskCache.put(fetcher.cacheKey(refWithDur), "OLD-JPEG".toByteArray())
        loader.diskCache.put(fetcher.cacheKey(refNoDur), "OLD-JPEG".toByteArray())

        assertFalse(loader.isPrimaryOrFallbackCachedOrExhausted(null, refWithDur))
        assertFalse(loader.isPrimaryOrFallbackCachedOrExhausted(null, refNoDur))

        loader.prefetchToDisk(null, refWithDur, AtomicBoolean(false))
        loader.prefetchToDisk(null, refNoDur, AtomicBoolean(false))
        assertEquals(2, genCalls.get())
        assertEquals(3720, durationCache.get(refWithDur.target))
        assertEquals(null, durationCache.get(refNoDur.target))
        assertTrue(durationCache.hasRecord(refNoDur.target))

        // Both are now marked done (positive or known-unavailable) and won't be recomputed.
        assertTrue(loader.isPrimaryOrFallbackCachedOrExhausted(null, refWithDur))
        assertTrue(loader.isPrimaryOrFallbackCachedOrExhausted(null, refNoDur))
        loader.prefetchToDisk(null, refWithDur, AtomicBoolean(false))
        loader.prefetchToDisk(null, refNoDur, AtomicBoolean(false))
        assertEquals(2, genCalls.get())
    }
}
