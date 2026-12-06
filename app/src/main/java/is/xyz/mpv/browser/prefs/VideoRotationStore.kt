package `is`.xyz.mpv.browser.prefs

import `is`.xyz.mpv.VideoRotation
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.sync.SyncMediaSource
import java.net.URI

data class MediaPathIdentity(
    val key: String,
    val displayPath: String,
)

data class SavedVideoRotationEntry(
    val pathKey: String,
    val displayPath: String,
    val rotation: VideoRotation,
)

class VideoRotationStore(
    private val store: KeyValueStore,
) {
    fun get(pathKey: String): VideoRotation? = readEntry(pathKey)?.rotation

    fun set(pathKey: String, displayPath: String, rotation: VideoRotation) {
        if (rotation == VideoRotation.NORMAL) {
            forget(pathKey)
            return
        }
        val encoded = KvMapCodec.encode(
            mapOf(
                "pathKey" to pathKey,
                "displayPath" to displayPath,
                "rotation" to rotation.name,
            ),
        )
        store.putString(KEY_PREFIX + pathKey, encoded)
    }

    fun listEntries(): List<SavedVideoRotationEntry> =
        store.allKeys()
            .filter { it.startsWith(KEY_PREFIX) }
            .mapNotNull { fullKey -> readEntry(fullKey.removePrefix(KEY_PREFIX)) }
            .sortedBy { it.displayPath.lowercase() }

    fun forget(pathKey: String) {
        store.remove(KEY_PREFIX + pathKey)
    }

    fun forgetAll() {
        store.removeAll(store.allKeys().filter { it.startsWith(KEY_PREFIX) })
    }

    private fun readEntry(pathKey: String): SavedVideoRotationEntry? {
        val raw = store.getString(KEY_PREFIX + pathKey) ?: return null
        val fields = KvMapCodec.decode(raw)
        val rotation = runCatching { VideoRotation.valueOf(fields["rotation"].orEmpty()) }.getOrNull() ?: return null
        if (rotation == VideoRotation.NORMAL) return null
        val display = fields["displayPath"]?.takeIf { it.isNotBlank() } ?: pathKey
        return SavedVideoRotationEntry(pathKey, display, rotation)
    }

    companion object {
        private const val KEY_PREFIX = "rot:"
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")
        const val EXTRA_MEDIA_KEY = "mpv_media_rotation_key"
        const val EXTRA_MEDIA_DISPLAY_PATH = "mpv_media_rotation_display_path"

        fun fromPlaybackTarget(
            target: PlaybackTarget,
            breadcrumbDisplayPath: String? = null,
        ): MediaPathIdentity {
            val display = when (target) {
                is PlaybackTarget.SmbFile -> "${target.server.name} / ${target.share} / ${target.path}"
                is PlaybackTarget.LocalFile -> target.path
                is PlaybackTarget.DirectUrl -> {
                    val title = target.title.ifBlank { target.url }
                    if (!breadcrumbDisplayPath.isNullOrBlank()) "$breadcrumbDisplayPath / $title" else title
                }
            }
            return MediaPathIdentity(target.identityKey, display)
        }

        fun fromSyncMediaSource(source: SyncMediaSource): MediaPathIdentity = when (source) {
            is SyncMediaSource.Smb -> MediaPathIdentity(
                key = PlaybackTarget.SmbFile(
                    source.server,
                    source.share,
                    source.path,
                    source.title,
                    source.sizeBytes,
                    source.subtitlePaths,
                ).identityKey,
                displayPath = "${source.server.name} / ${source.share} / ${source.path}",
            )
            is SyncMediaSource.DirectUrl -> MediaPathIdentity(
                key = PlaybackTarget.DirectUrl(source.url, source.title).identityKey,
                displayPath = source.title.ifBlank { source.url },
            )
        }

        fun fromDirectFilepath(filepath: String, fallbackTitle: String? = null): MediaPathIdentity? {
            val trimmed = filepath.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith('/')) {
                return MediaPathIdentity(PlaybackTarget.LocalFile(trimmed, trimmed).identityKey, trimmed)
            }
            val uri = runCatching { URI(trimmed.replace(" ", "%20")) }.getOrNull()
            val host = uri?.host?.lowercase()
            // Loopback URLs come from our local SMB HTTP proxy, whose stable path is supplied via EXTRA_MEDIA_KEY.
            if (host != null && host in LOOPBACK_HOSTS) return null
            val display = fallbackTitle?.takeIf { it.isNotBlank() } ?: trimmed
            return MediaPathIdentity(PlaybackTarget.DirectUrl(trimmed, display).identityKey, display)
        }
    }
}
