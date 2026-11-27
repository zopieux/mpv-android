package `is`.xyz.mpv.browser.ui

import android.util.Log
import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.upnp.UpnpClient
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.coroutineContext

data class FolderScanResult(
    val playableFileCount: Int,
    val childFolders: List<BrowseLocation>,
    val pageTruncated: Boolean = false,
)

fun interface FolderListingSource {
    suspend fun scanFolder(location: BrowseLocation, deadlineMs: Long): FolderScanResult?
}

class DefaultFolderListingSource(
    private val smbClient: SmbClient,
    private val upnpClient: UpnpClient,
    private val directoryCache: DirectoryCache,
    private val credsProvider: (RemoteServer) -> SmbCredentials?,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : FolderListingSource {
    override suspend fun scanFolder(location: BrowseLocation, deadlineMs: Long): FolderScanResult? {
        directoryCache.getFolder(location.pathKey)?.let { cached ->
            return FolderScanResult(
                playableFileCount = cached.count { !it.isContainer },
                childFolders = cached.mapNotNull { if (it.kind == ItemKind.FOLDER) it.childLocation else null },
            )
        }
        return try {
            when (location) {
                is BrowseLocation.SmbFolder -> {
                    val creds = credsProvider(location.server) ?: SmbCredentials.GUEST
                    val scan = smbClient.scanDirectoryForCount(location, creds) ?: return null
                    FolderScanResult(
                        playableFileCount = scan.playableFileCount,
                        childFolders = scan.childFolderNames.map { location.child(it) },
                    )
                }
                is BrowseLocation.UpnpFolder -> {
                    val bounded = upnpClient.browseBounded(location, deadlineMs, clockMs)
                    FolderScanResult(
                        playableFileCount = bounded.items.count { !it.isContainer },
                        childFolders = bounded.items.mapNotNull { if (it.kind == ItemKind.FOLDER) it.childLocation else null },
                        pageTruncated = bounded.truncated,
                    )
                }
                else -> null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Folder scan failed for ${location.pathKey}: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    companion object {
        private const val TAG = "FolderListingSource"
    }
}

class FolderCountLoader(
    private val listingSource: FolderListingSource,
    private val isThumbsIdle: () -> Boolean,
    private val awaitThumbsIdle: suspend (Long) -> Unit,
    private val maxDepth: Int = DEFAULT_MAX_DEPTH,
    private val maxDurationMs: Long = DEFAULT_MAX_DURATION_MS,
    private val settleMs: Long = DEFAULT_SETTLE_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val workerDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val callbackDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private sealed class CacheEntry {
        data class Ready(val count: FolderCount) : CacheEntry()
        data object Unavailable : CacheEntry()
    }

    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val folderLoadActive = MutableStateFlow(false)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val listeners = CopyOnWriteArrayList<(String, FolderCount) -> Unit>()

    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<BrowseLocation>()
    private var workerJob: Job? = null
    private var currentRunningPathKey: String? = null
    private var currentRunningJob: Job? = null

    fun setFolderLoadActive(active: Boolean) {
        folderLoadActive.value = active
    }

    fun getCached(pathKey: String): FolderCount? = (cache[pathKey] as? CacheEntry.Ready)?.count

    fun isKnownUnavailable(pathKey: String): Boolean = cache[pathKey] is CacheEntry.Unavailable

    fun addListener(listener: (pathKey: String, count: FolderCount) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (pathKey: String, count: FolderCount) -> Unit) {
        listeners -= listener
    }

    fun request(location: BrowseLocation) {
        if (location !is BrowseLocation.SmbFolder && location !is BrowseLocation.UpnpFolder) return
        val pathKey = location.pathKey
        if (cache.containsKey(pathKey)) return
        synchronized(queueLock) {
            if (cache.containsKey(pathKey)) return
            if (currentRunningPathKey == pathKey) return
            if (pendingQueue.any { it.pathKey == pathKey }) return
            pendingQueue.addLast(location)
            ensureWorkerLocked()
        }
    }

    fun cancelLocation(pathKey: String) {
        var jobToCancel: Job? = null
        synchronized(queueLock) {
            val it = pendingQueue.iterator()
            while (it.hasNext()) {
                if (it.next().pathKey == pathKey) {
                    it.remove()
                }
            }
            if (currentRunningPathKey == pathKey) {
                jobToCancel = currentRunningJob
            }
        }
        jobToCancel?.cancel()
    }

    fun cancelPending() {
        val jobsToCancel = synchronized(queueLock) {
            pendingQueue.clear()
            currentRunningPathKey = null
            val running = currentRunningJob
            currentRunningJob = null
            val worker = workerJob
            workerJob = null
            listOfNotNull(running, worker)
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun invalidateRelated(pathKey: String) {
        if (pathKey == BrowseLocation.Root.pathKey) {
            cache.clear()
            return
        }
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            val k = it.next().key
            if (k == pathKey || k.startsWith("$pathKey/") || pathKey.startsWith("$k/")) {
                it.remove()
            }
        }
    }

    private fun ensureWorkerLocked() {
        if (workerJob?.isActive == true) return
        val started = scope.launch { runWorkerLoop() }
        workerJob = started
    }

    private suspend fun runWorkerLoop() {
        try {
            if (settleMs > 0L) {
                delay(settleMs)
            }
            while (currentCoroutineContext().isActive) {
                awaitPriorityIdle()
                val next = synchronized(queueLock) {
                    while (pendingQueue.isNotEmpty() && cache.containsKey(pendingQueue.first().pathKey)) {
                        pendingQueue.removeFirst()
                    }
                    if (pendingQueue.isEmpty()) {
                        workerJob = null
                        currentRunningPathKey = null
                        currentRunningJob = null
                        return
                    }
                    val loc = pendingQueue.removeFirst()
                    val itemJob = Job(coroutineContext[Job])
                    currentRunningPathKey = loc.pathKey
                    currentRunningJob = itemJob
                    loc to itemJob
                }
                val (loc, itemJob) = next
                try {
                    var cancelledItem = false
                    val counted = try {
                        withContext(itemJob) {
                            countFolder(loc)
                        }
                    } catch (ce: CancellationException) {
                        // Only swallow single-item recycle cancellation while the worker itself remains active.
                        if (itemJob.isCancelled && coroutineContext.isActive) {
                            cancelledItem = true
                            null
                        } else {
                            throw ce
                        }
                    } finally {
                        itemJob.complete()
                    }
                    if (!cancelledItem && coroutineContext.isActive) {
                        if (counted != null) {
                            cache[loc.pathKey] = CacheEntry.Ready(counted)
                            notifyListeners(loc.pathKey, counted)
                        } else {
                            cache[loc.pathKey] = CacheEntry.Unavailable
                        }
                    }
                } finally {
                    synchronized(queueLock) {
                        if (currentRunningJob === itemJob) {
                            currentRunningJob = null
                            currentRunningPathKey = null
                        }
                    }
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

    private suspend fun awaitPriorityIdle() {
        while (true) {
            folderLoadActive.first { !it }
            awaitThumbsIdle(settleMs)
            if (!folderLoadActive.value && isThumbsIdle()) {
                return
            }
        }
    }

    private suspend fun notifyListeners(pathKey: String, count: FolderCount) {
        if (listeners.isEmpty()) return
        withContext(callbackDispatcher) {
            for (listener in listeners) {
                listener(pathKey, count)
            }
        }
    }

    internal suspend fun countFolder(root: BrowseLocation): FolderCount? {
        val queue = ArrayDeque<Pair<BrowseLocation, Int>>()
        val visited = HashSet<String>()
        visitKeyOf(root)?.let { visited += it }
        queue.addLast(root to 0)

        var totalFiles = 0
        var totalFolders = 0
        var truncated = false
        var activeElapsedMs = 0L

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if (folderLoadActive.value || !isThumbsIdle()) {
                awaitPriorityIdle()
                currentCoroutineContext().ensureActive()
            }
            val remainingMs = maxDurationMs - activeElapsedMs
            if (remainingMs <= 0L) {
                truncated = true
                break
            }

            val (loc, depth) = queue.removeFirst()
            val stepStartMs = clockMs()
            val scan = listingSource.scanFolder(loc, stepStartMs + remainingMs)
            activeElapsedMs += (clockMs() - stepStartMs).coerceAtLeast(0L)

            if (scan == null) {
                if (depth == 0) return null
                truncated = true
                continue
            }

            totalFiles += scan.playableFileCount
            totalFolders += scan.childFolders.size
            if (scan.pageTruncated) {
                truncated = true
            }

            if (scan.childFolders.isNotEmpty()) {
                if (depth + 1 >= maxDepth) {
                    truncated = true
                } else {
                    for (child in scan.childFolders) {
                        val visitKey = visitKeyOf(child)
                        if (visitKey == null || visited.add(visitKey)) {
                            queue.addLast(child to (depth + 1))
                        }
                    }
                }
            }
        }
        return FolderCount(totalFiles, totalFolders, truncated)
    }

    private fun visitKeyOf(loc: BrowseLocation): String? = when (loc) {
        is BrowseLocation.UpnpFolder -> "upnp:${loc.server.id}:${loc.objectId}"
        is BrowseLocation.SmbFolder -> loc.pathKey
        else -> null
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 7
        const val DEFAULT_MAX_DURATION_MS = 5_000L
        const val DEFAULT_SETTLE_MS = 250L
    }
}
