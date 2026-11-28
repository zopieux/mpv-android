package `is`.xyz.mpv.browser.ui

import android.util.Log
import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.local.LocalFileClient
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.KeyValueStore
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
    private val localFileClient: LocalFileClient = LocalFileClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : FolderListingSource, DirectoryItemsSource {
    override suspend fun scanFolder(location: BrowseLocation, deadlineMs: Long): FolderScanResult? {
        directoryCache.getFolder(location.pathKey)?.let { cached ->
            return FolderScanResult(
                playableFileCount = cached.count { !it.isContainer },
                childFolders = cached.mapNotNull { if (it.kind == ItemKind.FOLDER) it.childLocation else null },
            )
        }
        return runSafely(location) {
            when (location) {
                is BrowseLocation.LocalFolder -> localFileClient.scanDirectoryForCount(location)?.let { scan ->
                    FolderScanResult(scan.playableFileCount, scan.childFolderNames.map(location::child))
                }
                is BrowseLocation.SmbFolder -> {
                    val creds = credsProvider(location.server) ?: SmbCredentials.GUEST
                    smbClient.scanDirectoryForCount(location, creds)?.let { scan ->
                        FolderScanResult(scan.playableFileCount, scan.childFolderNames.map(location::child))
                    }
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
        }
    }

    override suspend fun listItems(location: BrowseLocation, deadlineMs: Long): DirectoryListResult? {
        directoryCache.getFolder(location.pathKey)?.let { return DirectoryListResult(it, truncated = false) }
        return runSafely(location) {
            when (location) {
                is BrowseLocation.LocalFolder -> {
                    val items = localFileClient.listDirectory(location)
                    directoryCache.putFolder(location.pathKey, items)
                    DirectoryListResult(items, truncated = false)
                }
                is BrowseLocation.SmbFolder -> {
                    val creds = credsProvider(location.server) ?: SmbCredentials.GUEST
                    val items = smbClient.listDirectory(location, creds)
                    directoryCache.putFolder(location.pathKey, items)
                    DirectoryListResult(items, truncated = false)
                }
                is BrowseLocation.UpnpFolder -> {
                    val bounded = upnpClient.browseBounded(location, deadlineMs, clockMs)
                    if (!bounded.truncated) directoryCache.putFolder(location.pathKey, bounded.items)
                    DirectoryListResult(bounded.items, truncated = bounded.truncated)
                }
                else -> null
            }
        }
    }

    private inline fun <T> runSafely(location: BrowseLocation, block: () -> T?): T? = try {
        block()
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.w(TAG, "Directory scan failed for ${location.pathKey}: ${t.javaClass.simpleName}: ${t.message}")
        null
    }

    companion object {
        private const val TAG = "FolderListingSource"
    }
}

class FolderCountLoader(
    private val listingSource: FolderListingSource,
    private val isThumbsIdle: () -> Boolean,
    private val awaitThumbsIdle: suspend (Long) -> Unit,
    private val isBackgroundPriorityIdle: () -> Boolean = { true },
    private val awaitBackgroundPriorityIdle: suspend (Long) -> Unit = { },
    private val store: KeyValueStore? = null,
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
    private val folderLoadIdle = IdleTracker(initiallyIdle = true)
    private val idleTracker = IdleTracker(initiallyIdle = true)
    private val visibleIdleTracker = IdleTracker(initiallyIdle = true)
    private val visiblePriorityGate = PriorityGate.fromTracker(folderLoadIdle) +
        PriorityGate.of(isThumbsIdle, awaitThumbsIdle)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val listeners = CopyOnWriteArrayList<(String, FolderCount) -> Unit>()

    init {
        store?.getAll()?.forEach { (fullKey, raw) ->
            if (!fullKey.startsWith(STORE_KEY_PREFIX)) return@forEach
            val decoded = decodeCount(raw) ?: return@forEach
            cache[fullKey.removePrefix(STORE_KEY_PREFIX)] = CacheEntry.Ready(decoded)
        }
    }

    private val queueLock = Any()
    private val pendingQueue = ArrayDeque<BrowseLocation>()
    private val backgroundQueue = ArrayDeque<BrowseLocation>()
    private var workerJob: Job? = null
    private var currentRunningPathKey: String? = null
    private var currentRunningLocation: BrowseLocation? = null
    private var currentRunningIsVisible: Boolean = false
    private var currentRunningJob: Job? = null

    val isIdle: Boolean
        get() = idleTracker.isIdle

    val isVisibleIdle: Boolean
        get() = visibleIdleTracker.isIdle

    suspend fun awaitIdle(settleMs: Long = IdleTracker.DEFAULT_SETTLE_MS) =
        idleTracker.awaitIdle(settleMs)

    suspend fun awaitVisibleIdle(settleMs: Long = IdleTracker.DEFAULT_SETTLE_MS) =
        visibleIdleTracker.awaitIdle(settleMs)

    private fun updateBusyLocked() {
        val visibleBusy = pendingQueue.isNotEmpty() || (currentRunningJob != null && currentRunningIsVisible)
        visibleIdleTracker.isIdle = !visibleBusy
        idleTracker.isIdle = !(visibleBusy || backgroundQueue.isNotEmpty() || currentRunningJob != null || workerJob?.isActive == true)
    }

    fun setFolderLoadActive(active: Boolean) {
        folderLoadIdle.isIdle = !active
    }

    fun getCached(pathKey: String): FolderCount? = (cache[pathKey] as? CacheEntry.Ready)?.count

    fun isKnownUnavailable(pathKey: String): Boolean = cache[pathKey] is CacheEntry.Unavailable

    fun addListener(listener: (pathKey: String, count: FolderCount) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (pathKey: String, count: FolderCount) -> Unit) {
        listeners -= listener
    }

    fun setBackgroundLocations(locations: List<BrowseLocation>) {
        synchronized(queueLock) {
            backgroundQueue.clear()
            for (loc in locations) {
                if (!loc.isCountableFolder) continue
                val key = loc.pathKey
                if (cache.containsKey(key)) continue
                if (currentRunningPathKey == key) continue
                if (pendingQueue.any { it.pathKey == key }) continue
                if (backgroundQueue.any { it.pathKey == key }) continue
                backgroundQueue.addLast(loc)
            }
            if (backgroundQueue.isNotEmpty()) {
                ensureWorkerLocked()
            }
            updateBusyLocked()
        }
    }

    fun request(location: BrowseLocation) {
        if (!location.isCountableFolder) return
        val pathKey = location.pathKey
        if (cache.containsKey(pathKey)) return
        var bgJobToPreempt: Job? = null
        synchronized(queueLock) {
            if (cache.containsKey(pathKey)) return
            if (currentRunningPathKey == pathKey) {
                currentRunningIsVisible = true
                updateBusyLocked()
                return
            }
            val bgIt = backgroundQueue.iterator()
            while (bgIt.hasNext()) {
                if (bgIt.next().pathKey == pathKey) bgIt.remove()
            }
            if (!pendingQueue.any { it.pathKey == pathKey }) {
                pendingQueue.addLast(location)
            }
            if (currentRunningJob != null && !currentRunningIsVisible) {
                currentRunningLocation?.let { runningLoc ->
                    if (!backgroundQueue.any { it.pathKey == runningLoc.pathKey }) {
                        backgroundQueue.addFirst(runningLoc)
                    }
                }
                bgJobToPreempt = currentRunningJob
            }
            ensureWorkerLocked()
            updateBusyLocked()
        }
        bgJobToPreempt?.cancel()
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
            if (currentRunningPathKey == pathKey && currentRunningIsVisible) {
                jobToCancel = currentRunningJob
            }
            updateBusyLocked()
        }
        jobToCancel?.cancel()
    }

    fun cancelPending() {
        val jobsToCancel = synchronized(queueLock) {
            pendingQueue.clear()
            backgroundQueue.clear()
            currentRunningPathKey = null
            currentRunningLocation = null
            currentRunningIsVisible = false
            val running = currentRunningJob
            currentRunningJob = null
            val worker = workerJob
            workerJob = null
            updateBusyLocked()
            listOfNotNull(running, worker)
        }
        jobsToCancel.forEach { it.cancel() }
    }

    fun invalidateRelated(pathKey: String) {
        if (pathKey == BrowseLocation.Root.pathKey) {
            cache.clear()
            store?.clear()
            return
        }
        val removedStoreKeys = mutableListOf<String>()
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            val k = it.next().key
            if (k == pathKey || k.startsWith("$pathKey/") || pathKey.startsWith("$k/")) {
                it.remove()
                removedStoreKeys += STORE_KEY_PREFIX + k
            }
        }
        if (removedStoreKeys.isNotEmpty()) {
            store?.removeAll(removedStoreKeys)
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
                val hasVisible = synchronized(queueLock) {
                    while (pendingQueue.isNotEmpty() && cache.containsKey(pendingQueue.first().pathKey)) {
                        pendingQueue.removeFirst()
                    }
                    pendingQueue.isNotEmpty()
                }
                if (hasVisible) {
                    visiblePriorityGate.awaitOpen(settleMs)
                } else {
                    awaitBackgroundIdle()
                }
                val next = synchronized(queueLock) {
                    while (pendingQueue.isNotEmpty() && cache.containsKey(pendingQueue.first().pathKey)) {
                        pendingQueue.removeFirst()
                    }
                    while (backgroundQueue.isNotEmpty() && cache.containsKey(backgroundQueue.first().pathKey)) {
                        backgroundQueue.removeFirst()
                    }
                    val (loc, isVisible) = when {
                        pendingQueue.isNotEmpty() -> pendingQueue.removeFirst() to true
                        backgroundQueue.isNotEmpty() -> {
                            if (!isBackgroundPriorityIdle()) {
                                null to false
                            } else {
                                backgroundQueue.removeFirst() to false
                            }
                        }
                        else -> {
                            workerJob = null
                            currentRunningPathKey = null
                            currentRunningLocation = null
                            currentRunningIsVisible = false
                            currentRunningJob = null
                            updateBusyLocked()
                            return
                        }
                    }
                    if (loc == null) {
                        null
                    } else {
                        val itemJob = Job(coroutineContext[Job])
                        currentRunningPathKey = loc.pathKey
                        currentRunningLocation = loc
                        currentRunningIsVisible = isVisible
                        currentRunningJob = itemJob
                        updateBusyLocked()
                        loc to itemJob
                    }
                } ?: continue
                val (loc, itemJob) = next
                try {
                    var cancelledItem = false
                    val counted = try {
                        withContext(itemJob) {
                            countFolder(loc)
                        }
                    } catch (ce: CancellationException) {
                        // Only swallow single-item recycle or preemption cancellation while the worker remains active.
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
                            store?.putString(STORE_KEY_PREFIX + loc.pathKey, encodeCount(counted))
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
                            currentRunningLocation = null
                            currentRunningIsVisible = false
                            updateBusyLocked()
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
                updateBusyLocked()
            }
        }
    }

    private suspend fun awaitBackgroundIdle() {
        while (true) {
            visiblePriorityGate.awaitOpen(settleMs)
            if (synchronized(queueLock) { pendingQueue.isNotEmpty() }) {
                return
            }
            awaitBackgroundPriorityIdle(settleMs)
            if (visiblePriorityGate.isOpen() &&
                (isBackgroundPriorityIdle() || synchronized(queueLock) { pendingQueue.isNotEmpty() })
            ) {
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

    private class ScanNode(
        val location: BrowseLocation,
        var directFiles: Int = 0,
        var directFolders: Int = 0,
        var truncated: Boolean = false,
        val children: MutableList<ScanNode> = mutableListOf(),
    )

    internal suspend fun countFolder(root: BrowseLocation): FolderCount? {
        val rootNode = ScanNode(root)
        val queue = ArrayDeque<Pair<ScanNode, Int>>()
        val visited = HashSet<String>()
        root.visitKey()?.let { visited += it }
        queue.addLast(rootNode to 0)

        var activeElapsedMs = 0L

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            if (!visiblePriorityGate.isOpen()) {
                visiblePriorityGate.awaitOpen(settleMs)
                currentCoroutineContext().ensureActive()
            }
            val remainingMs = maxDurationMs - activeElapsedMs
            if (remainingMs <= 0L) {
                for ((pendingNode, _) in queue) {
                    pendingNode.truncated = true
                }
                break
            }

            val (node, depth) = queue.removeFirst()
            if (depth > 0) {
                val cached = getCached(node.location.pathKey)
                if (cached != null && !cached.truncated) {
                    node.directFiles = cached.fileCount
                    node.directFolders = cached.folderCount
                    node.truncated = false
                    continue
                }
            }

            val stepStartMs = clockMs()
            val scan = listingSource.scanFolder(node.location, stepStartMs + remainingMs)
            activeElapsedMs += (clockMs() - stepStartMs).coerceAtLeast(0L)

            if (scan == null) {
                if (depth == 0) return null
                node.truncated = true
                continue
            }

            node.directFiles = scan.playableFileCount
            node.directFolders = scan.childFolders.size
            if (scan.pageTruncated) {
                node.truncated = true
            }

            if (scan.childFolders.isNotEmpty()) {
                if (depth + 1 >= maxDepth) {
                    node.truncated = true
                } else {
                    for (child in scan.childFolders) {
                        val visitKey = child.visitKey()
                        if (visitKey == null || visited.add(visitKey)) {
                            val childNode = ScanNode(child)
                            node.children += childNode
                            queue.addLast(childNode to (depth + 1))
                        }
                    }
                }
            }
        }
        val newlyCached = LinkedHashMap<String, String>()
        val result = aggregateAndCacheDescendants(rootNode, isRoot = true, newlyCached = newlyCached)
        if (newlyCached.isNotEmpty()) {
            store?.putAll(newlyCached)
        }
        return result
    }

    private fun aggregateAndCacheDescendants(
        node: ScanNode,
        isRoot: Boolean,
        newlyCached: MutableMap<String, String>,
    ): FolderCount {
        var totalFiles = node.directFiles
        var totalFolders = node.directFolders
        var truncated = node.truncated
        for (child in node.children) {
            val childCount = aggregateAndCacheDescendants(child, isRoot = false, newlyCached = newlyCached)
            totalFiles += childCount.fileCount
            totalFolders += childCount.folderCount
            if (childCount.truncated) {
                truncated = true
            }
        }
        val result = FolderCount(totalFiles, totalFolders, truncated)
        if (!isRoot && !truncated) {
            if (cache.putIfAbsent(node.location.pathKey, CacheEntry.Ready(result)) == null) {
                newlyCached[STORE_KEY_PREFIX + node.location.pathKey] = encodeCount(result)
            }
        }
        return result
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 7
        const val DEFAULT_MAX_DURATION_MS = 5_000L
        const val DEFAULT_SETTLE_MS = 250L
        private const val STORE_KEY_PREFIX = "fcount:"

        private fun encodeCount(count: FolderCount): String =
            "${count.fileCount},${count.folderCount},${if (count.truncated) 1 else 0}"

        private fun decodeCount(raw: String): FolderCount? {
            val parts = raw.split(',')
            if (parts.size != 3) return null
            val files = parts[0].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val folders = parts[1].toIntOrNull()?.takeIf { it >= 0 } ?: return null
            val truncated = when (parts[2]) {
                "1" -> true
                "0" -> false
                else -> return null
            }
            return FolderCount(files, folders, truncated)
        }
    }
}
