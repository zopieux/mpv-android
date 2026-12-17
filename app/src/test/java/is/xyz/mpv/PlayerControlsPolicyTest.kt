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
    fun videoViewportScaleCyclesFitAndZoomWithMutualExclusivity() {
        val controller = VideoViewportScaleController()
        assertEquals(VideoViewportScale.Normal, controller.state)

        assertEquals(VideoFitMode.COVER_START, controller.cycleFit())
        assertEquals(VideoViewportScale.Fit(VideoFitMode.COVER_START), controller.state)
        assertEquals(VideoFitMode.COVER_CENTER, controller.cycleFit())
        assertEquals(VideoFitMode.COVER_END, controller.cycleFit())
        assertEquals(VideoFitMode.NORMAL, controller.cycleFit())
        assertEquals(VideoViewportScale.Normal, controller.state)

        assertEquals(VideoZoomLevel.STEP_1, controller.cycleZoom())
        assertEquals(0.25, controller.state.panscan, 0.001)
        assertEquals(VideoZoomLevel.STEP_2, controller.cycleZoom())
        assertEquals(0.50, controller.state.panscan, 0.001)
        assertEquals(VideoZoomLevel.STEP_3, controller.cycleZoom())
        assertEquals(0.75, controller.state.panscan, 0.001)
        assertEquals(VideoZoomLevel.COVER, controller.cycleZoom())
        assertEquals(1.00, controller.state.panscan, 0.001)
        assertEquals(VideoZoomLevel.FIT, controller.cycleZoom())
        assertEquals(VideoViewportScale.Normal, controller.state)

        assertEquals(VideoFitMode.COVER_START, controller.cycleFit())
        assertEquals(VideoFitMode.COVER_CENTER, controller.cycleFit())
        assertEquals(VideoZoomLevel.STEP_1, controller.cycleZoom())
        assertEquals(VideoViewportScale.Zoom(VideoZoomLevel.STEP_1), controller.state)
        assertEquals(VideoFitMode.COVER_START, controller.cycleFit())
        assertEquals(VideoViewportScale.Fit(VideoFitMode.COVER_START), controller.state)

        assertEquals(VideoViewportScale.Normal, controller.set(VideoViewportScale.Fit(VideoFitMode.NORMAL)))
        assertEquals(VideoViewportScale.Normal, controller.set(VideoViewportScale.Zoom(VideoZoomLevel.FIT)))

        assertEquals(
            VideoViewportScale.Fit(VideoFitMode.COVER_CENTER),
            controller.set(VideoViewportScale.Fit(VideoFitMode.COVER_CENTER)),
        )
        assertEquals(VideoFitMode.COVER_END, controller.cycleFit())

        assertEquals(
            VideoViewportScale.Zoom(VideoZoomLevel.STEP_2),
            controller.set(VideoViewportScale.Zoom(VideoZoomLevel.STEP_2)),
        )
        assertEquals(VideoZoomLevel.STEP_3, controller.cycleZoom())

        assertEquals(VideoViewportScale.Normal, controller.reset())
        assertEquals(VideoViewportScale.Normal, controller.state)
    }

    @Test
    fun videoViewportPolicyAdaptsToAspectMatchAndRotation() {
        assertEquals(false, VideoViewportPolicy.isAspectFillUseful(null, 1920, 1080))
        assertEquals(false, VideoViewportPolicy.isAspectFillUseful(16.0 / 9.0, 0, 1080))
        assertEquals(false, VideoViewportPolicy.isAspectFillUseful(16.0 / 9.0, 1920, 1080))
        assertEquals(false, VideoViewportPolicy.isAspectFillUseful(854.0 / 480.0, 1920, 1080))

        // Unrotated 9:16 on 16:9 has large black bars -> useful; rotated 90deg -> 16:9 matches -> not useful.
        assertEquals(true, VideoViewportPolicy.isAspectFillUseful(9.0 / 16.0, 1920, 1080))
        assertEquals(false, VideoViewportPolicy.isAspectFillUseful(16.0 / 9.0, 1920, 1080))

        assertEquals(true, VideoViewportPolicy.isAspectFillUseful(4.0 / 3.0, 1920, 1080))
        assertEquals(true, VideoViewportPolicy.isAspectFillUseful(21.0 / 9.0, 1920, 1080))
        assertEquals(true, VideoViewportPolicy.isAspectFillUseful(16.0 / 9.0, 2400, 1080))
    }
}
