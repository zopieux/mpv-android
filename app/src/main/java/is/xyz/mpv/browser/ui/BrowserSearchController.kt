package `is`.xyz.mpv.browser.ui

import android.content.Context
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class RecursiveScanPhase { SCANNING, COMPLETE, TRUNCATED }

sealed interface SearchScopeState {
    data object CurrentFolder : SearchScopeState
    data class Recursive(val locationKey: String, val phase: RecursiveScanPhase, val entries: List<SearchableEntry>) : SearchScopeState
}

sealed interface SearchState {
    data object Inactive : SearchState
    data class Active(val query: String = "", val scope: SearchScopeState = SearchScopeState.CurrentFolder) : SearchState
}

class BrowserSearchController(
    private val searchEngine: DirectorySearchEngine,
    private val coroutineScope: CoroutineScope,
    private val isHostActive: () -> Boolean,
    private val currentLocationKey: () -> String,
    private val onStateChanged: (scrollToTop: Boolean) -> Unit,
) {
    var state: SearchState = SearchState.Inactive
        private set

    private var cachedRecursive: SearchScopeState.Recursive? = null
    private var scanJob: Job? = null
    private val ancestorsByItemId = HashMap<String, List<BrowseLocation>>()

    val isActive: Boolean get() = state is SearchState.Active
    val isScanning: Boolean get() = ((state as? SearchState.Active)?.scope as? SearchScopeState.Recursive)?.phase == RecursiveScanPhase.SCANNING

    fun open() {
        if (state is SearchState.Active) return
        state = SearchState.Active()
        onStateChanged(false)
    }

    fun close() {
        if (state !is SearchState.Active) return
        stopScan()
        state = SearchState.Inactive
        onStateChanged(false)
    }

    fun updateQuery(nextQuery: String) {
        val active = state as? SearchState.Active ?: return
        if (nextQuery == active.query) return
        state = active.copy(query = nextQuery)
        onStateChanged(true)
    }

    fun toggleRecursive(location: BrowseLocation, rawItems: List<BrowseItem>) {
        val active = state as? SearchState.Active ?: return
        if (active.scope is SearchScopeState.Recursive) {
            stopScan()
            state = active.copy(scope = SearchScopeState.CurrentFolder)
            onStateChanged(true)
            return
        }

        val cached = cachedRecursive
        if (cached != null && cached.locationKey == location.pathKey && cached.phase != RecursiveScanPhase.SCANNING) {
            state = active.copy(scope = cached)
            onStateChanged(true)
            return
        }

        stopScan()
        cachedRecursive = null
        state = active.copy(scope = SearchScopeState.Recursive(location.pathKey, RecursiveScanPhase.SCANNING, rawItems.map(::SearchableEntry)))
        onStateChanged(true)

        scanJob = coroutineScope.launch {
            try {
                searchEngine.scanSubtree(location, rawItems).collect { snapshot ->
                    if (!isHostActive() || location.pathKey != currentLocationKey()) return@collect
                    val phase = when {
                        snapshot.inProgress -> RecursiveScanPhase.SCANNING
                        snapshot.truncated -> RecursiveScanPhase.TRUNCATED
                        else -> RecursiveScanPhase.COMPLETE
                    }
                    val updatedScope = SearchScopeState.Recursive(location.pathKey, phase, snapshot.entries)
                    if (!snapshot.inProgress) cachedRecursive = updatedScope
                    val cur = state as? SearchState.Active ?: return@collect
                    if (cur.scope is SearchScopeState.Recursive) {
                        state = cur.copy(scope = updatedScope)
                        onStateChanged(false)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (isHostActive() && location.pathKey == currentLocationKey()) {
                    val cur = state as? SearchState.Active
                    val curRec = cur?.scope as? SearchScopeState.Recursive
                    if (cur != null && curRec != null && curRec.phase == RecursiveScanPhase.SCANNING) {
                        state = cur.copy(scope = curRec.copy(phase = RecursiveScanPhase.COMPLETE))
                        onStateChanged(false)
                    }
                }
            }
        }
    }

    fun clearLocationCache() {
        stopScan()
        cachedRecursive = null
        ancestorsByItemId.clear()
        val active = state as? SearchState.Active
        if (active != null && active.scope is SearchScopeState.Recursive) {
            state = active.copy(scope = SearchScopeState.CurrentFolder)
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        scanJob = null
    }

    private fun stopScan() {
        cancelScan()
        if (cachedRecursive?.phase == RecursiveScanPhase.SCANNING) cachedRecursive = null
    }

    fun buildDisplayItems(favoritesAtRoot: List<BrowseItem>, sortedItems: List<BrowseItem>): List<BrowseItem> {
        ancestorsByItemId.clear()
        val active = state as? SearchState.Active ?: return favoritesAtRoot + sortedItems
        val baseEntries = when (val scope = active.scope) {
            is SearchScopeState.Recursive -> scope.entries
            SearchScopeState.CurrentFolder -> (favoritesAtRoot + sortedItems).map(::SearchableEntry)
        }
        return DirectorySearchEngine.filterAndRank(baseEntries, active.query).map { entry ->
            if (entry.ancestorPath.isNotEmpty()) ancestorsByItemId[entry.item.id] = entry.ancestorPath
            if (entry.relativePath.isNotEmpty()) entry.item.copy(subtitle = entry.relativePath) else entry.item
        }
    }

    fun ancestorsFor(itemId: String): List<BrowseLocation> = ancestorsByItemId[itemId].orEmpty()

    fun statusText(context: Context, matchCount: Int): String? {
        val active = state as? SearchState.Active ?: return null
        return when (val scope = active.scope) {
            is SearchScopeState.Recursive -> when (scope.phase) {
                RecursiveScanPhase.SCANNING -> context.getString(R.string.browser_search_scanning, matchCount)
                RecursiveScanPhase.TRUNCATED -> context.getString(R.string.browser_search_results_partial, matchCount)
                RecursiveScanPhase.COMPLETE -> context.getString(R.string.browser_search_results, matchCount)
            }
            SearchScopeState.CurrentFolder -> context.getString(R.string.browser_search_results, matchCount)
        }
    }
}
