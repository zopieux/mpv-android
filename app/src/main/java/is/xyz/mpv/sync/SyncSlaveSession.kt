package `is`.xyz.mpv.sync

import android.os.SystemClock
import `is`.xyz.mpv.MPVLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.Closeable
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class ConnectedSlaveHandshake(
    val socket: Socket,
    val reader: BufferedReader,
    val writer: BufferedWriter,
    val hello: SyncWireMessage.Hello,
    val clock: SyncClock,
    val initialTargetPosSec: Double,
)

class SyncSlaveSession(
    private val handshake: ConnectedSlaveHandshake,
    private val bridge: SyncPlayerBridge,
    private val monoClockMs: () -> Long = SystemClock::elapsedRealtime,
    private val onMasterStopped: (masterDeviceName: String) -> Unit,
) : MPVLib.EventObserver, Closeable {

    val clientId: String = UUID.randomUUID().toString()
    val sessionId: String = handshake.hello.sessionId
    val masterDeviceName: String = handshake.hello.masterDeviceName
    val mediaSource: SyncMediaSource = handshake.hello.source
    private val clock: SyncClock = handshake.clock
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val closed = AtomicBoolean(false)
    private val mutationGen = AtomicLong(0L)
    private val remoteSeekGuard = RemoteSeekEchoGuard()
    private val controlLock = Any()
    private val controlWake = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var latestMasterState: SyncPlaybackState = handshake.hello.state

    @Volatile
    private var pendingNominalSpeed: Double? = null

    val nominalSpeed: Double
        get() = pendingNominalSpeed ?: latestMasterState.speed

    @Volatile
    private var fileLoaded: Boolean = false

    @Volatile
    private var lastAppliedPause: Boolean = handshake.hello.state.paused || handshake.hello.state.buffering

    @Volatile
    private var lastWrittenBridgeSpeed: Double = handshake.hello.state.speed

    @Volatile
    private var lastSeekCommandMonoMs: Long = 0L

    private var pendingPosSec: Double? = null
    private var pendingPaused: Boolean? = null
    private var pendingSpeed: Double? = null
    private var pendingMutationId: Long = 0L
    private var urgentControl: Boolean = false
    private var latestSentMutationId: Long = 0L
    private var ackedMutationId: Long = 0L
    private var lastLocalControlMonoMs: Long = 0L

    fun start() {
        bridge.addObserver(this)
        scope.launch { readLoop() }
        scope.launch { controlSendLoop() }
        scope.launch {
            while (isActive && !closed.get()) {
                delay(PING_INTERVAL_MS)
                sendPing()
            }
        }
        scope.launch {
            while (isActive && !closed.get()) {
                delay(SYNC_TICK_MS)
                if (fileLoaded && !closed.get() && !hasUnackedLocalControl(monoClockMs())) {
                    applyMasterState(latestMasterState, forceSeek = false)
                }
            }
        }
    }

    private fun hasUnackedLocalControl(nowMonoMs: Long): Boolean = synchronized(controlLock) {
        hasUnackedLocalControlLocked(nowMonoMs)
    }

    private fun hasUnackedLocalControlLocked(nowMonoMs: Long): Boolean =
        latestSentMutationId > ackedMutationId && (nowMonoMs - lastLocalControlMonoMs) in 0L until LOCAL_CONTROL_HOLD_MS

    private fun enqueueControl(posSec: Double? = null, paused: Boolean? = null, speed: Double? = null) {
        if (closed.get()) return
        synchronized(controlLock) {
            val mutId = mutationGen.incrementAndGet()
            latestSentMutationId = mutId
            lastLocalControlMonoMs = monoClockMs()
            posSec?.let { pendingPosSec = it }
            paused?.let {
                pendingPaused = it
                urgentControl = true
            }
            speed?.let {
                pendingSpeed = it
                urgentControl = true
            }
            pendingMutationId = mutId
        }
        controlWake.trySend(Unit)
    }

    private suspend fun controlSendLoop() {
        var lastSeekSendNanos = 0L
        for (ignored in controlWake) {
            if (closed.get()) break
            var waitMs = 0L
            synchronized(controlLock) {
                if (!urgentControl && pendingPosSec != null && lastSeekSendNanos != 0L) {
                    val elapsedMs = (System.nanoTime() - lastSeekSendNanos) / NANOS_PER_MILLI
                    if (elapsedMs < SEEK_SEND_MIN_INTERVAL_MS) {
                        waitMs = SEEK_SEND_MIN_INTERVAL_MS - elapsedMs
                    }
                }
            }
            if (waitMs > 0L) delay(waitMs)
            val msg = synchronized(controlLock) {
                val pos = pendingPosSec
                val p = pendingPaused
                val s = pendingSpeed
                if (pos == null && p == null && s == null) {
                    null
                } else {
                    pendingPosSec = null
                    pendingPaused = null
                    pendingSpeed = null
                    urgentControl = false
                    SyncWireMessage.Control(clientId, pendingMutationId, pos, p, s)
                }
            } ?: continue
            if (msg.posSec != null) {
                lastSeekSendNanos = System.nanoTime()
            }
            if (!writeSyncMessage(handshake.writer, msg)) {
                runCatching { handshake.socket.close() }
                break
            }
        }
    }

    private fun applyTargetSpeed(targetSpeed: Double) {
        if (abs(bridge.speed - targetSpeed) > SyncDriftPolicy.SPEED_WRITE_EPSILON) {
            lastWrittenBridgeSpeed = targetSpeed
            bridge.speed = targetSpeed
        } else {
            lastWrittenBridgeSpeed = bridge.speed
        }
    }

    private fun applyMasterState(state: SyncPlaybackState, forceSeek: Boolean) {
        if (closed.get() || !fileLoaded) return
        val now = monoClockMs()
        val shouldPause = state.paused || state.buffering
        lastAppliedPause = shouldPause
        if (bridge.paused != shouldPause) {
            bridge.paused = shouldPause
        }

        val currentPos = bridge.posSec ?: return
        val targetPos = clock.targetPositionSec(state, now)
        val inSeekCooldown = (now - lastSeekCommandMonoMs) < SyncDriftPolicy.POST_SEEK_COOLDOWN_MS

        when (val correction = SyncDriftPolicy.evaluate(
            slavePosSec = currentPos,
            targetPosSec = targetPos,
            masterSpeed = state.speed,
            isExplicitSeek = forceSeek,
            isMasterRunning = !shouldPause,
            inSeekCooldown = inSeekCooldown,
        )) {
            is DriftCorrection.InSync,
            is DriftCorrection.RateAdjust -> applyTargetSpeed(correction.speed)
            is DriftCorrection.ExactSeek -> {
                lastSeekCommandMonoMs = now
                applyTargetSpeed(correction.speed)
                remoteSeekGuard.record(correction.targetPosSec, now)
                bridge.seekExact(correction.targetPosSec)
            }
        }
    }

    private suspend fun readLoop() {
        try {
            while (!closed.get() && !handshake.socket.isClosed) {
                val line = handshake.reader.readLine() ?: break
                when (val msg = SyncWireCodec.decode(line)) {
                    is SyncWireMessage.Pong -> clock.recordSample(msg.t0, msg.t1, msg.t2, monoClockMs())
                    is SyncWireMessage.State -> {
                        val state = msg.state
                        val now = monoClockMs()
                        val isOwnAck: Boolean
                        val holdUnacked: Boolean
                        synchronized(controlLock) {
                            if (state.originClientId == clientId) {
                                isOwnAck = true
                                if (state.originMutationId >= latestSentMutationId) {
                                    ackedMutationId = maxOf(ackedMutationId, state.originMutationId)
                                    pendingNominalSpeed = null
                                    holdUnacked = false
                                } else {
                                    // An earlier mutation was acked while a newer local mutation is still in flight.
                                    holdUnacked = (now - lastLocalControlMonoMs) in 0L until LOCAL_CONTROL_HOLD_MS
                                }
                            } else {
                                isOwnAck = false
                                holdUnacked = hasUnackedLocalControlLocked(now)
                                if (!holdUnacked) {
                                    pendingNominalSpeed = null
                                }
                            }
                        }
                        latestMasterState = state
                        if (!holdUnacked) {
                            applyMasterState(state, forceSeek = !isOwnAck && state.isSeek)
                        }
                    }
                    SyncWireMessage.Stop -> break
                    else -> Unit
                }
            }
        } catch (_: Throwable) {
        } finally {
            if (closed.compareAndSet(false, true)) {
                shutdownInternals()
                onMasterStopped(masterDeviceName)
            }
        }
    }

    private fun sendPing() {
        if (!writeSyncMessage(handshake.writer, SyncWireMessage.Ping(monoClockMs()))) {
            runCatching { handshake.socket.close() }
        }
    }

    override fun eventProperty(property: String) = Unit
    override fun eventProperty(property: String, value: Long) = Unit
    override fun eventProperty(property: String, value: Double) = Unit

    override fun eventProperty(property: String, value: Boolean) {
        if (property != "pause" || closed.get() || !fileLoaded) return
        if (bridge.paused != value || value == lastAppliedPause) return
        lastAppliedPause = value
        enqueueControl(paused = value)
    }

    override fun eventProperty(property: String, value: String) {
        if (property != "speed" || closed.get() || !fileLoaded) return
        val observed = value.toDoubleOrNull()?.takeIf { it.isFinite() } ?: return
        if (abs(bridge.speed - observed) > SyncDriftPolicy.SPEED_ECHO_EPSILON) return
        if (abs(observed - lastWrittenBridgeSpeed) <= SyncDriftPolicy.SPEED_ECHO_EPSILON) return
        lastWrittenBridgeSpeed = observed
        pendingNominalSpeed = observed
        enqueueControl(speed = observed)
    }

    override fun event(eventId: Int) {
        if (closed.get()) return
        when (eventId) {
            MPVLib.MpvEvent.MPV_EVENT_FILE_LOADED -> {
                lastAppliedPause = bridge.paused
                lastWrittenBridgeSpeed = bridge.speed
                fileLoaded = true
                applyMasterState(latestMasterState, forceSeek = true)
            }
            MPVLib.MpvEvent.MPV_EVENT_SEEK -> {
                if (!fileLoaded) return
                val pos = (bridge.posSec ?: return).coerceAtLeast(0.0)
                if (!remoteSeekGuard.consumeIfEcho(pos, lastWrittenBridgeSpeed, monoClockMs())) {
                    remoteSeekGuard.clear()
                    enqueueControl(posSec = pos)
                }
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        shutdownInternals()
    }

    private fun shutdownInternals() {
        bridge.removeObserver(this)
        controlWake.close()
        scope.cancel()
        Thread({ runCatching { handshake.socket.close() } }, "sync-slave-close").apply { isDaemon = true }.start()
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val READ_TIMEOUT_MS = 8_000
        private const val INITIAL_PING_BURST = 3
        private const val PING_INTERVAL_MS = 5_000L
        private const val SYNC_TICK_MS = 500L
        private const val LOCAL_CONTROL_HOLD_MS = 600L
        private const val SEEK_SEND_MIN_INTERVAL_MS = 60L
        private const val NANOS_PER_MILLI = 1_000_000L

        suspend fun connect(
            host: String,
            port: Int,
            connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
            monoClockMs: () -> Long = SystemClock::elapsedRealtime,
        ): ConnectedSlaveHandshake = withContext(Dispatchers.IO) {
            val sock = Socket()
            try {
                sock.connect(InetSocketAddress(host, port), connectTimeoutMs)
                sock.tcpNoDelay = true
                sock.soTimeout = READ_TIMEOUT_MS
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8))
                val writer = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8))

                val firstLine = reader.readLine() ?: throw IOException("Sync master closed before HELLO")
                val hello = SyncWireCodec.decode(firstLine) as? SyncWireMessage.Hello
                    ?: throw IOException("Invalid sync HELLO handshake")

                val clock = SyncClock()
                var latestState = hello.state
                repeat(INITIAL_PING_BURST) {
                    val t0 = monoClockMs()
                    writer.write(SyncWireCodec.encode(SyncWireMessage.Ping(t0)))
                    writer.write('\n'.code)
                    writer.flush()
                    while (true) {
                        val replyLine = reader.readLine() ?: throw IOException("Sync master disconnected during handshake")
                        when (val msg = SyncWireCodec.decode(replyLine)) {
                            is SyncWireMessage.Pong -> {
                                clock.recordSample(msg.t0, msg.t1, msg.t2, monoClockMs())
                                break
                            }
                            is SyncWireMessage.State -> latestState = msg.state
                            SyncWireMessage.Stop -> throw IOException("Sync master stopped")
                            else -> Unit
                        }
                    }
                }
                sock.soTimeout = 0
                val initialPos = clock.targetPositionSec(latestState, monoClockMs())
                ConnectedSlaveHandshake(sock, reader, writer, hello.copy(state = latestState), clock, initialPos)
            } catch (t: Throwable) {
                runCatching { sock.close() }
                throw t
            }
        }
    }
}
