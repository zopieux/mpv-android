package `is`.xyz.mpv.browser.model

import `is`.xyz.mpv.Utils
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

enum class Protocol {
    UPNP,
    SMB,
}

data class RemoteServer(
    val id: String,
    val name: String,
    val protocol: Protocol,
    val host: String,
    val port: Int,
    val controlUrl: String? = null,
    val serviceType: String? = null,
    val iconUrl: String? = null,
)

sealed class BrowseLocation(
    val pathKey: String,
    val label: String,
) {
    data object Root : BrowseLocation("root", "Browse")

    data class UpnpFolder(
        val server: RemoteServer,
        val objectId: String,
        val title: String,
        private val key: String,
    ) : BrowseLocation(key, title) {
        fun child(childObjectId: String, childTitle: String): UpnpFolder =
            UpnpFolder(server, childObjectId, childTitle, "$pathKey/${encodeSegment(childObjectId)}")

        companion object {
            fun serverRoot(server: RemoteServer): UpnpFolder =
                UpnpFolder(server, "0", server.name, "upnp:${server.id}/0")
        }
    }

    data class SmbServer(
        val server: RemoteServer,
    ) : BrowseLocation("smb:${server.id}", server.name) {
        fun share(shareName: String): SmbFolder =
            SmbFolder(server, shareName, "", shareName)
    }

    data class SmbFolder(
        val server: RemoteServer,
        val share: String,
        val relativePath: String,
        val title: String,
    ) : BrowseLocation(buildSmbPathKey(server.id, share, relativePath), title) {
        fun child(name: String): SmbFolder {
            val next = if (relativePath.isEmpty()) name else "$relativePath/$name"
            return SmbFolder(server, share, next, name)
        }
    }

    data class LocalFolder(
        val absolutePath: String,
        val title: String,
        val rootPath: String = absolutePath,
    ) : BrowseLocation(buildLocalPathKey(absolutePath), title) {
        fun child(name: String): LocalFolder {
            val sep = if (absolutePath.endsWith('/')) "" else "/"
            return LocalFolder("$absolutePath$sep$name", name, rootPath)
        }
    }

    val isCountableFolder: Boolean
        get() = this is SmbFolder || this is UpnpFolder || this is LocalFolder

    fun visitKey(): String? = when (this) {
        is UpnpFolder -> "upnp:${server.id}:$objectId"
        is SmbFolder, is LocalFolder -> pathKey
        else -> null
    }
}

private fun encodeSegment(segment: String): String =
    URLEncoder.encode(segment, StandardCharsets.UTF_8.name())

private fun buildLocalPathKey(absolutePath: String): String {
    val trimmed = absolutePath.trim('/')
    return if (trimmed.isEmpty()) {
        "local:"
    } else {
        "local:" + trimmed.split('/').joinToString("/") { encodeSegment(it) }
    }
}

private fun buildSmbPathKey(serverId: String, share: String, relativePath: String): String {
    val encodedShare = encodeSegment(share)
    return if (relativePath.isEmpty()) {
        "smb:$serverId/$encodedShare"
    } else {
        val encodedPath = relativePath.split('/').joinToString("/") { encodeSegment(it) }
        "smb:$serverId/$encodedShare/$encodedPath"
    }
}

enum class ItemKind {
    SYNC_SESSION,
    SERVER,
    STORAGE,
    FOLDER,
    VIDEO,
    AUDIO,
    PLAYLIST,
}

sealed class ThumbnailRef {
    data class HttpUrl(val url: String) : ThumbnailRef()
    data class SmbFile(val server: RemoteServer, val share: String, val path: String) : ThumbnailRef()
    data class SmbFolderArt(val server: RemoteServer, val share: String, val dirPath: String) : ThumbnailRef()
    data class LocalFile(val path: String) : ThumbnailRef()
    data class LocalFolderArt(val dirPath: String) : ThumbnailRef()
    data class VideoFrame(
        val target: PlaybackTarget,
        val seekFraction: Float = DEFAULT_SEEK_FRACTION,
    ) : ThumbnailRef() {
        companion object {
            const val DEFAULT_SEEK_FRACTION = 0.10f
            val PREVIEW_SEEK_FRACTIONS = floatArrayOf(0.10f, 0.28f, 0.46f, 0.64f, 0.82f)
        }
    }
}

sealed class PlaybackTarget {
    abstract val mediaCacheKey: String
    abstract val identityKey: String
    open val subtitleCount: Int get() = 0

    data class DirectUrl(val url: String, val title: String) : PlaybackTarget() {
        override val mediaCacheKey: String get() = "http:$url"
        override val identityKey: String get() = "file:url:$url"
    }

    data class LocalFile(
        val path: String,
        val title: String,
        val sizeBytes: Long = 0L,
        val subtitlePaths: List<String> = emptyList(),
    ) : PlaybackTarget() {
        override val mediaCacheKey: String get() = "local:$path:$sizeBytes"
        override val identityKey: String get() = "file:local:$path"
        override val subtitleCount: Int get() = subtitlePaths.size
    }

    data class SmbFile(
        val server: RemoteServer,
        val share: String,
        val path: String,
        val title: String,
        val sizeBytes: Long,
        val subtitlePaths: List<String> = emptyList(),
    ) : PlaybackTarget() {
        override val mediaCacheKey: String get() = "smb:${server.id}:$share:$path:$sizeBytes"
        override val identityKey: String get() = "file:smb:${server.id}:$share:$path"
        override val subtitleCount: Int get() = subtitlePaths.size
    }
}

