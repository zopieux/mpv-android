package `is`.xyz.mpv.browser

import com.sun.net.httpserver.HttpServer
import `is`.xyz.mpv.browser.discovery.NoopMdnsDiscoverer
import `is`.xyz.mpv.browser.discovery.SmbDiscovery
import `is`.xyz.mpv.browser.discovery.SmbDiscoveryConfig
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.smb.SmbHttpProxy
import `is`.xyz.mpv.browser.ui.ThumbnailFetcher
import `is`.xyz.mpv.browser.ui.ThumbnailLoader
import `is`.xyz.mpv.browser.ui.VideoThumbnailGenerator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class VideoThumbnailFallbackTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun usesPrimaryThumbnailWithoutInvokingVideoGenerator() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val primaryBytes = "PRIMARY-ART-JPEG".toByteArray()
        server.createContext("/thumb.jpg") { ex ->
            ex.sendResponseHeaders(200, primaryBytes.size.toLong())
            ex.responseBody.use { it.write(primaryBytes) }
        }
        server.start()
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val genCalls = AtomicInteger(0)
            val generator = object : VideoThumbnailGenerator {
                override suspend fun generateJpeg(
                    target: PlaybackTarget,
                    maxWidth: Int,
                    maxHeight: Int,
                    cancelFlag: AtomicBoolean,
                ): ByteArray? {
                    genCalls.incrementAndGet()
                    return "GENERATED-FRAME".toByteArray()
                }
            }
            val fetcher = ThumbnailFetcher(SmbClient()) { null }
            val loader = ThumbnailLoader(
                fetcher = fetcher,
                diskCacheDir = tmp.newFolder("thumbs-primary"),
                videoGenerator = generator,
            )

            val item = BrowseItem(
                id = "vid1",
                name = "movie.mkv",
                kind = ItemKind.VIDEO,
                thumbnail = ThumbnailRef.HttpUrl("$baseUrl/thumb.jpg"),
                playbackTarget = PlaybackTarget.DirectUrl("$baseUrl/movie.mkv", "movie.mkv"),
            )

            val resolved = loader.resolveBytes(item.thumbnail, item.fallbackVideoThumbnail())
            assertNotNull(resolved)
            assertEquals("http:$baseUrl/thumb.jpg", resolved!!.first)
            assertEquals("PRIMARY-ART-JPEG", String(resolved.second))
            assertEquals(0, genCalls.get())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun fallsBackToVideoGeneratorSharesDiskCacheAndClearsOnFolderRefresh() = runBlocking {
        val httpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/missing.jpg") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        httpServer.start()
        try {
            val genCalls = AtomicInteger(0)
            val generator = object : VideoThumbnailGenerator {
                override suspend fun generateJpeg(
                    target: PlaybackTarget,
                    maxWidth: Int,
                    maxHeight: Int,
                    cancelFlag: AtomicBoolean,
                ): ByteArray? {
                    val callNum = genCalls.incrementAndGet()
                    return "GENERATED-$callNum-${maxWidth}x${maxHeight}".toByteArray()
                }
            }
            val fetcher = ThumbnailFetcher(SmbClient()) { null }
            val loader = ThumbnailLoader(
                fetcher = fetcher,
                diskCacheDir = tmp.newFolder("thumbs-fallback"),
                videoGenerator = generator,
            )

            val urlNoArt = "http://127.0.0.1:${httpServer.address.port}/noart.mkv"
            val noArtVideo = BrowseItem(
                id = "vid-no-art",
                name = "noart.mkv",
                kind = ItemKind.VIDEO,
                playbackTarget = PlaybackTarget.DirectUrl(urlNoArt, "noart.mkv"),
            )
            val audioItem = BrowseItem(
                id = "aud1",
                name = "track.flac",
                kind = ItemKind.AUDIO,
                playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/track.flac", "track.flac"),
            )
            assertNull(audioItem.fallbackVideoThumbnail())

            val first = loader.resolveBytes(noArtVideo.thumbnail, noArtVideo.fallbackVideoThumbnail())
            assertNotNull(first)
            assertEquals("GENERATED-1-360x240", String(first!!.second))
            assertEquals(1, genCalls.get())

            val cached = loader.resolveBytes(noArtVideo.thumbnail, noArtVideo.fallbackVideoThumbnail())
            assertNotNull(cached)
            assertEquals("GENERATED-1-360x240", String(cached!!.second))
            assertEquals(1, genCalls.get())

            val brokenArtVideo = BrowseItem(
                id = "vid-broken-art",
                name = "brokenart.mkv",
                kind = ItemKind.VIDEO,
                thumbnail = ThumbnailRef.HttpUrl("http://127.0.0.1:${httpServer.address.port}/missing.jpg"),
                playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/brokenart.mkv", "brokenart.mkv"),
            )
            val brokenResolved = loader.resolveBytes(brokenArtVideo.thumbnail, brokenArtVideo.fallbackVideoThumbnail())
            assertNotNull(brokenResolved)
            assertEquals("GENERATED-2-360x240", String(brokenResolved!!.second))

            loader.invalidateRefs(noArtVideo.allThumbnailRefs())
            assertNull(loader.diskCache.get(first.first))
            val regenerated = loader.resolveBytes(noArtVideo.thumbnail, noArtVideo.fallbackVideoThumbnail())
            assertNotNull(regenerated)
            assertEquals("GENERATED-3-360x240", String(regenerated!!.second))
        } finally {
            httpServer.stop(0)
        }
    }

    @Test
    fun capsConcurrentVideoGenerationAtTwoAndDoesNotPoisonMissingCacheOnCancel() = runBlocking {
        val inFlight = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val startedTwo = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        val generator = object : VideoThumbnailGenerator {
            override suspend fun generateJpeg(
                target: PlaybackTarget,
                maxWidth: Int,
                maxHeight: Int,
                cancelFlag: AtomicBoolean,
            ): ByteArray? {
                val cur = inFlight.incrementAndGet()
                maxConcurrent.updateAndGet { prev -> maxOf(prev, cur) }
                if (cur >= 2) startedTwo.complete(Unit)
                try {
                    gate.await()
                    if (cancelFlag.get()) return null
                    return "FRAME-${(target as PlaybackTarget.DirectUrl).title}".toByteArray()
                } finally {
                    inFlight.decrementAndGet()
                }
            }
        }
        val loader = ThumbnailLoader(
            fetcher = ThumbnailFetcher(SmbClient()) { null },
            diskCacheDir = tmp.newFolder("thumbs-concurrency"),
            videoGenerator = generator,
            maxVideoGenConcurrency = 2,
        )

        val items = (0 until 6).map { i ->
            BrowseItem(
                id = "v$i",
                name = "video_$i.mkv",
                kind = ItemKind.VIDEO,
                playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/video_$i.mkv", "video_$i.mkv"),
            )
        }
        val flags = List(6) { AtomicBoolean(false) }

        val jobs = items.mapIndexed { idx, item ->
            async(Dispatchers.IO) {
                loader.resolveBytes(item.thumbnail, item.fallbackVideoThumbnail(), flags[idx])
            }
        }

        startedTwo.await()
        assertEquals(2, maxConcurrent.get())

        flags[5].set(true)
        jobs[5].cancel()
        gate.complete(Unit)

        val finished = jobs.take(5).awaitAll()
        finished.forEachIndexed { idx, pair ->
            assertNotNull("Expected generated thumbnail for item $idx", pair)
        }
        assertEquals(2, maxConcurrent.get())

        val retried5 = loader.resolveBytes(items[5].thumbnail, items[5].fallbackVideoThumbnail(), AtomicBoolean(false))
        assertNotNull(retried5)
        assertEquals("FRAME-video_5.mkv", String(retried5!!.second))
    }

    @Test
    fun smbTemporaryProxyServesRangeAndCleansUpWithoutEvictingPlayback() = runBlocking {
        val mediaRoot = tmp.newFolder("smb-temp-media")
        SimServerProcess.start(
            mode = "smb",
            rootDir = mediaRoot,
            extraArgs = listOf(
                "--smb-name", "SIMTEMP",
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
            val server = discovery.discover().toList().single()
            val creds = SmbCredentials("alice", "hunter2")
            val smbClient = SmbClient()
            val proxy = SmbHttpProxy(smbClient)

            try {
                val shares = smbClient.listShares(server, creds)
                val mediaLoc = shares.single().childLocation as BrowseLocation.SmbFolder
                val entries = smbClient.listDirectory(mediaLoc, creds)
                val hugeTarget = entries.first { it.name == "newer_huge.mkv" }.playbackTarget as PlaybackTarget.SmbFile

                val playbackUrls = (1..64).map { proxy.register(hugeTarget, creds) }
                val evictedTempCheck = proxy.registerTemporary(hugeTarget, creds).use { temp ->
                    val rangeConn = (URL(temp.url).openConnection() as HttpURLConnection).apply {
                        setRequestProperty("Range", "bytes=1000-1127")
                    }
                    assertEquals(206, rangeConn.responseCode)
                    val slice = rangeConn.inputStream.use { it.readBytes() }
                    assertEquals(128, slice.size)
                    for (i in slice.indices) {
                        assertEquals(((1000 + i) % 251).toByte(), slice[i])
                    }
                    temp.url
                }

                val closedConn = (URL(evictedTempCheck).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                }
                assertEquals(404, closedConn.responseCode)

                val firstPlaybackHead = (URL(playbackUrls.first()).openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                }
                assertEquals(200, firstPlaybackHead.responseCode)
            } finally {
                proxy.close()
                smbClient.close()
            }
        }
    }

    @Test
    fun smbFolderArtProbesDoNotTearDownSharedSessionDuringConcurrentVideoStreams() = runBlocking {
        val mediaRoot = tmp.newFolder("smb-concurrent-media")
        val emptyDirNames = (1..4).map { "EmptyDir$it" }
        val videoSize = 262144
        val videoPayloads = (0 until 8).associate { idx ->
            val name = "vid_$idx.mkv"
            val bytes = ByteArray(videoSize) { offset -> ((offset * 31 + idx * 17) % 251).toByte() }
            name to bytes
        }

        SimServerProcess.start(
            mode = "smb",
            rootDir = mediaRoot,
            extraArgs = listOf(
                "--smb-name", "SIMCONC",
                "--smb-share", "Media",
                "--smb-user", "alice",
                "--smb-pass", "hunter2",
            ),
        ).use { sim ->
            for (dirName in emptyDirNames) {
                assertTrue(File(mediaRoot, dirName).mkdirs())
            }
            for ((name, bytes) in videoPayloads) {
                File(mediaRoot, name).writeBytes(bytes)
            }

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
            val server = discovery.discover().toList().single()
            val creds = SmbCredentials("alice", "hunter2")
            val smbClient = SmbClient()
            val proxy = SmbHttpProxy(smbClient)
            val fetcher = ThumbnailFetcher(smbClient) { creds }

            try {
                val shares = smbClient.listShares(server, creds)
                val mediaLoc = shares.single().childLocation as BrowseLocation.SmbFolder
                val entries = smbClient.listDirectory(mediaLoc, creds)
                val initialSessions = smbClient.sessionCreateCount.get()
                assertTrue("Expected at least one initial SMB session", initialSessions >= 1)

                val emptyFolderRefs = emptyDirNames.map { dirName ->
                    entries.first { it.name == dirName }.thumbnail!!
                }
                val alphaArtRef = entries.first { it.name == "AlphaFolder" }.thumbnail!!
                val videoItems = videoPayloads.keys.map { name ->
                    entries.first { it.name == name }
                }

                val emptyJobs = emptyFolderRefs.map { ref ->
                    async(Dispatchers.IO) { fetcher.fetchBytes(ref) }
                }
                val alphaJob = async(Dispatchers.IO) { fetcher.fetchBytes(alphaArtRef) }
                val streamJobs = videoItems.map { item ->
                    async(Dispatchers.IO) {
                        val target = item.playbackTarget as PlaybackTarget.SmbFile
                        val expected = videoPayloads.getValue(item.name)
                        proxy.registerTemporary(target, creds).use { temp ->
                            val ranges = listOf(
                                0 to 4095,
                                (videoSize / 10) to (videoSize / 10 + 4095),
                                (videoSize - 4096) to (videoSize - 1),
                            )
                            for ((start, end) in ranges) {
                                val conn = (URL(temp.url).openConnection() as HttpURLConnection).apply {
                                    setRequestProperty("Range", "bytes=$start-$end")
                                }
                                assertEquals("Unexpected status for ${item.name} $start-$end", 206, conn.responseCode)
                                val slice = conn.inputStream.use { it.readBytes() }
                                assertArrayEquals(
                                    "Mismatched slice for ${item.name} $start-$end",
                                    expected.copyOfRange(start, end + 1),
                                    slice,
                                )
                            }
                        }
                    }
                }

                val emptyResults = emptyJobs.awaitAll()
                assertTrue("Expected null art for empty folders", emptyResults.all { it == null })
                val alphaArt = alphaJob.await()
                assertNotNull(alphaArt)
                assertTrue(String(alphaArt!!).endsWith("alpha-folder"))
                streamJobs.awaitAll()

                assertEquals(
                    "Shared SMB session must not be torn down on missing-file folder art probes",
                    initialSessions,
                    smbClient.sessionCreateCount.get(),
                )
            } finally {
                proxy.close()
                smbClient.close()
            }
        }
    }

    @Test
    fun transientVideoFailureRecoversAfterCooldownOrNavigationWhilePermanentFailureStops() = runBlocking {
        var nowMs = 1_000L
        val calls = AtomicInteger(0)
        var succeedTransient = false
        val generator = object : VideoThumbnailGenerator {
            override suspend fun generateJpeg(
                target: PlaybackTarget,
                maxWidth: Int,
                maxHeight: Int,
                cancelFlag: AtomicBoolean,
            ): ByteArray? {
                calls.incrementAndGet()
                return when ((target as PlaybackTarget.DirectUrl).title) {
                    "transient.mkv" -> if (succeedTransient) "OK-TRANSIENT".toByteArray() else null
                    "perm.mkv" -> if (succeedTransient) "OK-PERM-INVALIDATED".toByteArray() else null
                    else -> null
                }
            }
        }
        val loader = ThumbnailLoader(
            fetcher = ThumbnailFetcher(SmbClient()) { null },
            diskCacheDir = tmp.newFolder("thumbs-transient"),
            videoGenerator = generator,
            clockMs = { nowMs },
        )

        val transientItem = BrowseItem(
            id = "t1",
            name = "transient.mkv",
            kind = ItemKind.VIDEO,
            playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/transient.mkv", "transient.mkv"),
        )
        assertNull(loader.resolveBytes(transientItem.thumbnail, transientItem.fallbackVideoThumbnail()))
        assertEquals(1, calls.get())

        succeedTransient = true
        nowMs += 5_000L
        assertNull(loader.resolveBytes(transientItem.thumbnail, transientItem.fallbackVideoThumbnail()))
        assertEquals("Should respect 15s retry cooldown on same folder", 1, calls.get())

        loader.cancelPending()
        val afterNav = loader.resolveBytes(transientItem.thumbnail, transientItem.fallbackVideoThumbnail())
        assertNotNull(afterNav)
        assertEquals("OK-TRANSIENT", String(afterNav!!.second))
        assertEquals(2, calls.get())

        val cooldownItem = BrowseItem(
            id = "t2",
            name = "transient.mkv",
            kind = ItemKind.VIDEO,
            playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/transient2.mkv", "transient.mkv"),
        )
        succeedTransient = false
        assertNull(loader.resolveBytes(cooldownItem.thumbnail, cooldownItem.fallbackVideoThumbnail()))
        assertEquals(3, calls.get())
        succeedTransient = true
        nowMs += 15_001L
        val afterCooldown = loader.resolveBytes(cooldownItem.thumbnail, cooldownItem.fallbackVideoThumbnail())
        assertNotNull(afterCooldown)
        assertEquals("OK-TRANSIENT", String(afterCooldown!!.second))
        assertEquals(4, calls.get())

        succeedTransient = false
        val permItem = BrowseItem(
            id = "p1",
            name = "perm.mkv",
            kind = ItemKind.VIDEO,
            playbackTarget = PlaybackTarget.DirectUrl("http://127.0.0.1/perm.mkv", "perm.mkv"),
        )
        assertNull(loader.resolveBytes(permItem.thumbnail, permItem.fallbackVideoThumbnail()))
        nowMs += 20_000L
        assertNull(loader.resolveBytes(permItem.thumbnail, permItem.fallbackVideoThumbnail()))
        assertEquals(6, calls.get())

        succeedTransient = true
        nowMs += 60_000L
        loader.cancelPending()
        assertNull(loader.resolveBytes(permItem.thumbnail, permItem.fallbackVideoThumbnail()))
        assertEquals("Permanent failure should not retry even after cooldown and cancelPending", 6, calls.get())

        loader.invalidateRefs(permItem.allThumbnailRefs())
        val afterRefresh = loader.resolveBytes(permItem.thumbnail, permItem.fallbackVideoThumbnail())
        assertNotNull(afterRefresh)
        assertEquals("OK-PERM-INVALIDATED", String(afterRefresh!!.second))
        assertEquals(7, calls.get())
    }
}
