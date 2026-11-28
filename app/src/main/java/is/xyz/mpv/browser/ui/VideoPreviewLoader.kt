package `is`.xyz.mpv.browser.ui

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.ThumbnailRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

class VideoPreviewLoader(
    private val generateFrame: suspend (ThumbnailRef.VideoFrame, AtomicBoolean) -> Boolean,
    private val isFrameCached: (ThumbnailRef.VideoFrame) -> Boolean,
    private val isFrameSuppressed: (ThumbnailRef.VideoFrame) -> Boolean = { false },
    private val isHigherPriorityIdle: () -> Boolean,
    private val awaitHigherPriorityIdle: suspend (Long) -> Unit,
    private val isFocusedPriorityIdle: () -> Boolean = isHigherPriorityIdle,
    private val awaitFocusedPriorityIdle: suspend (Long) -> Unit = awaitHigherPriorityIdle,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val focusPreemptDelayMs: Long = DEFAULT_FOCUS_PREEMPT_DELAY_MS,
    workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val callbackDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private data class QueuedVideo(
        val itemId: String,
        val frames: List<ThumbnailRef.VideoFrame>,
        val failedFractions: MutableSet<Float> = HashSet(),
    )

    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val folderLoadActive = MutableStateFlow(false)
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<QueuedVideo>()
    private var focusedItemId: String? = null
    private var currentRunningItemId: String? = null
    private var currentCancelFlag: AtomicBoolean? = null
    private var workerJob: Job? = null
    private var preemptJob: Job? = null

    fun setFolderLoadActive(active: Boolean) {
        folderLoadActive.value = active
    }

    fun addListener(listener: (itemId: String) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (itemId: String) -> Unit) {
        listeners -= listener
    }

    fun setFolderItems(items: List<BrowseItem>) {
        val jobsToCancel = mutableListOf<Job>()
        synchronized(queueLock) {
            currentCancelFlag?.set(true)
            currentCancelFlag = null
            currentRunningItemId = null
            preemptJob?.let { jobsToCancel += it }
            preemptJob = null
            workerJob?.let { jobsToCancel += it }
            workerJob = null
            pendingQueue.clear()

            for (item in items) {
                val frames = item.previewVideoThumbnails()
                if (frames.isNotEmpty()) {
                    pendingQueue.addLast(QueuedVideo(item.id, frames))
                }
            }
            focusedItemId?.let { promoteLocked(it) }
            if (pendingQueue.isNotEmpty()) {
                ensureWorkerLocked()
            }
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun prioritize(itemId: String) {
        var oldPreempt: Job? = null
        synchronized(queueLock) {
            focusedItemId = itemId
            val promoted = promoteLocked(itemId)
            val shouldPreempt = promoted && currentRunningItemId != null && currentRunningItemId != itemId
            oldPreempt = preemptJob
            preemptJob = null
            if (shouldPreempt) {
                val targetId = itemId
                preemptJob = scope.launch {
                    if (focusPreemptDelayMs > 0L) {
                        delay(focusPreemptDelayMs)
                    }
                    synchronized(queueLock) {
                        if (focusedItemId == targetId && currentRunningItemId != null && currentRunningItemId != targetId) {
                            currentCancelFlag?.set(true)
                        }
                    }
                }
            }
            if (pendingQueue.isNotEmpty()) {
                ensureWorkerLocked()
            }
        }
        oldPreempt?.cancel()
    }

    fun clearFocus() {
        val oldPreempt = synchronized(queueLock) {
            focusedItemId = null
            preemptJob.also { preemptJob = null }
        }
        oldPreempt?.cancel()
    }

    fun cancelPending() {
        val jobsToCancel = synchronized(queueLock) {
            currentCancelFlag?.set(true)
            currentCancelFlag = null
            currentRunningItemId = null
            pendingQueue.clear()
            focusedItemId = null
            val preempt = preemptJob
            preemptJob = null
            val worker = workerJob
            workerJob = null
            listOfNotNull(preempt, worker)
        }
        jobsToCancel.forEach { it.cancel() }
    }

    private fun promoteLocked(itemId: String): Boolean {
        val idx = pendingQueue.indexOfFirst { it.itemId == itemId }
        if (idx < 0) return false
        if (idx > 0) {
            val entry = pendingQueue.removeAt(idx)
            pendingQueue.addFirst(entry)
        }
        return true
    }

    private fun ensureWorkerLocked() {
        if (workerJob?.isActive == true) return
        workerJob = scope.launch { runWorkerLoop() }
    }

    private suspend fun runWorkerLoop() {
        try {
            if (settleMs > 0L) {
                delay(settleMs)
            }
            while (currentCoroutineContext().isActive) {
                val headIsFocused = synchronized(queueLock) {
                    val head = pendingQueue.firstOrNull()
                    head != null && head.itemId == focusedItemId
                }
                awaitPriorityIdle(forFocusedItem = headIsFocused)
                currentCoroutineContext().ensureActive()

                val step = synchronized(queueLock) {
                    var picked: Pair<QueuedVideo, ThumbnailRef.VideoFrame>? = null
                    while (pendingQueue.isNotEmpty()) {
                        val head = pendingQueue.first()
                        val nextFrame = head.frames.firstOrNull {
                            it.seekFraction !in head.failedFractions && !isFrameCached(it) && !isFrameSuppressed(it)
                        }
                        if (nextFrame == null) {
                            pendingQueue.removeFirst()
                            continue
                        }
                        picked = head to nextFrame
                        break
                    }
                    if (picked == null) {
                        workerJob = null
                        currentRunningItemId = null
                        currentCancelFlag = null
                        return
                    }
                    val (entry, frame) = picked
                    val flag = AtomicBoolean(false)
                    currentRunningItemId = entry.itemId
                    currentCancelFlag = flag
                    Triple(entry, frame, flag)
                }

                val (entry, frame, cancelFlag) = step
                var succeeded = false
                try {
                    succeeded = generateFrame(frame, cancelFlag)
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    synchronized(queueLock) {
                        if (!succeeded && !cancelFlag.get()) {
                            entry.failedFractions += frame.seekFraction
                        }
                        if (currentCancelFlag === cancelFlag) {
                            currentCancelFlag = null
                            currentRunningItemId = null
                        }
                        focusedItemId?.let { promoteLocked(it) }
                    }
                }
                if (succeeded && !cancelFlag.get() && coroutineContext.isActive) {
                    notifyListeners(entry.itemId)
                }
            }
        } finally {
            val selfJob = coroutineContext[Job]
            synchronized(queueLock) {
                if (workerJob === selfJob) {
                    workerJob = null
                }
            }
        }
    }

    private suspend fun awaitPriorityIdle(forFocusedItem: Boolean) {
        while (true) {
            folderLoadActive.first { !it }
            if (forFocusedItem) {
                awaitFocusedPriorityIdle(settleMs)
                if (!folderLoadActive.value && isFocusedPriorityIdle()) return
            } else {
                awaitHigherPriorityIdle(settleMs)
                val becameFocused = synchronized(queueLock) {
                    val head = pendingQueue.firstOrNull()
                    head != null && head.itemId == focusedItemId
                }
                if (!folderLoadActive.value && (isHigherPriorityIdle() || (becameFocused && isFocusedPriorityIdle()))) {
                    return
                }
            }
        }
    }

    private suspend fun notifyListeners(itemId: String) {
        if (listeners.isEmpty()) return
        withContext(callbackDispatcher) {
            for (listener in listeners) {
                listener(itemId)
            }
        }
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 350L
        const val DEFAULT_FOCUS_PREEMPT_DELAY_MS = 250L
    }
}
