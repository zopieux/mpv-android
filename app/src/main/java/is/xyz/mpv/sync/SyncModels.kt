package `is`.xyz.mpv.sync

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.preference.PreferenceManager
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.KvMapCodec
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import java.io.BufferedWriter
import java.net.URI
import java.util.UUID

sealed interface SyncMediaSource {
    val title: String

    data class DirectUrl(
        val url: String,
        override val title: String,
        val subtitleUrls: List<String> = emptyList(),
    ) : SyncMediaSource

    data class Smb(
        val server: RemoteServer,
        val share: String,
        val path: String,
        val sizeBytes: Long,
        override val title: String,
        val subtitlePaths: List<String> = emptyList(),
        val credentials: SmbCredentials,
    ) : SyncMediaSource

    companion object {
        private val SHAREABLE_SCHEMES = setOf(
            "http", "https", "rtsp", "rtmp", "rtmps", "rtp", "mms", "mmst", "mmsh", "ftp",
        )
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "localhost", "::1", "[::1]")

        fun fromDirectPathIfShareable(filepath: String, fallbackTitle: String? = null): DirectUrl? {
            val uri = runCatching { URI(filepath.trim().replace(" ", "%20")) }.getOrNull() ?: return null
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme !in SHAREABLE_SCHEMES) return null
            val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            if (host in LOOPBACK_HOSTS) return null
            val lastSeg = uri.path?.trimEnd('/')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            val derivedTitle = fallbackTitle?.takeIf { it.isNotBlank() } ?: lastSeg ?: filepath
            return DirectUrl(url = filepath, title = derivedTitle)
        }
    }
}

data class SyncPlaybackState(
    val seq: Long,
    val masterMonoMs: Long,
    val posSec: Double,
    val durationSec: Double,
    val paused: Boolean,
    val buffering: Boolean,
    val speed: Double,
    val isSeek: Boolean = false,
    val originClientId: String = "",
    val originMutationId: Long = 0L,
)

data class DiscoveredSyncSession(
    val deviceId: String,
    val deviceName: String,
    val sessionId: String,
    val host: String,
    val controlPort: Int,
    val title: String,
    val posSec: Double,
    val durationSec: Double,
    val paused: Boolean,
    val lastSeenMonoMs: Long,
)

object SyncDeviceIdentity {
    const val PREF_DEVICE_ID = "sync_device_id"
    const val PREF_DEVICE_NAME = "sync_device_name"

    fun deviceId(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        prefs.getString(PREF_DEVICE_ID, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val generated = UUID.randomUUID().toString()
        prefs.edit().putString(PREF_DEVICE_ID, generated).apply()
        return generated
    }

    fun defaultDeviceName(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
            runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }
                .getOrNull()?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        return Build.MODEL?.trim()?.takeIf { it.isNotEmpty() } ?: "mpv-android"
    }

    fun deviceName(context: Context): String {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)
        return prefs.getString(PREF_DEVICE_NAME, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultDeviceName(context)
    }
}

sealed interface SyncWireMessage {
    data class WhoIsPlaying(val senderDeviceId: String) : SyncWireMessage

    data class Announce(
        val deviceId: String,
        val deviceName: String,
        val sessionId: String,
        val controlPort: Int,
        val title: String,
        val posSec: Double,
        val durationSec: Double,
        val paused: Boolean,
    ) : SyncWireMessage

    data class Bye(val deviceId: String, val sessionId: String) : SyncWireMessage

    data class Hello(
        val sessionId: String,
        val masterDeviceName: String,
        val source: SyncMediaSource,
        val state: SyncPlaybackState,
    ) : SyncWireMessage

    data class Ping(val t0: Long) : SyncWireMessage

    data class Pong(val t0: Long, val t1: Long, val t2: Long) : SyncWireMessage

    data class State(val state: SyncPlaybackState) : SyncWireMessage

    data class Control(
        val clientId: String,
        val mutationId: Long,
        val posSec: Double? = null,
        val paused: Boolean? = null,
        val speed: Double? = null,
    ) : SyncWireMessage

    data object Stop : SyncWireMessage
}

internal fun writeSyncLine(writer: BufferedWriter, line: String): Boolean = synchronized(writer) {
    runCatching {
        writer.write(line)
        writer.write('\n'.code)
        writer.flush()
        true
    }.getOrDefault(false)
}

internal fun writeSyncMessage(writer: BufferedWriter, msg: SyncWireMessage): Boolean =
    writeSyncLine(writer, SyncWireCodec.encode(msg))

object SyncWireCodec {
    private const val PROTOCOL_VERSION = "1"
    private const val OP_WHO = "who"
    private const val OP_ANNOUNCE = "announce"
    private const val OP_BYE = "bye"
    private const val OP_HELLO = "hello"
    private const val OP_PING = "ping"
    private const val OP_PONG = "pong"
    private const val OP_STATE = "state"
    private const val OP_CONTROL = "control"
    private const val OP_STOP = "stop"

