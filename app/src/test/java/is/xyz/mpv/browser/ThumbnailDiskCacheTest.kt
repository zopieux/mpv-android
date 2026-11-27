package `is`.xyz.mpv.browser

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import `is`.xyz.mpv.browser.cache.DiskSpaceInfo
import `is`.xyz.mpv.browser.cache.DiskSpaceProvider
import `is`.xyz.mpv.browser.cache.ThumbnailDiskCache
import java.io.File
import java.util.concurrent.atomic.AtomicLong

class ThumbnailDiskCacheTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun enforcesTenPercentDiskReserveWithLruEviction() {
        val dir = tmp.newFolder("thumbs-reserve")
        val clock = AtomicLong(1000L)
        // Total disk = 1000 bytes, 10% reserve = 100 bytes; 300 bytes usable when cache is empty => budget = 200 bytes.
        val totalDisk = 1000L
        val nonCacheUsed = 700L
        val cache = ThumbnailDiskCache(
            cacheDir = dir,
            spaceProvider = object : DiskSpaceProvider {
                override fun query(dir: File): DiskSpaceInfo {
                    val cacheBytes = dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }?.sumOf { it.length() } ?: 0L
                    return DiskSpaceInfo(totalDisk, (totalDisk - nonCacheUsed - cacheBytes).coerceAtLeast(0L))
                }
            },
            clockMs = { clock.addAndGet(100L) },
        )

        assertEquals(200L, cache.effectiveMaxBytes())
        assertTrue(cache.put("k1", ByteArray(80) { 1 }))
        assertTrue(cache.put("k2", ByteArray(80) { 2 }))
        // Touch k1 so k2 becomes the least-recently-used entry.
        assertNotNull(cache.get("k1"))

        assertTrue(cache.put("k3", ByteArray(80) { 3 }))
        assertNotNull(cache.get("k1"))
        assertNull(cache.get("k2"))
        assertNotNull(cache.get("k3"))
        assertTrue(cache.totalSizeBytes() <= 200L)

        // An oversized item exceeding the entire reserve budget must not be kept.
        assertFalse(cache.put("huge", ByteArray(250) { 9 }))
        assertNull(cache.get("huge"))
    }

    @Test
    fun usesFallback2GbMaxWhenDiskInfoUnavailableAndSupportsFolderRemove() {
        val dir = tmp.newFolder("thumbs-fallback")
        val clock = AtomicLong(1000L)
        val unavailable = object : DiskSpaceProvider {
            override fun query(dir: File): DiskSpaceInfo? = null
        }
        val defaultCache = ThumbnailDiskCache(dir, spaceProvider = unavailable, clockMs = { clock.addAndGet(100L) })
        assertEquals(2L * 1024L * 1024L * 1024L, defaultCache.effectiveMaxBytes())

        val smallCapCache = ThumbnailDiskCache(
            cacheDir = dir,
            fallbackMaxBytes = 150L,
            spaceProvider = unavailable,
            clockMs = { clock.addAndGet(100L) },
        )
        assertTrue(smallCapCache.put("folderA/1", ByteArray(60) { 4 }))
        assertTrue(smallCapCache.put("folderA/2", ByteArray(60) { 5 }))
        assertTrue(smallCapCache.put("folderB/1", ByteArray(60) { 6 }))
        assertNull(smallCapCache.get("folderA/1"))
        assertArrayEquals(ByteArray(60) { 5 }, smallCapCache.get("folderA/2"))
        assertArrayEquals(ByteArray(60) { 6 }, smallCapCache.get("folderB/1"))

        // Refreshing folderA removes folderA entries while keeping folderB entries cached.
        smallCapCache.removeAll(listOf("folderA/1", "folderA/2"))
        assertNull(smallCapCache.get("folderA/2"))
        assertNotNull(smallCapCache.get("folderB/1"))
    }
}
