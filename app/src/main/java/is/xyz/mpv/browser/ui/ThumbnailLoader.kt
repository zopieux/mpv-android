package `is`.xyz.mpv.browser.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.cache.ThumbnailDiskCache
import `is`.xyz.mpv.browser.model.ThumbnailRef
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class ThumbnailLoader(
    private val fetcher: ThumbnailFetcher,
    diskCacheDir: File,
    val diskCache: ThumbnailDiskCache = ThumbnailDiskCache(diskCacheDir),
    private val videoGenerator: VideoThumbnailGenerator? = null,
    maxVideoGenConcurrency: Int = 2,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class ActiveThumbRequest(
        val requestToken: String,
        val targetWidth: Int,
        val targetHeight: Int,
        val job: Job,
        val cancelFlag: AtomicBoolean,
    )

    private data class VideoFailureState(
        val attempts: Int,
        val retryAfterMs: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val primaryFetchSemaphore = Semaphore(4)
    private val videoGenSemaphore = Semaphore(maxVideoGenConcurrency.coerceAtLeast(1))
    private val activeCancelFlags = ConcurrentHashMap.newKeySet<AtomicBoolean>()
    private val memoryCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val missingCache = ConcurrentHashMap<String, Boolean>()
    private val videoFailures = ConcurrentHashMap<String, VideoFailureState>()
    private val inFlightCount = MutableStateFlow(0)

    val isIdle: Boolean
        get() = inFlightCount.value == 0

    suspend fun awaitIdle(settleMs: Long = 200L) {
        while (true) {
            inFlightCount.first { it == 0 }
            if (settleMs <= 0L) return
            delay(settleMs)
            if (inFlightCount.value == 0) return
        }
    }

    fun cancelPending() {
        val it = activeCancelFlags.iterator()
        while (it.hasNext()) {
            it.next().set(true)
            it.remove()
        }
        scope.coroutineContext.cancelChildren()
        // Allow transient video failures to retry immediately upon returning to a folder.
        val failIt = videoFailures.entries.iterator()
        while (failIt.hasNext()) {
            if (failIt.next().value.attempts < MAX_VIDEO_ATTEMPTS) {
                failIt.remove()
            }
        }
    }

    fun cancel(imageView: ImageView) {
        val oldReq = imageView.getTag(R.id.thumbView) as? ActiveThumbRequest
        oldReq?.cancelFlag?.set(true)
        oldReq?.job?.cancel()
        imageView.setTag(R.id.thumbView, null)
        imageView.setTag(R.id.placeholderIcon, null)
    }

    private fun isVideoSuppressed(key: String): Boolean {
        val state = videoFailures[key] ?: return false
        return state.attempts >= MAX_VIDEO_ATTEMPTS || clockMs() < state.retryAfterMs
    }

    fun load(
        imageView: ImageView,
        placeholder: View?,
        ref: ThumbnailRef?,
        targetWidth: Int,
        targetHeight: Int,
        fallbackVideoRef: ThumbnailRef.VideoFrame? = null,
    ) {
        val oldReq = imageView.getTag(R.id.thumbView) as? ActiveThumbRequest
        val effectiveFallback = if (videoGenerator != null) fallbackVideoRef else null
        val primaryKey = ref?.let { fetcher.cacheKey(it) }
        val fallbackKey = effectiveFallback?.let { fetcher.cacheKey(it) }

        if (primaryKey == null && fallbackKey == null) {
            cancel(imageView)
            imageView.setImageDrawable(null)
            placeholder?.visibility = View.VISIBLE
            return
        }

        val requestToken = "${primaryKey.orEmpty()}|${fallbackKey.orEmpty()}"
        val cachedBmp = primaryKey?.let { memoryCache.get("$it@${targetWidth}x$targetHeight") }
            ?: fallbackKey?.let { memoryCache.get("$it@${targetWidth}x$targetHeight") }
        if (cachedBmp != null) {
            cancel(imageView)
            imageView.setImageBitmap(cachedBmp)
            placeholder?.visibility = View.GONE
            return
        }

        if (oldReq != null &&
            oldReq.requestToken == requestToken &&
            oldReq.targetWidth == targetWidth &&
            oldReq.targetHeight == targetHeight &&
            oldReq.job.isActive &&
            !oldReq.cancelFlag.get()
        ) {
            return
        }

        cancel(imageView)
        imageView.setImageDrawable(null)
        placeholder?.visibility = View.VISIBLE

        val primaryExhausted = primaryKey == null || missingCache.containsKey(primaryKey)
        val fallbackExhausted = fallbackKey == null || isVideoSuppressed(fallbackKey)
        if (primaryExhausted && fallbackExhausted) {
            return
        }

        imageView.setTag(R.id.placeholderIcon, requestToken)
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlags += cancelFlag
        inFlightCount.update { it + 1 }
        val job = scope.launch {
            try {
                val resolved = resolveBytes(ref, effectiveFallback, cancelFlag) ?: return@launch
                ensureActive()
                val (resolvedKey, bytes) = resolved
                val bmp = decodeSampled(bytes, targetWidth, targetHeight) ?: return@launch
                val memKey = "$resolvedKey@${targetWidth}x$targetHeight"
                withContext(Dispatchers.Main) {
                    if (imageView.getTag(R.id.placeholderIcon) != requestToken) return@withContext
                    memoryCache.put(memKey, bmp)
                    imageView.setImageBitmap(bmp)
                    placeholder?.visibility = View.GONE
                }
            } finally {
                cancelFlag.set(true)
                activeCancelFlags -= cancelFlag
            }
        }
        imageView.setTag(R.id.thumbView, ActiveThumbRequest(requestToken, targetWidth, targetHeight, job, cancelFlag))
        job.invokeOnCompletion {
            activeCancelFlags -= cancelFlag
            inFlightCount.update { (it - 1).coerceAtLeast(0) }
        }
    }

    internal suspend fun resolveBytes(
        primaryRef: ThumbnailRef?,
        fallbackVideoRef: ThumbnailRef.VideoFrame?,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
    ): Pair<String, ByteArray>? {
        val primaryKey = primaryRef?.let { fetcher.cacheKey(it) }
        val fallbackKey = fallbackVideoRef?.let { fetcher.cacheKey(it) }

        if (primaryKey != null) {
            diskCache.get(primaryKey)?.let { return primaryKey to it }
        }
        if (fallbackKey != null) {
            diskCache.get(fallbackKey)?.let { return fallbackKey to it }
        }

        if (primaryRef != null && primaryKey != null && !missingCache.containsKey(primaryKey)) {
            if (cancelFlag.get()) return null
            var primaryResult: Pair<String, ByteArray>? = null
            primaryFetchSemaphore.withPermit {
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) return@withPermit
                diskCache.get(primaryKey)?.let {
                    primaryResult = primaryKey to it
                    return@withPermit
                }
                if (missingCache.containsKey(primaryKey)) return@withPermit

                var primaryThrew = false
                val fetched = try {
                    fetcher.fetchBytes(primaryRef, cancelFlag)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    primaryThrew = true
                    Log.w(TAG, "Primary thumbnail fetch failed for $primaryKey: ${t.message}")
                    null
                }
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) return@withPermit
                if (fetched != null && fetched.isNotEmpty()) {
                    diskCache.put(primaryKey, fetched)
                    primaryResult = primaryKey to fetched
                } else if (!primaryThrew) {
                    missingCache[primaryKey] = true
                }
            }
            if (primaryResult != null || cancelFlag.get()) return primaryResult
        }

        if (fallbackVideoRef != null && fallbackKey != null && videoGenerator != null && !isVideoSuppressed(fallbackKey)) {
            if (cancelFlag.get()) return null
            return videoGenSemaphore.withPermit {
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) return@withPermit null
                diskCache.get(fallbackKey)?.let { return@withPermit fallbackKey to it }
                if (isVideoSuppressed(fallbackKey)) return@withPermit null

                val generated = try {
                    videoGenerator.generateJpeg(
                        fallbackVideoRef.target,
                        GEN_MAX_WIDTH,
                        GEN_MAX_HEIGHT,
                        fallbackVideoRef.seekFraction,
                        cancelFlag,
                    )
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Log.w(TAG, "Video thumbnail generation threw for $fallbackKey: ${t.message}")
                    null
                }
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) return@withPermit null
                if (generated != null && generated.isNotEmpty()) {
                    videoFailures.remove(fallbackKey)
                    diskCache.put(fallbackKey, generated)
                    fallbackKey to generated
                } else {
                    val nextAttempts = (videoFailures[fallbackKey]?.attempts ?: 0) + 1
                    val retryAfter = if (nextAttempts >= MAX_VIDEO_ATTEMPTS) {
                        Long.MAX_VALUE
                    } else {
                        clockMs() + VIDEO_RETRY_COOLDOWN_MS
                    }
                    videoFailures[fallbackKey] = VideoFailureState(nextAttempts, retryAfter)
                    Log.w(TAG, "Video thumbnail generation failed for $fallbackKey (attempt=$nextAttempts)")
                    null
                }
            }
        }
        return null
    }

    fun cacheKey(ref: ThumbnailRef): String = fetcher.cacheKey(ref)

    fun isCachedOnDisk(ref: ThumbnailRef): Boolean {
        val key = fetcher.cacheKey(ref)
        return diskCache.contains(key)
    }

    fun isVideoFrameSuppressed(ref: ThumbnailRef.VideoFrame): Boolean =
        isVideoSuppressed(fetcher.cacheKey(ref))

    /**
     * Generates a single low-priority video frame directly to disk cache without counting toward
     * high-priority [inFlightCount].
     */
    suspend fun generateVideoFrameToDisk(
        ref: ThumbnailRef.VideoFrame,
        cancelFlag: AtomicBoolean,
    ): Boolean {
        val gen = videoGenerator ?: return false
        val key = fetcher.cacheKey(ref)
        if (diskCache.get(key) != null) return true
        if (isVideoSuppressed(key) || cancelFlag.get()) return false
        return videoGenSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) return@withPermit false
            if (diskCache.get(key) != null) return@withPermit true
            if (isVideoSuppressed(key)) return@withPermit false

            val generated = try {
                gen.generateJpeg(ref.target, GEN_MAX_WIDTH, GEN_MAX_HEIGHT, ref.seekFraction, cancelFlag)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Preview thumbnail generation threw for $key: ${t.message}")
                null
            }
            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) return@withPermit false
            if (generated != null && generated.isNotEmpty()) {
                videoFailures.remove(key)
                diskCache.put(key, generated)
                true
            } else {
                val nextAttempts = (videoFailures[key]?.attempts ?: 0) + 1
                val retryAfter = if (nextAttempts >= MAX_VIDEO_ATTEMPTS) {
                    Long.MAX_VALUE
                } else {
                    clockMs() + VIDEO_RETRY_COOLDOWN_MS
                }
                videoFailures[key] = VideoFailureState(nextAttempts, retryAfter)
                false
            }
        }
    }

    fun loadCachedOnly(
        imageView: ImageView,
        placeholder: View?,
        ref: ThumbnailRef,
        targetWidth: Int,
        targetHeight: Int,
    ) {
        val key = fetcher.cacheKey(ref)
        val memKey = "$key@${targetWidth}x$targetHeight"
        val cachedBmp = memoryCache.get(memKey)
        if (cachedBmp != null) {
            cancel(imageView)
            imageView.setImageBitmap(cachedBmp)
            placeholder?.visibility = View.GONE
            return
        }
        cancel(imageView)
        val requestToken = "cached|$key"
        imageView.setTag(R.id.placeholderIcon, requestToken)
        val cancelFlag = AtomicBoolean(false)
        val job = scope.launch {
            val bytes = diskCache.get(key) ?: return@launch
            ensureActive()
            val bmp = decodeSampled(bytes, targetWidth, targetHeight) ?: return@launch
            withContext(Dispatchers.Main) {
                if (imageView.getTag(R.id.placeholderIcon) != requestToken) return@withContext
                memoryCache.put(memKey, bmp)
                imageView.setImageBitmap(bmp)
                placeholder?.visibility = View.GONE
            }
        }
        imageView.setTag(R.id.thumbView, ActiveThumbRequest(requestToken, targetWidth, targetHeight, job, cancelFlag))
    }

    fun invalidateRefs(refs: Collection<ThumbnailRef>) {
        if (refs.isEmpty()) return
        val keys = refs.map { fetcher.cacheKey(it) }.toSet()
        for (key in keys) {
            missingCache.remove(key)
            videoFailures.remove(key)
        }
        diskCache.removeAll(keys)
        val snapshot = memoryCache.snapshot() ?: emptyMap()
        for (memKey in snapshot.keys) {
            if (keys.any { memKey.startsWith("$it@") }) {
                memoryCache.remove(memKey)
            }
        }
    }

    private fun decodeSampled(bytes: ByteArray, reqWidth: Int, reqHeight: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var inSampleSize = 1
        val targetW = reqWidth.coerceAtLeast(96)
        val targetH = reqHeight.coerceAtLeast(96)
        if (bounds.outHeight > targetH || bounds.outWidth > targetW) {
            val halfH = bounds.outHeight / 2
            val halfW = bounds.outWidth / 2
            while ((halfH / inSampleSize) >= targetH && (halfW / inSampleSize) >= targetW) {
                inSampleSize *= 2
            }
        }

        val opts = BitmapFactory.Options().apply { this.inSampleSize = inSampleSize }
        return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) }.getOrNull()
    }

    companion object {
        private const val TAG = "ThumbnailLoader"
        private const val GEN_MAX_WIDTH = 360
        private const val GEN_MAX_HEIGHT = 240
        private const val MAX_VIDEO_ATTEMPTS = 2
        private const val VIDEO_RETRY_COOLDOWN_MS = 15_000L
    }
}
