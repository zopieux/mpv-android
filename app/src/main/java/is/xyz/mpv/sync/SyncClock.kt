package `is`.xyz.mpv.sync

import kotlin.math.abs

class SyncClock(private val maxSamples: Int = MAX_SAMPLES) {
    private data class Sample(val rttMs: Long, val offsetMs: Long)

    private val lock = Any()
    private val samples = ArrayDeque<Sample>(maxSamples)

    @Volatile
    var offsetMs: Long = 0L
        private set

    fun recordSample(t0: Long, t1: Long, t2: Long, t3: Long) {
        val rtt = ((t3 - t0) - (t2 - t1)).coerceAtLeast(0L)
        val offset = ((t1 - t0) + (t2 - t3)) / 2L
        synchronized(lock) {
            if (samples.size >= maxSamples) {
                samples.removeFirst()
            }
            samples.addLast(Sample(rtt, offset))
            offsetMs = samples.minBy { it.rttMs }.offsetMs
        }
    }

    fun targetPositionSec(state: SyncPlaybackState, nowSlaveMonoMs: Long): Double {
        if (state.paused || state.buffering) return state.posSec.coerceAtLeast(0.0)
        val elapsedMs = ((nowSlaveMonoMs + offsetMs) - state.masterMonoMs).coerceAtLeast(0L)
        val projected = state.posSec + (elapsedMs / MILLIS_PER_SECOND) * state.speed
        return if (state.durationSec > 0.0) {
            projected.coerceIn(0.0, state.durationSec)
        } else {
            projected.coerceAtLeast(0.0)
        }
    }

    companion object {
        const val MAX_SAMPLES = 8
        private const val MILLIS_PER_SECOND = 1_000.0
    }
}

sealed interface DriftCorrection {
    val speed: Double

    data class InSync(override val speed: Double) : DriftCorrection
    data class RateAdjust(override val speed: Double) : DriftCorrection
    data class ExactSeek(val targetPosSec: Double, override val speed: Double) : DriftCorrection
}

object SyncDriftPolicy {
    const val DEADBAND_SEC = 0.040
    const val HARD_SEEK_THRESHOLD_SEC = 1.50
    const val RATE_GAIN = 0.15
    const val MAX_RATE_DELTA = 0.04
    const val SEEK_DECODE_LEAD_SEC = 0.12
    const val POST_SEEK_COOLDOWN_MS = 750L
    const val SPEED_WRITE_EPSILON = 0.002
    const val SPEED_ECHO_EPSILON = 0.001
    const val MIN_PLAYBACK_SPEED = 0.05
    const val MAX_PLAYBACK_SPEED = 16.0

    fun evaluate(
        slavePosSec: Double,
        targetPosSec: Double,
        masterSpeed: Double,
        isExplicitSeek: Boolean,
        isMasterRunning: Boolean,
        inSeekCooldown: Boolean,
    ): DriftCorrection {
        val driftSec = slavePosSec - targetPosSec
        val absDrift = abs(driftSec)
        if (absDrift <= DEADBAND_SEC) return DriftCorrection.InSync(masterSpeed)

        val shouldHardSeek = isExplicitSeek || (!inSeekCooldown && (!isMasterRunning || absDrift > HARD_SEEK_THRESHOLD_SEC))
        if (shouldHardSeek) {
            val lead = if (isMasterRunning) SEEK_DECODE_LEAD_SEC else 0.0
            return DriftCorrection.ExactSeek((targetPosSec + lead).coerceAtLeast(0.0), masterSpeed)
        }
        if (!isMasterRunning || inSeekCooldown) return DriftCorrection.InSync(masterSpeed)

        val factor = (1.0 - driftSec * RATE_GAIN).coerceIn(1.0 - MAX_RATE_DELTA, 1.0 + MAX_RATE_DELTA)
        return DriftCorrection.RateAdjust(masterSpeed * factor)
    }
}

/**
 * Suppresses libmpv `MPV_EVENT_SEEK` echoes caused by programmatic seeks using a time+position
 * window rather than a counter, so coalesced seeks in libmpv never leak stale suppressions.
 */
class RemoteSeekEchoGuard(
    private val echoWindowMs: Long = DEFAULT_ECHO_WINDOW_MS,
    private val posToleranceSec: Double = DEFAULT_POS_TOLERANCE_SEC,
) {
    @Volatile private var targetSec: Double = 0.0
    @Volatile private var recordedMonoMs: Long = 0L
    @Volatile private var armed: Boolean = false

    fun record(posSec: Double, nowMonoMs: Long) {
        targetSec = posSec
        recordedMonoMs = nowMonoMs
        armed = true
    }

    fun clear() {
        armed = false
    }

    fun consumeIfEcho(observedPosSec: Double, speed: Double, nowMonoMs: Long): Boolean {
        if (!armed) return false
        val ageMs = (nowMonoMs - recordedMonoMs).coerceAtLeast(0L)
        if (ageMs > echoWindowMs) {
            armed = false
            return false
        }
        val projected = targetSec + (ageMs / MILLIS_PER_SECOND) * speed
        if (abs(observedPosSec - projected) <= posToleranceSec) {
            armed = false
            return true
        }
        return false
    }

    companion object {
        const val DEFAULT_ECHO_WINDOW_MS = 600L
        const val DEFAULT_POS_TOLERANCE_SEC = 0.85
        private const val MILLIS_PER_SECOND = 1_000.0
    }
}
