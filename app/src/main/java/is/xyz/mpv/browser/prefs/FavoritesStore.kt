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
    private data class StoredFavorite(val key: String, val item: BrowseItem, val addedAtMs: Long, val ancestorTrail: List<BrowseLocation> = emptyList())

    private val lock = Any()
    private val entries = LinkedHashMap<String, StoredFavorite>()

    init {
        val loaded = store.allKeys().filter { it.startsWith(KEY_PREFIX) }.mapNotNull { fullKey ->
            store.getString(fullKey)?.let { decode(fullKey.removePrefix(KEY_PREFIX), it) }
        }.sortedBy { it.addedAtMs }
        loaded.forEach { entries[it.key] = it }
    }

    fun isFavorite(item: BrowseItem): Boolean = synchronized(lock) { entries.containsKey(keyOf(item)) }

    fun listItems(): List<BrowseItem> = synchronized(lock) { entries.values.sortedBy { it.addedAtMs }.map { it.item } }

    fun ancestorTrailFor(item: BrowseItem): List<BrowseLocation> {
        val stored = synchronized(lock) { entries[keyOf(item)]?.ancestorTrail.orEmpty() }
        return stored.ifEmpty { deriveAncestors(item.childLocation) }
    }

    fun toggle(item: BrowseItem, ancestorTrail: List<BrowseLocation> = emptyList()): Boolean {
        if (!isFavoritable(item)) return false
        val key = keyOf(item)
        return synchronized(lock) {
            if (entries.remove(key) != null) {
                store.remove(KEY_PREFIX + key)
                false
            } else {
                val stored = StoredFavorite(key, item, clockMs(), ancestorTrail.ifEmpty { deriveAncestors(item.childLocation) })
                entries[key] = stored
                store.putString(KEY_PREFIX + key, encode(stored))
                true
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
        putThumb(m, item.thumbnail)
        putPlayback(m, item.playbackTarget)
        putLocation(m, "loc", item.childLocation)
        if (fav.ancestorTrail.isNotEmpty()) {
            m["ancCount"] = fav.ancestorTrail.size.toString()
            fav.ancestorTrail.forEachIndexed { idx, anc -> putLocation(m, "anc${idx}_", anc) }
        }
        return KvMapCodec.encode(m)
    }

    private fun putThumb(m: MutableMap<String, String>, thumb: ThumbnailRef?) {
        when (thumb) {
            is ThumbnailRef.HttpUrl -> { m["thumbType"] = "http"; m["thumbUrl"] = thumb.url }
            is ThumbnailRef.SmbFile -> putSmbRef(m, "thumb", "smbfile", thumb.server, thumb.share, "thumbPath", thumb.path)
            is ThumbnailRef.SmbFolderArt -> putSmbRef(m, "thumb", "smbdir", thumb.server, thumb.share, "thumbDir", thumb.dirPath)
            is ThumbnailRef.LocalFile -> { m["thumbType"] = "localfile"; m["thumbPath"] = thumb.path }
            is ThumbnailRef.LocalFolderArt -> { m["thumbType"] = "localdir"; m["thumbDir"] = thumb.dirPath }
            is ThumbnailRef.VideoFrame, null -> Unit
        }
    }

    private fun putPlayback(m: MutableMap<String, String>, playback: PlaybackTarget?) {
        when (playback) {
            is PlaybackTarget.DirectUrl -> { m["playType"] = "url"; m["playUrl"] = playback.url; m["playTitle"] = playback.title }
            is PlaybackTarget.LocalFile -> { m["playType"] = "local"; m["playPath"] = playback.path; putPlaybackFileMeta(m, playback.title, playback.sizeBytes, playback.subtitlePaths) }
            is PlaybackTarget.SmbFile -> { putSmbRef(m, "play", "smb", playback.server, playback.share, "playPath", playback.path); putPlaybackFileMeta(m, playback.title, playback.sizeBytes, playback.subtitlePaths) }
            null -> Unit
        }
    }

    private fun putSmbRef(m: MutableMap<String, String>, kindPrefix: String, typeTag: String, server: RemoteServer, share: String, pathKey: String, pathValue: String) {
        m["${kindPrefix}Type"] = typeTag
        putServer(m, "${kindPrefix}Srv_", server)
        m["${kindPrefix}Share"] = share
        m[pathKey] = pathValue
    }

    private fun putPlaybackFileMeta(m: MutableMap<String, String>, title: String, sizeBytes: Long, subtitlePaths: List<String>) {
        m["playTitle"] = title
        m["playSize"] = sizeBytes.toString()
        if (subtitlePaths.isNotEmpty()) m["playSubs"] = subtitlePaths.joinToString("\n")
    }

    private fun putLocation(m: MutableMap<String, String>, prefix: String, loc: BrowseLocation?) {
        when (loc) {
            is BrowseLocation.LocalFolder -> { m["${prefix}Type"] = "local"; m["${prefix}Path"] = loc.absolutePath; m["${prefix}Title"] = loc.title; m["${prefix}Root"] = loc.rootPath }
            is BrowseLocation.SmbServer -> { m["${prefix}Type"] = "smbsrv"; putServer(m, "${prefix}Srv_", loc.server) }
            is BrowseLocation.SmbFolder -> { m["${prefix}Type"] = "smb"; putServer(m, "${prefix}Srv_", loc.server); m["${prefix}Share"] = loc.share; m["${prefix}Rel"] = loc.relativePath; m["${prefix}Title"] = loc.title }
            is BrowseLocation.UpnpFolder -> { m["${prefix}Type"] = "upnp"; putServer(m, "${prefix}Srv_", loc.server); m["${prefix}ObjId"] = loc.objectId; m["${prefix}Title"] = loc.title; m["${prefix}Key"] = loc.pathKey }
            BrowseLocation.Root, null -> Unit
        }
    }

    private fun readThumb(m: Map<String, String>): ThumbnailRef? = when (m["thumbType"]) {
        "http" -> m["thumbUrl"]?.let(ThumbnailRef::HttpUrl)
        "smbfile" -> readSmbTriple(m, "thumb", "thumbPath")?.let { (s, sh, p) -> ThumbnailRef.SmbFile(s, sh, p) }
        "smbdir" -> readSmbTriple(m, "thumb", "thumbDir")?.let { (s, sh, d) -> ThumbnailRef.SmbFolderArt(s, sh, d) }
        "localfile" -> m["thumbPath"]?.let(ThumbnailRef::LocalFile)
        "localdir" -> m["thumbDir"]?.let(ThumbnailRef::LocalFolderArt)
        else -> null
    }

    private fun readPlayback(m: Map<String, String>, fallbackName: String, fallbackSize: Long): PlaybackTarget? {
        val title = m["playTitle"] ?: fallbackName
        val size = m["playSize"]?.toLongOrNull() ?: fallbackSize
        val subs = m["playSubs"]?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
        return when (m["playType"]) {
            "url" -> m["playUrl"]?.let { PlaybackTarget.DirectUrl(it, title) }
            "local" -> m["playPath"]?.let { PlaybackTarget.LocalFile(it, title, size, subs) }
            "smb" -> readSmbTriple(m, "play", "playPath")?.let { (s, sh, p) -> PlaybackTarget.SmbFile(s, sh, p, title, size, subs) }
            else -> null
        }
    }

    private fun readSmbTriple(m: Map<String, String>, kindPrefix: String, pathKey: String): Triple<RemoteServer, String, String>? {
        val srv = readServer(m, "${kindPrefix}Srv_") ?: return null
        val share = m["${kindPrefix}Share"] ?: return null
        val path = m[pathKey] ?: return null
        return Triple(srv, share, path)
    }

    private fun readLocation(m: Map<String, String>, prefix: String, fallbackName: String? = null): BrowseLocation? =
        when (m["${prefix}Type"]) {
            "local" -> {
                val path = m["${prefix}Path"]
                val title = m["${prefix}Title"] ?: fallbackName
                val root = m["${prefix}Root"] ?: path
                if (path != null && title != null && root != null) BrowseLocation.LocalFolder(path, title, root) else null
            }
            "smbsrv" -> readServer(m, "${prefix}Srv_")?.let(BrowseLocation::SmbServer)
            "smb" -> {
                val srv = readServer(m, "${prefix}Srv_")
                val share = m["${prefix}Share"]
                val title = m["${prefix}Title"] ?: fallbackName
                if (srv != null && share != null && title != null) BrowseLocation.SmbFolder(srv, share, m["${prefix}Rel"] ?: "", title) else null
            }
            "upnp" -> {
                val srv = readServer(m, "${prefix}Srv_")
                val objId = m["${prefix}ObjId"]
                val title = m["${prefix}Title"] ?: fallbackName
                val locKey = m["${prefix}Key"]
                if (srv != null && objId != null && title != null && locKey != null) BrowseLocation.UpnpFolder(srv, objId, title, locKey) else null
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
        val playback = readPlayback(m, name, sizeBytes)
        val childLoc = readLocation(m, "loc", fallbackName = name)
        if (playback == null && childLoc == null) return null

        val ancCount = m["ancCount"]?.toIntOrNull() ?: 0
        val ancestorTrail = if (ancCount > 0) (0 until ancCount).mapNotNull { idx -> readLocation(m, "anc${idx}_") } else emptyList()
        val item = BrowseItem(id, name, kind, sizeBytes, lastModifiedMs, readThumb(m), playback, childLoc, m["subtitle"])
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
        return RemoteServer(id, name, proto, host, port, m["${prefix}ctrl"], m["${prefix}svc"], m["${prefix}icon"])
    }

    companion object {
        private const val KEY_PREFIX = "fav:"

        fun isFavoritable(item: BrowseItem): Boolean =
            item.kind != ItemKind.SYNC_SESSION && item.kind != ItemKind.SERVER && item.kind != ItemKind.STORAGE

        fun deriveAncestors(location: BrowseLocation?): List<BrowseLocation> = when (location) {
            is BrowseLocation.SmbFolder -> buildList {
                val srvLoc = BrowseLocation.SmbServer(location.server)
                add(srvLoc)
                if (location.relativePath.isNotEmpty()) {
                    addParentSegments(srvLoc.share(location.share), location.relativePath) { cur, seg -> cur.child(seg) }
                }
            }
            is BrowseLocation.LocalFolder -> buildList {
                val rootClean = location.rootPath.trimEnd('/')
                val absClean = location.absolutePath.trimEnd('/')
                if (rootClean.isNotEmpty() && absClean.startsWith("$rootClean/")) {
                    val rootName = rootClean.substringAfterLast('/').ifEmpty { "Storage" }
                    addParentSegments(BrowseLocation.LocalFolder(rootClean, rootName, location.rootPath), absClean.removePrefix("$rootClean/")) { cur, seg -> cur.child(seg) }
                }
            }
            is BrowseLocation.UpnpFolder -> {
                val serverRoot = BrowseLocation.UpnpFolder.serverRoot(location.server)
                if (location.pathKey != serverRoot.pathKey) listOf(serverRoot) else emptyList()
            }
            else -> emptyList()
        }

        private fun <L : BrowseLocation> MutableList<BrowseLocation>.addParentSegments(start: L, path: String, childOf: (L, String) -> L) {
            var cur = start
            add(cur)
            path.split('/').filter { it.isNotEmpty() }.dropLast(1).forEach { seg ->
                cur = childOf(cur, seg)
                add(cur)
            }
        }

        fun keyOf(item: BrowseItem): String =
            item.childLocation?.pathKey ?: item.playbackTarget?.identityKey ?: item.id
    }
}
