package `is`.xyz.mpv.browser.ui

import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbClient
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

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
            probeFolderArt(cancelFlag) { candidate ->
                val path = if (base.isEmpty()) candidate else "$base/$candidate"
                smbClient.readFileBytes(ref.server, ref.share, path, creds, MAX_THUMB_BYTES)
            }
        }
        is ThumbnailRef.LocalFile -> readLocalFile(File(ref.path))
        is ThumbnailRef.LocalFolderArt -> {
            val dir = File(ref.dirPath)
            probeFolderArt(cancelFlag) { candidate -> readLocalFile(File(dir, candidate)) }
        }
        is ThumbnailRef.VideoFrame -> null
    }

    private inline fun probeFolderArt(
        cancelFlag: AtomicBoolean?,
        readCandidate: (String) -> ByteArray?,
    ): ByteArray? {
        for (candidate in FOLDER_ART_CANDIDATES) {
            if (cancelFlag?.get() == true) return null
            val bytes = readCandidate(candidate)
            if (bytes != null && bytes.isNotEmpty()) {
                return if (cancelFlag?.get() == true) null else bytes
            }
        }
        return null
    }

    fun cacheKey(ref: ThumbnailRef): String = when (ref) {
        is ThumbnailRef.HttpUrl -> "http:${ref.url}"
        is ThumbnailRef.SmbFile -> "smb:${ref.server.id}:${ref.share}:${ref.path}"
        is ThumbnailRef.SmbFolderArt -> "smbdir:${ref.server.id}:${ref.share}:${ref.dirPath}"
        is ThumbnailRef.LocalFile -> "local:${ref.path}"
        is ThumbnailRef.LocalFolderArt -> "localdir:${ref.dirPath}"
        is ThumbnailRef.VideoFrame -> {
            val base = "vframe:${ref.target.mediaCacheKey}"
            if (ref.seekFraction == ThumbnailRef.VideoFrame.DEFAULT_SEEK_FRACTION) {
                base
            } else {
                "$base:f${(ref.seekFraction * SEEK_PERCENT_SCALE).roundToInt()}"
            }
        }
    }

    private fun readLocalFile(file: File): ByteArray? = runCatching {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_THUMB_BYTES) return@runCatching null
        file.readBytes()
    }.getOrNull()

    private fun fetchHttp(url: String): ByteArray? {
        return runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = HTTP_CONNECT_TIMEOUT_MS
                readTimeout = HTTP_READ_TIMEOUT_MS
                requestMethod = "GET"
            }
            try {
                if (conn.responseCode !in HTTP_OK_RANGE) return@runCatching null
                conn.inputStream.use { ins ->
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(IO_BUFFER_BYTES)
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
        private const val HTTP_CONNECT_TIMEOUT_MS = 3_000
        private const val HTTP_READ_TIMEOUT_MS = 5_000
        private val HTTP_OK_RANGE = 200..299
        private const val IO_BUFFER_BYTES = 16 * 1024
        private const val SEEK_PERCENT_SCALE = 100f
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
