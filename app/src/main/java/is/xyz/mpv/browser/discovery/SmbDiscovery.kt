package `is`.xyz.mpv.browser.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

interface MdnsDiscoverer {
    fun discover(timeoutMs: Long): Flow<RemoteServer>
}

object NoopMdnsDiscoverer : MdnsDiscoverer {
    override fun discover(timeoutMs: Long): Flow<RemoteServer> = emptyFlow()
}

class AndroidMdnsDiscoverer(
    private val context: Context,
) : MdnsDiscoverer {
    override fun discover(timeoutMs: Long): Flow<RemoteServer> = callbackFlow {
        val nsd = context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            close()
            return@callbackFlow
        }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                close()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(
                    serviceInfo,
                    object : NsdManager.ResolveListener {
                        override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) = Unit

                        override fun onServiceResolved(resolved: NsdServiceInfo) {
                            val host = extractHost(resolved) ?: return
                            val port = resolved.port.takeIf { it > 0 } ?: 445
                            val name = resolved.serviceName?.takeIf { it.isNotBlank() } ?: host
                            trySend(SmbDiscovery.buildServer(name, host, port))
                        }
                    },
                )
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
        }

        val started = runCatching {
            nsd.discoverServices("_smb._tcp.", NsdManager.PROTOCOL_DNS_SD, listener)
        }.isSuccess
        if (!started) {
            close()
            return@callbackFlow
        }

        val timer = launch {
            delay(timeoutMs)
            close()
        }
        awaitClose {
            timer.cancel()
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    private fun extractHost(resolved: NsdServiceInfo): String? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            resolved.hostAddresses.firstOrNull { it is Inet4Address }?.hostAddress?.let { return it }
            resolved.hostAddresses.firstOrNull()?.hostAddress?.let { return it }
        }
        @Suppress("DEPRECATION")
        return resolved.host?.hostAddress
    }
}

data class SmbDiscoveryConfig(
    val smbPort: Int = 445,
    val netbiosPort: Int = 137,
    val wsDiscoveryPort: Int = 3702,
    val timeoutMs: Long = 3500L,
    val subnetScanEnabled: Boolean = true,
    val explicitBroadcastTargets: List<Inet4Address>? = null,
    val explicitProbeHosts: List<String>? = null,
)

