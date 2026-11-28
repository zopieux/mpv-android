package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.FavoritesStore
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FavoritesStoreTest {
    private val smbServer = RemoteServer(
        id = "nas1",
        name = "NAS",
        protocol = Protocol.SMB,
        host = "192.168.1.50",
        port = 445,
    )

    private val upnpServer = RemoteServer(
        id = "dlna1",
        name = "Jellyfin",
        protocol = Protocol.UPNP,
        host = "192.168.1.60",
        port = 8096,
        controlUrl = "http://192.168.1.60:8096/ctl",
        serviceType = "urn:schemas-upnp-org:service:ContentDirectory:1",
    )

    @Test
    fun roundTripsLocalSmbAndUpnpFavoritesAcrossReload() {
        val kv = InMemoryKeyValueStore()
        var now = 1_000L
        val store = FavoritesStore(kv) { now += 10L; now }

        val localFolder = BrowseItem(
            id = "local:storage/emulated/0/Movies",
            name = "Movies",
            kind = ItemKind.FOLDER,
            lastModifiedMs = 12345L,
            thumbnail = ThumbnailRef.LocalFolderArt("/storage/emulated/0/Movies"),
            childLocation = BrowseLocation.LocalFolder("/storage/emulated/0/Movies", "Movies", "/storage/emulated/0"),
        )
        val smbVideo = BrowseItem(
            id = "smb:nas1/Media/film.mkv",
            name = "film.mkv",
            kind = ItemKind.VIDEO,
            sizeBytes = 987654321L,
            lastModifiedMs = 55555L,
            thumbnail = ThumbnailRef.SmbFile(smbServer, "Media", "film.jpg"),
            playbackTarget = PlaybackTarget.SmbFile(
                server = smbServer,
                share = "Media",
                path = "film.mkv",
                title = "film.mkv",
                sizeBytes = 987654321L,
                subtitlePaths = listOf("film.en.srt", "film.fr.srt"),
            ),
        )
        val upnpFolder = BrowseItem(
            id = "dlna1:42",
            name = "Anime",
            kind = ItemKind.FOLDER,
            childLocation = BrowseLocation.UpnpFolder.serverRoot(upnpServer).child("42", "Anime"),
        )
        val serverRoot = BrowseItem(
            id = "nas1:192.168.1.50:445",
            name = "NAS",
            kind = ItemKind.SERVER,
            childLocation = BrowseLocation.SmbServer(smbServer),
        )

        assertFalse(store.toggle(serverRoot))
        assertTrue(store.toggle(localFolder))
        assertTrue(store.toggle(smbVideo))
        assertTrue(store.toggle(upnpFolder))

        assertTrue(store.isFavorite(localFolder))
        assertTrue(store.isFavorite(smbVideo))
        assertTrue(store.isFavorite(upnpFolder))
        assertEquals(listOf("Movies", "film.mkv", "Anime"), store.listItems().map { it.name })

        // Reload into a fresh FavoritesStore instance backed by the same KeyValueStore.
        val reloaded = FavoritesStore(kv)
        val items = reloaded.listItems()
        assertEquals(3, items.size)
        assertEquals(localFolder, items[0])
        assertEquals(smbVideo, items[1])
        assertEquals(upnpFolder, items[2])

        // Toggling again removes it persistently.
        assertFalse(reloaded.toggle(smbVideo))
        assertFalse(reloaded.isFavorite(smbVideo))
        assertEquals(listOf("Movies", "Anime"), FavoritesStore(kv).listItems().map { it.name })
    }

    @Test
    fun persistsAndDerivesFullBreadcrumbAncestorsForNestedFavorites() {
        val kv = InMemoryKeyValueStore()
        val store = FavoritesStore(kv)

        val upnpRoot = BrowseLocation.UpnpFolder.serverRoot(upnpServer)
        val upnpVideos = upnpRoot.child("10", "Videos")
        val upnpSciFi = upnpVideos.child("20", "Sci-Fi")
        val upnpFav = BrowseItem(
            id = "dlna1:20",
            name = "Sci-Fi",
            kind = ItemKind.FOLDER,
            childLocation = upnpSciFi,
        )
        store.toggle(upnpFav, ancestorTrail = listOf(upnpRoot, upnpVideos))

        val smbDeep = BrowseLocation.SmbFolder(smbServer, "Media", "Shows/Drama/2025", "2025")
        val smbFav = BrowseItem(
            id = smbDeep.pathKey,
            name = "2025",
            kind = ItemKind.FOLDER,
            childLocation = smbDeep,
        )
        // Even without an explicit ancestorTrail, SMB ancestors are derived automatically.
        store.toggle(smbFav)

        val reloaded = FavoritesStore(kv)
        assertEquals(listOf("Jellyfin", "Videos"), reloaded.ancestorTrailFor(upnpFav).map { it.label })
        assertEquals(listOf("NAS", "Media", "Shows", "Drama"), reloaded.ancestorTrailFor(smbFav).map { it.label })
    }
}
