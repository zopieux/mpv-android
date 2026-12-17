package `is`.xyz.mpv

import androidx.annotation.StringRes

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

    fun next(): VideoFitMode = entries[(ordinal + 1) % entries.size]
}

enum class VideoZoomLevel(
    val panscan: Double,
    @get:StringRes val labelRes: Int,
) {
    FIT(0.0, R.string.zoom_mode_normal),
    STEP_1(0.25, R.string.zoom_mode_25),
    STEP_2(0.50, R.string.zoom_mode_50),
    STEP_3(0.75, R.string.zoom_mode_75),
    COVER(1.0, R.string.zoom_mode_100),
    ;

    fun next(): VideoZoomLevel = entries[(ordinal + 1) % entries.size]
}

sealed interface VideoViewportScale {
    val panscan: Double
    val align: Double
    @get:StringRes val labelRes: Int

    fun normalized(): VideoViewportScale = when (this) {
        is Fit -> if (mode == VideoFitMode.NORMAL) Normal else this
        is Zoom -> if (level == VideoZoomLevel.FIT) Normal else this
        Normal -> Normal
    }

    data object Normal : VideoViewportScale {
        override val panscan: Double = 0.0
        override val align: Double = 0.0
        override val labelRes: Int = R.string.fit_mode_normal
    }

    data class Fit(val mode: VideoFitMode) : VideoViewportScale {
        override val panscan: Double = mode.panscan
        override val align: Double = mode.align
        override val labelRes: Int = mode.labelRes
    }

    data class Zoom(val level: VideoZoomLevel) : VideoViewportScale {
        override val panscan: Double = level.panscan
        override val align: Double = 0.0
        override val labelRes: Int = level.labelRes
    }
}

data class VideoDisplayMode(
    val rotation: VideoRotation = VideoRotation.NORMAL,
    val scale: VideoViewportScale = VideoViewportScale.Normal,
) {
    val isDefault: Boolean
        get() = rotation == VideoRotation.NORMAL && scale == VideoViewportScale.Normal
}

class VideoViewportScaleController {
    @Volatile
    var state: VideoViewportScale = VideoViewportScale.Normal
        private set

    fun set(scale: VideoViewportScale): VideoViewportScale {
        state = scale.normalized()
        return state
    }

    fun cycleFit(): VideoFitMode {
        val next = when (val cur = state) {
            is VideoViewportScale.Fit -> cur.mode.next()
            VideoViewportScale.Normal, is VideoViewportScale.Zoom -> VideoFitMode.COVER_START
        }
        set(VideoViewportScale.Fit(next))
        return next
    }

    fun cycleZoom(): VideoZoomLevel {
        val next = when (val cur = state) {
            is VideoViewportScale.Zoom -> cur.level.next()
            VideoViewportScale.Normal, is VideoViewportScale.Fit -> VideoZoomLevel.STEP_1
        }
        set(VideoViewportScale.Zoom(next))
        return next
    }

    fun reset(): VideoViewportScale = set(VideoViewportScale.Normal)
}

object VideoViewportPolicy {
    const val ASPECT_MATCH_TOLERANCE = 0.02
    private const val MIN_VALID_ASPECT = 0.001

    fun isAspectFillUseful(videoAspect: Double?, viewportWidth: Int, viewportHeight: Int): Boolean {
        if (videoAspect == null || !videoAspect.isFinite() || videoAspect <= MIN_VALID_ASPECT) return false
        if (viewportWidth <= 0 || viewportHeight <= 0) return false
        val viewportAspect = viewportWidth.toDouble() / viewportHeight.toDouble()
        val ratio = maxOf(videoAspect / viewportAspect, viewportAspect / videoAspect)
        return ratio > 1.0 + ASPECT_MATCH_TOLERANCE
    }
}