class SmbDiscovery(
    private val mdnsDiscoverer: MdnsDiscoverer = NoopMdnsDiscoverer,
    private val config: SmbDiscoveryConfig = SmbDiscoveryConfig(),
) {
    private val txCounter = AtomicInteger(100)

    fun discover(): Flow<RemoteServer> = channelFlow {
        val byEndpoint = ConcurrentHashMap<String, RemoteServer>()

        fun offer(server: RemoteServer) {
            val key = "${server.host}:${server.port}"
            var toEmit: RemoteServer? = null
            byEndpoint.compute(key) { _, prev ->
                // Prefer a resolved NetBIOS/mDNS server name over a raw IP string fallback.
                if (prev == null || (prev.name == prev.host && server.name != server.host)) {
                    toEmit = server
                    server
                } else {
                    prev
                }
            }
            toEmit?.let { trySend(it) }
        }

        val ifaces = NetworkUtils.listActiveIpv4Interfaces()
        val deadline = System.currentTimeMillis() + config.timeoutMs

        coroutineScope {
            launch(Dispatchers.IO) {
                discoverViaNetBiosBroadcast(ifaces, deadline) { offer(it) }
            }
            launch(Dispatchers.IO) {
                discoverViaWsDiscovery(ifaces, deadline) { offer(it) }
            }
            launch(Dispatchers.IO) {
                withTimeoutOrNull(config.timeoutMs) {
                    mdnsDiscoverer.discover(config.timeoutMs).collect { offer(it) }
                }
            }
            launch(Dispatchers.IO) {
                discoverViaPortProbe(ifaces) { offer(it) }
            }
        }
    }

    private fun discoverViaNetBiosBroadcast(
        ifaces: List<InterfaceInfo>,
        deadlineMs: Long,
        onFound: (RemoteServer) -> Unit,
    ) {
        val targets = config.explicitBroadcastTargets
            ?: ifaces.mapNotNull { it.broadcast }.distinct()
        if (targets.isEmpty()) return

        val sock = runCatching {
            DatagramSocket().apply {
                broadcast = true
                soTimeout = 300
            }
        }.getOrNull() ?: return

        sock.use { s ->
            val pktBytes = NetBiosProtocol.buildWildcardNameQuery(txCounter.incrementAndGet())
            for (bcast in targets) {
                runCatching { s.send(DatagramPacket(pktBytes, pktBytes.size, bcast, config.netbiosPort)) }
            }
            val buf = ByteArray(1500)
            val seenIps = HashSet<String>()
            while (System.currentTimeMillis() < deadlineMs) {
                val dp = DatagramPacket(buf, buf.size)
                try {
                    s.receive(dp)
                    val addr = NetBiosProtocol.parseNameQueryResponse(dp.data, dp.length)
                        ?: (dp.address as? Inet4Address)
                        ?: continue
                    val ip = addr.hostAddress ?: continue
                    if (!seenIps.add(ip)) continue
                    val node = queryNetBiosNodeName(addr, config.netbiosPort, 600)
                    if (probeTcpPort(ip, config.smbPort, 500)) {
                        onFound(buildServer(node?.serverName ?: ip, ip, config.smbPort))
                    }
                } catch (_: SocketTimeoutException) {
                    // Poll until discovery window expires.
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private fun discoverViaWsDiscovery(
        ifaces: List<InterfaceInfo>,
        deadlineMs: Long,
        onFound: (RemoteServer) -> Unit,
    ) {
        val sock = runCatching {
            DatagramSocket().apply { soTimeout = 300 }
        }.getOrNull() ?: return

        sock.use { s ->
            val probe = buildWsdProbe().toByteArray(Charsets.UTF_8)
            val mcast = InetAddress.getByName("239.255.255.250")
            runCatching { s.send(DatagramPacket(probe, probe.size, mcast, config.wsDiscoveryPort)) }
            ifaces.firstOrNull() // Keep signature symmetry if per-interface sending is needed later.

            val buf = ByteArray(8192)
            val seenIps = HashSet<String>()
            while (System.currentTimeMillis() < deadlineMs) {
                val dp = DatagramPacket(buf, buf.size)
                try {
                    s.receive(dp)
                    val addr = dp.address as? Inet4Address ?: continue
                    val ip = addr.hostAddress ?: continue
                    if (!seenIps.add(ip)) continue
                    if (probeTcpPort(ip, config.smbPort, 500)) {
                        val node = queryNetBiosNodeName(addr, config.netbiosPort, 600)
                        onFound(buildServer(node?.serverName ?: ip, ip, config.smbPort))
                    }
                } catch (_: SocketTimeoutException) {
                    // Poll until discovery window expires.
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private suspend fun discoverViaPortProbe(
        ifaces: List<InterfaceInfo>,
        onFound: (RemoteServer) -> Unit,
    ) = coroutineScope {
        val candidates = LinkedHashSet<String>()
        config.explicitProbeHosts?.let { candidates.addAll(it) }
        if (config.subnetScanEnabled) {
            for (iface in ifaces) {
                for (host in NetworkUtils.enumerateSubnetHosts(iface)) {
                    host.hostAddress?.let { candidates.add(it) }
                }
            }
        }
        if (candidates.isEmpty()) return@coroutineScope

        val gate = Semaphore(64)
        for (host in candidates) {
            launch(Dispatchers.IO) {
                gate.withPermit {
                    if (!probeTcpPort(host, config.smbPort, 300)) return@withPermit
                    val addr = runCatching { InetAddress.getByName(host) as? Inet4Address }.getOrNull()
                    val nbName = addr?.let { queryNetBiosNodeName(it, config.netbiosPort, 500)?.serverName }
                    val fallbackName = nbName ?: run {
                        val canonical = addr?.canonicalHostName
                        if (!canonical.isNullOrBlank() && canonical != host) {
                            canonical.substringBefore('.')
                        } else {
                            host
                        }
                    }
                    onFound(buildServer(fallbackName, host, config.smbPort))
                }
            }
        }
    }

    private fun queryNetBiosNodeName(addr: Inet4Address, port: Int, timeoutMs: Int): NetBiosNodeInfo? {
        return runCatching {
            DatagramSocket().use { sock ->
                sock.soTimeout = timeoutMs
                val q = NetBiosProtocol.buildNodeStatusQuery(txCounter.incrementAndGet())
                sock.send(DatagramPacket(q, q.size, addr, port))
                val buf = ByteArray(1500)
                val resp = DatagramPacket(buf, buf.size)
                sock.receive(resp)
                NetBiosProtocol.parseNodeStatusResponse(resp.data, resp.length)
            }
        }.getOrNull()
    }

    private fun probeTcpPort(host: String, port: Int, timeoutMs: Int): Boolean {
        return runCatching {
            Socket().use { sock ->
                sock.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        }.getOrDefault(false)
    }

    private fun buildWsdProbe(): String {
        val msgId = UUID.randomUUID()
        return """<?xml version="1.0" encoding="utf-8"?>""" +
            """<soap:Envelope xmlns:soap="http://www.w3.org/2003/05/soap-envelope" """ +
            """xmlns:wsa="http://schemas.xmlsoap.org/ws/2004/08/addressing" """ +
            """xmlns:wsd="http://schemas.xmlsoap.org/ws/2005/04/discovery" """ +
            """xmlns:wsdp="http://schemas.xmlsoap.org/ws/2006/02/devprof">""" +
            """<soap:Header>""" +
            """<wsa:To>urn:schemas-xmlsoap-org:ws:2005:04:discovery</wsa:To>""" +
            """<wsa:Action>http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</wsa:Action>""" +
            """<wsa:MessageID>urn:uuid:$msgId</wsa:MessageID>""" +
            """</soap:Header>""" +
            """<soap:Body><wsd:Probe><wsd:Types>wsdp:Device</wsd:Types></wsd:Probe></soap:Body>""" +
            """</soap:Envelope>"""
    }

    companion object {
        fun buildServer(name: String, host: String, port: Int): RemoteServer {
            val cleanName = name.removeSuffix(".local").trim().ifEmpty { host }
            val stableId = "smb:${cleanName.lowercase()}:$port"
            return RemoteServer(
                id = stableId,
                name = cleanName,
                protocol = Protocol.SMB,
                host = host,
                port = port,
            )
        }
    }
}
