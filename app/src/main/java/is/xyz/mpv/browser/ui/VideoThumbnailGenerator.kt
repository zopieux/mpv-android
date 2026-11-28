package `is`.xyz.mpv.browser.ui

import android.graphics.Bitmap
import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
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
    private val seekFraction: Float = ThumbnailRef.VideoFrame.DEFAULT_SEEK_FRACTION,
    private val jpegQuality: Int = DEFAULT_JPEG_QUALITY,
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
            if (payload.size < MIN_PAYLOAD_INTS || cancelFlag.get()) return@withContext null

            val w = payload[0]
            val h = payload[1]
            val pixelEnd = PAYLOAD_PIXEL_OFFSET + w * h
            if (w <= 0 || h <= 0 || payload.size < pixelEnd) return@withContext null
            val durationSec = if (payload.size > pixelEnd && payload[pixelEnd] > 0) payload[pixelEnd] else null

            val bmp = Bitmap.createBitmap(payload, PAYLOAD_PIXEL_OFFSET, w, w, h, Bitmap.Config.ARGB_8888)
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

    companion object {
        private const val DEFAULT_JPEG_QUALITY = 82
        private const val PAYLOAD_PIXEL_OFFSET = 2
        private const val MIN_PAYLOAD_INTS = 3
    }
}
