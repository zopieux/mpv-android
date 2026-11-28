package `is`.xyz.mpv.sync

import `is`.xyz.mpv.MPVLib

interface SyncPlayerBridge {
    val posSec: Double?
    val durationSec: Double?
    var paused: Boolean
    val buffering: Boolean
    var speed: Double

    fun seekExact(posSec: Double)
    fun addObserver(observer: MPVLib.EventObserver)
    fun removeObserver(observer: MPVLib.EventObserver)
}

object MpvSyncPlayerBridge : SyncPlayerBridge {
    override val posSec: Double?
        get() = MPVLib.getPropertyDouble("time-pos/full")

    override val durationSec: Double?
        get() = MPVLib.getPropertyDouble("duration/full")

    override var paused: Boolean
        get() = MPVLib.getPropertyBoolean("pause") ?: false
        set(value) {
            MPVLib.setPropertyBoolean("pause", value)
        }

    override val buffering: Boolean
        get() = MPVLib.getPropertyBoolean("paused-for-cache") ?: false

    override var speed: Double
        get() = MPVLib.getPropertyDouble("speed") ?: 1.0
        set(value) {
            MPVLib.setPropertyDouble("speed", value)
        }

    override fun seekExact(posSec: Double) {
        MPVLib.command(arrayOf("seek", posSec.coerceAtLeast(0.0).toString(), "absolute+exact"))
    }

    override fun addObserver(observer: MPVLib.EventObserver) {
        MPVLib.addObserver(observer)
    }

    override fun removeObserver(observer: MPVLib.EventObserver) {
        MPVLib.removeObserver(observer)
    }
}
