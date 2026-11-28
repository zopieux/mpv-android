package `is`.xyz.mpv.browser.ui

import android.graphics.Bitmap
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbHttpProxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class GeneratedVideoThumb(
    val jpegBytes: ByteArray,
    val durationSeconds: Int? = null,
)

interface VideoThumbnailGenerator {
    suspend fun generateJpeg(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        cancelFlag: AtomicBoolean,
    ): ByteArray?

    suspend fun generateJpeg(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        seekFraction: Float,
        cancelFlag: AtomicBoolean,
    ): ByteArray? = generateJpeg(target, maxWidth, maxHeight, cancelFlag)

    suspend fun generate(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        seekFraction: Float,
        cancelFlag: AtomicBoolean,
    ): GeneratedVideoThumb? = generateJpeg(target, maxWidth, maxHeight, seekFraction, cancelFlag)?.let {
        GeneratedVideoThumb(it, durationSeconds = null)
    }
}

class FfmpegVideoThumbnailGenerator(
    private val smbHttpProxy: SmbHttpProxy,
    private val credsProvider: (RemoteServer) -> SmbCredentials?,
    private val seekFraction: Float = 0.10f,
    private val jpegQuality: Int = 82,
) : VideoThumbnailGenerator {
    override suspend fun generateJpeg(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        cancelFlag: AtomicBoolean,
    ): ByteArray? = generate(target, maxWidth, maxHeight, seekFraction, cancelFlag)?.jpegBytes

    override suspend fun generateJpeg(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        seekFraction: Float,
        cancelFlag: AtomicBoolean,
    ): ByteArray? = generate(target, maxWidth, maxHeight, seekFraction, cancelFlag)?.jpegBytes

    override suspend fun generate(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        seekFraction: Float,
        cancelFlag: AtomicBoolean,
    ): GeneratedVideoThumb? = withContext(Dispatchers.IO) {
        if (cancelFlag.get()) return@withContext null

        var tempStream: SmbHttpProxy.TemporaryStream? = null
        val url = when (target) {
            is PlaybackTarget.DirectUrl -> target.url
            is PlaybackTarget.LocalFile -> target.path
            is PlaybackTarget.SmbFile -> {
                val creds = credsProvider(target.server) ?: SmbCredentials.GUEST
                smbHttpProxy.registerTemporary(target, creds).also { tempStream = it }.url
            }
        }

        try {
            val payload = MPVLib.extractVideoThumbnail(url, maxWidth, maxHeight, seekFraction, cancelFlag)
                ?: return@withContext null
            if (payload.size < 3 || cancelFlag.get()) return@withContext null

            val w = payload[0]
            val h = payload[1]
            if (w <= 0 || h <= 0 || payload.size < 2 + w * h) return@withContext null
            val durationSec = if (payload.size >= 3 + w * h && payload[2 + w * h] > 0) {
                payload[2 + w * h]
            } else {
                null
            }

            val bmp = Bitmap.createBitmap(payload, 2, w, w, h, Bitmap.Config.ARGB_8888)
            try {
                val out = ByteArrayOutputStream()
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) {
                    return@withContext null
                }
                GeneratedVideoThumb(out.toByteArray(), durationSec)
            } finally {
                bmp.recycle()
            }
        } finally {
            tempStream?.close()
        }
    }
}
