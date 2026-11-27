package `is`.xyz.mpv.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.upnp.DidlLiteParser

class DidlLiteParserTest {
    private val server = RemoteServer(
        id = "upnp:uuid:nas",
        name = "NAS",
        protocol = Protocol.UPNP,
        host = "192.168.1.10",
        port = 8200,
        controlUrl = "http://192.168.1.10:8200/ctl/ContentDir",
    )

    @Test
    fun parsesContainersItemsAlbumArtDatesSizesAndUndeclaredVendorPrefixes() {
        val didl = """
            <DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/"
                       xmlns:dc="http://purl.org/dc/elements/1.1/"
                       xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">
              <container id="1" parentID="0" restricted="1">
                <dc:title>Movies</dc:title>
                <dc:date>2026-05-01T10:00:00Z</dc:date>
                <upnp:class>object.container.storageFolder</upnp:class>
                <upnp:albumArtURI>http://192.168.1.10:8200/folder.jpg</upnp:albumArtURI>
              </container>
              <item id="2" parentID="0" restricted="1">
                <dc:title>Demo Movie</dc:title>
                <dc:date>2026-06-15T20:30:00Z</dc:date>
                <upnp:class>object.item.videoItem.movie</upnp:class>
                <upnp:albumArtURI dlna:profileID="JPEG_TN">http://192.168.1.10:8200/thumb.jpg</upnp:albumArtURI>
                <res size="123456" protocolInfo="http-get:*:video/x-matroska:*">http://192.168.1.10:8200/movie.mkv</res>
                <res size="5000" protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN">http://192.168.1.10:8200/res_thumb.jpg</res>
              </item>
              <item id="3" parentID="0" restricted="1">
                <dc:title>Vacation Photo</dc:title>
                <upnp:class>object.item.imageItem.photo</upnp:class>
                <res size="999" protocolInfo="http-get:*:image/jpeg:*">http://192.168.1.10:8200/photo.jpg</res>
              </item>
            </DIDL-Lite>
        """.trimIndent()

        val root = BrowseLocation.UpnpFolder.serverRoot(server)
        val parsed = DidlLiteParser.parse(didl, root)
        assertEquals(2, parsed.size)

        val folder = parsed[0]
        assertEquals(ItemKind.FOLDER, folder.kind)
        assertEquals("Movies", folder.name)
        assertTrue(folder.lastModifiedMs > 0L)
        assertEquals(ThumbnailRef.HttpUrl("http://192.168.1.10:8200/folder.jpg"), folder.thumbnail)

        val movie = parsed[1]
        assertEquals(ItemKind.VIDEO, movie.kind)
        assertEquals("Demo Movie", movie.name)
        assertEquals(123456L, movie.sizeBytes)
        assertTrue(movie.lastModifiedMs > folder.lastModifiedMs)
        assertEquals(ThumbnailRef.HttpUrl("http://192.168.1.10:8200/thumb.jpg"), movie.thumbnail)
        assertEquals(
            PlaybackTarget.DirectUrl("http://192.168.1.10:8200/movie.mkv", "Demo Movie"),
            movie.playbackTarget,
        )
    }
}
