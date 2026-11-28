package `is`.xyz.mpv.browser.ui

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.view.KeyEvent
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class BrowserRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RecyclerView(context, attrs, defStyleAttr) {

    var onExitToRightBar: (() -> Boolean)? = null
    var onExitToBreadcrumbs: (() -> Boolean)? = null
    var onFastScrollStep: ((position: Int, totalCount: Int, accelerated: Boolean) -> Unit)? = null
    var onFastScrollEnd: (() -> Unit)? = null

    private var holdKeyCode: Int = 0
    private var holdStartTimeMs: Long = 0L
    private var pendingTargetPos: Int = NO_POSITION
    private var awaitLayoutBeforeFocus: Boolean = false
    private var focusRetryRunnable: Runnable? = null

    init {
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        isFocusable = true
        isFocusableInTouchMode = false
    }

    fun clearHoldState() {
        holdKeyCode = 0
        holdStartTimeMs = 0L
        pendingTargetPos = NO_POSITION
        awaitLayoutBeforeFocus = false
        focusRetryRunnable?.let(::removeCallbacks)
        focusRetryRunnable = null
    }

    fun currentFocusedPosition(): Int {
        val count = adapter?.itemCount ?: 0
        if (pendingTargetPos != NO_POSITION && pendingTargetPos in 0 until count) {
            return pendingTargetPos
        }
        val itemView = findFocus()?.let { findContainingItemView(it) } ?: focusedChild ?: return NO_POSITION
        return getChildAdapterPosition(itemView)
    }

    fun scrollToAndFocus(position: Int, alignTop: Boolean = false) {
        val currentAdapter = adapter ?: return
        val itemCount = currentAdapter.itemCount
        if (itemCount <= 0) return

        val target = position.coerceIn(0, itemCount - 1)
        pendingTargetPos = target
        focusRetryRunnable?.let(::removeCallbacks)
        focusRetryRunnable = null

        val existingHolder = findViewHolderForAdapterPosition(target)
        val lm = layoutManager as? LinearLayoutManager
        if (lm != null) {
            val spanCount = (lm as? GridLayoutManager)?.spanCount ?: 1
            val view = existingHolder?.itemView
            val anchor = ScrollAccelerationPolicy.chooseScrollAnchor(
                targetPos = target,
                itemCount = itemCount,
                spanCount = spanCount,
                alignTop = alignTop,
                isAttached = view != null,
                decoratedTop = if (view != null) lm.getDecoratedTop(view) else 0,
                decoratedBottom = if (view != null) lm.getDecoratedBottom(view) else 0,
                viewportTop = paddingTop,
                viewportBottom = height - paddingBottom,
                canScrollUp = canScrollVertically(-1),
                canScrollDown = canScrollVertically(1),
            )
            if (anchor == ScrollAnchor.NONE) {
                awaitLayoutBeforeFocus = false
                focusPositionWithRetry(target, attemptsLeft = 2)
                return
            }

            stopScroll()
            if (existingHolder == null) {
                // Keep focus inside the RecyclerView while recycling old holders so focus cannot jump to the side rail.
                requestFocus()
            }
            awaitLayoutBeforeFocus = true
            when (anchor) {
                ScrollAnchor.TOP -> lm.scrollToPositionWithOffset(target, 0)
                ScrollAnchor.BOTTOM -> lm.scrollToPosition(itemCount - 1)
                ScrollAnchor.UPPER_THIRD -> lm.scrollToPositionWithOffset(target, height / 3)
                ScrollAnchor.NONE -> Unit
            }
        } else {
            stopScroll()
            if (existingHolder == null) {
                requestFocus()
            }
            awaitLayoutBeforeFocus = true
            scrollToPosition(target)
        }

        // Fallback if scrollToPosition resulted in no layout pass.
        val safety = Runnable {
            focusRetryRunnable = null
            if (!isLayoutRequested && awaitLayoutBeforeFocus && pendingTargetPos == target) {
                awaitLayoutBeforeFocus = false
                focusPositionWithRetry(target, attemptsLeft = 3)
            }
        }
        focusRetryRunnable = safety
        postOnAnimation(safety)
    }

    fun scrollToPositionAligned(position: Int) {
        val currentAdapter = adapter ?: return
        val itemCount = currentAdapter.itemCount
        if (itemCount <= 0) return

        val target = position.coerceIn(0, itemCount - 1)
        clearHoldState()
        stopScroll()
        val lm = layoutManager as? LinearLayoutManager
        if (lm != null) {
            lm.scrollToPositionWithOffset(target, 0)
        } else {
            scrollToPosition(target)
        }
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (awaitLayoutBeforeFocus && pendingTargetPos != NO_POSITION) {
            val target = pendingTargetPos
            awaitLayoutBeforeFocus = false
            focusRetryRunnable?.let(::removeCallbacks)
            focusRetryRunnable = null
            // Defer focus until after onLayout so Android sees post-scroll bounds and never bounces the viewport.
            post {
                if (pendingTargetPos == target) {
                    focusPositionWithRetry(target, attemptsLeft = 2)
                }
            }
        }
    }

    private fun focusPositionWithRetry(target: Int, attemptsLeft: Int) {
        val holder = findViewHolderForAdapterPosition(target)
        if (holder != null) {
            holder.itemView.requestFocus()
            if (pendingTargetPos == target) {
                pendingTargetPos = NO_POSITION
            }
            return
        }
        if (attemptsLeft > 0) {
            val runnable = Runnable {
                focusRetryRunnable = null
                if (pendingTargetPos == target) {
                    focusPositionWithRetry(target, attemptsLeft - 1)
                }
            }
            focusRetryRunnable = runnable
            post(runnable)
        } else if (pendingTargetPos == target) {
            pendingTargetPos = NO_POSITION
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        val count = adapter?.itemCount ?: 0
        if (gainFocus && pendingTargetPos == NO_POSITION && count > 0) {
            val lm = layoutManager as? LinearLayoutManager
            val firstPos = if (lm != null) {
                lm.findFirstCompletelyVisibleItemPosition()
                    .takeIf { it >= 0 }
                    ?: lm.findFirstVisibleItemPosition().coerceAtLeast(0)
            } else {
                0
            }
            val holder = findViewHolderForAdapterPosition(firstPos)
            if (holder != null) {
                holder.itemView.requestFocus()
            } else {
                scrollToAndFocus(firstPos, alignTop = false)
            }
        }
    }

    override fun onDetachedFromWindow() {
        clearHoldState()
        super.onDetachedFromWindow()
    }

    override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
        if (event == null) return false
        val count = adapter?.itemCount ?: 0
        if (count == 0) return super.dispatchKeyEvent(event)

        val spanCount = (layoutManager as? GridLayoutManager)?.spanCount ?: 1
        if (event.action == KeyEvent.ACTION_UP) {
            if (event.keyCode == holdKeyCode) {
                holdKeyCode = 0
                holdStartTimeMs = 0L
                if (pendingTargetPos != NO_POSITION && !awaitLayoutBeforeFocus) {
                    focusPositionWithRetry(pendingTargetPos, attemptsLeft = 3)
                }
                onFastScrollEnd?.invoke()
            }
            return super.dispatchKeyEvent(event)
        }

        if (event.action != KeyEvent.ACTION_DOWN) {
            return super.dispatchKeyEvent(event)
        }

        if (event.keyCode != holdKeyCode) {
            holdKeyCode = 0
            holdStartTimeMs = 0L
        }

        return when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val pos = currentFocusedPosition()
                if (pos != NO_POSITION && (spanCount == 1 || pos % spanCount == spanCount - 1 || pos == count - 1)) {
                    clearHoldState()
                    if (onExitToRightBar?.invoke() == true) return true
                }
                super.dispatchKeyEvent(event)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                val pos = currentFocusedPosition()
                if (pos != NO_POSITION && pos % spanCount == 0) {
                    if (spanCount > 1 && pos > 0) {
                        scrollToAndFocus(pos - 1, alignTop = false)
                    }
                    true
                } else {
                    super.dispatchKeyEvent(event)
                }
            }
            KeyEvent.KEYCODE_DPAD_UP -> handleVerticalDpad(event, direction = -1, itemCount = count, spanCount = spanCount)
            KeyEvent.KEYCODE_DPAD_DOWN -> handleVerticalDpad(event, direction = +1, itemCount = count, spanCount = spanCount)
            else -> super.dispatchKeyEvent(event)
        }
    }

    private fun handleVerticalDpad(
        event: KeyEvent,
        direction: Int,
        itemCount: Int,
        spanCount: Int,
    ): Boolean {
        val pos = currentFocusedPosition()
        if (pos == NO_POSITION) return super.dispatchKeyEvent(event)

        if (event.repeatCount == 0) {
            holdKeyCode = event.keyCode
            holdStartTimeMs = event.eventTime
            pendingTargetPos = NO_POSITION

            if (direction < 0) {
                if (pos < spanCount) {
                    clearHoldState()
                    if (onExitToBreadcrumbs?.invoke() == true) return true
                }
                return super.dispatchKeyEvent(event)
            } else {
                val maxRow = (itemCount - 1) / spanCount
                val currentRow = pos / spanCount
                if (currentRow >= maxRow) return true
                // Land on the last item when the incomplete final row leaves an empty cell directly below.
                if (currentRow == maxRow - 1 && pos + spanCount >= itemCount) {
                    scrollToAndFocus(itemCount - 1, alignTop = false)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }

        if (holdKeyCode != event.keyCode) {
            holdKeyCode = event.keyCode
            holdStartTimeMs = event.eventTime
        }
        val totalRows = (itemCount + spanCount - 1) / spanCount
        val rows = ScrollAccelerationPolicy.rowsPerStep(event.eventTime - holdStartTimeMs, event.repeatCount, totalRows)
        val nextPos = ScrollAccelerationPolicy.nextPosition(pos, itemCount, spanCount, direction, rows)
        if (nextPos != pos) {
            scrollToAndFocus(nextPos, alignTop = false)
            onFastScrollStep?.invoke(nextPos, itemCount, rows > 1)
        }
        return true
    }
}
