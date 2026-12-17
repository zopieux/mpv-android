package `is`.xyz.mpv

import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerControlsPolicyTest {
    @Test
    fun lockedUiAlwaysShowsUnlockFirst() {
        val policy = PlayerBackPressPolicy()
        policy.onHudHidden(isAutoHide = true, nowMonoMs = 1_000L)
        assertEquals(
            BackPressAction.SHOW_UNLOCK,
            policy.onBackPressed(lockedUi = true, hudOverlayVisible = true, nowMonoMs = 1_500L),
        )
        assertEquals(
            BackPressAction.SHOW_UNLOCK,
            policy.onBackPressed(lockedUi = true, hudOverlayVisible = false, nowMonoMs = 2_000L),
        )
    }

    @Test
    fun visibleHudHidesHudAndSubsequentBackExits() {
        val policy = PlayerBackPressPolicy()
        assertEquals(
            BackPressAction.HIDE_HUD,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = true, nowMonoMs = 1_000L),
        )
        policy.onHudHidden(isAutoHide = false, nowMonoMs = 1_000L)
        assertEquals(
            BackPressAction.EXIT,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = false, nowMonoMs = 1_500L),
        )
    }

    @Test
    fun autoHideGuardIgnoresFirstBackWithinWindowAndExitsOnSecond() {
        val policy = PlayerBackPressPolicy()
        policy.onHudHidden(isAutoHide = true, nowMonoMs = 10_000L)

        assertEquals(
            BackPressAction.IGNORE,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = false, nowMonoMs = 12_999L),
        )
        assertEquals(
            BackPressAction.EXIT,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = false, nowMonoMs = 12_999L),
        )
    }

    @Test
    fun autoHideGuardExpiresAtExactThreeSeconds() {
        val policy = PlayerBackPressPolicy()
        policy.onHudHidden(isAutoHide = true, nowMonoMs = 10_000L)

        assertEquals(
            BackPressAction.EXIT,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = false, nowMonoMs = 13_000L),
        )
    }

    @Test
    fun showingHudClearsAutoHideGuard() {
        val policy = PlayerBackPressPolicy()
        policy.onHudHidden(isAutoHide = true, nowMonoMs = 10_000L)
        assertEquals(
            BackPressAction.IGNORE,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = false, nowMonoMs = 10_500L),
        )

        policy.onHudShown()
        assertEquals(
            BackPressAction.HIDE_HUD,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = true, nowMonoMs = 11_000L),
        )
        policy.onHudHidden(isAutoHide = false, nowMonoMs = 11_000L)
        assertEquals(
            BackPressAction.EXIT,
            policy.onBackPressed(lockedUi = false, hudOverlayVisible = false, nowMonoMs = 11_200L),
        )
    }

    @Test
    fun videoRotationCyclesNormal90AndMinus90() {
        assertEquals(VideoRotation.CW_90, VideoRotation.nextFromMpvProperty("0"))
        assertEquals(VideoRotation.CCW_90, VideoRotation.nextFromMpvProperty("90"))
        assertEquals(VideoRotation.NORMAL, VideoRotation.nextFromMpvProperty("270"))

        assertEquals(VideoRotation.CW_90, VideoRotation.nextFromMpvProperty(null))
        assertEquals(VideoRotation.CW_90, VideoRotation.nextFromMpvProperty("no"))
        assertEquals(VideoRotation.CW_90, VideoRotation.nextFromMpvProperty(" 0 "))
        assertEquals(VideoRotation.NORMAL, VideoRotation.nextFromMpvProperty("-90"))
        assertEquals(VideoRotation.NORMAL, VideoRotation.nextFromMpvProperty("180"))
    }

    @Test
    fun videoFitModeCyclesGravityAndResolvesFromMpvProperties() {
        assertEquals(VideoFitMode.NORMAL, VideoFitMode.fromMpvProperties(null, null, null))
        assertEquals(VideoFitMode.NORMAL, VideoFitMode.fromMpvProperties(0.2, -1.0, 1.0))

        assertEquals(VideoFitMode.COVER_START, VideoFitMode.nextFromMpvProperties(0.0, 0.0, 0.0))
        assertEquals(VideoFitMode.COVER_CENTER, VideoFitMode.nextFromMpvProperties(1.0, -1.0, -1.0))
        assertEquals(VideoFitMode.COVER_END, VideoFitMode.nextFromMpvProperties(1.0, 0.0, 0.0))
        assertEquals(VideoFitMode.NORMAL, VideoFitMode.nextFromMpvProperties(1.0, 1.0, 1.0))

        assertEquals(VideoFitMode.COVER_START, VideoFitMode.fromMpvProperties(1.0, -1.0, 0.0))
        assertEquals(VideoFitMode.COVER_START, VideoFitMode.fromMpvProperties(1.0, 0.0, -1.0))
        assertEquals(VideoFitMode.COVER_END, VideoFitMode.fromMpvProperties(1.0, 1.0, 0.0))
        assertEquals(VideoFitMode.COVER_END, VideoFitMode.fromMpvProperties(1.0, 0.0, 1.0))
        assertEquals(VideoFitMode.COVER_CENTER, VideoFitMode.fromMpvProperties(1.0, 0.0, 0.0))
    }
}
