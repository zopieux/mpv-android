package `is`.xyz.mpv.browser.cache

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.RemoteServer
import java.util.concurrent.ConcurrentHashMap

class DirectoryCache {
    @Volatile
    private var cachedServers: List<RemoteServer>? = null
    private val folderCache = ConcurrentHashMap<String, List<BrowseItem>>()

    fun getServers(): List<RemoteServer>? = cachedServers

    fun putServers(servers: List<RemoteServer>) {
        cachedServers = servers.toList()
    }

    fun invalidateServers() {
        cachedServers = null
    }

    fun getFolder(pathKey: String): List<BrowseItem>? = folderCache[pathKey]

    fun putFolder(pathKey: String, items: List<BrowseItem>) {
        folderCache[pathKey] = items.toList()
    }

    fun invalidateFolder(pathKey: String) {
        folderCache.remove(pathKey)
    }

    fun invalidateSubtree(pathKey: String) {
        val it = folderCache.entries.iterator()
        while (it.hasNext()) {
            val key = it.next().key
            if (key == pathKey || key.startsWith("$pathKey/")) {
                it.remove()
            }
        }
    }

    fun clearAll() {
        cachedServers = null
        folderCache.clear()
    }
}
