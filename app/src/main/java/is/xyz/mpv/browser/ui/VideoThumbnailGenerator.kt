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
    ): ByteArray? = generateJpeg(target, maxWidth, maxHeight, seekFraction, cancelFlag)

    override suspend fun generateJpeg(
        target: PlaybackTarget,
        maxWidth: Int,
        maxHeight: Int,
        seekFraction: Float,
        cancelFlag: AtomicBoolean,
    ): ByteArray? = withContext(Dispatchers.IO) {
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

            val bmp = Bitmap.createBitmap(payload, 2, w, w, h, Bitmap.Config.ARGB_8888)
            try {
                val out = ByteArrayOutputStream()
                if (!bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)) {
                    return@withContext null
                }
                out.toByteArray()
            } finally {
                bmp.recycle()
            }
        } finally {
            tempStream?.close()
        }
    }
}