    fun encode(msg: SyncWireMessage): String {
        val m = LinkedHashMap<String, String>()
        m["v"] = PROTOCOL_VERSION
        when (msg) {
            is SyncWireMessage.WhoIsPlaying -> {
                m["op"] = OP_WHO
                m["did"] = msg.senderDeviceId
            }
            is SyncWireMessage.Announce -> {
                m["op"] = OP_ANNOUNCE
                m["did"] = msg.deviceId
                m["dname"] = msg.deviceName
                m["sid"] = msg.sessionId
                m["port"] = msg.controlPort.toString()
                m["title"] = msg.title
                m["pos"] = msg.posSec.toString()
                m["dur"] = msg.durationSec.toString()
                m["paused"] = if (msg.paused) "1" else "0"
            }
            is SyncWireMessage.Bye -> {
                m["op"] = OP_BYE
                m["did"] = msg.deviceId
                m["sid"] = msg.sessionId
            }
            is SyncWireMessage.Hello -> {
                m["op"] = OP_HELLO
                m["sid"] = msg.sessionId
                m["dname"] = msg.masterDeviceName
                putMediaSource(m, msg.source)
                putState(m, msg.state)
            }
            is SyncWireMessage.Ping -> {
                m["op"] = OP_PING
                m["t0"] = msg.t0.toString()
            }
            is SyncWireMessage.Pong -> {
                m["op"] = OP_PONG
                m["t0"] = msg.t0.toString()
                m["t1"] = msg.t1.toString()
                m["t2"] = msg.t2.toString()
            }
            is SyncWireMessage.State -> {
                m["op"] = OP_STATE
                putState(m, msg.state)
            }
            is SyncWireMessage.Control -> {
                m["op"] = OP_CONTROL
                m["cid"] = msg.clientId
                m["mut"] = msg.mutationId.toString()
                msg.posSec?.let { m["pos"] = it.toString() }
                msg.paused?.let { m["paused"] = if (it) "1" else "0" }
                msg.speed?.let { m["speed"] = it.toString() }
            }
            SyncWireMessage.Stop -> m["op"] = OP_STOP
        }
        return KvMapCodec.encode(m)
    }

