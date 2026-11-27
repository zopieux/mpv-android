package `is`.xyz.mpv.browser.ui

enum class ScrollAnchor {
    NONE,
    TOP,
    BOTTOM,
    UPPER_THIRD,
}

object ScrollAccelerationPolicy {
    fun rowsPerStep(holdDurationMs: Long, repeatCount: Int, totalRows: Int): Int {
        if (repeatCount <= 0) return 1
        val effectiveMs = if (holdDurationMs > 0L) holdDurationMs else repeatCount * 50L
        return when {
            effectiveMs < 550L -> 1
            effectiveMs < 1250L -> 2
            effectiveMs < 2100L -> 4
            effectiveMs < 3100L -> 8
            else -> maxOf(16, totalRows / 25).coerceAtMost(maxOf(16, totalRows / 10))
        }
    }

    fun nextPosition(currentPos: Int, itemCount: Int, spanCount: Int, direction: Int, rows: Int): Int {
        if (itemCount <= 0) return -1
        val spans = spanCount.coerceAtLeast(1)
        val clamped = currentPos.coerceIn(0, itemCount - 1)
        val currentRow = clamped / spans
        val currentCol = clamped % spans
        val maxRow = (itemCount - 1) / spans
        val targetRow = (currentRow + direction * rows.coerceAtLeast(1)).coerceIn(0, maxRow)
        return (targetRow * spans + currentCol).coerceAtMost(itemCount - 1)
    }

    fun chooseScrollAnchor(
        targetPos: Int,
        itemCount: Int,
        spanCount: Int,
        alignTop: Boolean,
        isAttached: Boolean,
        decoratedTop: Int,
        decoratedBottom: Int,
        viewportTop: Int,
        viewportBottom: Int,
        canScrollUp: Boolean,
        canScrollDown: Boolean,
    ): ScrollAnchor {
        if (itemCount <= 0) return ScrollAnchor.NONE
        if (alignTop) return ScrollAnchor.TOP

        val spans = spanCount.coerceAtLeast(1)
        val clamped = targetPos.coerceIn(0, itemCount - 1)
        val targetRow = clamped / spans
        val maxRow = (itemCount - 1) / spans
        val fullyVisible = isAttached && decoratedTop >= viewportTop && decoratedBottom <= viewportBottom

        if (targetRow == 0) {
            return if (fullyVisible) ScrollAnchor.NONE else ScrollAnchor.TOP
        }
        if (targetRow == maxRow) {
            return if (fullyVisible) ScrollAnchor.NONE else ScrollAnchor.BOTTOM
        }

        val viewportHeight = (viewportBottom - viewportTop).coerceAtLeast(1)
        val comfortTop = viewportTop + viewportHeight / 6
        val comfortBottom = viewportBottom - viewportHeight / 6
        val topOk = decoratedTop >= comfortTop || !canScrollUp
        val bottomOk = decoratedBottom <= comfortBottom || !canScrollDown
        return if (fullyVisible && topOk && bottomOk) ScrollAnchor.NONE else ScrollAnchor.UPPER_THIRD
    }
}
