package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.ui.VideoPreviewLoader
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class VideoPreviewLoaderTest {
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
        val firstFive = generatedOrder.take(5)
        assertEquals(5, firstFive.size)
        assertTrue("Expected focused v3 to jump ahead of v1/v2, got $firstFive", firstFive.all { it.contains("/v3.mkv@") })
        loader.cancelPending()
    }
}
