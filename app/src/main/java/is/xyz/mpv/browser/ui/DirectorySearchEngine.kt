package `is`.xyz.mpv.browser.ui

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FuzzyMatcher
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

typealias DefaultDirectoryItemsSource = DefaultFolderListingSource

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
        rootLocation.visitKey()?.let { visited += it }

        var truncated = false
        for (item in rootItems) {
            val childLoc = item.countableFolderLocation() ?: continue
            if (maxDepth <= 1) {
                truncated = true
            } else {
                val vk = childLoc.visitKey()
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
                val nextLoc = childItem.countableFolderLocation() ?: continue
                if (node.depth + 1 >= maxDepth) {
                    truncated = true
                } else {
                    val vk = nextLoc.visitKey()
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

    companion object {
        private const val RELATIVE_PATH_MATCH_PENALTY = 30

        fun filterAndRank(entries: List<SearchableEntry>, query: String): List<SearchableEntry> {
            if (query.isBlank()) return entries
            return entries.mapNotNull { entry ->
                val nameScore = FuzzyMatcher.score(query, entry.item.name)
                val effectiveScore = nameScore ?: if (entry.relativePath.isNotEmpty()) {
                    FuzzyMatcher.score(query, "${entry.relativePath}/${entry.item.name}")
                        ?.minus(RELATIVE_PATH_MATCH_PENALTY)
                } else {
                    null
                }
                effectiveScore?.let { entry to it }
            }.sortedByDescending { it.second }.map { it.first }
        }
    }
}
