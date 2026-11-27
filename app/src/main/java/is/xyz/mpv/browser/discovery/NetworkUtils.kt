package `is`.xyz.mpv.browser.discovery

import android.content.Context
import android.net.wifi.WifiManager
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

data class InterfaceInfo(
    val name: String,
    val address: Inet4Address,
    val prefixLength: Int,
    val broadcast: Inet4Address?,
    val networkInterface: NetworkInterface?,
)

object NetworkUtils {
    fun listActiveIpv4Interfaces(): List<InterfaceInfo> {
        val result = mutableListOf<InterfaceInfo>()
        val ifaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return emptyList()
        while (ifaces.hasMoreElements()) {
            val nif = ifaces.nextElement()
            val usable = runCatching { nif.isUp && !nif.isLoopback && !nif.isPointToPoint }.getOrDefault(false)
            if (!usable) continue
            for (ifaceAddr in nif.interfaceAddresses) {
                val addr = ifaceAddr.address as? Inet4Address ?: continue
                val prefix = ifaceAddr.networkPrefixLength.toInt().coerceIn(0, 32)
                val bcast = (ifaceAddr.broadcast as? Inet4Address) ?: computeBroadcast(addr, prefix)
                result += InterfaceInfo(
                    name = nif.name,
                    address = addr,
                    prefixLength = prefix,
                    broadcast = bcast,
                    networkInterface = nif,
                )
            }
        }
        return result
    }

    fun computeBroadcast(addr: Inet4Address, prefixLength: Int): Inet4Address? {
        if (prefixLength <= 0 || prefixLength >= 32) return null
        val ipInt = ipv4ToInt(addr)
        val mask = (-1 shl (32 - prefixLength))
        val bcastInt = ipInt or mask.inv()
        return intToIpv4(bcastInt)
    }

    fun enumerateSubnetHosts(info: InterfaceInfo): List<Inet4Address> {
        val ipInt = ipv4ToInt(info.address)
        // Large subnets (e.g. /16) are clamped to the host's /24 slice so probing finishes promptly.
        val effectivePrefix = info.prefixLength.coerceAtLeast(24)
        if (effectivePrefix >= 31) return emptyList()
        val mask = -1 shl (32 - effectivePrefix)
        val network = ipInt and mask
        val broadcast = ipInt or mask.inv()
        val hosts = ArrayList<Inet4Address>((broadcast - network - 1).coerceAtLeast(0))
        var cur = network + 1
        while (cur < broadcast) {
            if (cur != ipInt) {
                intToIpv4(cur)?.let { hosts.add(it) }
            }
            cur++
        }
        return hosts
    }

    private fun ipv4ToInt(addr: Inet4Address): Int {
        val b = addr.address
        return ((b[0].toInt() and 0xFF) shl 24) or
            ((b[1].toInt() and 0xFF) shl 16) or
            ((b[2].toInt() and 0xFF) shl 8) or
            (b[3].toInt() and 0xFF)
    }

    private fun intToIpv4(value: Int): Inet4Address? {
        val bytes = byteArrayOf(
            ((value ushr 24) and 0xFF).toByte(),
            ((value ushr 16) and 0xFF).toByte(),
            ((value ushr 8) and 0xFF).toByte(),
            (value and 0xFF).toByte(),
        )
        return InetAddress.getByAddress(bytes) as? Inet4Address
    }
}

class MulticastLockHelper(
    private val context: Context?,
) {
    suspend fun <T> withLock(block: suspend () -> T): T {
        val lock = acquire()
        return try {
            block()
        } finally {
            runCatching {
                if (lock != null && lock.isHeld) lock.release()
            }
        }
    }

    private fun acquire(): WifiManager.MulticastLock? {
        val ctx = context?.applicationContext ?: return null
        return runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return null
            wm.createMulticastLock("mpv_android_discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
    }
}
