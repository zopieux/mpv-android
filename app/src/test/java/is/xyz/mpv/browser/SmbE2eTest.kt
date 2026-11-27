package `is`.xyz.mpv.browser

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.cache.ThumbnailDiskCache
import `is`.xyz.mpv.browser.discovery.NoopMdnsDiscoverer
import `is`.xyz.mpv.browser.discovery.SmbDiscovery
import `is`.xyz.mpv.browser.discovery.SmbDiscoveryConfig
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import `is`.xyz.mpv.browser.prefs.NoopSecretCipher
import `is`.xyz.mpv.browser.prefs.SmbCredentialStore
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbAuthException
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.smb.SmbHttpProxy
import `is`.xyz.mpv.browser.ui.ThumbnailFetcher
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL

class SmbE2eTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun discoversAuthenticatesRepromptsBrowsesCachesRefreshesThumbnailsAndStreamsRange() = runBlocking {
        val mediaRoot = tmp.newFolder("smb-media")
        val thumbCacheDir = tmp.newFolder("smb-thumbs")
        SimServerProcess.start(
            mode = "smb",
            rootDir = mediaRoot,
            extraArgs = listOf(
                "--smb-name", "SIMNAS",
                "--smb-share", "Media",
                "--smb-user", "alice",
                "--smb-pass", "hunter2",
            ),
        ).use { sim ->
            val smbPort = sim.intProp("smb.smb_port")
            val nbPort = sim.intProp("smb.netbios_port")
            val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address

            val discovery = SmbDiscovery(
                mdnsDiscoverer = NoopMdnsDiscoverer,
                config = SmbDiscoveryConfig(
                    smbPort = smbPort,
                    netbiosPort = nbPort,
                    timeoutMs = 1500L,
                    subnetScanEnabled = false,
                    explicitBroadcastTargets = listOf(loopback),
                    explicitProbeHosts = listOf("127.0.0.1"),
                ),
            )
            val discovered = discovery.discover().toList()
            assertEquals(1, discovered.size)
            val server = discovered.single()
            assertEquals(Protocol.SMB, server.protocol)
            assertEquals("SIMNAS", server.name)
            assertEquals(smbPort, server.port)

            val smbClient = SmbClient()
            val credStore = SmbCredentialStore(InMemoryKeyValueStore(), NoopSecretCipher())
            val dirCache = DirectoryCache()
            val diskThumbCache = ThumbnailDiskCache(thumbCacheDir)
            val proxy = SmbHttpProxy(smbClient)

            try {
                credStore.save(server, SmbCredentials("alice", "wrong-password"))
                var authError: SmbAuthException? = null
                try {
                    smbClient.listShares(server, credStore.get(server)!!)
                } catch (e: SmbAuthException) {
                    authError = e
                }
                assertNotNull("Expected SmbAuthException when saved credentials are wrong", authError)

                val validCreds = SmbCredentials("alice", "hunter2")
                val shares = smbClient.listShares(server, validCreds)
                credStore.save(server, validCreds)
                assertEquals(listOf("MEDIA"), shares.map { it.name.uppercase() })

                val mediaLoc = shares.single().childLocation as BrowseLocation.SmbFolder
                File(mediaRoot, ".foo").apply {
                    mkdirs()
                    File(this, "inside.mp4").writeBytes(ByteArray(512) { 1 })
                }
                File(mediaRoot, "#recycle").mkdirs()
                File(mediaRoot, ".secret_clip.mkv").writeBytes(ByteArray(512) { 2 })
                File(mediaRoot, ".secret_clip.jpg").writeBytes("JPG-SECRET".toByteArray())
                File(mediaRoot, ".hidden_notes.txt").writeText("ignored non-media")

                val rootEntries = smbClient.listDirectory(mediaLoc, credStore.get(server)!!)
                dirCache.putFolder(mediaLoc.pathKey, rootEntries)
                assertEquals(
                    setOf(
                        "AlphaFolder",
                        "ZetaFolder",
                        ".foo",
                        "#recycle",
                        "older_clip.mp4",
                        "newer_huge.mkv",
                        ".secret_clip.mkv",
                    ),
                    rootEntries.map { it.name }.toSet(),
                )

                val secretItem = rootEntries.first { it.name == ".secret_clip.mkv" }
                assertTrue(secretItem.thumbnail is ThumbnailRef.SmbFile)
                assertEquals(".secret_clip.jpg", (secretItem.thumbnail as ThumbnailRef.SmbFile).path)

                val dotFooLoc = rootEntries.first { it.name == ".foo" }.childLocation as BrowseLocation.SmbFolder
                val dotFooEntries = smbClient.listDirectory(dotFooLoc, credStore.get(server)!!)
                assertEquals(listOf("inside.mp4"), dotFooEntries.map { it.name })

                val olderItem = rootEntries.first { it.name == "older_clip.mp4" }
                assertEquals(ItemKind.VIDEO, olderItem.kind)
                assertTrue(olderItem.thumbnail is ThumbnailRef.SmbFile)
                val olderTarget = olderItem.playbackTarget as PlaybackTarget.SmbFile
                assertEquals(listOf("older_clip.en.srt"), olderTarget.subtitlePaths)

                val fetcher = ThumbnailFetcher(smbClient) { credStore.get(it) }
                val olderThumbKey = fetcher.cacheKey(olderItem.thumbnail!!)
                val olderThumbBytes = fetcher.fetchBytes(olderItem.thumbnail!!)!!
                assertTrue(String(olderThumbBytes).endsWith("older"))
                assertTrue(diskThumbCache.put(olderThumbKey, olderThumbBytes))

                val alphaThumbRef = rootEntries.first { it.name == "AlphaFolder" }.thumbnail!!
                val alphaThumbBytes = fetcher.fetchBytes(alphaThumbRef)!!
                assertTrue(String(alphaThumbBytes).endsWith("alpha-folder"))

                File(mediaRoot, "fresh_video.mp4").writeBytes(ByteArray(1024) { 3 })
                assertEquals(7, dirCache.getFolder(mediaLoc.pathKey)!!.size)

                val staleRefs = dirCache.getFolder(mediaLoc.pathKey)!!.mapNotNull { it.thumbnail }.map { fetcher.cacheKey(it) }
                dirCache.invalidateFolder(mediaLoc.pathKey)
                diskThumbCache.removeAll(staleRefs)
                assertEquals(null, diskThumbCache.get(olderThumbKey))

                val refreshedEntries = smbClient.listDirectory(mediaLoc, credStore.get(server)!!)
                assertTrue(refreshedEntries.any { it.name == "fresh_video.mp4" })

                val hugeItem = refreshedEntries.first { it.name == "newer_huge.mkv" }
                val hugeTarget = hugeItem.playbackTarget as PlaybackTarget.SmbFile
                val streamUrl = proxy.register(hugeTarget, credStore.get(server)!!)

                val headConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                }
                assertEquals(200, headConn.responseCode)
                assertEquals("262144", headConn.getHeaderField("Content-Length"))
                assertEquals("bytes", headConn.getHeaderField("Accept-Ranges"))

                // Range spanning across the 128 KB proxy stream chunk boundary.
                val rangeConn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Range", "bytes=131000-131255")
                }
                assertEquals(206, rangeConn.responseCode)
                val slice = rangeConn.inputStream.use { it.readBytes() }
                assertEquals(256, slice.size)
                for (i in slice.indices) {
                    assertEquals(((131000 + i) % 251).toByte(), slice[i])
                }

                val fullBytes = URL(streamUrl).openStream().use { it.readBytes() }
                assertArrayEquals(File(mediaRoot, "newer_huge.mkv").readBytes(), fullBytes)

                val subUrl = proxy.registerPath(
                    server,
                    hugeTarget.share,
                    olderTarget.subtitlePaths.single(),
                    0L,
                    credStore.get(server)!!,
                )
                val subText = URL(subUrl).readText()
                assertTrue(subText.contains("Hello SMB"))
            } finally {
                proxy.close()
                smbClient.close()
            }
        }
    }
}
