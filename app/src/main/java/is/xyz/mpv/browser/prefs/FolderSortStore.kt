package `is`.xyz.mpv.browser.prefs

import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec

data class SavedSortEntry(
    val pathKey: String,
    val displayPath: String,
    val spec: SortSpec,
)

data class ResolvedSort(
    val spec: SortSpec,
    val ownerPathKey: String?,
    val inherited: Boolean,
)

class FolderSortStore(
    private val store: KeyValueStore,
) {
    fun resolveSort(breadcrumb: List<BrowseLocation>): ResolvedSort {
        for (i in breadcrumb.lastIndex downTo 0) {
            val loc = breadcrumb[i]
            val entry = readEntry(loc.pathKey) ?: continue
            return ResolvedSort(
                spec = entry.spec,
                ownerPathKey = loc.pathKey,
                inherited = i < breadcrumb.lastIndex,
            )
        }
        return ResolvedSort(SortSpec.DEFAULT, ownerPathKey = null, inherited = false)
    }

    fun setSort(location: BrowseLocation, displayPath: String, spec: SortSpec) {
        val encoded = KvMapCodec.encode(
            mapOf(
                "pathKey" to location.pathKey,
                "displayPath" to displayPath,
                "field" to spec.field.name,
                "order" to spec.order.name,
            ),
        )
        store.putString(KEY_PREFIX + location.pathKey, encoded)
    }

    fun listEntries(): List<SavedSortEntry> =
        store.allKeys()
            .filter { it.startsWith(KEY_PREFIX) }
            .mapNotNull { fullKey -> readEntry(fullKey.removePrefix(KEY_PREFIX)) }
            .sortedBy { it.displayPath.lowercase() }

    fun forget(pathKey: String) {
        store.remove(KEY_PREFIX + pathKey)
    }

    fun forgetAll() {
        for (key in store.allKeys().filter { it.startsWith(KEY_PREFIX) }) {
            store.remove(key)
        }
    }

    private fun readEntry(pathKey: String): SavedSortEntry? {
        val raw = store.getString(KEY_PREFIX + pathKey) ?: return null
        val fields = KvMapCodec.decode(raw)
        val field = runCatching { SortField.valueOf(fields["field"] ?: "") }.getOrNull() ?: return null
        val order = runCatching { SortOrder.valueOf(fields["order"] ?: "") }.getOrNull() ?: return null
        val display = fields["displayPath"] ?: pathKey
        return SavedSortEntry(pathKey, display, SortSpec(field, order))
    }

    companion object {
        private const val KEY_PREFIX = "sort:"
    }
}
