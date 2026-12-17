package `is`.xyz.mpv

import androidx.annotation.StringRes
import kotlin.math.abs

enum class BackPressAction {
    SHOW_UNLOCK,
    HIDE_HUD,
    IGNORE,
    EXIT,
}

class PlayerBackPressPolicy(
    private val autoHideGuardMs: Long = AUTO_HIDE_BACK_GUARD_MS,
) {
    private sealed interface GuardState {
        data object Idle : GuardState
        data class AutoHideGuard(
            val hiddenAtMonoMs: Long,
            val ignoredFirstBack: Boolean = false,
        ) : GuardState
    }

    private var guardState: GuardState = GuardState.Idle

    fun onHudShown() {
        guardState = GuardState.Idle
    }

    fun onHudHidden(isAutoHide: Boolean, nowMonoMs: Long) {
        guardState = if (isAutoHide) GuardState.AutoHideGuard(nowMonoMs) else GuardState.Idle
    }

    fun onBackPressed(lockedUi: Boolean, hudOverlayVisible: Boolean, nowMonoMs: Long): BackPressAction {
        if (lockedUi) return BackPressAction.SHOW_UNLOCK
        if (hudOverlayVisible) {
            guardState = GuardState.Idle
            return BackPressAction.HIDE_HUD
        }
        val active = guardState as? GuardState.AutoHideGuard
        if (active != null && (nowMonoMs - active.hiddenAtMonoMs) in 0L until autoHideGuardMs) {
            if (!active.ignoredFirstBack) {
                guardState = active.copy(ignoredFirstBack = true)
                return BackPressAction.IGNORE
            }
        }
        guardState = GuardState.Idle
        return BackPressAction.EXIT
    }

    companion object {
        const val AUTO_HIDE_BACK_GUARD_MS = 3_000L
    }
}

enum class VideoRotation(
    val mpvDegrees: Int,
    @get:StringRes val labelRes: Int,
) {
    NORMAL(0, R.string.rotate_video_normal),
    CW_90(90, R.string.rotate_video_90),
    CCW_90(270, R.string.rotate_video_neg90),
    ;

    companion object {
        fun nextFromMpvProperty(rawValue: String?): VideoRotation {
            return when (rawValue?.trim()?.toIntOrNull()?.mod(360)) {
                null, 0 -> CW_90
                90 -> CCW_90
                else -> NORMAL
            }
        }
    }
}

enum class VideoFitMode(
    val panscan: Double,
    val align: Double,
    @get:StringRes val labelRes: Int,
) {
    NORMAL(0.0, 0.0, R.string.fit_mode_normal),
    COVER_START(1.0, -1.0, R.string.fit_mode_cover_start),
    COVER_CENTER(1.0, 0.0, R.string.fit_mode_cover_center),
    COVER_END(1.0, 1.0, R.string.fit_mode_cover_end),
    ;

    fun next(): VideoFitMode {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }

    companion object {
        private const val PANSCAN_ACTIVE_THRESHOLD = 0.5
        private const val ALIGN_EDGE_THRESHOLD = 0.5

        fun fromMpvProperties(panscan: Double?, alignX: Double?, alignY: Double?): VideoFitMode {
            if ((panscan ?: 0.0) < PANSCAN_ACTIVE_THRESHOLD) return NORMAL
            // Non-overflowing axis has zero slack in mpv, so the non-zero align axis identifies gravity.
            val align = alignX?.takeIf { abs(it) >= ALIGN_EDGE_THRESHOLD }
                ?: alignY?.takeIf { abs(it) >= ALIGN_EDGE_THRESHOLD }
                ?: 0.0
            return when {
                align <= -ALIGN_EDGE_THRESHOLD -> COVER_START
                align >= ALIGN_EDGE_THRESHOLD -> COVER_END
                else -> COVER_CENTER
            }
        }

        fun nextFromMpvProperties(panscan: Double?, alignX: Double?, alignY: Double?): VideoFitMode =
            fromMpvProperties(panscan, alignX, alignY).next()
    }
}
