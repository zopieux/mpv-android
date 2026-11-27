package `is`.xyz.mpv.browser

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.cache.ThumbnailDiskCache
import `is`.xyz.mpv.browser.discovery.UpnpDiscovery
import `is`.xyz.mpv.browser.discovery.UpnpDiscoveryConfig
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.BrowseSorter
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.ui.ThumbnailFetcher
import `is`.xyz.mpv.browser.upnp.UpnpClient
import kotlinx.coroutines.flow.toList
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

class UpnpE2eTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun discoversBrowsesCachesRefreshesFetchesThumbnailsAndStreamsRange() = runBlocking {
        val mediaRoot = tmp.newFolder("upnp-media")
        val thumbCacheDir = tmp.newFolder("upnp-thumbs")
        SimServerProcess.start(
            mode = "upnp",
            rootDir = mediaRoot,
            extraArgs = listOf("--upnp-name", "Sim-NAS-DLNA"),
        ).use { sim ->
            val ssdpPort = sim.intProp("upnp.ssdp_port")
            val statsUrl = sim.prop("upnp.stats_url")

            val discovery = UpnpDiscovery(
                UpnpDiscoveryConfig(
                    multicastHost = "127.0.0.1",
                    ssdpPort = ssdpPort,
                    bindInterfaces = emptyList(),
                    timeoutMs = 1500L,
                    listenNotify = false,
                ),
            )
            val discovered = discovery.discover().toList()
            assertEquals(1, discovered.size)
            val server = discovered.single()
            assertEquals(Protocol.UPNP, server.protocol)
            assertEquals("Sim-NAS-DLNA", server.name)

            val client = UpnpClient()
            val cache = DirectoryCache()
            val rootLoc = BrowseLocation.UpnpFolder.serverRoot(server)

            val firstBrowse = client.browse(rootLoc)
            cache.putFolder(rootLoc.pathKey, firstBrowse)
            assertEquals(1, firstBrowse.count { it.name == "AlphaFolder" })
            assertEquals(1, firstBrowse.count { it.name == "ZetaFolder" })
            assertEquals(1, firstBrowse.count { it.name == "older_clip.mp4" })
            assertEquals(1, firstBrowse.count { it.name == "newer_huge.mkv" })
            assertTrue(firstBrowse.none { it.name == "notes.nfo" })

            val sortedDefault = BrowseSorter.sort(firstBrowse, SortSpec.DEFAULT)
            assertTrue(sortedDefault[0].isContainer)
            assertTrue(sortedDefault[1].isContainer)
            assertEquals("ZetaFolder", sortedDefault[0].name)
            assertEquals("AlphaFolder", sortedDefault[1].name)
            assertEquals("newer_huge.mkv", sortedDefault[2].name)
            assertEquals("older_clip.mp4", sortedDefault[3].name)

            val sortedBySizeAsc = BrowseSorter.sort(firstBrowse, SortSpec(SortField.SIZE, SortOrder.ASC))
            assertEquals("older_clip.mp4", sortedBySizeAsc[2].name)
            assertEquals("newer_huge.mkv", sortedBySizeAsc[3].name)

            val callsAfterFirst = readStat(statsUrl, "browse_calls")
            assertTrue(callsAfterFirst >= 2)

            val cachedRoot = cache.getFolder(rootLoc.pathKey)!!
            assertEquals(firstBrowse, cachedRoot)
            assertEquals(callsAfterFirst, readStat(statsUrl, "browse_calls"))

            File(mediaRoot, "brand_new_episode.mkv").writeBytes(ByteArray(3210) { 7 })
            cache.invalidateFolder(rootLoc.pathKey)
            val refreshed = client.browse(rootLoc)
            cache.putFolder(rootLoc.pathKey, refreshed)
            assertTrue(refreshed.any { it.name == "brand_new_episode.mkv" })
            assertTrue(readStat(statsUrl, "browse_calls") > callsAfterFirst)

            val alphaLoc = firstBrowse.first { it.name == "AlphaFolder" }.childLocation as BrowseLocation.UpnpFolder
            val alphaItems = client.browse(alphaLoc)
            assertEquals(listOf("nested_movie.mkv"), alphaItems.map { it.name })

            val fetcher = ThumbnailFetcher(SmbClient()) { null }
            val diskThumbCache = ThumbnailDiskCache(thumbCacheDir)
            val alphaThumbRef = firstBrowse.first { it.name == "AlphaFolder" }.thumbnail!!
            val alphaThumb = fetcher.fetchBytes(alphaThumbRef)
            assertNotNull(alphaThumb)
            assertTrue(String(alphaThumb!!).endsWith("alpha-folder"))
            val alphaThumbKey = fetcher.cacheKey(alphaThumbRef)
            assertTrue(diskThumbCache.put(alphaThumbKey, alphaThumb))

            val nestedThumbRef = alphaItems.single().thumbnail!!
            val nestedThumb = fetcher.fetchBytes(nestedThumbRef)
            assertNotNull(nestedThumb)
            assertTrue(String(nestedThumb!!).endsWith("nested"))
            val nestedThumbKey = fetcher.cacheKey(nestedThumbRef)
            assertTrue(diskThumbCache.put(nestedThumbKey, nestedThumb))

            assertNotNull(diskThumbCache.get(alphaThumbKey))
            assertNotNull(diskThumbCache.get(nestedThumbKey))
            diskThumbCache.removeAll(alphaItems.mapNotNull { it.thumbnail }.map { fetcher.cacheKey(it) })
            assertNull(diskThumbCache.get(nestedThumbKey))
            assertNotNull(diskThumbCache.get(alphaThumbKey))

            val target = firstBrowse.first { it.name == "newer_huge.mkv" }.playbackTarget as PlaybackTarget.DirectUrl
            val conn = (URL(target.url).openConnection() as HttpURLConnection).apply {
                setRequestProperty("Range", "bytes=1000-1127")
            }
            assertEquals(206, conn.responseCode)
            val slice = conn.inputStream.use { it.readBytes() }
            assertEquals(128, slice.size)
            for (i in slice.indices) {
                assertEquals(((1000 + i) % 251).toByte(), slice[i])
            }
        }
    }

    private fun readStat(statsUrl: String, field: String): Int {
        val raw = URL(statsUrl).readText()
        return SimServerProcess.parseSimpleJson(raw)[field]?.toInt() ?: 0
    }
}
