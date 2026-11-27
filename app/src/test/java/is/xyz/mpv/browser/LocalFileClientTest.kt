package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.local.LocalFileClient
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.ui.DefaultDirectoryItemsSource
import `is`.xyz.mpv.browser.ui.DirectorySearchEngine
import `is`.xyz.mpv.browser.ui.ThumbnailFetcher
import `is`.xyz.mpv.browser.upnp.UpnpClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LocalFileClientTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun listsMediaFoldersSidecarsAndCountsLocalDirectory() = runBlocking {
        val rootDir = tmp.newFolder("storage")
        val subDir = File(rootDir, "Season 1").apply { mkdirs() }
        File(subDir, "folder.jpg").writeBytes("FOLDER-ART".toByteArray())
        File(subDir, "ep01.mkv").writeBytes("EP1-DATA".toByteArray())

        File(rootDir, "movie.mkv").writeBytes("VIDEO-DATA".toByteArray())
        File(rootDir, "movie.jpg").writeBytes("MOVIE-THUMB".toByteArray())
        File(rootDir, "movie.en.srt").writeText("1\n00:00:00,000 --> 00:00:01,000\nHi\n")
        File(rootDir, "notes.txt").writeText("ignored")
        File(rootDir, "track.flac").writeBytes("AUDIO-DATA".toByteArray())

        val client = LocalFileClient()
        val loc = BrowseLocation.LocalFolder(rootDir.absolutePath, "Internal Storage")
        val items = client.listDirectory(loc)

        assertEquals(3, items.size)
        val folderItem = items.first { it.kind == ItemKind.FOLDER }
        assertEquals("Season 1", folderItem.name)
        assertTrue(folderItem.thumbnail is ThumbnailRef.LocalFolderArt)

        val videoItem = items.first { it.kind == ItemKind.VIDEO }
        assertEquals("movie.mkv", videoItem.name)
        assertTrue(videoItem.thumbnail is ThumbnailRef.LocalFile)
        val target = videoItem.playbackTarget as PlaybackTarget.LocalFile
        assertEquals(1, target.subtitlePaths.size)
        assertTrue(target.subtitlePaths[0].endsWith("movie.en.srt"))

        val audioItem = items.first { it.kind == ItemKind.AUDIO }
        assertEquals("track.flac", audioItem.name)

        val scan = client.scanDirectoryForCount(loc)
        assertNotNull(scan)
        assertEquals(2, scan!!.playableFileCount)
        assertEquals(listOf("Season 1"), scan.childFolderNames)

        val fetcher = ThumbnailFetcher(SmbClient()) { null }
        assertArrayEquals("MOVIE-THUMB".toByteArray(), fetcher.fetchBytes(videoItem.thumbnail!!))
        assertArrayEquals("FOLDER-ART".toByteArray(), fetcher.fetchBytes(folderItem.thumbnail!!))

        val searchEngine = DirectorySearchEngine(
            itemsSource = DefaultDirectoryItemsSource(
                smbClient = SmbClient(),
                upnpClient = UpnpClient(),
                directoryCache = DirectoryCache(),
                credsProvider = { null },
                localFileClient = client,
            ),
            ioDispatcher = Dispatchers.Unconfined,
        )
        val recursive = searchEngine.scanSubtree(loc, items).last()
        val matches = DirectorySearchEngine.filterAndRank(recursive.entries, "ep01")
        assertEquals(1, matches.size)
        assertEquals("ep01.mkv", matches[0].item.name)
        assertEquals("Season 1", matches[0].relativePath)
    }
}
