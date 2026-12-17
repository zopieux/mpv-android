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
import `is`.xyz.mpv.browser.model.BrowseItem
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
import kotlinx.coroutines.ensureActive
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
    maxVideoGenConcurrency: Int = DEFAULT_VIDEO_GEN_CONCURRENCY,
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
    private val primaryFetchSemaphore = Semaphore(PRIMARY_FETCH_CONCURRENCY)
    private val videoGenSemaphore = Semaphore(maxVideoGenConcurrency.coerceAtLeast(1))
    private val activeCancelFlags = ConcurrentHashMap.newKeySet<AtomicBoolean>()
    private val memoryCache = object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val missingCache = ConcurrentHashMap<String, Boolean>()
    private val failedVideoTargets = ConcurrentHashMap.newKeySet<String>()
    private val failedVideoFrames = ConcurrentHashMap.newKeySet<String>()
    private val inFlightLock = Any()
    private var inFlightCount = 0
    private val idleTracker = IdleTracker(initiallyIdle = true)

    init {
        failureStore?.getAll()?.keys?.forEach { fullKey ->
            when {
                fullKey.startsWith(FAILURE_KEY_PREFIX) ->
                    failedVideoTargets.add(fullKey.removePrefix(FAILURE_KEY_PREFIX))
                fullKey.startsWith(FRAME_FAILURE_KEY_PREFIX) ->
                    failedVideoFrames.add(fullKey.removePrefix(FRAME_FAILURE_KEY_PREFIX))
            }
        }
    }

    val isIdle: Boolean
        get() = idleTracker.isIdle

    suspend fun awaitIdle(settleMs: Long = IdleTracker.DEFAULT_SETTLE_MS) =
        idleTracker.awaitIdle(settleMs)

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

    private fun isVideoTargetSuppressed(target: PlaybackTarget): Boolean =
        failedVideoTargets.contains(VideoDurationCache.keyOf(target))

    private fun recordFailure(set: MutableSet<String>, prefix: String, key: String) {
        if (set.add(key)) {
            failureStore?.putString(prefix + key, "1")
        }
    }

    private fun clearFailure(set: MutableSet<String>, prefix: String, key: String) {
        if (set.remove(key)) {
            failureStore?.remove(prefix + key)
        }
    }

    private fun recordVideoTargetFailure(target: PlaybackTarget) {
        recordFailure(failedVideoTargets, FAILURE_KEY_PREFIX, VideoDurationCache.keyOf(target))
        videoDurationCache?.markUnavailable(target)
    }

    private fun clearVideoTargetFailure(target: PlaybackTarget) =
        clearFailure(failedVideoTargets, FAILURE_KEY_PREFIX, VideoDurationCache.keyOf(target))

    private fun recordVideoFrameFailure(frameKey: String) {
        recordFailure(failedVideoFrames, FRAME_FAILURE_KEY_PREFIX, frameKey)
    }

    private fun clearVideoFrameFailure(frameKey: String) {
        clearFailure(failedVideoFrames, FRAME_FAILURE_KEY_PREFIX, frameKey)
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

        imageView.setTag(R.id.placeholderIcon, requestToken)
        val cancelFlag = AtomicBoolean(false)
        activeCancelFlags += cancelFlag
        synchronized(inFlightLock) {
            inFlightCount++
            idleTracker.isIdle = false
        }
        val job = scope.launch {
            try {
                val resolved = resolveDecoded(ref, effectiveFallback, cancelFlag) { bytes ->
                    decodeSampled(bytes, targetWidth, targetHeight)
                } ?: return@launch
                ensureActive()
                val (resolvedKey, bmp) = resolved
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
            synchronized(inFlightLock) {
                inFlightCount = (inFlightCount - 1).coerceAtLeast(0)
                idleTracker.isIdle = inFlightCount == 0
            }
        }
    }

    internal suspend fun <T : Any> resolveDecoded(
        primaryRef: ThumbnailRef?,
        fallbackVideoRef: ThumbnailRef.VideoFrame?,
        cancelFlag: AtomicBoolean = AtomicBoolean(false),
        decode: (ByteArray) -> T?,
    ): Pair<String, T>? {
        fun tryDecodeOrEvict(key: String, bytes: ByteArray): T? {
            decode(bytes)?.let { return it }
            diskCache.remove(key)
            return null
        }

        val (resolvedKey, bytes) = resolveBytes(primaryRef, fallbackVideoRef, cancelFlag) ?: return null
        currentCoroutineContext().ensureActive()
        tryDecodeOrEvict(resolvedKey, bytes)?.let { return resolvedKey to it }

        val primaryKey = primaryRef?.let { fetcher.cacheKey(it) }
        if (primaryKey != null && resolvedKey == primaryKey) {
            missingCache[primaryKey] = true
            if (fallbackVideoRef != null) {
                val (fbKey, fbBytes) = resolveBytes(null, fallbackVideoRef, cancelFlag) ?: return null
                currentCoroutineContext().ensureActive()
                tryDecodeOrEvict(fbKey, fbBytes)?.let { return fbKey to it }
            }
        }
        return null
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
            diskCache.get(fallbackKey)?.let {
                // Clear stale target-level failures from older builds when the resting frame is cached on disk.
                clearVideoTargetFailure(fallbackVideoRef.target)
                return fallbackKey to it
            }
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

        if (fallbackVideoRef != null && fallbackKey != null && videoGenerator != null) {
            generateAndCacheVideoFrame(fallbackVideoRef, cancelFlag, forceIfMissingDuration = false)?.let {
                return it
            }
        }
        return null
    }

    fun cacheKey(ref: ThumbnailRef): String = fetcher.cacheKey(ref)

    fun isCachedOnDisk(ref: ThumbnailRef): Boolean {
        val key = fetcher.cacheKey(ref)
        return diskCache.contains(key)
    }

    fun availablePreviewRefs(item: BrowseItem): List<ThumbnailRef> {
        val capacity = ThumbnailRef.VideoFrame.PREVIEW_SEEK_FRACTIONS.size + 1
        val result = ArrayList<ThumbnailRef>(capacity)
        val seenKeys = HashSet<String>(capacity)
        item.thumbnail?.let { primary ->
            if (isCachedOnDisk(primary) && seenKeys.add(cacheKey(primary))) {
                result += primary
            }
        }
        for (frame in item.previewVideoThumbnails()) {
            if (isCachedOnDisk(frame) && seenKeys.add(cacheKey(frame))) {
                result += frame
            }
        }
        return result
    }

    fun isPrimaryOrFallbackCachedOrExhausted(
        primaryRef: ThumbnailRef?,
        fallbackVideoRef: ThumbnailRef.VideoFrame?,
    ): Boolean {
        val effectiveFallback = if (videoGenerator != null) fallbackVideoRef else null
        val primaryKey = primaryRef?.let { fetcher.cacheKey(it) }
        val fallbackKey = effectiveFallback?.let { fetcher.cacheKey(it) }
        if (effectiveFallback != null && needsDuration(effectiveFallback, forceIfMissingDuration = true) &&
            !isVideoFrameSuppressed(effectiveFallback)
        ) {
            return false
        }
        if (primaryKey != null && diskCache.contains(primaryKey)) return true
        if (fallbackKey != null && diskCache.contains(fallbackKey)) return true
        val primaryDone = primaryKey == null || missingCache.containsKey(primaryKey)
        val fallbackDone = effectiveFallback == null || isVideoFrameSuppressed(effectiveFallback)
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
            needsDuration(effectiveFallback, forceIfMissingDuration = true) &&
            !isVideoFrameSuppressed(effectiveFallback)
        ) {
            return generateVideoFrameToDisk(effectiveFallback, cancelFlag, forceIfMissingDuration = true) || primaryOk
        }
        return primaryOk
    }

    fun isVideoFrameSuppressed(ref: ThumbnailRef.VideoFrame): Boolean =
        isVideoTargetSuppressed(ref.target) || failedVideoFrames.contains(fetcher.cacheKey(ref))

    suspend fun generateVideoFrameToDisk(
        ref: ThumbnailRef.VideoFrame,
        cancelFlag: AtomicBoolean,
        forceIfMissingDuration: Boolean = false,
    ): Boolean {
        if (videoGenerator == null) return false
        val key = fetcher.cacheKey(ref)
        if (diskCache.contains(key) && !needsDuration(ref, forceIfMissingDuration)) return true
        return generateAndCacheVideoFrame(ref, cancelFlag, forceIfMissingDuration) != null
    }

    private fun needsDuration(ref: ThumbnailRef.VideoFrame, forceIfMissingDuration: Boolean): Boolean =
        forceIfMissingDuration && videoDurationCache != null && !videoDurationCache.hasRecord(ref.target)

    private suspend fun generateAndCacheVideoFrame(
        ref: ThumbnailRef.VideoFrame,
        cancelFlag: AtomicBoolean,
        forceIfMissingDuration: Boolean,
    ): Pair<String, ByteArray>? {
        val gen = videoGenerator ?: return null
        if (isVideoFrameSuppressed(ref) || cancelFlag.get()) return null
        val key = fetcher.cacheKey(ref)
        return videoGenSemaphore.withPermit {
            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) return@withPermit null
            if (!needsDuration(ref, forceIfMissingDuration)) {
                diskCache.get(key)?.let { return@withPermit key to it }
            }
            if (isVideoFrameSuppressed(ref)) return@withPermit null

            val generated = try {
                gen.generate(ref.target, GEN_MAX_WIDTH, GEN_MAX_HEIGHT, ref.seekFraction, cancelFlag)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "Video thumbnail generation threw for $key: ${t.message}")
                null
            }
            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) return@withPermit null
            if (generated != null && generated.jpegBytes.isNotEmpty()) {
                clearVideoTargetFailure(ref.target)
                clearVideoFrameFailure(key)
                diskCache.put(key, generated.jpegBytes)
                val dur = generated.durationSeconds
                if (dur != null && dur > 0) {
                    videoDurationCache?.put(ref.target, dur)
                } else {
                    videoDurationCache?.markUnavailable(ref.target)
                }
                key to generated.jpegBytes
            } else {
                if (ref.seekFraction == ThumbnailRef.VideoFrame.DEFAULT_SEEK_FRACTION && !diskCache.contains(key)) {
                    recordVideoTargetFailure(ref.target)
                } else if (ref.seekFraction != ThumbnailRef.VideoFrame.DEFAULT_SEEK_FRACTION) {
                    recordVideoFrameFailure(key)
                } else {
                    videoDurationCache?.markUnavailable(ref.target)
                }
                Log.w(TAG, "Video thumbnail generation failed for $key; cached as failed")
                null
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
            val bmp = decodeSampled(bytes, targetWidth, targetHeight)
            if (bmp == null) {
                diskCache.remove(key)
                return@launch
            }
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
                val frameKey = fetcher.cacheKey(ref)
                if (failedVideoFrames.remove(frameKey)) {
                    clearedFailureKeys += FRAME_FAILURE_KEY_PREFIX + frameKey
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
        val targetW = reqWidth.coerceAtLeast(MIN_DECODE_DIM_PX)
        val targetH = reqHeight.coerceAtLeast(MIN_DECODE_DIM_PX)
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
        private const val PRIMARY_FETCH_CONCURRENCY = 4
        private const val DEFAULT_VIDEO_GEN_CONCURRENCY = 2
        private const val MEMORY_CACHE_BYTES = 12 * 1024 * 1024
        private const val GEN_MAX_WIDTH = 360
        private const val GEN_MAX_HEIGHT = 240
        private const val MIN_DECODE_DIM_PX = 96
        private const val FAILURE_KEY_PREFIX = "vfail:"
        private const val FRAME_FAILURE_KEY_PREFIX = "vffail:"
    }
}
