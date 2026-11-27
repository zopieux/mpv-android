package `is`.xyz.mpv.browser.discovery

import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.xml.parsers.DocumentBuilderFactory

data class UpnpDiscoveryConfig(
    val multicastHost: String = "239.255.255.250",
    val ssdpPort: Int = 1900,
    val bindInterfaces: List<InterfaceInfo>? = null,
    val timeoutMs: Long = 3500L,
    val listenNotify: Boolean = true,
)

class UpnpDiscovery(
    private val config: UpnpDiscoveryConfig = UpnpDiscoveryConfig(),
) {
    fun discover(): Flow<RemoteServer> = channelFlow {
        val seenLocations = ConcurrentHashMap.newKeySet<String>()
        val seenServers = ConcurrentHashMap.newKeySet<String>()
        val locationChannel = Channel<String>(Channel.UNLIMITED)

        coroutineScope {
            val fetcherJobs = List(4) {
                launch(Dispatchers.IO) {
                    for (loc in locationChannel) {
                        val server = runCatching { fetchAndParseDescription(loc) }.getOrNull() ?: continue
                        if (seenServers.add(server.id)) {
                            trySend(server)
                        }
                    }
                }
            }

            fun submitLocation(raw: String?) {
                val loc = raw?.trim()?.takeIf { it.startsWith("http", ignoreCase = true) } ?: return
                if (seenLocations.add(loc)) {
                    locationChannel.trySend(loc)
                }
            }

            val ifaces = config.bindInterfaces ?: NetworkUtils.listActiveIpv4Interfaces()
            val deadline = System.currentTimeMillis() + config.timeoutMs

            val searchJobs = if (ifaces.isNotEmpty()) {
                ifaces.map { iface ->
                    launch(Dispatchers.IO) {
                        runSearchOnAddress(iface.address, deadline, ::submitLocation)
                    }
                }
            } else {
                listOf(
                    launch(Dispatchers.IO) {
                        runSearchOnAddress(null, deadline, ::submitLocation)
                    },
                )
            }

            val notifyJob = if (config.listenNotify) {
                launch(Dispatchers.IO) {
                    runNotifyListener(ifaces, deadline, ::submitLocation)
                }
            } else null

            searchJobs.forEach { it.join() }
            notifyJob?.join()
            locationChannel.close()
            fetcherJobs.forEach { it.join() }
        }
    }

    private fun runSearchOnAddress(
        bindAddr: InetAddress?,
        deadlineMs: Long,
        onLocation: (String?) -> Unit,
    ) {
        val socket = runCatching {
            if (bindAddr != null) DatagramSocket(InetSocketAddress(bindAddr, 0)) else DatagramSocket()
        }.getOrNull() ?: return

        socket.use { sock ->
            sock.soTimeout = 300
            val target = InetAddress.getByName(config.multicastHost)
            for (st in SEARCH_TARGETS) {
                val payload = buildMSearch(config.multicastHost, config.ssdpPort, st)
                val pkt = DatagramPacket(payload, payload.size, target, config.ssdpPort)
                runCatching { sock.send(pkt) }
            }

            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadlineMs) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val headers = parseSsdpHeaders(text)
                    val st = headers["st"] ?: headers["nt"]
                    if (st == null || isRelevantSearchTarget(st)) {
                        onLocation(headers["location"])
                    }
                } catch (_: SocketTimeoutException) {
                    // Poll loop checks deadline between socket timeouts.
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private fun runNotifyListener(
        ifaces: List<InterfaceInfo>,
        deadlineMs: Long,
        onLocation: (String?) -> Unit,
    ) {
        val mcast = runCatching {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(config.ssdpPort))
                soTimeout = 300
                val group = InetAddress.getByName(config.multicastHost)
                for (iface in ifaces) {
                    iface.networkInterface?.let { nif ->
                        runCatching { joinGroup(InetSocketAddress(group, config.ssdpPort), nif) }
                    }
                }
            }
        }.getOrNull() ?: return

        mcast.use { sock ->
            val buf = ByteArray(4096)
            while (System.currentTimeMillis() < deadlineMs) {
                val pkt = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(pkt)
                    val text = String(pkt.data, pkt.offset, pkt.length, Charsets.UTF_8)
                    val firstLine = text.lineSequence().firstOrNull()?.uppercase().orEmpty()
                    if (!firstLine.startsWith("NOTIFY")) continue
                    val headers = parseSsdpHeaders(text)
                    val nts = headers["nts"]?.lowercase()
                    if (nts != null && nts != "ssdp:alive") continue
                    val nt = headers["nt"].orEmpty()
                    if (isRelevantSearchTarget(nt)) {
                        onLocation(headers["location"])
                    }
                } catch (_: SocketTimeoutException) {
                    // Poll loop checks deadline between socket timeouts.
                } catch (_: Throwable) {
                    break
                }
            }
        }
    }

    private fun fetchAndParseDescription(locationUrl: String): RemoteServer? {
        val conn = (URL(locationUrl).openConnection() as HttpURLConnection).apply {
            connectTimeout = 2500
            readTimeout = 2500
            requestMethod = "GET"
        }
        val bytes = try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
        return parseDeviceDescription(locationUrl, bytes)
    }

    companion object {
        private const val MEDIA_SERVER_TYPE = "urn:schemas-upnp-org:device:MediaServer:1"
        private const val CONTENT_DIR_PREFIX = "urn:schemas-upnp-org:service:ContentDirectory:"
        private val SEARCH_TARGETS = listOf(
            MEDIA_SERVER_TYPE,
            "urn:schemas-upnp-org:service:ContentDirectory:1",
            "upnp:rootdevice",
        )

        internal fun buildMSearch(host: String, port: Int, st: String): ByteArray {
            val req = "M-SEARCH * HTTP/1.1\r\n" +
                "HOST: $host:$port\r\n" +
                "MAN: \"ssdp:discover\"\r\n" +
                "MX: 2\r\n" +
                "ST: $st\r\n" +
                "USER-AGENT: Android/11 UPnP/1.1 mpv-android/1.0\r\n" +
                "\r\n"
            return req.toByteArray(Charsets.UTF_8)
        }

        internal fun parseSsdpHeaders(raw: String): Map<String, String> {
            val map = HashMap<String, String>()
            for (line in raw.lineSequence().drop(1)) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val key = line.substring(0, idx).trim().lowercase()
                val value = line.substring(idx + 1).trim()
                map[key] = value
            }
            return map
        }

        private fun isRelevantSearchTarget(target: String): Boolean {
            val lo = target.lowercase()
            return lo.contains("mediaserver") || lo.contains("contentdirectory") || lo == "upnp:rootdevice"
        }

        internal fun parseDeviceDescription(locationUrl: String, xmlBytes: ByteArray): RemoteServer? {
            val factory = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            val urlBase = directChildText(doc.documentElement, "URLBase")?.takeIf { it.isNotBlank() } ?: locationUrl
            val rootDevice = firstDirectChild(doc.documentElement, "device") ?: return null
            val match = findContentDirectoryDevice(rootDevice) ?: return null
            val (deviceElem, serviceType, controlUrlRel) = match

            val friendlyName = directChildText(deviceElem, "friendlyName")?.takeIf { it.isNotBlank() }
                ?: URI(locationUrl).host
                ?: locationUrl
            val udn = directChildText(deviceElem, "UDN")?.takeIf { it.isNotBlank() }
            val baseUri = URI(urlBase)
            val resolvedControl = baseUri.resolve(controlUrlRel).toString()
            val locUri = URI(locationUrl)
            val iconRel = findBestIconUrl(deviceElem)
            val iconUrl = iconRel?.let { runCatching { baseUri.resolve(it).toString() }.getOrNull() }
            val host = locUri.host ?: baseUri.host ?: return null
            val port = if (locUri.port > 0) locUri.port else 80
            val id = udn?.let { "upnp:$it" } ?: "upnp:$resolvedControl"

            return RemoteServer(
                id = id,
                name = friendlyName,
                protocol = Protocol.UPNP,
                host = host,
                port = port,
                controlUrl = resolvedControl,
                serviceType = serviceType,
                iconUrl = iconUrl,
            )
        }

        private data class DeviceServiceMatch(
            val device: Element,
            val serviceType: String,
            val controlUrl: String,
        )

        private fun findContentDirectoryDevice(device: Element): DeviceServiceMatch? {
            val serviceList = firstDirectChild(device, "serviceList")
            if (serviceList != null) {
                for (svc in directChildren(serviceList, "service")) {
                    val st = directChildText(svc, "serviceType") ?: continue
                    if (st.startsWith(CONTENT_DIR_PREFIX, ignoreCase = true)) {
                        val ctrl = directChildText(svc, "controlURL") ?: continue
                        return DeviceServiceMatch(device, st, ctrl)
                    }
                }
            }
            val devList = firstDirectChild(device, "deviceList")
            if (devList != null) {
                for (child in directChildren(devList, "device")) {
                    findContentDirectoryDevice(child)?.let { return it }
                }
            }
            return null
        }

        private fun findBestIconUrl(device: Element): String? {
            val iconList = firstDirectChild(device, "iconList") ?: return null
            var bestUrl: String? = null
            var bestScore = -1
            for (icon in directChildren(iconList, "icon")) {
                val url = directChildText(icon, "url")?.takeIf { it.isNotBlank() } ?: continue
                val width = directChildText(icon, "width")?.toIntOrNull() ?: 0
                val mime = directChildText(icon, "mimetype").orEmpty().lowercase()
                val score = width + if (mime.contains("png") || mime.contains("jpeg")) 100 else 0
                if (score > bestScore) {
                    bestScore = score
                    bestUrl = url
                }
            }
            return bestUrl
        }

        private fun firstDirectChild(parent: Element, localName: String): Element? =
            directChildren(parent, localName).firstOrNull()

        private fun directChildren(parent: Element, localName: String): List<Element> {
            val out = mutableListOf<Element>()
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val node = nodes.item(i)
                if (node.nodeType == Node.ELEMENT_NODE) {
                    val el = node as Element
                    val name = el.localName ?: el.tagName
                    if (name == localName) out += el
                }
            }
            return out
        }

        private fun directChildText(parent: Element, localName: String): String? =
            firstDirectChild(parent, localName)?.textContent?.trim()
    }
}