data class BrowseItem(
    val id: String,
    val name: String,
    val kind: ItemKind,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val thumbnail: ThumbnailRef? = null,
    val playbackTarget: PlaybackTarget? = null,
    val childLocation: BrowseLocation? = null,
    val subtitle: String? = null,
) {
    val isContainer: Boolean
        get() = kind == ItemKind.SERVER || kind == ItemKind.STORAGE || kind == ItemKind.FOLDER

    fun countableFolderLocation(): BrowseLocation? =
        childLocation?.takeIf { kind == ItemKind.FOLDER && it.isCountableFolder }

    fun fallbackVideoThumbnail(): ThumbnailRef.VideoFrame? =
        if (kind == ItemKind.VIDEO && playbackTarget != null) ThumbnailRef.VideoFrame(playbackTarget) else null

    fun previewVideoThumbnails(): List<ThumbnailRef.VideoFrame> =
        if (kind == ItemKind.VIDEO && playbackTarget != null) {
            ThumbnailRef.VideoFrame.PREVIEW_SEEK_FRACTIONS.map { ThumbnailRef.VideoFrame(playbackTarget, it) }
        } else {
            emptyList()
        }

    fun allThumbnailRefs(): List<ThumbnailRef> = buildList {
        thumbnail?.let(::add)
        addAll(previewVideoThumbnails())
    }
}

class SidecarMediaIndex<P> {
    private val thumbsByLowerName = HashMap<String, P>()
    private val subsByPrefix = HashMap<String, MutableList<P>>()

    fun addIfSidecar(fileName: String, payload: P): Boolean {
        if (MediaFileFilter.isThumbnailFile(fileName)) {
            thumbsByLowerName[fileName.lowercase()] = payload
            return true
        }
        if (MediaFileFilter.isSubtitleFile(fileName)) {
            var prefix = MediaFileFilter.baseNameOf(fileName.lowercase())
            while (prefix.isNotEmpty()) {
                subsByPrefix.getOrPut(prefix) { mutableListOf() }.add(payload)
                val dot = prefix.lastIndexOf('.')
                if (dot <= 0) break
                prefix = prefix.substring(0, dot)
            }
            return true
        }
        return false
    }

    fun findThumbnail(baseLower: String): P? {
        if (thumbsByLowerName.isEmpty()) return null
        val prefixes = arrayOf(baseLower, "$baseLower-thumb", "$baseLower-poster")
        for (prefix in prefixes) {
            for (ext in MediaFileFilter.THUMBNAIL_EXTS) {
                thumbsByLowerName["$prefix.$ext"]?.let { return it }
            }
        }
        return null
    }

    fun findSubtitles(baseLower: String): List<P> =
        subsByPrefix[baseLower]?.distinct().orEmpty()
}

object MediaFileFilter {
    private val PLAYLIST_EXTS = setOf("cue", "m3u", "m3u8", "pls", "strm", "vlc")
    private val AUDIO_EXTS = setOf(
        "3ga", "3ga2", "a52", "aac", "ac3", "ac4", "adt", "adts", "aif", "aifc", "aiff", "alac",
        "amr", "ape", "au", "awb", "dsf", "dts", "dts-hd", "dtshd", "eac3", "f4a", "flac",
        "lc3", "lpcm", "m1a", "m2a", "m4a", "mka", "mlp", "mp+", "mp1", "mp2", "mp3",
        "mpa", "mpc", "mpga", "mpp", "oga", "ogg", "opus", "pcm", "qoa", "ra", "ram", "rax",
        "shn", "snd", "spx", "tak", "thd", "thd+ac3", "true-hd", "truehd", "tta", "wav", "weba",
        "wma", "wv", "wvp",
    )
    private val IMAGE_EXTS = setOf(
        "apng", "avif", "bmp", "exr", "gif", "heic", "heif", "j2c", "j2k", "jfif", "jp2", "jpc",
        "jpe", "jpeg", "jpg", "jpg2", "png", "qoi", "tga", "tif", "tiff", "webp", "tbn",
    )
    val THUMBNAIL_EXTS = setOf("jpg", "jpeg", "png", "webp", "tbn")
    val SUBTITLE_EXTS = setOf("srt", "ass", "ssa", "vtt", "sub", "idx", "sup")

    fun extensionOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot <= 0 || dot == fileName.length - 1) "" else fileName.substring(dot + 1).lowercase()
    }

    fun baseNameOf(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        return if (dot <= 0) fileName else fileName.substring(0, dot)
    }

    fun classifyPlayableKind(fileName: String): ItemKind? {
        val ext = extensionOf(fileName)
        if (ext.isEmpty() || ext in IMAGE_EXTS || ext !in Utils.MEDIA_EXTENSIONS) return null
        return when (ext) {
            in PLAYLIST_EXTS -> ItemKind.PLAYLIST
            in AUDIO_EXTS -> ItemKind.AUDIO
            else -> ItemKind.VIDEO
        }
    }

    fun isThumbnailFile(fileName: String): Boolean = extensionOf(fileName) in THUMBNAIL_EXTS

    fun isSubtitleFile(fileName: String): Boolean = extensionOf(fileName) in SUBTITLE_EXTS
}
