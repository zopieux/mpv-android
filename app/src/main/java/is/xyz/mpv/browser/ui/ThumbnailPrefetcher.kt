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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext

class ThumbnailPrefetcher(
    private val prefetchItem: suspend (ThumbnailRef?, ThumbnailRef.VideoFrame?, AtomicBoolean) -> Boolean,
    private val isAlreadyCachedOrDone: (ThumbnailRef?, ThumbnailRef.VideoFrame?) -> Boolean,
    isHigherPriorityIdle: () -> Boolean,
    awaitHigherPriorityIdle: suspend (Long) -> Unit,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class QueuedThumb(
        val primaryRef: ThumbnailRef?,
        val fallbackVideoRef: ThumbnailRef.VideoFrame?,
    )

    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val folderLoadIdle = IdleTracker(initiallyIdle = true)
    private val idleTracker = IdleTracker(initiallyIdle = true)
    private val higherPriorityGate = PriorityGate.fromTracker(folderLoadIdle) +
        PriorityGate.of(isHigherPriorityIdle, awaitHigherPriorityIdle)

    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<QueuedThumb>()
    private var currentCancelFlag: AtomicBoolean? = null
    private var workerJob: Job? = null

    val isIdle: Boolean
        get() = idleTracker.isIdle

    suspend fun awaitIdle(settleMs: Long = IdleTracker.DEFAULT_SETTLE_MS) =
        idleTracker.awaitIdle(settleMs)

    fun setFolderLoadActive(active: Boolean) {
        folderLoadIdle.isIdle = !active
    }

    fun setFolderItems(items: List<BrowseItem>) {
        val oldWorker: Job?
        synchronized(queueLock) {
            currentCancelFlag?.set(true)
            currentCancelFlag = null
            oldWorker = workerJob
            workerJob = null
            pendingQueue.clear()

            for (item in items) {
                val primary = item.thumbnail
                val fallback = item.fallbackVideoThumbnail()
                if (primary != null || fallback != null) {
                    pendingQueue.addLast(QueuedThumb(primary, fallback))
                }
            }
            if (pendingQueue.isNotEmpty()) {
                workerJob = scope.launch { runWorkerLoop() }
            }
            updateBusyLocked()
        }
        oldWorker?.cancel()
    }

    fun cancelPending() {
        val oldWorker = synchronized(queueLock) {
            currentCancelFlag?.set(true)
            currentCancelFlag = null
            pendingQueue.clear()
            val w = workerJob
            workerJob = null
            updateBusyLocked()
            w
        }
        oldWorker?.cancel()
    }

    private fun updateBusyLocked() {
        idleTracker.isIdle = !(pendingQueue.isNotEmpty() || currentCancelFlag != null || workerJob?.isActive == true)
    }

    private suspend fun runWorkerLoop() {
        try {
            if (settleMs > 0L) {
                delay(settleMs)
            }
            while (currentCoroutineContext().isActive) {
                higherPriorityGate.awaitOpen(settleMs)
                currentCoroutineContext().ensureActive()

                val next = synchronized(queueLock) {
                    var picked: QueuedThumb? = null
                    while (pendingQueue.isNotEmpty()) {
                        val candidate = pendingQueue.removeFirst()
                        if (!isAlreadyCachedOrDone(candidate.primaryRef, candidate.fallbackVideoRef)) {
                            picked = candidate
                            break
                        }
                    }
                    if (picked == null) {
                        workerJob = null
                        currentCancelFlag = null
                        updateBusyLocked()
                        return
                    }
                    val flag = AtomicBoolean(false)
                    currentCancelFlag = flag
                    updateBusyLocked()
                    picked to flag
                }

                val (entry, cancelFlag) = next
                try {
                    prefetchItem(entry.primaryRef, entry.fallbackVideoRef, cancelFlag)
                } catch (ce: CancellationException) {
                    throw ce
                } finally {
                    synchronized(queueLock) {
                        if (currentCancelFlag === cancelFlag) {
                            currentCancelFlag = null
                        }
                        updateBusyLocked()
                    }
                }
            }
        } finally {
            val selfJob = coroutineContext[Job]
            synchronized(queueLock) {
                if (workerJob === selfJob) {
                    workerJob = null
                }
                updateBusyLocked()
            }
        }
    }

    companion object {
        const val DEFAULT_SETTLE_MS = 300L
    }
}
