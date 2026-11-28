package `is`.xyz.mpv.browser.ui

import `is`.xyz.mpv.browser.model.BrowseItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

class IdleTracker(initiallyIdle: Boolean = true) {
    private val state = MutableStateFlow(initiallyIdle)

    var isIdle: Boolean
        get() = state.value
        set(value) { state.value = value }

    suspend fun awaitIdle(settleMs: Long = DEFAULT_SETTLE_MS) {
        while (true) {
            state.first { it }
            if (settleMs <= 0L) return
            delay(settleMs)
            if (state.value) return
        }
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 200L
    }
}

class PriorityGate(val isOpen: () -> Boolean, private val awaitStep: suspend (Long) -> Unit) {
    suspend fun awaitOpen(settleMs: Long = IdleTracker.DEFAULT_SETTLE_MS) {
        while (true) {
            awaitStep(settleMs)
            if (isOpen()) return
        }
    }

    operator fun plus(other: PriorityGate): PriorityGate = PriorityGate(
        isOpen = { isOpen() && other.isOpen() },
        awaitStep = { ms -> awaitStep(ms); if (isOpen()) other.awaitStep(ms) },
    )

    companion object {
        fun of(isIdle: () -> Boolean, awaitIdle: suspend (Long) -> Unit): PriorityGate = PriorityGate(isIdle, awaitIdle)
        fun fromTracker(tracker: IdleTracker): PriorityGate = PriorityGate({ tracker.isIdle }, { tracker.awaitIdle(0L) })
    }
}

class BrowserWorkCoordinator(
    private val thumbnailLoader: ThumbnailLoader,
    private val thumbnailPrefetcher: ThumbnailPrefetcher,
    private val folderCountLoader: FolderCountLoader,
    private val videoPreviewLoader: VideoPreviewLoader,
) {
    fun setFolderLoadActive(active: Boolean) {
        thumbnailPrefetcher.setFolderLoadActive(active)
        folderCountLoader.setFolderLoadActive(active)
        videoPreviewLoader.setFolderLoadActive(active)
    }

    fun cancelBackgroundWork() {
        thumbnailPrefetcher.cancelPending()
        folderCountLoader.cancelPending()
        videoPreviewLoader.cancelPending()
    }

    fun cancelAllForNavigation() {
        thumbnailLoader.cancelPending()
        cancelBackgroundWork()
    }

    fun onDisplayListReady(items: List<BrowseItem>, isLoading: Boolean) {
        if (!isLoading && items.isNotEmpty()) {
            thumbnailPrefetcher.setFolderItems(items)
            folderCountLoader.setBackgroundLocations(items.mapNotNull { it.countableFolderLocation() })
            videoPreviewLoader.setFolderItems(items)
        } else {
            thumbnailPrefetcher.cancelPending()
            videoPreviewLoader.cancelPending()
        }
    }

    fun shutdown() {
        cancelBackgroundWork()
        setFolderLoadActive(false)
    }
}
