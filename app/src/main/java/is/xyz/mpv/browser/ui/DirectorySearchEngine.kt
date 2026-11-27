package `is`.xyz.mpv.browser.ui

import android.util.Log
import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.local.LocalFileClient
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FuzzyMatcher
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.upnp.UpnpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

data class DirectoryListResult(
    val items: List<BrowseItem>,
    val truncated: Boolean = false,
)

fun interface DirectoryItemsSource {
    suspend fun listItems(location: BrowseLocation, deadlineMs: Long): DirectoryListResult?
}

class DefaultDirectoryItemsSource(
    private val smbClient: SmbClient,
    private val upnpClient: UpnpClient,
    private val directoryCache: DirectoryCache,
    private val credsProvider: (RemoteServer) -> SmbCredentials?,
    private val localFileClient: LocalFileClient = LocalFileClient(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : DirectoryItemsSource {
    override suspend fun listItems(location: BrowseLocation, deadlineMs: Long): DirectoryListResult? {
        directoryCache.getFolder(location.pathKey)?.let { cached ->
            return DirectoryListResult(cached, truncated = false)
        }
        return try {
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
                    if (!bounded.truncated) {
                        directoryCache.putFolder(location.pathKey, bounded.items)
                    }
                    DirectoryListResult(bounded.items, truncated = bounded.truncated)
                }
                else -> null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "Recursive search scan failed for ${location.pathKey}: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    companion object {
        private const val TAG = "DirectoryItemsSource"
    }
}

data class SearchableEntry(
    val item: BrowseItem,
    val relativePath: String = "",
    val ancestorPath: List<BrowseLocation> = emptyList(),
)

data class RecursiveScanSnapshot(
    val entries: List<SearchableEntry>,
    val inProgress: Boolean,
    val truncated: Boolean,
)

class DirectorySearchEngine(
    private val itemsSource: DirectoryItemsSource,
    private val maxDepth: Int = FolderCountLoader.DEFAULT_MAX_DEPTH,
    private val maxDurationMs: Long = FolderCountLoader.DEFAULT_MAX_DURATION_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private data class QueueNode(
        val location: BrowseLocation,
        val depth: Int,
        val relativePath: String,
        val ancestorPath: List<BrowseLocation>,
    )

    fun scanSubtree(
        rootLocation: BrowseLocation,
        rootItems: List<BrowseItem>,
    ): Flow<RecursiveScanSnapshot> = flow {
        val collected = ArrayList<SearchableEntry>(rootItems.size * 2)
        for (item in rootItems) {
            collected += SearchableEntry(item = item, relativePath = "", ancestorPath = emptyList())
        }

        val queue = ArrayDeque<QueueNode>()
        val visited = HashSet<String>()
        visitKeyOf(rootLocation)?.let { visited += it }

        var truncated = false
        for (item in rootItems) {
            val childLoc = countableChildOf(item) ?: continue
            if (maxDepth <= 1) {
                truncated = true
            } else {
                val vk = visitKeyOf(childLoc)
                if (vk == null || visited.add(vk)) {
                    queue.addLast(
                        QueueNode(
                            location = childLoc,
                            depth = 1,
                            relativePath = item.name,
                            ancestorPath = listOf(childLoc),
                        ),
                    )
                }
            }
        }

        if (queue.isEmpty()) {
            emit(RecursiveScanSnapshot(collected.toList(), inProgress = false, truncated = truncated))
            return@flow
        }

        emit(RecursiveScanSnapshot(collected.toList(), inProgress = true, truncated = truncated))

        var activeElapsedMs = 0L
        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val remainingMs = maxDurationMs - activeElapsedMs
            if (remainingMs <= 0L) {
                truncated = true
                break
            }

            val node = queue.removeFirst()
            val stepStartMs = clockMs()
            val result = itemsSource.listItems(node.location, stepStartMs + remainingMs)
            activeElapsedMs += (clockMs() - stepStartMs).coerceAtLeast(0L)

            if (result == null) {
                truncated = true
                continue
            }
            if (result.truncated) {
                truncated = true
            }

            for (childItem in result.items) {
                collected += SearchableEntry(
                    item = childItem,
                    relativePath = node.relativePath,
                    ancestorPath = node.ancestorPath,
                )
                val nextLoc = countableChildOf(childItem) ?: continue
                if (node.depth + 1 >= maxDepth) {
                    truncated = true
                } else {
                    val vk = visitKeyOf(nextLoc)
                    if (vk == null || visited.add(vk)) {
                        val nextRel = "${node.relativePath} / ${childItem.name}"
                        queue.addLast(
                            QueueNode(
                                location = nextLoc,
                                depth = node.depth + 1,
                                relativePath = nextRel,
                                ancestorPath = node.ancestorPath + nextLoc,
                            ),
                        )
                    }
                }
            }

            emit(RecursiveScanSnapshot(collected.toList(), inProgress = queue.isNotEmpty(), truncated = truncated))
        }

        emit(RecursiveScanSnapshot(collected.toList(), inProgress = false, truncated = truncated))
    }.flowOn(ioDispatcher)

    private fun countableChildOf(item: BrowseItem): BrowseLocation? {
        if (item.kind != ItemKind.FOLDER) return null
        val loc = item.childLocation
        return if (loc is BrowseLocation.SmbFolder ||
            loc is BrowseLocation.UpnpFolder ||
            loc is BrowseLocation.LocalFolder
        ) loc else null
    }

    private fun visitKeyOf(loc: BrowseLocation): String? = when (loc) {
        is BrowseLocation.UpnpFolder -> "upnp:${loc.server.id}:${loc.objectId}"
        is BrowseLocation.SmbFolder -> loc.pathKey
        is BrowseLocation.LocalFolder -> loc.pathKey
        else -> null
    }

    companion object {
        fun filterAndRank(entries: List<SearchableEntry>, query: String): List<SearchableEntry> {
            if (query.isBlank()) return entries
            return entries.mapNotNull { entry ->
                val nameScore = FuzzyMatcher.score(query, entry.item.name)
                val effectiveScore = nameScore ?: if (entry.relativePath.isNotEmpty()) {
                    FuzzyMatcher.score(query, "${entry.relativePath}/${entry.item.name}")?.minus(30)
                } else {
                    null
                }
                effectiveScore?.let { entry to it }
            }.sortedByDescending { it.second }.map { it.first }
        }
    }
}
