package `is`.xyz.mpv.browser.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.cache.ThumbnailDiskCache
import `is`.xyz.mpv.browser.cache.VideoDurationCache
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.KeyValueStore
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
    private val videoDurationCache: VideoDurationCache? = null,
    private val failureStore: KeyValueStore? = null,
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

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val primaryFetchSemaphore = Semaphore(4)
    private val videoGenSemaphore = Semaphore(maxVideoGenConcurrency.coerceAtLeast(1))
    private val activeCancelFlags = ConcurrentHashMap.newKeySet<AtomicBoolean>()
    private val memoryCache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val missingCache = ConcurrentHashMap<String, Boolean>()
    private val failedVideoTargets = ConcurrentHashMap.newKeySet<String>()
    private val inFlightCount = MutableStateFlow(0)

    init {
        failureStore?.getAll()?.keys?.forEach { fullKey ->
            if (fullKey.startsWith(FAILURE_KEY_PREFIX)) {
                failedVideoTargets.add(fullKey.removePrefix(FAILURE_KEY_PREFIX))
            }
        }
    }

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
    }

    fun cancel(imageView: ImageView) {
        val oldReq = imageView.getTag(R.id.thumbView) as? ActiveThumbRequest
        oldReq?.cancelFlag?.set(true)
        oldReq?.job?.cancel()
        imageView.setTag(R.id.thumbView, null)
        imageView.setTag(R.id.placeholderIcon, null)
    }

    private fun isVideoSuppressed(target: PlaybackTarget): Boolean =
        failedVideoTargets.contains(VideoDurationCache.keyOf(target))

    private fun recordVideoFailure(target: PlaybackTarget) {
        val targetKey = VideoDurationCache.keyOf(target)
        if (failedVideoTargets.add(targetKey)) {
            failureStore?.putString(FAILURE_KEY_PREFIX + targetKey, "1")
        }
        videoDurationCache?.markUnavailable(target)
    }

    private fun clearVideoFailure(target: PlaybackTarget) {
        val targetKey = VideoDurationCache.keyOf(target)
        if (failedVideoTargets.remove(targetKey)) {
            failureStore?.remove(FAILURE_KEY_PREFIX + targetKey)
        }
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
        val fallbackExhausted = effectiveFallback == null || isVideoSuppressed(effectiveFallback.target)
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

        if (fallbackVideoRef != null && fallbackKey != null && videoGenerator != null && !isVideoSuppressed(fallbackVideoRef.target)) {
            if (cancelFlag.get()) return null
            return videoGenSemaphore.withPermit {
                currentCoroutineContext().ensureActive()
                if (cancelFlag.get()) return@withPermit null
                diskCache.get(fallbackKey)?.let { return@withPermit fallbackKey to it }
                if (isVideoSuppressed(fallbackVideoRef.target)) return@withPermit null

                val generated = try {
                    videoGenerator.generate(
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
                if (generated != null && generated.jpegBytes.isNotEmpty()) {
                    clearVideoFailure(fallbackVideoRef.target)
                    diskCache.put(fallbackKey, generated.jpegBytes)
                    val dur = generated.durationSeconds
                    if (dur != null && dur > 0) {
                        videoDurationCache?.put(fallbackVideoRef.target, dur)
                    } else {
                        videoDurationCache?.markUnavailable(fallbackVideoRef.target)
                    }
                    fallbackKey to generated.jpegBytes
                } else {
                    recordVideoFailure(fallbackVideoRef.target)
                    Log.w(TAG, "Video thumbnail generation failed for $fallbackKey; cached as failed")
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

    fun isPrimaryOrFallbackCachedOrExhausted(
        primaryRef: ThumbnailRef?,
        fallbackVideoRef: ThumbnailRef.VideoFrame?,
    ): Boolean {
        val effectiveFallback = if (videoGenerator != null) fallbackVideoRef else null
        val primaryKey = primaryRef?.let { fetcher.cacheKey(it) }
        val fallbackKey = effectiveFallback?.let { fetcher.cacheKey(it) }
        val needsDurationBackfill = effectiveFallback != null &&
            videoDurationCache != null &&
            !videoDurationCache.hasRecord(effectiveFallback.target) &&
            !isVideoSuppressed(effectiveFallback.target)
        if (needsDurationBackfill) return false
        if (primaryKey != null && diskCache.contains(primaryKey)) return true
        if (fallbackKey != null && diskCache.contains(fallbackKey)) return true
        val primaryDone = primaryKey == null || missingCache.containsKey(primaryKey)
        val fallbackDone = effectiveFallback == null || isVideoSuppressed(effectiveFallback.target)
        return primaryDone && fallbackDone
    }

    suspend fun prefetchToDisk(
        primaryRef: ThumbnailRef?,
        fallbackVideoRef: ThumbnailRef.VideoFrame?,
        cancelFlag: AtomicBoolean,
    ): Boolean {
        val effectiveFallback = if (videoGenerator != null) fallbackVideoRef else null
        if (primaryRef == null && effectiveFallback == null) return false
        val primaryOk = resolveBytes(primaryRef, effectiveFallback, cancelFlag) != null
        if (!cancelFlag.get() &&
            effectiveFallback != null &&
            videoDurationCache != null &&
            !videoDurationCache.hasRecord(effectiveFallback.target) &&
            !isVideoSuppressed(effectiveFallback.target)
        ) {
            return generateVideoFrameToDisk(effectiveFallback, cancelFlag, forceIfMissingDuration = true) || primaryOk
        }
        return primaryOk
    }

    fun isVideoFrameSuppressed(ref: ThumbnailRef.VideoFrame): Boolean =
        isVideoSuppressed(ref.target)

    /**
     * Generates a single low-priority video frame directly to disk cache without counting toward
     * high-priority [inFlightCount].
     */
    suspend fun generateVideoFrameToDisk(
        ref: ThumbnailRef.VideoFrame,
        cancelFlag: AtomicBoolean,
        forceIfMissingDuration: Boolean = false,
    ): Boolean {
        val gen = videoGenerator ?: return false
        val key = fetcher.cacheKey(ref)
        fun needsDuration(): Boolean =
            forceIfMissingDuration && videoDurationCache != null && !videoDurationCache.hasRecord(ref.target)
        if (diskCache.contains(key) && !needsDuration()) return true
        if (isVideoSuppressed(ref.target) || cancelFlag.get()) return false
        return videoGenSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) return@withPermit false
            if (diskCache.contains(key) && !needsDuration()) return@withPermit true
            if (isVideoSuppressed(ref.target)) return@withPermit false

            val generated = try {
                gen.generate(ref.target, GEN_MAX_WIDTH, GEN_MAX_HEIGHT, ref.seekFraction, cancelFlag)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Preview thumbnail generation threw for $key: ${t.message}")
                null
            }
            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) return@withPermit false
            if (generated != null && generated.jpegBytes.isNotEmpty()) {
                clearVideoFailure(ref.target)
                diskCache.put(key, generated.jpegBytes)
                val dur = generated.durationSeconds
                if (dur != null && dur > 0) {
                    videoDurationCache?.put(ref.target, dur)
                } else {
                    videoDurationCache?.markUnavailable(ref.target)
                }
                true
            } else {
                recordVideoFailure(ref.target)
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
        }
        val clearedFailureKeys = mutableListOf<String>()
        for (ref in refs) {
            if (ref is ThumbnailRef.VideoFrame) {
                val targetKey = VideoDurationCache.keyOf(ref.target)
                if (failedVideoTargets.remove(targetKey)) {
                    clearedFailureKeys += FAILURE_KEY_PREFIX + targetKey
                }
            }
        }
        if (clearedFailureKeys.isNotEmpty()) {
            failureStore?.removeAll(clearedFailureKeys)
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
        private const val FAILURE_KEY_PREFIX = "vfail:"
    }
}