    fun decode(raw: String): SyncWireMessage? {
        val m = KvMapCodec.decode(raw)
        if (m["v"] != PROTOCOL_VERSION) return null
        return when (m["op"]) {
            OP_WHO -> m["did"]?.let(SyncWireMessage::WhoIsPlaying)
            OP_ANNOUNCE -> {
                val did = m["did"] ?: return null
                val dname = m["dname"] ?: return null
                val sid = m["sid"] ?: return null
                val port = m["port"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
                val title = m["title"] ?: return null
                val pos = m["pos"]?.toDoubleOrNull() ?: 0.0
                val dur = m["dur"]?.toDoubleOrNull() ?: 0.0
                val paused = m["paused"] == "1"
                SyncWireMessage.Announce(did, dname, sid, port, title, pos, dur, paused)
            }
            OP_BYE -> {
                val did = m["did"] ?: return null
                val sid = m["sid"] ?: return null
                SyncWireMessage.Bye(did, sid)
            }
            OP_HELLO -> {
                val sid = m["sid"] ?: return null
                val dname = m["dname"] ?: return null
                val source = readMediaSource(m) ?: return null
                val state = readState(m) ?: return null
                SyncWireMessage.Hello(sid, dname, source, state)
            }
            OP_PING -> m["t0"]?.toLongOrNull()?.let(SyncWireMessage::Ping)
            OP_PONG -> {
                val t0 = m["t0"]?.toLongOrNull() ?: return null
                val t1 = m["t1"]?.toLongOrNull() ?: return null
                val t2 = m["t2"]?.toLongOrNull() ?: return null
                SyncWireMessage.Pong(t0, t1, t2)
            }
            OP_STATE -> readState(m)?.let(SyncWireMessage::State)
            OP_CONTROL -> {
                val cid = m["cid"]?.takeIf { it.isNotBlank() } ?: return null
                val mut = m["mut"]?.toLongOrNull() ?: return null
                val pos = m["pos"]?.let { it.toDoubleOrNull()?.takeIf { v -> v.isFinite() } ?: return null }
                val paused = when (m["paused"]) {
                    "1" -> true
                    "0" -> false
                    null -> null
                    else -> return null
                }
                val speed = m["speed"]?.let { it.toDoubleOrNull()?.takeIf { v -> v.isFinite() } ?: return null }
                if (pos == null && paused == null && speed == null) return null
                SyncWireMessage.Control(cid, mut, pos, paused, speed)
            }
            OP_STOP -> SyncWireMessage.Stop
            else -> null
        }
    }

    fun encodeMediaSource(source: SyncMediaSource): String {
        val m = LinkedHashMap<String, String>()
        m["v"] = PROTOCOL_VERSION
        putMediaSource(m, source)
        return KvMapCodec.encode(m)
    }

    fun decodeMediaSource(raw: String): SyncMediaSource? {
        val m = KvMapCodec.decode(raw)
        return if (m["v"] == PROTOCOL_VERSION) readMediaSource(m) else null
    }

    private fun putState(m: MutableMap<String, String>, s: SyncPlaybackState) {
        m["seq"] = s.seq.toString()
        m["mono"] = s.masterMonoMs.toString()
        m["pos"] = s.posSec.toString()
        m["dur"] = s.durationSec.toString()
        m["paused"] = if (s.paused) "1" else "0"
        m["buf"] = if (s.buffering) "1" else "0"
        m["speed"] = s.speed.toString()
        m["seek"] = if (s.isSeek) "1" else "0"
        if (s.originClientId.isNotEmpty()) {
            m["ocid"] = s.originClientId
            m["omut"] = s.originMutationId.toString()
        }
    }

    private fun readState(m: Map<String, String>): SyncPlaybackState? {
        val seq = m["seq"]?.toLongOrNull() ?: return null
        val mono = m["mono"]?.toLongOrNull() ?: return null
        val pos = m["pos"]?.toDoubleOrNull() ?: return null
        val dur = m["dur"]?.toDoubleOrNull() ?: 0.0
        val speed = m["speed"]?.toDoubleOrNull() ?: 1.0
        return SyncPlaybackState(
            seq = seq,
            masterMonoMs = mono,
            posSec = pos,
            durationSec = dur,
            paused = m["paused"] == "1",
            buffering = m["buf"] == "1",
            speed = speed,
            isSeek = m["seek"] == "1",
            originClientId = m["ocid"].orEmpty(),
            originMutationId = m["omut"]?.toLongOrNull() ?: 0L,
        )
    }

    private fun putMediaSource(m: MutableMap<String, String>, source: SyncMediaSource) {
        m["srcTitle"] = source.title
        when (source) {
            is SyncMediaSource.DirectUrl -> {
                m["srcType"] = "url"
                m["srcUrl"] = source.url
                if (source.subtitleUrls.isNotEmpty()) {
                    m["srcSubs"] = source.subtitleUrls.joinToString("\n")
                }
            }
            is SyncMediaSource.Smb -> {
                m["srcType"] = "smb"
                m["srvId"] = source.server.id
                m["srvName"] = source.server.name
                m["srvHost"] = source.server.host
                m["srvPort"] = source.server.port.toString()
                m["srcShare"] = source.share
                m["srcPath"] = source.path
                m["srcSize"] = source.sizeBytes.toString()
                if (source.subtitlePaths.isNotEmpty()) {
                    m["srcSubs"] = source.subtitlePaths.joinToString("\n")
                }
                m["credUser"] = source.credentials.username
                m["credPass"] = source.credentials.password
                m["credDom"] = source.credentials.domain
                m["credGuest"] = if (source.credentials.isGuest) "1" else "0"
            }
        }
    }

    private fun readMediaSource(m: Map<String, String>): SyncMediaSource? {
        val title = m["srcTitle"] ?: return null
        val subs = m["srcSubs"]?.split('\n')?.filter { it.isNotEmpty() }.orEmpty()
        return when (m["srcType"]) {
            "url" -> m["srcUrl"]?.let { SyncMediaSource.DirectUrl(it, title, subs) }
            "smb" -> {
                val srvId = m["srvId"] ?: return null
                val srvName = m["srvName"] ?: return null
                val srvHost = m["srvHost"] ?: return null
                val srvPort = m["srvPort"]?.toIntOrNull() ?: return null
                val share = m["srcShare"] ?: return null
                val path = m["srcPath"] ?: return null
                val size = m["srcSize"]?.toLongOrNull() ?: 0L
                val isGuest = m["credGuest"] == "1"
                val creds = if (isGuest) {
                    SmbCredentials.GUEST
                } else {
                    SmbCredentials(
                        username = m["credUser"].orEmpty(),
                        password = m["credPass"].orEmpty(),
                        domain = m["credDom"].orEmpty(),
                        isGuest = false,
                    )
                }
                SyncMediaSource.Smb(
                    server = RemoteServer(srvId, srvName, Protocol.SMB, srvHost, srvPort),
                    share = share,
                    path = path,
                    sizeBytes = size,
                    title = title,
                    subtitlePaths = subs,
                    credentials = creds,
                )
            }
            else -> null
        }
    }
}
