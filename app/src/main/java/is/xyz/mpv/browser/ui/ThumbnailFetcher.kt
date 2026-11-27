package `is`.xyz.mpv.browser.ui

import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbClient
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

class ThumbnailFetcher(
    private val smbClient: SmbClient,
    private val credsProvider: (RemoteServer) -> SmbCredentials?,
) {
    fun fetchBytes(ref: ThumbnailRef, cancelFlag: AtomicBoolean? = null): ByteArray? = when (ref) {
        is ThumbnailRef.HttpUrl -> fetchHttp(ref.url)
        is ThumbnailRef.SmbFile -> {
            val creds = credsProvider(ref.server) ?: SmbCredentials.GUEST
            smbClient.readFileBytes(ref.server, ref.share, ref.path, creds, MAX_THUMB_BYTES)
        }
        is ThumbnailRef.SmbFolderArt -> {
            val creds = credsProvider(ref.server) ?: SmbCredentials.GUEST
            val base = ref.dirPath.trim('/')
            var found: ByteArray? = null
            for (candidate in FOLDER_ART_CANDIDATES) {
                if (cancelFlag?.get() == true) break
                val path = if (base.isEmpty()) candidate else "$base/$candidate"
                val bytes = smbClient.readFileBytes(ref.server, ref.share, path, creds, MAX_THUMB_BYTES)
                if (bytes != null && bytes.isNotEmpty()) {
                    found = bytes
                    break
                }
            }
            if (cancelFlag?.get() == true) null else found
        }
        is ThumbnailRef.VideoFrame -> null
    }

    fun cacheKey(ref: ThumbnailRef): String = when (ref) {
        is ThumbnailRef.HttpUrl -> "http:${ref.url}"
        is ThumbnailRef.SmbFile -> "smb:${ref.server.id}:${ref.share}:${ref.path}"
        is ThumbnailRef.SmbFolderArt -> "smbdir:${ref.server.id}:${ref.share}:${ref.dirPath}"
        is ThumbnailRef.VideoFrame -> when (val t = ref.target) {
            is PlaybackTarget.DirectUrl -> "vframe:http:${t.url}"
            is PlaybackTarget.SmbFile -> "vframe:smb:${t.server.id}:${t.share}:${t.path}:${t.sizeBytes}"
        }
    }

    private fun fetchHttp(url: String): ByteArray? {
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 5000
                requestMethod = "GET"
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.use { ins ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16384)
                    while (out.size() < MAX_THUMB_BYTES) {
                        val n = ins.read(buf, 0, minOf(buf.size, MAX_THUMB_BYTES - out.size()))
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    companion object {
        private const val MAX_THUMB_BYTES = 4 * 1024 * 1024
        private val FOLDER_ART_CANDIDATES = listOf(
            "folder.jpg",
            "folder.png",
            "poster.jpg",
            "poster.png",
            "cover.jpg",
            "cover.png",
            "thumb.jpg",
            "thumb.png",
        )
    }
}
