package `is`.xyz.mpv.sync

import android.os.SystemClock
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

class SyncMasterSession(
    private val deviceId: String,
    private val deviceNameProvider: () -> String,
    val mediaSource: SyncMediaSource,
    private val bridge: SyncPlayerBridge,
    private val discovery: SyncDiscoveryService,
    private val monoClockMs: () -> Long = SystemClock::elapsedRealtime,
    val sessionId: String = UUID.randomUUID().toString(),
) : MPVLib.EventObserver, Closeable {

    private class ClientConn(
        val socket: Socket,
        val writer: BufferedWriter,
    )

    private val serverSocket = ServerSocket(0, SERVER_BACKLOG)
    val controlPort: Int = serverSocket.localPort

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clients = CopyOnWriteArrayList<ClientConn>()
    private val seqGen = AtomicLong(0L)
    private val pendingBroadcast = Channel<Boolean>(Channel.UNLIMITED)
    private val closed = AtomicBoolean(false)
    private val stateLock = Any()
    private val broadcastLock = Any()
    private val remoteSeekGuard = RemoteSeekEchoGuard()
    private var announceJob: Job? = null

    @Volatile
    private var pausedShadow: Boolean = bridge.paused

    @Volatile
    private var bufferingShadow: Boolean = bridge.buffering

    @Volatile
    private var speedShadow: Double = bridge.speed

    private var remoteOriginClientId: String = ""
    private var remoteOriginMutationId: Long = 0L
    private var seekPosOverrideSec: Double? = null
    private var seekPosOverrideMonoMs: Long = 0L

    fun start() {
        bridge.addObserver(this)
        announceJob = discovery.startAnnouncing(scope) { buildAnnounce() }
        scope.launch { acceptLoop() }
        scope.launch { broadcastLoop() }
        scope.launch {
            while (isActive && !closed.get()) {
                delay(HEARTBEAT_INTERVAL_MS)
                triggerBroadcast(isSeek = false)
            }
        }
    }

    private fun buildAnnounce(): SyncWireMessage.Announce? {
        if (closed.get()) return null
        return synchronized(stateLock) {
            SyncWireMessage.Announce(
                deviceId = deviceId,
                deviceName = deviceNameProvider(),
                sessionId = sessionId,
                controlPort = controlPort,
                title = mediaSource.title,
                posSec = (bridge.posSec ?: 0.0).coerceAtLeast(0.0),
                durationSec = (bridge.durationSec ?: 0.0).coerceAtLeast(0.0),
                paused = pausedShadow || bufferingShadow,
            )
        }
    }

    private fun snapshotStateLocked(isSeek: Boolean): SyncPlaybackState {
        val now = monoClockMs()
        val rawPos = (bridge.posSec ?: 0.0).coerceAtLeast(0.0)
        val override = seekPosOverrideSec
        // mpv executes seek commands asynchronously; project from the requested target briefly so immediate broadcasts don't carry the stale pre-seek position.
        val posSec = if (
            override != null &&
            (now - seekPosOverrideMonoMs) in 0L until REMOTE_SEEK_OVERRIDE_MS &&
            abs(rawPos - override) > SEEK_OVERRIDE_TOLERANCE_SEC
        ) {
            if (pausedShadow || bufferingShadow) {
                override
            } else {
                override + ((now - seekPosOverrideMonoMs) / MILLIS_PER_SECOND) * speedShadow
            }
        } else {
            seekPosOverrideSec = null
            rawPos
        }
        return SyncPlaybackState(
            seq = seqGen.incrementAndGet(),
            masterMonoMs = now,
            posSec = posSec.coerceAtLeast(0.0),
            durationSec = (bridge.durationSec ?: 0.0).coerceAtLeast(0.0),
            paused = pausedShadow,
            buffering = bufferingShadow,
            speed = speedShadow,
            isSeek = isSeek,
            originClientId = remoteOriginClientId,
            originMutationId = remoteOriginMutationId,
        )
    }

    private fun triggerBroadcast(isSeek: Boolean) {
        if (!closed.get()) pendingBroadcast.trySend(isSeek)
    }

    private suspend fun acceptLoop() {
        while (!closed.get() && !serverSocket.isClosed) {
            val sock = runCatching { serverSocket.accept() }.getOrNull() ?: break
            sock.tcpNoDelay = true
            val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))
            val conn = ClientConn(sock, writer)
            val initialState = synchronized(stateLock) { snapshotStateLocked(isSeek = false) }
            val sent = writeSyncMessage(
                conn.writer,
                SyncWireMessage.Hello(
                    sessionId = sessionId,
                    masterDeviceName = deviceNameProvider(),
                    source = mediaSource,
                    state = initialState,
                ),
            )
            if (!sent) {
                runCatching { sock.close() }
                continue
            }
            clients += conn
            scope.launch { handleClientReads(conn) }
        }
    }

    private fun handleClientReads(conn: ClientConn) {
        try {
            val reader = BufferedReader(InputStreamReader(conn.socket.getInputStream(), StandardCharsets.UTF_8))
            while (!closed.get() && !conn.socket.isClosed) {
                val line = reader.readLine() ?: break
                when (val msg = SyncWireCodec.decode(line)) {
                    is SyncWireMessage.Ping -> {
                        val t1 = monoClockMs()
                        val t2 = monoClockMs()
                        if (!writeSyncMessage(conn.writer, SyncWireMessage.Pong(msg.t0, t1, t2))) break
                    }
                    is SyncWireMessage.Control -> applyClientControl(msg)
                    else -> Unit
                }
            }
        } catch (_: Throwable) {
        } finally {
            removeClient(conn)
        }
    }

    private fun applyClientControl(msg: SyncWireMessage.Control) {
        val appliedSeek = msg.posSec != null
        synchronized(stateLock) {
            if (closed.get()) return
            remoteOriginClientId = msg.clientId
            remoteOriginMutationId = msg.mutationId

            msg.paused?.let { targetPaused ->
                pausedShadow = targetPaused
                if (bridge.paused != targetPaused) {
                    bridge.paused = targetPaused
                }
            }
            msg.speed?.let { rawSpeed ->
                val clamped = rawSpeed.coerceIn(SyncDriftPolicy.MIN_PLAYBACK_SPEED, SyncDriftPolicy.MAX_PLAYBACK_SPEED)
                speedShadow = clamped
                if (abs(bridge.speed - clamped) > SyncDriftPolicy.SPEED_WRITE_EPSILON) {
                    bridge.speed = clamped
                }
            }
            msg.posSec?.let { rawPos ->
                val targetPos = rawPos.coerceAtLeast(0.0)
                val now = monoClockMs()
                remoteSeekGuard.record(targetPos, now)
                seekPosOverrideSec = targetPos
                seekPosOverrideMonoMs = now
                bridge.seekExact(targetPos)
            }
        }
        broadcastSnapshot(isSeek = appliedSeek)
    }

    private suspend fun broadcastLoop() {
        for (firstSeek in pendingBroadcast) {
            var anySeek = firstSeek
            while (true) {
                val extra = pendingBroadcast.tryReceive().getOrNull() ?: break
                if (extra) anySeek = true
            }
            broadcastSnapshot(isSeek = anySeek)
        }
    }

    private fun broadcastSnapshot(isSeek: Boolean) {
        synchronized(broadcastLock) {
            if (closed.get() || clients.isEmpty()) return
            val encoded = SyncWireCodec.encode(
                SyncWireMessage.State(synchronized(stateLock) { snapshotStateLocked(isSeek) }),
            )
            for (conn in clients) {
                if (!writeSyncLine(conn.writer, encoded)) {
                    removeClient(conn)
                }
            }
        }
    }

    private fun removeClient(conn: ClientConn) {
        clients.remove(conn)
        runCatching { conn.socket.close() }
    }

    override fun eventProperty(property: String) = Unit
    override fun eventProperty(property: String, value: Long) = Unit
    override fun eventProperty(property: String, value: Double) = Unit

    override fun eventProperty(property: String, value: Boolean) {
        val shouldBroadcast = synchronized(stateLock) {
            when (property) {
                "pause" -> {
                    if (pausedShadow == value) false else {
                        pausedShadow = value
                        remoteOriginClientId = ""
                        remoteOriginMutationId = 0L
                        true
                    }
                }
                "paused-for-cache" -> {
                    if (bufferingShadow == value) false else {
                        bufferingShadow = value
                        true
                    }
                }
                else -> false
            }
        }
        if (shouldBroadcast) triggerBroadcast(isSeek = false)
    }

    override fun eventProperty(property: String, value: String) {
        if (property != "speed") return
        val parsed = value.toDoubleOrNull() ?: return
        val shouldBroadcast = synchronized(stateLock) {
            if (abs(speedShadow - parsed) <= SyncDriftPolicy.SPEED_ECHO_EPSILON) {
                false
            } else {
                speedShadow = parsed
                remoteOriginClientId = ""
                remoteOriginMutationId = 0L
                true
            }
        }
        if (shouldBroadcast) triggerBroadcast(isSeek = false)
    }

    override fun event(eventId: Int) {
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_SEEK -> {
                val shouldBroadcast = synchronized(stateLock) {
                    if (remoteSeekGuard.consumeIfEcho(bridge.posSec ?: 0.0, speedShadow, monoClockMs())) {
                        false
                    } else {
                        seekPosOverrideSec = null
                        remoteOriginClientId = ""
                        remoteOriginMutationId = 0L
                        true
                    }
                }
                if (shouldBroadcast) triggerBroadcast(isSeek = true)
            }
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                synchronized(stateLock) {
                    seekPosOverrideSec = null
                    pausedShadow = bridge.paused
                    bufferingShadow = bridge.buffering
                    speedShadow = bridge.speed
                }
                triggerBroadcast(isSeek = false)
            }
            MPVLib.MpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                synchronized(stateLock) {
                    pausedShadow = bridge.paused
                    bufferingShadow = bridge.buffering
                    speedShadow = bridge.speed
                }
                triggerBroadcast(isSeek = false)
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        bridge.removeObserver(this)
        announceJob?.cancel()
        pendingBroadcast.close()
        scope.cancel()
        val snapshotClients = clients.toList().also { clients.clear() }
        // Socket writes and UDP BYE bursts must stay off Main to avoid NetworkOnMainThreadException.
        Thread({
            val stopLine = SyncWireCodec.encode(SyncWireMessage.Stop)
            for (conn in snapshotClients) {
                writeSyncLine(conn.writer, stopLine)
                runCatching { conn.socket.close() }
            }
            runCatching { serverSocket.close() }
            discovery.sendByeBurst(deviceId, sessionId)
        }, "sync-master-close").apply { isDaemon = true }.start()
    }

    companion object {
        private const val SERVER_BACKLOG = 16
        private const val HEARTBEAT_INTERVAL_MS = 2_000L
        private const val REMOTE_SEEK_OVERRIDE_MS = 250L
        private const val SEEK_OVERRIDE_TOLERANCE_SEC = 1.0
        private const val MILLIS_PER_SECOND = 1_000.0
    }
}
