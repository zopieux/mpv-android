package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.discovery.NoopMdnsDiscoverer
import `is`.xyz.mpv.browser.discovery.SmbDiscovery
import `is`.xyz.mpv.browser.discovery.SmbDiscoveryConfig
import `is`.xyz.mpv.browser.discovery.UpnpDiscovery
import `is`.xyz.mpv.browser.discovery.UpnpDiscoveryConfig
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.FolderCountFormatter
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.ui.DefaultFolderListingSource
import `is`.xyz.mpv.browser.ui.FolderCountLoader
import `is`.xyz.mpv.browser.ui.FolderListingSource
import `is`.xyz.mpv.browser.ui.FolderScanResult
import `is`.xyz.mpv.browser.upnp.UpnpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class FolderCountLoaderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dummyServer = RemoteServer(
        id = "smb-test",
        name = "TestNAS",
        protocol = Protocol.SMB,
        host = "127.0.0.1",
        port = 445,
    )

    private fun smbFolder(relPath: String): BrowseLocation.SmbFolder =
        BrowseLocation.SmbFolder(dummyServer, "Media", relPath, relPath.substringAfterLast('/'))

    @Test
    fun formatterFormatsExactAndTruncatedCountsCleanly() {
        assertEquals("Empty", FolderCountFormatter.format(FolderCount(0, 0, truncated = false)))
        assertEquals("1 file", FolderCountFormatter.format(FolderCount(1, 0, truncated = false)))
        assertEquals("12 files", FolderCountFormatter.format(FolderCount(12, 0, truncated = false)))
        assertEquals("1 folder", FolderCountFormatter.format(FolderCount(0, 1, truncated = false)))
        assertEquals("3 folders", FolderCountFormatter.format(FolderCount(0, 3, truncated = false)))
        assertEquals("12 files, 3 folders", FolderCountFormatter.format(FolderCount(12, 3, truncated = false)))
        assertEquals("> 12 files, 3 folders", FolderCountFormatter.format(FolderCount(12, 3, truncated = true)))
        assertEquals("> 0 files, 3 folders", FolderCountFormatter.format(FolderCount(0, 3, truncated = true)))
        assertEquals("> 200 files", FolderCountFormatter.format(FolderCount(200, 0, truncated = true)))
    }

    @Test
    fun countsNestedTreeWithinDepthBoundExactlyAndMarksTruncatedBeyondDepthLimit() = runBlocking {
        val scans = HashMap<String, FolderScanResult>()
        val exactRoot = smbFolder("Exact7")
        scans[exactRoot.pathKey] = FolderScanResult(1, listOf(smbFolder("Exact7/d1")))
        for (level in 1..5) {
            val cur = smbFolder("Exact7/" + (1..level).joinToString("/") { "d$it" })
            val next = smbFolder("Exact7/" + (1..(level + 1)).joinToString("/") { "d$it" })
            scans[cur.pathKey] = FolderScanResult(1, listOf(next))
        }
        scans[smbFolder("Exact7/d1/d2/d3/d4/d5/d6").pathKey] = FolderScanResult(2, emptyList())

        val deepRoot = smbFolder("Deep8")
        scans[deepRoot.pathKey] = FolderScanResult(1, listOf(smbFolder("Deep8/d1")))
        for (level in 1..7) {
            val cur = smbFolder("Deep8/" + (1..level).joinToString("/") { "d$it" })
            val next = smbFolder("Deep8/" + (1..(level + 1)).joinToString("/") { "d$it" })
            scans[cur.pathKey] = FolderScanResult(1, listOf(next))
        }
        scans[smbFolder("Deep8/d1/d2/d3/d4/d5/d6/d7/d8").pathKey] = FolderScanResult(99, emptyList())

        val loader = FolderCountLoader(
            listingSource = FolderListingSource { loc, _ -> scans[loc.pathKey] },
            isThumbsIdle = { true },
            awaitThumbsIdle = {},
            maxDepth = 7,
            settleMs = 0L,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        val exactCount = loader.countFolder(exactRoot)!!
        assertEquals(FolderCount(fileCount = 8, folderCount = 6, truncated = false), exactCount)

        val deepCount = loader.countFolder(deepRoot)!!
        assertEquals(FolderCount(fileCount = 7, folderCount = 7, truncated = true), deepCount)
    }

    @Test
    fun stopsEarlyWhenPerFolderTimeBudgetExpiresAndMarksTruncated() = runBlocking {
        var nowMs = 10_000L
        val root = smbFolder("SlowTree")
        val children = (1..6).map { smbFolder("SlowTree/c$it") }
        val loader = FolderCountLoader(
            listingSource = FolderListingSource { loc, _ ->
                nowMs += 1_500L
                if (loc.pathKey == root.pathKey) {
                    FolderScanResult(playableFileCount = 2, childFolders = children)
                } else {
                    FolderScanResult(playableFileCount = 3, childFolders = emptyList())
                }
            },
            isThumbsIdle = { true },
            awaitThumbsIdle = {},
            maxDurationMs = 5_000L,
            settleMs = 0L,
            clockMs = { nowMs },
            callbackDispatcher = Dispatchers.Unconfined,
        )

        val result = loader.countFolder(root)!!
        assertTrue("Expected time budget exhaustion to mark truncated", result.truncated)
        // Root (2 files, 6 folders, 1500ms) + 3 children (9 files, 4500ms) -> total 6000ms >= 5000ms stops remaining 3 children.
        assertEquals(11, result.fileCount)
        assertEquals(6, result.folderCount)
    }

    @Test
    fun waitsForFolderLoadAndThumbnailsAndPausesMidCountWithoutBurningBudget() = runBlocking {
        val nowMs = AtomicLong(1_000L)
        val thumbsBusy = MutableStateFlow(true)
        val scanCalls = AtomicInteger(0)
        val rootStarted = CompletableDeferred<Unit>()
        val childCompleted = CompletableDeferred<FolderCount>()

        val root = smbFolder("PriRoot")
        val child = smbFolder("PriRoot/sub")

        val loader = FolderCountLoader(
            listingSource = FolderListingSource { loc, _ ->
                scanCalls.incrementAndGet()
                nowMs.addAndGet(100L)
                if (loc.pathKey == root.pathKey) {
                    // Re-mark thumbnails busy before releasing child so the worker pauses between BFS steps.
                    thumbsBusy.value = true
                    rootStarted.complete(Unit)
                    FolderScanResult(playableFileCount = 2, childFolders = listOf(child))
                } else {
                    FolderScanResult(playableFileCount = 4, childFolders = emptyList())
                }
            },
            isThumbsIdle = { !thumbsBusy.value },
            awaitThumbsIdle = { thumbsBusy.first { !it } },
            maxDurationMs = 5_000L,
            settleMs = 0L,
            clockMs = { nowMs.get() },
            callbackDispatcher = Dispatchers.Unconfined,
        )
        loader.addListener { pathKey, count ->
            if (pathKey == root.pathKey) childCompleted.complete(count)
        }

        loader.setFolderLoadActive(true)
        loader.request(root)
        delay(80)
        assertEquals("Must not scan while folder load is active", 0, scanCalls.get())

        loader.setFolderLoadActive(false)
        delay(80)
        assertEquals("Must not scan while thumbnails are busy", 0, scanCalls.get())

        thumbsBusy.value = false
        rootStarted.await()
        delay(80)
        assertEquals("Must pause before scanning child while thumbs became busy again", 1, scanCalls.get())

        nowMs.addAndGet(10_000L)
        thumbsBusy.value = false
        val finalCount = childCompleted.await()
        assertEquals(2, scanCalls.get())
        assertEquals(FolderCount(fileCount = 6, folderCount = 1, truncated = false), finalCount)
        assertFalse(finalCount.truncated)
    }

    @Test
    fun smbAndUpnpE2eRecursiveCountsWorkAndRespectDepthAndRefresh() = runBlocking {
        val mediaRoot = tmp.newFolder("both-media")
        SimServerProcess.start(
            mode = "both",
            rootDir = mediaRoot,
            extraArgs = listOf(
                "--smb-name", "SIMCOUNT",
                "--smb-share", "Media",
                "--smb-user", "alice",
                "--smb-pass", "hunter2",
                "--upnp-name", "Sim-Count-DLNA",
            ),
        ).use { sim ->
            val exactDir = File(mediaRoot, "ExactTree").apply { mkdirs() }
            File(exactDir, "a.mkv").writeBytes(ByteArray(256) { 1 })
            File(exactDir, "notes.txt").writeText("ignore non-media")
            val sub1 = File(exactDir, "sub1").apply { mkdirs() }
            File(sub1, "b.mp4").writeBytes(ByteArray(256) { 2 })
            File(sub1, "sub1.jpg").writeBytes(ByteArray(32) { 3 })
            File(sub1, "empty_sub").mkdirs()
            val sub2 = File(sub1, "sub2").apply { mkdirs() }
            File(sub2, "c.flac").writeBytes(ByteArray(256) { 4 })

            var curDepthDir = File(mediaRoot, "DeepTree").apply { mkdirs() }
            File(curDepthDir, "top.mkv").writeBytes(ByteArray(256) { 5 })
            for (d in 1..8) {
                curDepthDir = File(curDepthDir, "d$d").apply { mkdirs() }
            }
            File(curDepthDir, "deep.mkv").writeBytes(ByteArray(256) { 6 })

            val smbPort = sim.intProp("smb.smb_port")
            val nbPort = sim.intProp("smb.netbios_port")
            val ssdpPort = sim.intProp("upnp.ssdp_port")
            val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address

            val smbServer = SmbDiscovery(
                mdnsDiscoverer = NoopMdnsDiscoverer,
                config = SmbDiscoveryConfig(
                    smbPort = smbPort,
                    netbiosPort = nbPort,
                    timeoutMs = 1500L,
                    subnetScanEnabled = false,
                    explicitBroadcastTargets = listOf(loopback),
                    explicitProbeHosts = listOf("127.0.0.1"),
                ),
            ).discover().toList().single()

            val upnpServer = UpnpDiscovery(
                UpnpDiscoveryConfig(
                    multicastHost = "127.0.0.1",
                    ssdpPort = ssdpPort,
                    bindInterfaces = emptyList(),
                    timeoutMs = 1500L,
                    listenNotify = false,
                ),
            ).discover().toList().single()

            val smbClient = SmbClient()
            val upnpClient = UpnpClient()
            val dirCache = DirectoryCache()
            val creds = SmbCredentials("alice", "hunter2")
            val loader = FolderCountLoader(
                listingSource = DefaultFolderListingSource(smbClient, upnpClient, dirCache, credsProvider = { creds }),
                isThumbsIdle = { true },
                awaitThumbsIdle = {},
                maxDepth = 7,
                maxDurationMs = 5_000L,
                settleMs = 0L,
                callbackDispatcher = Dispatchers.Unconfined,
            )

            try {
                val shares = smbClient.listShares(smbServer, creds)
                val smbRoot = shares.single().childLocation as BrowseLocation.SmbFolder
                val smbEntries = smbClient.listDirectory(smbRoot, creds)
                val smbExact = smbEntries.first { it.name == "ExactTree" }.childLocation as BrowseLocation.SmbFolder
                val smbDeep = smbEntries.first { it.name == "DeepTree" }.childLocation as BrowseLocation.SmbFolder
                val initialSessions = smbClient.sessionCreateCount.get()

                suspend fun requestAndAwait(loc: BrowseLocation): FolderCount {
                    val existing = loader.getCached(loc.pathKey)
                    if (existing != null) return existing
                    val def = CompletableDeferred<FolderCount>()
                    val listener: (String, FolderCount) -> Unit = { k, c ->
                        if (k == loc.pathKey) def.complete(c)
                    }
                    loader.addListener(listener)
                    return try {
                        loader.request(loc)
                        def.await()
                    } finally {
                        loader.removeListener(listener)
                    }
                }

                val smbExactCount = requestAndAwait(smbExact)
                assertEquals(FolderCount(fileCount = 3, folderCount = 3, truncated = false), smbExactCount)

                val smbDeepCount = requestAndAwait(smbDeep)
                assertEquals(FolderCount(fileCount = 1, folderCount = 7, truncated = true), smbDeepCount)
                assertEquals("SMB counting must reuse shared session", initialSessions, smbClient.sessionCreateCount.get())

                val upnpRoot = BrowseLocation.UpnpFolder.serverRoot(upnpServer)
                val upnpEntries = upnpClient.browse(upnpRoot)
                val upnpExact = upnpEntries.first { it.name == "ExactTree" }.childLocation as BrowseLocation.UpnpFolder
                val upnpExactCount = requestAndAwait(upnpExact)
                assertEquals(FolderCount(fileCount = 3, folderCount = 3, truncated = false), upnpExactCount)

                File(exactDir, "new_ep.mp4").writeBytes(ByteArray(256) { 7 })
                dirCache.invalidateSubtree(smbRoot.pathKey)
                loader.invalidateRelated(smbRoot.pathKey)

                val refreshedCount = requestAndAwait(smbExact)
                assertEquals(FolderCount(fileCount = 4, folderCount = 3, truncated = false), refreshedCount)
            } finally {
                loader.cancelPending()
                smbClient.close()
            }
        }
    }

    @Test
    fun cachesDefinitiveDescendantCountsAndReusesCachedSubtrees() = runBlocking {
        val srv = RemoteServer("s1", "NAS", Protocol.SMB, "127.0.0.1", 445)
        val parent = BrowseLocation.SmbFolder(srv, "Share", "Parent", "Parent")
        val childA = parent.child("A")
        val emptyLeaf = childA.child("EmptyLeaf")
        val scanCounts = mutableMapOf<String, Int>()

        val source = FolderListingSource { loc, _ ->
            scanCounts[loc.pathKey] = (scanCounts[loc.pathKey] ?: 0) + 1
            when (loc.pathKey) {
                parent.pathKey -> FolderScanResult(1, listOf(childA))
                childA.pathKey -> FolderScanResult(0, listOf(emptyLeaf))
                emptyLeaf.pathKey -> FolderScanResult(0, emptyList())
                else -> null
            }
        }
        val loader = FolderCountLoader(
            listingSource = source,
            isThumbsIdle = { true },
            awaitThumbsIdle = { },
            settleMs = 0L,
            workerDispatcher = Dispatchers.Unconfined,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        val parentCount = loader.countFolder(parent)
        assertEquals(FolderCount(fileCount = 1, folderCount = 2, truncated = false), parentCount)
        assertEquals(FolderCount(fileCount = 0, folderCount = 1, truncated = false), loader.getCached(childA.pathKey))
        assertEquals(FolderCount(fileCount = 0, folderCount = 0, truncated = false), loader.getCached(emptyLeaf.pathKey))
        assertTrue(loader.getCached(childA.pathKey)!!.isUseless)

        // Counting parent again must reuse cached childA without re-scanning childA or emptyLeaf.
        val parentCount2 = loader.countFolder(parent)
        assertEquals(parentCount, parentCount2)
        assertEquals(1, scanCounts[childA.pathKey])
        assertEquals(1, scanCounts[emptyLeaf.pathKey])
    }

    @Test
    fun persistsFolderCountsAcrossRestartAndInvalidatesRelatedSubtree() = runBlocking {
        val srv = RemoteServer("s1", "NAS", Protocol.SMB, "127.0.0.1", 445)
        val parent = BrowseLocation.SmbFolder(srv, "Share", "Parent", "Parent")
        val childA = parent.child("A")
        val emptyLeaf = childA.child("EmptyLeaf")
        val kv = InMemoryKeyValueStore()

        val source = FolderListingSource { loc, _ ->
            when (loc.pathKey) {
                parent.pathKey -> FolderScanResult(1, listOf(childA))
                childA.pathKey -> FolderScanResult(0, listOf(emptyLeaf))
                emptyLeaf.pathKey -> FolderScanResult(0, emptyList())
                else -> null
            }
        }
        val loader = FolderCountLoader(
            listingSource = source,
            isThumbsIdle = { true },
            awaitThumbsIdle = { },
            store = kv,
            settleMs = 0L,
            workerDispatcher = Dispatchers.Unconfined,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        val done = CompletableDeferred<FolderCount>()
        val listener: (String, FolderCount) -> Unit = { k, c ->
            if (k == parent.pathKey) done.complete(c)
        }
        loader.addListener(listener)
        loader.request(parent)
        val parentCount = done.await()
        loader.removeListener(listener)
        assertEquals(FolderCount(fileCount = 1, folderCount = 2, truncated = false), parentCount)

        val failingSource = FolderListingSource { _, _ ->
            throw AssertionError("Should not rescan persisted folders")
        }
        val reloaded = FolderCountLoader(
            listingSource = failingSource,
            isThumbsIdle = { true },
            awaitThumbsIdle = { },
            store = kv,
            settleMs = 0L,
            workerDispatcher = Dispatchers.Unconfined,
            callbackDispatcher = Dispatchers.Unconfined,
        )

        assertEquals(parentCount, reloaded.getCached(parent.pathKey))
        assertEquals(FolderCount(fileCount = 0, folderCount = 1, truncated = false), reloaded.getCached(childA.pathKey))
        assertEquals(FolderCount(fileCount = 0, folderCount = 0, truncated = false), reloaded.getCached(emptyLeaf.pathKey))
        assertTrue(reloaded.getCached(childA.pathKey)!!.isUseless)
        assertTrue(reloaded.getCached(emptyLeaf.pathKey)!!.isUseless)

        reloaded.request(parent)
        reloaded.awaitIdle(settleMs = 0L)

        reloaded.invalidateRelated(parent.pathKey)
        val afterInvalidation = FolderCountLoader(
            listingSource = failingSource,
            isThumbsIdle = { true },
            awaitThumbsIdle = { },
            store = kv,
            settleMs = 0L,
            workerDispatcher = Dispatchers.Unconfined,
            callbackDispatcher = Dispatchers.Unconfined,
        )
        assertEquals(null, afterInvalidation.getCached(parent.pathKey))
        assertEquals(null, afterInvalidation.getCached(childA.pathKey))
        assertEquals(null, afterInvalidation.getCached(emptyLeaf.pathKey))
    }
}
