package `is`.xyz.mpv.browser.discovery

import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.toList
import java.util.concurrent.ConcurrentHashMap

class LanDiscoveryManager(
    private val upnpDiscovery: UpnpDiscovery,
    private val smbDiscovery: SmbDiscovery,
    private val multicastLock: MulticastLockHelper? = null,
) {
    fun discover(): Flow<List<RemoteServer>> = channelFlow {
        val map = ConcurrentHashMap<String, RemoteServer>()

        suspend fun runDiscovery() {
            merge(upnpDiscovery.discover(), smbDiscovery.discover()).collect { server ->
                val dedupKey = when (server.protocol) {
                    Protocol.UPNP -> server.id
                    Protocol.SMB -> "smb:${server.host}:${server.port}"
                }
                var updated = false
                map.compute(dedupKey) { _, prev ->
                    if (prev == null || (prev.name == prev.host && server.name != server.host)) {
                        updated = true
                        server
                    } else {
                        prev
                    }
                }
                if (updated) {
                    trySend(sortedSnapshot(map.values))
                }
            }
        }

        if (multicastLock != null) {
            multicastLock.withLock { runDiscovery() }
        } else {
            runDiscovery()
        }
    }

    suspend fun discoverFinal(): List<RemoteServer> {
        val snapshots = discover().toList()
        return snapshots.lastOrNull().orEmpty()
    }

    private fun sortedSnapshot(items: Collection<RemoteServer>): List<RemoteServer> =
        items.sortedWith(
            compareBy<RemoteServer> { it.name.lowercase() }
                .thenBy { it.protocol.name }
                .thenBy { it.host },
        )
}
