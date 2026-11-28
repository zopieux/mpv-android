package `is`.xyz.mpv.browser

import `is`.xyz.mpv.MPVLib
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.sync.DriftCorrection
import `is`.xyz.mpv.sync.SyncClock
import `is`.xyz.mpv.sync.SyncDiscoveryConfig
import `is`.xyz.mpv.sync.SyncDiscoveryService
import `is`.xyz.mpv.sync.SyncDriftPolicy
import `is`.xyz.mpv.sync.SyncMediaSource
import `is`.xyz.mpv.sync.SyncPlayCoordinator
import `is`.xyz.mpv.sync.SyncPlaybackState
import `is`.xyz.mpv.sync.SyncPlayerBridge
import `is`.xyz.mpv.sync.SyncRoleState
import `is`.xyz.mpv.sync.SyncWireCodec
import `is`.xyz.mpv.sync.SyncWireMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class SyncPlayTest {
    private class FakeSyncPlayerBridge(
        initialPos: Double = 0.0,
        initialDur: Double = 3600.0,
    ) : SyncPlayerBridge {
        private val observers = CopyOnWriteArrayList<MPVLib.EventObserver>()
        val seeks = Collections.synchronizedList(mutableListOf<Double>())

        @Volatile override var posSec: Double? = initialPos
        @Volatile override var durationSec: Double? = initialDur
        private var _paused: Boolean = false
        override var paused: Boolean
            get() = _paused
            set(value) {
                if (_paused != value) {
                    _paused = value
                    observers.forEach { it.eventProperty("pause", value) }
                }
            }

        @Volatile override var buffering: Boolean = false

        private var _speed: Double = 1.0
        override var speed: Double
            get() = _speed
            set(value) {
                if (_speed != value) {
                    _speed = value
                    observers.forEach { it.eventProperty("speed", value.toString()) }
                }
            }

        override fun seekExact(posSec: Double) {
            this.posSec = posSec
            seeks.add(posSec)
            observers.forEach { it.event(MPVLib.MpvEvent.MPV_EVENT_SEEK) }
        }

        override fun addObserver(observer: MPVLib.EventObserver) {
            observers.addIfAbsent(observer)
        }

        override fun removeObserver(observer: MPVLib.EventObserver) {
            observers.remove(observer)
        }

        fun observerCount(): Int = observers.size

        fun fireFileLoaded() {
            observers.forEach { it.event(MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED) }
        }
    }

    @Test
    fun wireCodecRoundTripsDirectAndSmbWithCredentials() {
        val srv = RemoteServer("smb1", "NAS", Protocol.SMB, "192.168.1.50", 445)
        val smbSource = SyncMediaSource.Smb(
            server = srv,
            share = "Media",
            path = "Movies/Sample.mkv",
            sizeBytes = 1_234_567L,
            title = "Sample.mkv",
            subtitlePaths = listOf("Movies/Sample.en.srt", "Movies/Sample.fr.srt"),
            credentials = SmbCredentials("alice", "s3cr3t!&=+", "WORKGROUP", isGuest = false),
        )
        val state = SyncPlaybackState(
            seq = 7L,
            masterMonoMs = 123_456L,
            posSec = 42.75,
            durationSec = 7200.0,
            paused = false,
            buffering = true,
            speed = 1.25,
            isSeek = true,
            originClientId = "client-9",
            originMutationId = 33L,
        )
        val hello = SyncWireMessage.Hello("sess-1", "SHIELD Android TV", smbSource, state)
        val decodedHello = SyncWireCodec.decode(SyncWireCodec.encode(hello)) as? SyncWireMessage.Hello
        assertEquals(hello, decodedHello)

        val control = SyncWireMessage.Control("client-9", 33L, posSec = 99.5, paused = true, speed = 1.5)
        assertEquals(control, SyncWireCodec.decode(SyncWireCodec.encode(control)))
        val controlPauseOnly = SyncWireMessage.Control("client-9", 34L, paused = false)
        assertEquals(controlPauseOnly, SyncWireCodec.decode(SyncWireCodec.encode(controlPauseOnly)))

        val direct = SyncMediaSource.DirectUrl("http://192.168.1.60:8096/v.mkv", "v.mkv", listOf("http://192.168.1.60:8096/s.srt"))
        assertEquals(direct, SyncWireCodec.decodeMediaSource(SyncWireCodec.encodeMediaSource(direct)))

        assertNull(SyncMediaSource.fromDirectPathIfShareable("/storage/emulated/0/local.mkv"))
        assertNull(SyncMediaSource.fromDirectPathIfShareable("http://127.0.0.1:41234/smb/token/movie.mkv"))
        assertNotNull(SyncMediaSource.fromDirectPathIfShareable("http://nas.local/movie.mkv"))

        val announce = SyncWireMessage.Announce("dev-1", "Living Room TV", "sess-1", 40123, "Sample.mkv", 42.5, 7200.0, true)
        assertEquals(announce, SyncWireCodec.decode(SyncWireCodec.encode(announce)))
        assertEquals(SyncWireMessage.Stop, SyncWireCodec.decode(SyncWireCodec.encode(SyncWireMessage.Stop)))
    }

    @Test
    fun clockAndDriftPolicySelectMinRttAndComputeThreeZones() {
        val clock = SyncClock()
        clock.recordSample(t0 = 1_000L, t1 = 6_050L, t2 = 6_052L, t3 = 1_100L) // rtt = 98ms, offset = 5001
        clock.recordSample(t0 = 2_000L, t1 = 7_010L, t2 = 7_012L, t3 = 2_020L) // rtt = 18ms, offset = 5001
        assertEquals(5001L, clock.offsetMs)

        val state = SyncPlaybackState(seq = 1, masterMonoMs = 7_000L, posSec = 100.0, durationSec = 500.0, paused = false, buffering = false, speed = 1.5)
        val projected = clock.targetPositionSec(state, nowSlaveMonoMs = 3_999L) // master clock ~= 9000ms -> +2.0s * 1.5
        assertTrue(abs(projected - 103.0) < 0.001)

        val inSync = SyncDriftPolicy.evaluate(100.02, 100.0, 1.0, isExplicitSeek = false, isMasterRunning = true, inSeekCooldown = false)
        assertTrue(inSync is DriftCorrection.InSync)

        val gentleCatchup = SyncDriftPolicy.evaluate(99.5, 100.0, 1.0, isExplicitSeek = false, isMasterRunning = true, inSeekCooldown = false)
        assertTrue(gentleCatchup is DriftCorrection.RateAdjust)
        assertTrue(gentleCatchup.speed in 1.001..1.04)

        val hardSeek = SyncDriftPolicy.evaluate(95.0, 100.0, 1.0, isExplicitSeek = false, isMasterRunning = true, inSeekCooldown = false)
        assertTrue(hardSeek is DriftCorrection.ExactSeek)
        assertEquals(100.12, (hardSeek as DriftCorrection.ExactSeek).targetPosSec, 0.001)

        val suppressedByCooldown = SyncDriftPolicy.evaluate(95.0, 100.0, 1.0, isExplicitSeek = false, isMasterRunning = true, inSeekCooldown = true)
        assertTrue(suppressedByCooldown is DriftCorrection.InSync)
    }

    @Test
    fun whoIsPlayingProbeReceivesImmediateUnicastReply() = runBlocking {
        val probePort = DatagramSocket(0).use { it.localPort }
        val localhost = InetAddress.getByName("127.0.0.1")
        val discovery = SyncDiscoveryService(
            selfDeviceId = { "master-probe" },
            config = SyncDiscoveryConfig(
                udpPort = probePort,
                announceIntervalMs = 60_000L,
                explicitTargets = listOf(localhost),
                bindProbeListener = true,
            ),
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val announce = SyncWireMessage.Announce("master-probe", "SHIELD TV", "s-probe", 50001, "Clip.mkv", 10.0, 120.0, false)
        val job = discovery.startAnnouncing(scope) { announce }
        delay(80L)

        try {
            DatagramSocket(0).use { clientSock ->
                clientSock.soTimeout = 2_000
                val query = SyncWireCodec.encode(SyncWireMessage.WhoIsPlaying("peer-1")).toByteArray(StandardCharsets.UTF_8)
                clientSock.send(DatagramPacket(query, query.size, localhost, probePort))
                val buf = ByteArray(1024)
                val reply = DatagramPacket(buf, buf.size)
                clientSock.receive(reply)
                val decoded = SyncWireCodec.decode(String(reply.data, reply.offset, reply.length, StandardCharsets.UTF_8))
                assertEquals(announce, decoded)
            }
        } finally {
            job.cancel()
            scope.cancel()
        }
    }

    @Test
    fun loopbackMasterDiscoveryMultiSlaveBidirectionalSyncAndDisconnect(): Unit = runBlocking {
        val udpPort = DatagramSocket(0).use { it.localPort }
        val localhost = InetAddress.getByName("127.0.0.1")
        val monoNow = AtomicLong(10_000L)

        val peerDiscovery = SyncDiscoveryService(
            selfDeviceId = { "observer-peer" },
            config = SyncDiscoveryConfig(
                udpPort = udpPort,
                announceIntervalMs = 60L,
                sessionTtlMs = 2_000L,
                pruneIntervalMs = 100L,
                explicitTargets = listOf(localhost),
            ),
            monoClockMs = monoNow::get,
        )
        val masterDiscovery = SyncDiscoveryService(
            selfDeviceId = { "master-id" },
            config = SyncDiscoveryConfig(
                udpPort = udpPort,
                announceIntervalMs = 60L,
                explicitTargets = listOf(localhost),
                bindProbeListener = false,
            ),
            monoClockMs = monoNow::get,
        )
        val slave1Discovery = SyncDiscoveryService(
            selfDeviceId = { "slave1-id" },
            config = SyncDiscoveryConfig(
                udpPort = udpPort,
                announceIntervalMs = 60L,
                explicitTargets = listOf(localhost),
                bindProbeListener = false,
            ),
            monoClockMs = monoNow::get,
        )

        val discoveredFlow = MutableStateFlow(emptyList<`is`.xyz.mpv.sync.DiscoveredSyncSession>())
        val observerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        observerScope.launch {
            peerDiscovery.observeSessions().collect { discoveredFlow.value = it }
        }

        val masterCoord = SyncPlayCoordinator(masterDiscovery, monoNow::get, { "master-id" }, { "SHIELD TV" })
        val slave1Coord = SyncPlayCoordinator(slave1Discovery, monoNow::get, { "slave1-id" }, { "Galaxy A50" })
        val slave2Coord = SyncPlayCoordinator(slave1Discovery, monoNow::get, { "slave2-id" }, { "Tablet" })

        val smbCreds = SmbCredentials("alice", "hunter2")
        val masterSource = SyncMediaSource.Smb(
            server = RemoteServer("nas", "Synology", Protocol.SMB, "192.168.1.20", 445),
            share = "Media",
            path = "Film.mkv",
            sizeBytes = 5_000_000L,
            title = "Film.mkv",
            subtitlePaths = listOf("Film.en.srt"),
            credentials = smbCreds,
        )
        val masterBridge = FakeSyncPlayerBridge(initialPos = 120.0)
        val slave1Bridge = FakeSyncPlayerBridge(initialPos = 0.0)
        val slave2Bridge = FakeSyncPlayerBridge(initialPos = 0.0)
        val slave1Stopped = CompletableDeferred<String>()
        val slave2Stopped = CompletableDeferred<String>()

        try {
            masterCoord.attachPlayer(null, masterBridge, masterSource, null) {}
            val sessions = withTimeout(3_000L) { discoveredFlow.first { it.any { s -> s.deviceId == "master-id" } } }
            val masterSession = sessions.first { it.deviceId == "master-id" }

            val (joinedSrc1, _) = slave1Coord.prepareJoin(masterSession)
            val (joinedSrc2, _) = slave2Coord.prepareJoin(masterSession)
            assertEquals(masterSource, joinedSrc1)
            assertEquals(masterSource, joinedSrc2)

            slave1Coord.attachPlayer(null, slave1Bridge, null, masterSession.sessionId) { slave1Stopped.complete(it) }
            slave2Coord.attachPlayer(null, slave2Bridge, null, masterSession.sessionId) { slave2Stopped.complete(it) }
            slave1Bridge.fireFileLoaded()
            slave2Bridge.fireFileLoaded()

            delay(180L)
            assertEquals("Active slaves must NOT announce on LAN", 1, discoveredFlow.value.size)

            masterBridge.seekExact(450.0)
            masterBridge.speed = 1.5
            withTimeout(2_000L) {
                while (abs((slave1Bridge.posSec ?: 0.0) - 450.0) > 1.0 || abs((slave2Bridge.posSec ?: 0.0) - 450.0) > 1.0) {
                    delay(30L)
                }
            }
            assertEquals(1.5, slave1Bridge.speed, 0.06)
            assertEquals(1.5, slave2Bridge.speed, 0.06)

            // Slave 1 pauses -> stays Following and pauses Master + Slave 2 without becoming a master.
            slave1Bridge.paused = true
            withTimeout(2_000L) {
                while (!masterBridge.paused || !slave2Bridge.paused) {
                    delay(20L)
                }
            }
            assertTrue(slave1Coord.roleState is SyncRoleState.Following)
            assertEquals(1, discoveredFlow.value.size)

            // Slave 2 resumes -> resumes Master + Slave 1.
            slave2Bridge.paused = false
            withTimeout(2_000L) {
                while (masterBridge.paused || slave1Bridge.paused) {
                    delay(20L)
                }
            }

            // Slave 1 seeks and changes speed -> Master + Slave 2 follow without echoing a seek back onto Slave 1.
            val slave1SeeksBefore = slave1Bridge.seeks.size
            slave1Bridge.seekExact(900.0)
            slave1Bridge.speed = 2.0
            withTimeout(2_000L) {
                while (
                    abs((masterBridge.posSec ?: 0.0) - 900.0) > 1.0 ||
                    abs((slave2Bridge.posSec ?: 0.0) - 900.0) > 1.0 ||
                    abs(masterBridge.speed - 2.0) > 0.05 ||
                    abs(slave2Bridge.speed - 2.0) > 0.08
                ) {
                    delay(20L)
                }
            }
            assertEquals(2.0, slave1Coord.nominalSpeed ?: 0.0, 0.01)
            delay(150L)
            assertEquals("Originating slave must not echo-seek itself", slave1SeeksBefore + 1, slave1Bridge.seeks.size)

            // Slave 1 disconnects -> Master keeps playing & hosting, Slave 2 keeps following.
            slave1Coord.detachPlayer()
            assertEquals(0, slave1Bridge.observerCount())
            delay(120L)
            assertTrue(masterCoord.roleState is SyncRoleState.Hosting)
            assertTrue(slave2Coord.roleState is SyncRoleState.Following)
            assertFalse(slave2Stopped.isCompleted)
            assertTrue(discoveredFlow.value.any { it.deviceId == "master-id" })

            // Master exits -> Slave 2 automatically stops and cleans up; LAN session disappears.
            masterCoord.detachPlayer()
            assertEquals("SHIELD TV", withTimeout(2_000L) { slave2Stopped.await() })
            slave2Coord.detachPlayer()
            assertEquals(0, slave2Bridge.observerCount())

            withTimeout(3_000L) {
                discoveredFlow.first { it.isEmpty() }
            }
        } finally {
            masterCoord.detachPlayer()
            slave1Coord.detachPlayer()
            slave2Coord.detachPlayer()
            observerScope.cancel()
        }
    }
}
