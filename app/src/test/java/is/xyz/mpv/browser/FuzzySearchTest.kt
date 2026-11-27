package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.FuzzyMatcher
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.BrowserUiMode
import `is`.xyz.mpv.browser.prefs.BrowserUiModeResolver
import `is`.xyz.mpv.browser.ui.DirectoryItemsSource
import `is`.xyz.mpv.browser.ui.DirectoryListResult
import `is`.xyz.mpv.browser.ui.DirectorySearchEngine
import `is`.xyz.mpv.browser.ui.SearchableEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FuzzySearchTest {
    private val server = RemoteServer(
        id = "srv1",
        name = "NAS",
        protocol = Protocol.SMB,
        host = "192.168.1.10",
        port = 445,
    )

    private fun folder(parent: BrowseLocation.SmbFolder, name: String): BrowseItem = BrowseItem(
        id = "${parent.pathKey}/$name",
        name = name,
        kind = ItemKind.FOLDER,
        childLocation = parent.child(name),
    )

    private fun video(parent: BrowseLocation.SmbFolder, name: String): BrowseItem = BrowseItem(
        id = "${parent.pathKey}/$name",
        name = name,
        kind = ItemKind.VIDEO,
    )

    @Test
    fun fuzzyMatcherScoresAndRanksMatches() {
        val exact = FuzzyMatcher.score("matrix", "The Matrix (1999).mkv")
        val fuzzy = FuzzyMatcher.score("matrix", "My_Art_Trix_Video.mkv")
        assertNotNull(exact)
        assertNotNull(fuzzy)
        assertTrue("Exact substring should outrank scattered subsequence", exact!! > fuzzy!!)

        assertNotNull(FuzzyMatcher.score("amelie", "Amélie (2001).mkv"))
        assertNotNull(FuzzyMatcher.score("s01 e03", "Show.S01E03.1080p.mkv"))
        assertNull(FuzzyMatcher.score("inception", "Interstellar.mkv"))
    }

    @Test
    fun recursiveSearchCollectsSubtreeWithRelativeAndAncestorPaths() = runBlocking {
        val root = BrowseLocation.SmbFolder(server, "Media", "", "Media")
        val shows = root.child("Shows")
        val s1 = shows.child("Season 1")

        val tree = mapOf(
            shows.pathKey to listOf(folder(shows, "Season 1"), video(shows, "trailer.mkv")),
            s1.pathKey to listOf(video(s1, "Pilot.S01E01.mkv"), video(s1, "Episode.S01E02.mkv")),
        )
        val engine = DirectorySearchEngine(
            itemsSource = DirectoryItemsSource { loc, _ ->
                tree[loc.pathKey]?.let { DirectoryListResult(it) }
            },
            ioDispatcher = Dispatchers.Unconfined,
        )

        val rootItems = listOf(folder(root, "Shows"), video(root, "RootMovie.mkv"))
        val finalSnapshot = engine.scanSubtree(root, rootItems).last()

        assertFalse(finalSnapshot.inProgress)
        assertFalse(finalSnapshot.truncated)
        assertEquals(6, finalSnapshot.entries.size)

        val ranked = DirectorySearchEngine.filterAndRank(finalSnapshot.entries, "s01e02")
        assertEquals(1, ranked.size)
        assertEquals("Episode.S01E02.mkv", ranked[0].item.name)
        assertEquals("Shows / Season 1", ranked[0].relativePath)
        assertEquals(listOf(shows, s1), ranked[0].ancestorPath)

        val byPath = DirectorySearchEngine.filterAndRank(finalSnapshot.entries, "season 1 pilot")
        assertEquals(1, byPath.size)
        assertEquals("Pilot.S01E01.mkv", byPath[0].item.name)
    }

    @Test
    fun recursiveSearchEnforcesDepthLimit() = runBlocking {
        val root = BrowseLocation.SmbFolder(server, "Media", "", "Media")
        val d1 = root.child("d1")
        val d2 = d1.child("d2")
        val d3 = d2.child("d3")

        val tree = mapOf(
            d1.pathKey to listOf(folder(d1, "d2"), video(d1, "v1.mkv")),
            d2.pathKey to listOf(folder(d2, "d3"), video(d2, "v2.mkv")),
            d3.pathKey to listOf(video(d3, "v3.mkv")),
        )
        val engine = DirectorySearchEngine(
            itemsSource = DirectoryItemsSource { loc, _ ->
                tree[loc.pathKey]?.let { DirectoryListResult(it) }
            },
            maxDepth = 2,
            ioDispatcher = Dispatchers.Unconfined,
        )

        val snapshot = engine.scanSubtree(root, listOf(folder(root, "d1"))).last()
        assertTrue(snapshot.truncated)
        val names = snapshot.entries.map { it.item.name }
        assertTrue("v1.mkv" in names)
        assertFalse("v2.mkv" in names)
        assertFalse("v3.mkv" in names)
    }

    @Test
    fun recursiveSearchEnforcesDurationLimit() = runBlocking {
        val root = BrowseLocation.SmbFolder(server, "Media", "", "Media")
        val f1 = root.child("f1")
        val f2 = root.child("f2")

        var fakeNow = 1_000L
        val engine = DirectorySearchEngine(
            itemsSource = DirectoryItemsSource { loc, _ ->
                fakeNow += 6_000L
                DirectoryListResult(listOf(video(loc as BrowseLocation.SmbFolder, "${loc.title}.mkv")))
            },
            maxDurationMs = 5_000L,
            clockMs = { fakeNow },
            ioDispatcher = Dispatchers.Unconfined,
        )

        val snapshot = engine.scanSubtree(root, listOf(folder(root, "f1"), folder(root, "f2"))).last()
        assertTrue(snapshot.truncated)
        val names = snapshot.entries.map { it.item.name }
        assertTrue("f1.mkv" in names)
        assertFalse("f2.mkv" in names)
    }

    @Test
    fun uiModeResolverRespectsOverrideAndAutoDetection() {
        assertEquals(BrowserUiMode.TV, BrowserUiModeResolver.resolveForPreference("auto", isTelevision = true))
        assertEquals(BrowserUiMode.PHONE, BrowserUiModeResolver.resolveForPreference("auto", isTelevision = false))
        assertEquals(BrowserUiMode.TV, BrowserUiModeResolver.resolveForPreference("tv", isTelevision = false))
        assertEquals(BrowserUiMode.PHONE, BrowserUiModeResolver.resolveForPreference("phone", isTelevision = true))
    }

    @Test
    fun emptyQueryPreservesInputOrder() {
        val root = BrowseLocation.SmbFolder(server, "Media", "", "Media")
        val entries = listOf(
            SearchableEntry(video(root, "Zebra.mkv")),
            SearchableEntry(video(root, "Alpha.mkv")),
        )
        val out = DirectorySearchEngine.filterAndRank(entries, "   ")
        assertEquals(listOf("Zebra.mkv", "Alpha.mkv"), out.map { it.item.name })
    }

    @Test
    fun folderCountUselessFlagDetectsDefinitiveZeroPlayableBranches() {
        assertTrue(FolderCount(fileCount = 0, folderCount = 0, truncated = false).isUseless)
        assertTrue(FolderCount(fileCount = 0, folderCount = 5, truncated = false).isUseless)
        assertFalse(FolderCount(fileCount = 0, folderCount = 5, truncated = true).isUseless)
        assertFalse(FolderCount(fileCount = 1, folderCount = 5, truncated = false).isUseless)
    }
}
