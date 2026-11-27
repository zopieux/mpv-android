package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.ui.ScrollAccelerationPolicy
import `is`.xyz.mpv.browser.ui.ScrollAnchor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrollAccelerationPolicyTest {
    @Test
    fun holdDurationRampsScrollStepVelocity() {
        assertEquals(1, ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 2000L, repeatCount = 0, totalRows = 1000))
        assertEquals(1, ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 300L, repeatCount = 2, totalRows = 1000))
        assertEquals(2, ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 700L, repeatCount = 5, totalRows = 1000))
        assertEquals(4, ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 1500L, repeatCount = 12, totalRows = 1000))
        assertEquals(8, ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 2500L, repeatCount = 25, totalRows = 1000))

        val maxGearSmall = ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 3500L, repeatCount = 40, totalRows = 100)
        assertEquals(16, maxGearSmall)

        val maxGearLarge = ScrollAccelerationPolicy.rowsPerStep(holdDurationMs = 3500L, repeatCount = 40, totalRows = 1000)
        assertEquals(40, maxGearLarge)
        assertTrue(maxGearLarge <= 100)
    }

    @Test
    fun nextPositionPreservesGridColumnAndClampsAtBounds() {
        assertEquals(-1, ScrollAccelerationPolicy.nextPosition(0, itemCount = 0, spanCount = 4, direction = +1, rows = 2))

        assertEquals(5, ScrollAccelerationPolicy.nextPosition(currentPos = 3, itemCount = 20, spanCount = 1, direction = +1, rows = 2))
        assertEquals(0, ScrollAccelerationPolicy.nextPosition(currentPos = 3, itemCount = 20, spanCount = 1, direction = -1, rows = 10))

        assertEquals(9, ScrollAccelerationPolicy.nextPosition(currentPos = 1, itemCount = 14, spanCount = 4, direction = +1, rows = 2))
        assertEquals(2, ScrollAccelerationPolicy.nextPosition(currentPos = 6, itemCount = 14, spanCount = 4, direction = -1, rows = 5))

        assertEquals(9, ScrollAccelerationPolicy.nextPosition(currentPos = 3, itemCount = 10, spanCount = 4, direction = +1, rows = 5))
    }

    @Test
    fun chooseScrollAnchorKeepsLastRowFlushAtBottomWithoutBounce() {
        assertEquals(
            ScrollAnchor.BOTTOM,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 19,
                itemCount = 20,
                spanCount = 4,
                alignTop = false,
                isAttached = false,
                decoratedTop = 0,
                decoratedBottom = 0,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = true,
                canScrollDown = true,
            ),
        )

        assertEquals(
            ScrollAnchor.BOTTOM,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 18,
                itemCount = 20,
                spanCount = 4,
                alignTop = false,
                isAttached = true,
                decoratedTop = 780,
                decoratedBottom = 960,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = true,
                canScrollDown = true,
            ),
        )

        assertEquals(
            ScrollAnchor.NONE,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 19,
                itemCount = 20,
                spanCount = 4,
                alignTop = false,
                isAttached = true,
                decoratedTop = 720,
                decoratedBottom = 900,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = true,
                canScrollDown = false,
            ),
        )

        assertEquals(
            ScrollAnchor.NONE,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 15,
                itemCount = 20,
                spanCount = 4,
                alignTop = false,
                isAttached = true,
                decoratedTop = 620,
                decoratedBottom = 800,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = true,
                canScrollDown = false,
            ),
        )

        assertEquals(
            ScrollAnchor.UPPER_THIRD,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 9,
                itemCount = 20,
                spanCount = 4,
                alignTop = false,
                isAttached = false,
                decoratedTop = 0,
                decoratedBottom = 0,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = true,
                canScrollDown = true,
            ),
        )

        assertEquals(
            ScrollAnchor.TOP,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 1,
                itemCount = 20,
                spanCount = 4,
                alignTop = false,
                isAttached = false,
                decoratedTop = 0,
                decoratedBottom = 0,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = true,
                canScrollDown = true,
            ),
        )

        assertEquals(
            ScrollAnchor.NONE,
            ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = 1,
                itemCount = 20,
                spanCount = 4,
                alignTop = true,
                isAttached = true,
                decoratedTop = 0,
                decoratedBottom = 180,
                viewportTop = 0,
                viewportBottom = 900,
                canScrollUp = false,
                canScrollDown = true,
            ).let { anchorWhenAlignTopForced ->
                assertEquals(ScrollAnchor.TOP, anchorWhenAlignTopForced)
                ScrollAccelerationPolicy.chooseScrollAnchor(
                    targetPos = 1,
                    itemCount = 20,
                    spanCount = 4,
                    alignTop = false,
                    isAttached = true,
                    decoratedTop = 0,
                    decoratedBottom = 180,
                    viewportTop = 0,
                    viewportBottom = 900,
                    canScrollUp = false,
                    canScrollDown = true,
                )
            },
        )
    }
}
