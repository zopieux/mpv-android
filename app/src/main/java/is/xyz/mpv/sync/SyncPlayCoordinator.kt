package `is`.xyz.mpv.sync

import android.content.Context
import android.os.SystemClock

sealed interface SyncRoleState {
    data object Idle : SyncRoleState
    data class PendingJoin(val handshake: ConnectedSlaveHandshake) : SyncRoleState
    data class Following(val slave: SyncSlaveSession) : SyncRoleState
    data class Hosting(val master: SyncMasterSession) : SyncRoleState
}

class SyncPlayCoordinator(
    private val discovery: SyncDiscoveryService,
    private val monoClockMs: () -> Long = SystemClock::elapsedRealtime,
    private val deviceIdProvider: (Context?) -> String = { ctx -> SyncDeviceIdentity.deviceId(ctx!!) },
    private val deviceNameProvider: (Context?) -> String = { ctx -> SyncDeviceIdentity.deviceName(ctx!!) },
) {
    private val lock = Any()
    @Volatile
    var roleState: SyncRoleState = SyncRoleState.Idle
        private set

    val isFollowingSlave: Boolean
        get() = roleState is SyncRoleState.Following

    val nominalSpeed: Double?
        get() = (roleState as? SyncRoleState.Following)?.slave?.nominalSpeed

    suspend fun prepareJoin(session: DiscoveredSyncSession): Pair<SyncMediaSource, Double> {
        val handshake = SyncSlaveSession.connect(session.host, session.controlPort, monoClockMs = monoClockMs)
        val staleToClose = synchronized(lock) {
            val prev = closeableOfLocked()
            roleState = SyncRoleState.PendingJoin(handshake)
            prev
        }
        closeAny(staleToClose)
        return handshake.hello.source to handshake.initialTargetPosSec
    }

    fun cancelPendingJoin(sessionId: String? = null) {
        val toClose = synchronized(lock) {
            val pending = roleState as? SyncRoleState.PendingJoin ?: return
            if (sessionId != null && pending.handshake.hello.sessionId != sessionId) return
            roleState = SyncRoleState.Idle
            pending.handshake.socket
        }
        closeAny(toClose)
    }

    fun attachPlayer(
        context: Context?,
        bridge: SyncPlayerBridge,
        intentMediaSource: SyncMediaSource?,
        joinedSessionId: String?,
        onMasterStoppedUi: (String) -> Unit,
    ) {
        val appCtx = context?.applicationContext
        val previousToClose: Any?
        var startedSlave: SyncSlaveSession? = null
        var startedMaster: SyncMasterSession? = null

        synchronized(lock) {
            val pending = roleState as? SyncRoleState.PendingJoin
            if (joinedSessionId != null && pending != null && pending.handshake.hello.sessionId == joinedSessionId) {
                previousToClose = null
                val slave = SyncSlaveSession(
                    handshake = pending.handshake,
                    bridge = bridge,
                    monoClockMs = monoClockMs,
                    onMasterStopped = { masterName ->
                        val removed = synchronized(lock) {
                            val cur = roleState as? SyncRoleState.Following
                            if (cur != null) {
                                roleState = SyncRoleState.Idle
                                true
                            } else false
                        }
                        if (removed) onMasterStoppedUi(masterName)
                    },
                )
                roleState = SyncRoleState.Following(slave)
                startedSlave = slave
            } else {
                previousToClose = closeableOfLocked()
                if (intentMediaSource != null) {
                    val master = createMaster(appCtx, bridge, intentMediaSource)
                    roleState = SyncRoleState.Hosting(master)
                    startedMaster = master
                } else {
                    roleState = SyncRoleState.Idle
                }
            }
        }

        closeAny(previousToClose)
        startedSlave?.start()
        startedMaster?.start()
    }

    fun detachPlayer() {
        val toClose = synchronized(lock) {
            closeableOfLocked().also { roleState = SyncRoleState.Idle }
        }
        closeAny(toClose)
    }

    private fun createMaster(
        appCtx: Context?,
        bridge: SyncPlayerBridge,
        source: SyncMediaSource,
    ): SyncMasterSession = SyncMasterSession(
        deviceId = deviceIdProvider(appCtx),
        deviceNameProvider = { deviceNameProvider(appCtx) },
        mediaSource = source,
        bridge = bridge,
        discovery = discovery,
        monoClockMs = monoClockMs,
    )

    private fun closeableOfLocked(): Any? = when (val s = roleState) {
        is SyncRoleState.PendingJoin -> s.handshake.socket
        is SyncRoleState.Following -> s.slave
        is SyncRoleState.Hosting -> s.master
        SyncRoleState.Idle -> null
    }

    private fun closeAny(target: Any?) {
        when (target) {
            is SyncMasterSession -> runCatching { target.close() }
            is SyncSlaveSession -> runCatching { target.close() }
            is java.io.Closeable -> Thread({ runCatching { target.close() } }, "sync-close").apply { isDaemon = true }.start()
        }
    }

    companion object {
        const val EXTRA_MEDIA_SOURCE = "sync_media_source"
        const val EXTRA_JOINED_SESSION_ID = "sync_joined_session_id"
    }
}
