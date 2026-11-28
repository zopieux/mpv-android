package `is`.xyz.mpv.sync

import android.os.SystemClock
import `is`.xyz.mpv.browser.discovery.MulticastLockHelper
import `is`.xyz.mpv.browser.discovery.NetworkUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap

data class SyncDiscoveryConfig(
    val multicastHost: String = DEFAULT_MULTICAST_HOST,
    val udpPort: Int = DEFAULT_UDP_PORT,
    val announceIntervalMs: Long = DEFAULT_ANNOUNCE_INTERVAL_MS,
    val sessionTtlMs: Long = DEFAULT_SESSION_TTL_MS,
    val pruneIntervalMs: Long = DEFAULT_PRUNE_INTERVAL_MS,
    val explicitTargets: List<InetAddress>? = null,
    val bindProbeListener: Boolean = true,
) {
    companion object {
        const val DEFAULT_MULTICAST_HOST = "239.255.77.80"
        const val DEFAULT_UDP_PORT = 47780
        const val DEFAULT_ANNOUNCE_INTERVAL_MS = 2_000L
        const val DEFAULT_SESSION_TTL_MS = 6_500L
        const val DEFAULT_PRUNE_INTERVAL_MS = 1_000L
    }
}

class SyncDiscoveryService(
    private val selfDeviceId: () -> String,
    private val multicastLock: MulticastLockHelper? = null,
    private val config: SyncDiscoveryConfig = SyncDiscoveryConfig(),
    private val monoClockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    fun observeSessions(): Flow<List<DiscoveredSyncSession>> = channelFlow {
        suspend fun runObserver() {
            val socket = openDiscoverySocket(config.udpPort) ?: return
            val sessions = ConcurrentHashMap<String, DiscoveredSyncSession>()
            val recvBuf = ByteArray(MAX_PACKET_BYTES)

            fun emitSnapshot() {
                trySend(sessions.values.sortedWith(compareBy<DiscoveredSyncSession> { it.deviceName.lowercase() }.thenBy { it.sessionId }))
            }

            val pruneJob = launch(Dispatchers.IO) {
                while (isActive) {
                    delay(config.pruneIntervalMs)
                    val now = monoClockMs()
                    var removed = false
                    val it = sessions.entries.iterator()
                    while (it.hasNext()) {
                        if (now - it.next().value.lastSeenMonoMs > config.sessionTtlMs) {
                            it.remove()
                            removed = true
                        }
                    }
                    if (removed) emitSnapshot()
                }
            }

            val recvJob = launch(Dispatchers.IO) {
                sendDatagramToTargets(socket, SyncWireCodec.encode(SyncWireMessage.WhoIsPlaying(selfDeviceId())))
                while (isActive && !socket.isClosed) {
                    val packet = DatagramPacket(recvBuf, recvBuf.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    } catch (_: Throwable) {
                        break
                    }
                    val raw = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
                    val msg = SyncWireCodec.decode(raw) ?: continue
                    val ownId = selfDeviceId()
                    when (msg) {
                        is SyncWireMessage.Announce -> {
                            if (msg.deviceId == ownId) continue
                            val host = packet.address?.hostAddress ?: continue
                            sessions[msg.sessionId] = DiscoveredSyncSession(
                                deviceId = msg.deviceId,
                                deviceName = msg.deviceName,
                                sessionId = msg.sessionId,
                                host = host,
                                controlPort = msg.controlPort,
                                title = msg.title,
                                posSec = msg.posSec,
                                durationSec = msg.durationSec,
                                paused = msg.paused,
                                lastSeenMonoMs = monoClockMs(),
                            )
                            emitSnapshot()
                        }
                        is SyncWireMessage.Bye -> {
                            if (sessions.remove(msg.sessionId) != null) emitSnapshot()
                        }
                        else -> Unit
                    }
                }
            }

            awaitClose {
                recvJob.cancel()
                pruneJob.cancel()
                runCatching { socket.close() }
            }
        }

        if (multicastLock != null) multicastLock.withLock { runObserver() } else runObserver()
    }

    fun startAnnouncing(
        scope: CoroutineScope,
        buildAnnounce: () -> SyncWireMessage.Announce?,
    ): Job = scope.launch(Dispatchers.IO) {
        val boundProbe = if (config.bindProbeListener) openDiscoverySocket(config.udpPort) else null
        val socket = boundProbe ?: DatagramSocket().apply { broadcast = true }
        val probeJob = if (boundProbe != null) {
            launch { listenForProbes(boundProbe, buildAnnounce) }
        } else null

        try {
            while (currentCoroutineContext().isActive) {
                buildAnnounce()?.let { sendDatagramToTargets(socket, SyncWireCodec.encode(it)) }
                delay(config.announceIntervalMs)
            }
        } finally {
            probeJob?.cancel()
            runCatching { socket.close() }
        }
    }

    fun sendByeBurst(deviceId: String, sessionId: String) {
        val payload = SyncWireCodec.encode(SyncWireMessage.Bye(deviceId, sessionId))
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                repeat(BYE_BURST_COUNT) { idx ->
                    if (idx > 0) Thread.sleep(BYE_BURST_DELAY_MS)
                    sendDatagramToTargets(socket, payload)
                }
            }
        }
    }

    private suspend fun listenForProbes(
        socket: DatagramSocket,
        buildAnnounce: () -> SyncWireMessage.Announce?,
    ) {
        val buf = ByteArray(MAX_PACKET_BYTES)
        while (currentCoroutineContext().isActive && !socket.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Throwable) {
                break
            }
            val raw = String(packet.data, packet.offset, packet.length, StandardCharsets.UTF_8)
            val who = SyncWireCodec.decode(raw) as? SyncWireMessage.WhoIsPlaying ?: continue
            if (who.senderDeviceId == selfDeviceId()) continue
            val announce = buildAnnounce() ?: continue
            val bytes = SyncWireCodec.encode(announce).toByteArray(StandardCharsets.UTF_8)
            val addr = packet.address ?: continue
            val replyPort = packet.port.takeIf { it > 0 } ?: config.udpPort
            runCatching { socket.send(DatagramPacket(bytes, bytes.size, addr, replyPort)) }
        }
    }

    private fun openDiscoverySocket(port: Int): DatagramSocket? = runCatching {
        if (config.explicitTargets != null) {
            return@runCatching DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = SOCKET_POLL_TIMEOUT_MS
                bind(InetSocketAddress(port))
            }
        }
        MulticastSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = SOCKET_POLL_TIMEOUT_MS
            bind(InetSocketAddress(port))
            val group = InetAddress.getByName(config.multicastHost)
            val ifaces = NetworkUtils.listActiveIpv4Interfaces().mapNotNull { it.networkInterface }.distinct()
            if (ifaces.isNotEmpty()) {
                for (nif in ifaces) {
                    runCatching { joinGroup(InetSocketAddress(group, port), nif) }
                }
            } else {
                @Suppress("DEPRECATION")
                runCatching { joinGroup(group) }
            }
        }
    }.getOrNull()

    private fun sendDatagramToTargets(socket: DatagramSocket, text: String) {
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        for (target in resolveTargets()) {
            runCatching { socket.send(DatagramPacket(bytes, bytes.size, target, config.udpPort)) }
        }
    }

    private fun resolveTargets(): List<InetAddress> {
        config.explicitTargets?.let { return it }
        val targets = LinkedHashSet<InetAddress>()
        runCatching { InetAddress.getByName(config.multicastHost) }.getOrNull()?.let(targets::add)
        for (iface in NetworkUtils.listActiveIpv4Interfaces()) {
            iface.broadcast?.let(targets::add)
        }
        return targets.toList()
    }

    companion object {
        private const val SOCKET_POLL_TIMEOUT_MS = 300
        private const val MAX_PACKET_BYTES = 2048
        private const val BYE_BURST_COUNT = 3
        private const val BYE_BURST_DELAY_MS = 20L
    }
}
