package `is`.xyz.mpv.browser.prefs

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef

class FavoritesStore(
    private val store: KeyValueStore,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class StoredFavorite(
        val key: String,
        val item: BrowseItem,
        val addedAtMs: Long,
        val ancestorTrail: List<BrowseLocation> = emptyList(),
    )

    private val lock = Any()
    private val entries = LinkedHashMap<String, StoredFavorite>()

    init {
        loadFromStore()
    }

    fun isFavorite(item: BrowseItem): Boolean = isFavoriteKey(keyOf(item))

    fun isFavoriteKey(key: String): Boolean = synchronized(lock) {
        entries.containsKey(key)
    }

    fun favoriteKeys(): Set<String> = synchronized(lock) {
        entries.keys.toSet()
    }

    fun listItems(): List<BrowseItem> = synchronized(lock) {
        entries.values.sortedBy { it.addedAtMs }.map { it.item }
    }

    fun ancestorTrailFor(item: BrowseItem): List<BrowseLocation> {
        val key = keyOf(item)
        val stored = synchronized(lock) { entries[key]?.ancestorTrail.orEmpty() }
        if (stored.isNotEmpty()) return stored
        return deriveAncestors(item.childLocation)
    }

    fun toggle(item: BrowseItem, ancestorTrail: List<BrowseLocation> = emptyList()): Boolean {
        if (!isFavoritable(item)) return false
        val key = keyOf(item)
        return synchronized(lock) {
            if (entries.containsKey(key)) {
                entries.remove(key)
                store.remove(KEY_PREFIX + key)
                false
            } else {
                val now = clockMs()
                val effectiveTrail = ancestorTrail.ifEmpty { deriveAncestors(item.childLocation) }
                val stored = StoredFavorite(key, item, now, effectiveTrail)
                entries[key] = stored
                store.putString(KEY_PREFIX + key, encode(stored))
                true
            }
        }
    }

    fun add(item: BrowseItem, ancestorTrail: List<BrowseLocation> = emptyList()) {
        if (!isFavoritable(item)) return
        val key = keyOf(item)
        synchronized(lock) {
            if (entries.containsKey(key)) return
            val effectiveTrail = ancestorTrail.ifEmpty { deriveAncestors(item.childLocation) }
            val stored = StoredFavorite(key, item, clockMs(), effectiveTrail)
            entries[key] = stored
            store.putString(KEY_PREFIX + key, encode(stored))
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            entries.remove(key)
            store.remove(KEY_PREFIX + key)
        }
    }

    private fun loadFromStore() {
        val loaded = store.allKeys()
            .filter { it.startsWith(KEY_PREFIX) }
            .mapNotNull { fullKey ->
                val raw = store.getString(fullKey) ?: return@mapNotNull null
                decode(fullKey.removePrefix(KEY_PREFIX), raw)
            }
            .sortedBy { it.addedAtMs }
        synchronized(lock) {
            entries.clear()
            for (fav in loaded) {
                entries[fav.key] = fav
            }
        }
    }

    private fun encode(fav: StoredFavorite): String {
        val m = LinkedHashMap<String, String>()
        val item = fav.item
        m["addedAtMs"] = fav.addedAtMs.toString()
        m["id"] = item.id
        m["name"] = item.name
        m["kind"] = item.kind.name
        m["sizeBytes"] = item.sizeBytes.toString()
        m["lastModifiedMs"] = item.lastModifiedMs.toString()
        item.subtitle?.let { m["subtitle"] = it }

        when (val t = item.thumbnail) {
            is ThumbnailRef.HttpUrl -> {
                m["thumbType"] = "http"
                m["thumbUrl"] = t.url
            }
            is ThumbnailRef.SmbFile -> {
                m["thumbType"] = "smbfile"
                putServer(m, "thumbSrv_", t.server)
                m["thumbShare"] = t.share
                m["thumbPath"] = t.path
            }
            is ThumbnailRef.SmbFolderArt -> {
                m["thumbType"] = "smbdir"
                putServer(m, "thumbSrv_", t.server)
                m["thumbShare"] = t.share
                m["thumbDir"] = t.dirPath
            }
            is ThumbnailRef.LocalFile -> {
                m["thumbType"] = "localfile"
                m["thumbPath"] = t.path
            }
            is ThumbnailRef.LocalFolderArt -> {
                m["thumbType"] = "localdir"
                m["thumbDir"] = t.dirPath
            }
            is ThumbnailRef.VideoFrame, null -> Unit
        }

        when (val p = item.playbackTarget) {
            is PlaybackTarget.DirectUrl -> {
                m["playType"] = "url"
                m["playUrl"] = p.url
                m["playTitle"] = p.title
            }
            is PlaybackTarget.LocalFile -> {
                m["playType"] = "local"
                m["playPath"] = p.path
                m["playTitle"] = p.title
                m["playSize"] = p.sizeBytes.toString()
                if (p.subtitlePaths.isNotEmpty()) {
                    m["playSubs"] = p.subtitlePaths.joinToString("\n")
                }
            }
            is PlaybackTarget.SmbFile -> {
                m["playType"] = "smb"
                putServer(m, "playSrv_", p.server)
                m["playShare"] = p.share
                m["playPath"] = p.path
                m["playTitle"] = p.title
                m["playSize"] = p.sizeBytes.toString()
                if (p.subtitlePaths.isNotEmpty()) {
                    m["playSubs"] = p.subtitlePaths.joinToString("\n")
                }
            }
            null -> Unit
        }

        putLocation(m, "loc", item.childLocation)

        if (fav.ancestorTrail.isNotEmpty()) {
            m["ancCount"] = fav.ancestorTrail.size.toString()
            fav.ancestorTrail.forEachIndexed { idx, anc ->
                putLocation(m, "anc${idx}_", anc)
            }
        }

        return KvMapCodec.encode(m)
    }

    private fun putLocation(m: MutableMap<String, String>, prefix: String, loc: BrowseLocation?) {
        when (loc) {
            is BrowseLocation.LocalFolder -> {
                m["${prefix}Type"] = "local"
                m["${prefix}Path"] = loc.absolutePath
                m["${prefix}Title"] = loc.title
                m["${prefix}Root"] = loc.rootPath
            }
            is BrowseLocation.SmbServer -> {
                m["${prefix}Type"] = "smbsrv"
                putServer(m, "${prefix}Srv_", loc.server)
            }
            is BrowseLocation.SmbFolder -> {
                m["${prefix}Type"] = "smb"
                putServer(m, "${prefix}Srv_", loc.server)
                m["${prefix}Share"] = loc.share
                m["${prefix}Rel"] = loc.relativePath
                m["${prefix}Title"] = loc.title
            }
            is BrowseLocation.UpnpFolder -> {
                m["${prefix}Type"] = "upnp"
                putServer(m, "${prefix}Srv_", loc.server)
                m["${prefix}ObjId"] = loc.objectId
                m["${prefix}Title"] = loc.title
                m["${prefix}Key"] = loc.pathKey
            }
            BrowseLocation.Root, null -> Unit
        }
    }

    private fun readLocation(m: Map<String, String>, prefix: String, fallbackName: String? = null): BrowseLocation? =
        when (m["${prefix}Type"]) {
            "local" -> {
                val path = m["${prefix}Path"]
                val title = m["${prefix}Title"] ?: fallbackName
                val root = m["${prefix}Root"] ?: path
                if (path != null && title != null && root != null) {
                    BrowseLocation.LocalFolder(path, title, root)
                } else {
                    null
                }
            }
            "smbsrv" -> readServer(m, "${prefix}Srv_")?.let { BrowseLocation.SmbServer(it) }
            "smb" -> {
                val srv = readServer(m, "${prefix}Srv_")
                val share = m["${prefix}Share"]
                val rel = m["${prefix}Rel"] ?: ""
                val title = m["${prefix}Title"] ?: fallbackName
                if (srv != null && share != null && title != null) {
                    BrowseLocation.SmbFolder(srv, share, rel, title)
                } else {
                    null
                }
            }
            "upnp" -> {
                val srv = readServer(m, "${prefix}Srv_")
                val objId = m["${prefix}ObjId"]
                val title = m["${prefix}Title"] ?: fallbackName
                val locKey = m["${prefix}Key"]
                if (srv != null && objId != null && title != null && locKey != null) {
                    BrowseLocation.UpnpFolder(srv, objId, title, locKey)
                } else {
                    null
                }
            }
            else -> null
        }

    private fun decode(key: String, raw: String): StoredFavorite? {
        val m = KvMapCodec.decode(raw)
        val id = m["id"] ?: return null
        val name = m["name"] ?: return null
        val kind = runCatching { ItemKind.valueOf(m["kind"] ?: "") }.getOrNull() ?: return null
        val addedAtMs = m["addedAtMs"]?.toLongOrNull() ?: 0L
        val sizeBytes = m["sizeBytes"]?.toLongOrNull() ?: 0L
        val lastModifiedMs = m["lastModifiedMs"]?.toLongOrNull() ?: 0L
        val subtitle = m["subtitle"]

        val thumb: ThumbnailRef? = when (m["thumbType"]) {
            "http" -> m["thumbUrl"]?.let { ThumbnailRef.HttpUrl(it) }
            "smbfile" -> {
                val srv = readServer(m, "thumbSrv_")
                val share = m["thumbShare"]
                val path = m["thumbPath"]
                if (srv != null && share != null && path != null) ThumbnailRef.SmbFile(srv, share, path) else null
            }
            "smbdir" -> {
                val srv = readServer(m, "thumbSrv_")
                val share = m["thumbShare"]
                val dir = m["thumbDir"]
                if (srv != null && share != null && dir != null) ThumbnailRef.SmbFolderArt(srv, share, dir) else null
            }
            "localfile" -> m["thumbPath"]?.let { ThumbnailRef.LocalFile(it) }
            "localdir" -> m["thumbDir"]?.let { ThumbnailRef.LocalFolderArt(it) }
            else -> null
        }

        val playback: PlaybackTarget? = when (m["playType"]) {
            "url" -> {
                val url = m["playUrl"]
                val title = m["playTitle"] ?: name
                if (url != null) PlaybackTarget.DirectUrl(url, title) else null
            }
            "local" -> {
                val path = m["playPath"]
                val title = m["playTitle"] ?: name
                val size = m["playSize"]?.toLongOrNull() ?: sizeBytes
                val subs = m["playSubs"]?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
                if (path != null) PlaybackTarget.LocalFile(path, title, size, subs) else null
            }
            "smb" -> {
                val srv = readServer(m, "playSrv_")
                val share = m["playShare"]
                val path = m["playPath"]
                val title = m["playTitle"] ?: name
                val size = m["playSize"]?.toLongOrNull() ?: sizeBytes
                val subs = m["playSubs"]?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
                if (srv != null && share != null && path != null) {
                    PlaybackTarget.SmbFile(srv, share, path, title, size, subs)
                } else {
                    null
                }
            }
            else -> null
        }

        val childLoc: BrowseLocation? = readLocation(m, "loc", fallbackName = name)

        if (playback == null && childLoc == null) return null

        val ancCount = m["ancCount"]?.toIntOrNull() ?: 0
        val ancestorTrail = if (ancCount > 0) {
            (0 until ancCount).mapNotNull { idx -> readLocation(m, "anc${idx}_") }
        } else {
            emptyList()
        }

        val item = BrowseItem(
            id = id,
            name = name,
            kind = kind,
            sizeBytes = sizeBytes,
            lastModifiedMs = lastModifiedMs,
            thumbnail = thumb,
            playbackTarget = playback,
            childLocation = childLoc,
            subtitle = subtitle,
        )
        return StoredFavorite(key, item, addedAtMs, ancestorTrail)
    }

    private fun putServer(m: MutableMap<String, String>, prefix: String, server: RemoteServer) {
        m["${prefix}id"] = server.id
        m["${prefix}name"] = server.name
        m["${prefix}proto"] = server.protocol.name
        m["${prefix}host"] = server.host
        m["${prefix}port"] = server.port.toString()
        server.controlUrl?.let { m["${prefix}ctrl"] = it }
        server.serviceType?.let { m["${prefix}svc"] = it }
        server.iconUrl?.let { m["${prefix}icon"] = it }
    }

    private fun readServer(m: Map<String, String>, prefix: String): RemoteServer? {
        val id = m["${prefix}id"] ?: return null
        val name = m["${prefix}name"] ?: return null
        val proto = runCatching { Protocol.valueOf(m["${prefix}proto"] ?: "") }.getOrNull() ?: return null
        val host = m["${prefix}host"] ?: return null
        val port = m["${prefix}port"]?.toIntOrNull() ?: return null
        return RemoteServer(
            id = id,
            name = name,
            protocol = proto,
            host = host,
            port = port,
            controlUrl = m["${prefix}ctrl"],
            serviceType = m["${prefix}svc"],
            iconUrl = m["${prefix}icon"],
        )
    }

    companion object {
        private const val KEY_PREFIX = "fav:"

        fun isFavoritable(item: BrowseItem): Boolean =
            item.kind != ItemKind.SERVER && item.kind != ItemKind.STORAGE

        fun deriveAncestors(location: BrowseLocation?): List<BrowseLocation> = when (location) {
            is BrowseLocation.SmbFolder -> buildList {
                val srvLoc = BrowseLocation.SmbServer(location.server)
                add(srvLoc)
                if (location.relativePath.isNotEmpty()) {
                    var cur = srvLoc.share(location.share)
                    add(cur)
                    val segments = location.relativePath.split('/').filter { it.isNotEmpty() }
                    for (i in 0 until (segments.size - 1)) {
                        cur = cur.child(segments[i])
                        add(cur)
                    }
                }
            }
            is BrowseLocation.LocalFolder -> buildList {
                val rootClean = location.rootPath.trimEnd('/')
                val absClean = location.absolutePath.trimEnd('/')
                if (rootClean.isNotEmpty() && absClean.startsWith("$rootClean/")) {
                    val rootName = rootClean.substringAfterLast('/').ifEmpty { "Storage" }
                    var cur = BrowseLocation.LocalFolder(rootClean, rootName, location.rootPath)
                    add(cur)
                    val rel = absClean.removePrefix("$rootClean/")
                    val segments = rel.split('/').filter { it.isNotEmpty() }
                    for (i in 0 until (segments.size - 1)) {
                        cur = cur.child(segments[i])
                        add(cur)
                    }
                }
            }
            is BrowseLocation.UpnpFolder -> {
                val serverRoot = BrowseLocation.UpnpFolder.serverRoot(location.server)
                if (location.pathKey != serverRoot.pathKey) listOf(serverRoot) else emptyList()
            }
            else -> emptyList()
        }

        fun keyOf(item: BrowseItem): String {
            item.childLocation?.let { return it.pathKey }
            return when (val p = item.playbackTarget) {
                is PlaybackTarget.LocalFile -> "file:local:${p.path}"
                is PlaybackTarget.SmbFile -> "file:smb:${p.server.id}:${p.share}:${p.path}"
                is PlaybackTarget.DirectUrl -> "file:url:${p.url}"
                null -> item.id
            }
        }
    }
}
