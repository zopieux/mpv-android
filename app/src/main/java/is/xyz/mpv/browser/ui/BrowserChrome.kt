package `is`.xyz.mpv.browser.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FastJumpEntry
import `is`.xyz.mpv.browser.model.FastJumpIndex
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.prefs.LayoutMode
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserBinding
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserPhoneBinding
import kotlin.math.max
import kotlin.math.roundToInt

internal object BrowserUiConstants {
    const val GRID_THUMB_WIDTH = 320
    const val GRID_THUMB_HEIGHT = 180
    const val LIST_THUMB_WIDTH = 144
    const val LIST_THUMB_HEIGHT = 96
    const val PREVIEW_MODAL_THUMB_WIDTH = 640
    const val PREVIEW_MODAL_THUMB_HEIGHT = 360

    const val PREVIEW_CYCLE_START_DELAY_MS = 600L
    const val PREVIEW_CYCLE_INTERVAL_MS = 1_500L

    const val MIN_GRID_SPANS = 2
    const val TV_RIGHT_RAIL_RESERVED_DP = 64
    const val TV_GRID_CELL_MIN_DP = 170
    const val PHONE_GRID_CELL_MIN_DP = 160

    const val TV_FAST_JUMP_MIN_SLOT_DP = 22
    const val TV_FAST_JUMP_MAX_SLOT_DP = 30
    const val TV_FAST_JUMP_LABEL_PAD_DP = 2
    const val TV_FAST_JUMP_TEXT_SP = 11f
    const val TV_RAIL_TOOLTIP_MIN_TOP_DP = 4

    const val PHONE_FAST_JUMP_MIN_SLOT_DP = 18
    const val PHONE_FAST_JUMP_TEXT_SP = 9f
    const val PHONE_FAST_JUMP_TEXT_COLOR = 0xCCFFFFFF.toInt()
    const val PHONE_CONTENT_BASE_PAD_DP = 6
    const val PHONE_CONTENT_RAIL_END_PAD_DP = 28

    const val FAST_SCROLL_HUD_STEP_HIDE_MS = 900L
    const val FAST_SCROLL_HUD_RELEASE_HIDE_MS = 700L
}

@get:DrawableRes
internal val ItemKind.placeholderIconRes: Int
    get() = when (this) {
        ItemKind.SYNC_SESSION -> R.drawable.ic_sync_play_24
        ItemKind.SERVER -> R.drawable.ic_dns_24
        ItemKind.STORAGE -> R.drawable.ic_sd_card_white_24dp
        ItemKind.FOLDER -> R.drawable.ic_folder_white_48dp
        ItemKind.AUDIO -> R.drawable.ic_music_note_24
        ItemKind.VIDEO, ItemKind.PLAYLIST -> R.drawable.ic_movie_24
    }

@get:StringRes
internal val SortSpec.labelRes: Int
    get() = when (this) {
        SortSpec(SortField.NAME, SortOrder.ASC) -> R.string.browser_sort_name_asc
        SortSpec(SortField.NAME, SortOrder.DESC) -> R.string.browser_sort_name_desc
        SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC) -> R.string.browser_sort_date_asc
        SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC) -> R.string.browser_sort_date_desc
        SortSpec(SortField.SIZE, SortOrder.ASC) -> R.string.browser_sort_size_asc
        SortSpec(SortField.SIZE, SortOrder.DESC) -> R.string.browser_sort_size_desc
        else -> R.string.browser_sort_date_desc
    }

internal enum class PendingFocusMode { NONE, FIRST_OR_SAVED, KEEP_CURRENT }

internal interface BrowserChromeHost {
    val isHostActive: Boolean
    val currentSortSpec: SortSpec
    val displayedItems: List<BrowseItem>
    val breadcrumb: List<BrowseLocation>
    var lastFocusedContentPos: Int
    fun onNavigateUp()
    fun onShowSortDialog()
    fun onOpenSearch()
    fun onCloseSearch()
    fun onSearchQueryChanged(query: String)
    fun onToggleSearchRecurse()
    fun onRefreshRequested(clearThumbs: Boolean)
    fun onShowOpenUrlDialog()
    fun onOpenSettings()
}

internal class BrowserCommonViews(
    val root: View,
    val breadcrumbRecycler: RecyclerView,
    val sortIndicatorView: TextView,
    val progressBar: ProgressBar,
    val contentRecycler: BrowserRecyclerView,
    val fastScrollHud: TextView,
    val emptyState: LinearLayout,
    val emptyText: TextView,
    val emptyRetryBtn: Button,
    val layoutToggleBtn: ImageButton,
    val sortBtn: ImageButton,
)

internal sealed class BrowserChrome(
    val views: BrowserCommonViews,
    protected val host: BrowserChromeHost,
) {
    private val hideHudRunnable = Runnable { if (host.isHostActive) views.fastScrollHud.isVisible = false }
    protected var lastFastJumpMaxSlots: Int = -1

    abstract val gridSpanCount: Int

    open fun onLocationChanged(breadcrumb: List<BrowseLocation>) {}
    open fun onLayoutModeApplied(mode: LayoutMode) {}
    abstract fun rebuildFastJump(items: List<BrowseItem>, sortSpec: SortSpec, searchActive: Boolean)

    abstract fun handleListCommitted(
        displayList: List<BrowseItem>,
        isLoading: Boolean,
        pendingFocusMode: PendingFocusMode,
        savedFocusId: String?,
        onFocusedPosUpdated: (Int) -> Unit,
    ): PendingFocusMode

    open fun focusBreadcrumbs(): Boolean = false
    open fun focusRightRail(): Boolean = false
    open fun focusContent(): Boolean = false
    open fun syncSearchUi(state: SearchState, statusText: String?) {}

    fun cancelFastScrollHud() {
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.fastScrollHud.isVisible = false
    }

    fun cleanup() {
        cancelFastScrollHud()
        views.contentRecycler.clearHoldState()
    }

    protected fun showFastScrollHud(pos: Int, total: Int) {
        val items = host.displayedItems
        val item = items.getOrNull(pos) ?: return
        val bucket = FastJumpIndex.labelForItem(item, host.currentSortSpec, items)
        views.fastScrollHud.text = "$bucket · ${pos + 1}/$total"
        views.fastScrollHud.isVisible = true
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.fastScrollHud.postDelayed(hideHudRunnable, BrowserUiConstants.FAST_SCROLL_HUD_STEP_HIDE_MS)
    }

    protected fun scheduleHideFastScrollHud() {
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.fastScrollHud.postDelayed(hideHudRunnable, BrowserUiConstants.FAST_SCROLL_HUD_RELEASE_HIDE_MS)
    }

    protected fun dpToPx(dp: Int): Int = (dp * views.root.resources.displayMetrics.density).roundToInt()

    protected fun observeFastJumpSlots(container: View, minSlotDp: Int, onSlotsChanged: () -> Unit) {
        container.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val minSlotPx = dpToPx(minSlotDp).coerceAtLeast(1)
            val maxSlots = ((bottom - top).coerceAtLeast(0)) / minSlotPx
            if (maxSlots != lastFastJumpMaxSlots) {
                lastFastJumpMaxSlots = maxSlots
                onSlotsChanged()
            }
        }
    }
}

internal class TvBrowserChrome(
    private val tb: FragmentRemoteBrowserBinding,
    host: BrowserChromeHost,
) : BrowserChrome(
    BrowserCommonViews(
        tb.root, tb.breadcrumbRecycler, tb.sortIndicatorView, tb.progressBar, tb.contentRecycler,
        tb.fastScrollHud, tb.emptyState, tb.emptyText, tb.emptyRetryBtn, tb.layoutToggleBtn, tb.sortBtn,
    ),
    host,
) {
    private sealed class RailFocusTarget {
        data class Action(val viewId: Int) : RailFocusTarget()
        data class FastJump(val label: String) : RailFocusTarget()
    }

    private var lastFocusedRailTarget: RailFocusTarget = RailFocusTarget.Action(R.id.sortBtn)
    private val fastJumpViewsByLabel = LinkedHashMap<String, View>()

    init {
        views.contentRecycler.onExitToRightBar = { focusRightRail() }
        views.contentRecycler.onExitToBreadcrumbs = { focusBreadcrumbs() }
        views.contentRecycler.onFastScrollStep = { pos, total, accelerated ->
            if (accelerated && pos in host.displayedItems.indices) showFastScrollHud(pos, total)
        }
        views.contentRecycler.onFastScrollEnd = { scheduleHideFastScrollHud() }

        tb.refreshBtn.setOnClickListener { host.onRefreshRequested(false) }
        tb.refreshBtn.setOnLongClickListener { host.onRefreshRequested(true); true }
        tb.openUrlBtn.setOnClickListener { host.onShowOpenUrlDialog() }
        tb.settingsBtn.setOnClickListener { host.onOpenSettings() }
        tb.emptyRetryBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { focusRightRail(); true }
                KeyEvent.KEYCODE_DPAD_UP -> focusBreadcrumbs()
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }

        wireRightRailFocus(emptyList())
        bindRightRailTooltips()
        observeFastJumpSlots(tb.fastJumpContainer, BrowserUiConstants.TV_FAST_JUMP_MIN_SLOT_DP) {
            rebuildFastJump(host.displayedItems, host.currentSortSpec, searchActive = false)
        }
    }

    override val gridSpanCount: Int
        get() = max(
            BrowserUiConstants.MIN_GRID_SPANS,
            (views.root.resources.configuration.screenWidthDp - BrowserUiConstants.TV_RIGHT_RAIL_RESERVED_DP) /
                BrowserUiConstants.TV_GRID_CELL_MIN_DP,
        )

    override fun onLayoutModeApplied(mode: LayoutMode) {
        if (views.layoutToggleBtn.hasFocus()) showRailTooltip(views.layoutToggleBtn)
    }

    override fun focusRightRail(): Boolean {
        if (!host.isHostActive) return false
        val targetView = when (val target = lastFocusedRailTarget) {
            is RailFocusTarget.Action -> rightRailActionButtons().firstOrNull { it.id == target.viewId } ?: tb.sortBtn
            is RailFocusTarget.FastJump -> fastJumpViewsByLabel[target.label] ?: run {
                lastFocusedRailTarget = RailFocusTarget.Action(R.id.sortBtn)
                tb.sortBtn
            }
        }
        return targetView.requestFocus()
    }

    override fun focusBreadcrumbs(): Boolean {
        val size = host.breadcrumb.size
        if (!host.isHostActive || size <= 0) return false
        val targetIndex = (size - 2).coerceAtLeast(0)
        views.breadcrumbRecycler.scrollToPosition(size - 1)
        val immediate = views.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
        if (immediate is BreadcrumbAdapter.Holder && immediate.binding.crumbLabel.isFocusable &&
            immediate.binding.crumbLabel.requestFocus()
        ) {
            return true
        }
        views.breadcrumbRecycler.post {
            if (!host.isHostActive || targetIndex >= host.breadcrumb.size) return@post
            val holder = views.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
            if (holder is BreadcrumbAdapter.Holder) {
                holder.binding.crumbLabel.requestFocus()
            } else {
                views.breadcrumbRecycler.scrollToPosition(targetIndex)
                views.breadcrumbRecycler.post {
                    if (!host.isHostActive) return@post
                    (views.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex) as? BreadcrumbAdapter.Holder)
                        ?.binding?.crumbLabel?.requestFocus()
                }
            }
        }
        return true
    }

    override fun focusContent(): Boolean {
        if (!host.isHostActive) return false
        val items = host.displayedItems
        if (items.isEmpty()) return views.emptyRetryBtn.isVisible && views.emptyRetryBtn.requestFocus()
        val lm = views.contentRecycler.layoutManager as? LinearLayoutManager
        val target = if (lm != null) {
            val firstVisible = lm.findFirstCompletelyVisibleItemPosition().takeIf { it >= 0 }
                ?: lm.findFirstVisibleItemPosition().coerceAtLeast(0)
            val lastVisible = lm.findLastVisibleItemPosition().coerceAtLeast(firstVisible)
            if (host.lastFocusedContentPos in firstVisible..lastVisible && host.lastFocusedContentPos in items.indices) {
                host.lastFocusedContentPos
            } else {
                firstVisible.coerceIn(0, items.lastIndex)
            }
        } else {
            host.lastFocusedContentPos.coerceIn(0, items.lastIndex)
        }
        host.lastFocusedContentPos = target
        views.contentRecycler.scrollToAndFocus(target, alignTop = false)
        return true
    }

    override fun handleListCommitted(
        displayList: List<BrowseItem>,
        isLoading: Boolean,
        pendingFocusMode: PendingFocusMode,
        savedFocusId: String?,
        onFocusedPosUpdated: (Int) -> Unit,
    ): PendingFocusMode {
        if (pendingFocusMode == PendingFocusMode.KEEP_CURRENT) {
            return if (!views.progressBar.isVisible) PendingFocusMode.NONE else PendingFocusMode.KEEP_CURRENT
        }
        if (pendingFocusMode != PendingFocusMode.FIRST_OR_SAVED) return pendingFocusMode

        val userFocusedControls = tb.rightRail.hasFocus() || tb.breadcrumbRecycler.hasFocus()
        if (displayList.isNotEmpty()) {
            val targetPos = savedFocusId?.let { id -> displayList.indexOfFirst { it.id == id } }?.takeIf { it >= 0 } ?: 0
            onFocusedPosUpdated(targetPos)
            if (!userFocusedControls) views.contentRecycler.scrollToAndFocus(targetPos, alignTop = false)
            return PendingFocusMode.NONE
        } else if (!views.progressBar.isVisible) {
            if (!userFocusedControls && views.emptyRetryBtn.isVisible) views.emptyRetryBtn.requestFocus()
            return PendingFocusMode.NONE
        }
        return pendingFocusMode
    }

    override fun rebuildFastJump(items: List<BrowseItem>, sortSpec: SortSpec, searchActive: Boolean) {
        if (!host.isHostActive) return
        val entries = FastJumpIndex.build(items, sortSpec, lastFastJumpMaxSlots)
        val prevFocusedFastJump = if (tb.fastJumpContainer.hasFocus()) lastFocusedRailTarget as? RailFocusTarget.FastJump else null
        if (prevFocusedFastJump != null) tb.sortBtn.requestFocus()
        fastJumpViewsByLabel.clear()
        tb.fastJumpContainer.removeAllViews()
        if (entries.isEmpty()) {
            tb.fastJumpDivider.isVisible = false
            wireRightRailFocus(emptyList())
            return
        }

        tb.fastJumpDivider.isVisible = true
        val minSlotPx = dpToPx(BrowserUiConstants.TV_FAST_JUMP_MIN_SLOT_DP).coerceAtLeast(1)
        val maxSlotPx = dpToPx(BrowserUiConstants.TV_FAST_JUMP_MAX_SLOT_DP).coerceAtLeast(minSlotPx)
        val slotHeightPx = (tb.fastJumpContainer.height.coerceAtLeast(minSlotPx * entries.size) / entries.size).coerceIn(minSlotPx, maxSlotPx)
        val createdViews = ArrayList<View>(entries.size)
        val padH = dpToPx(BrowserUiConstants.TV_FAST_JUMP_LABEL_PAD_DP)
        val ctx = views.root.context

        for (entry in entries) {
            val labelView = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, slotHeightPx)
                setBackgroundResource(R.drawable.bg_fast_jump_item)
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                text = entry.label
                contentDescription = entry.label
                textSize = BrowserUiConstants.TV_FAST_JUMP_TEXT_SP
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(padH, 0, padH, 0)
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) lastFocusedRailTarget = RailFocusTarget.FastJump(entry.label)
                }
                setOnClickListener {
                    host.lastFocusedContentPos = entry.targetIndex
                    views.contentRecycler.scrollToPositionAligned(entry.targetIndex)
                }
            }
            tb.fastJumpContainer.addView(labelView)
            fastJumpViewsByLabel[entry.label] = labelView
            createdViews += labelView
        }
        wireRightRailFocus(createdViews)
        if (prevFocusedFastJump != null) {
            fastJumpViewsByLabel[prevFocusedFastJump.label]?.let { restoredView ->
                lastFocusedRailTarget = prevFocusedFastJump
                restoredView.requestFocus()
            }
        }
    }

    private fun rightRailActionButtons(): List<View> =
        listOf(tb.sortBtn, tb.refreshBtn, tb.layoutToggleBtn, tb.openUrlBtn, tb.settingsBtn)

    private fun bindRightRailTooltips() {
        for (btn in rightRailActionButtons()) {
            TooltipCompat.setTooltipText(btn, btn.contentDescription)
            btn.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    lastFocusedRailTarget = RailFocusTarget.Action(v.id)
                    showRailTooltip(v)
                } else {
                    if (host.isHostActive && rightRailActionButtons().none { it.hasFocus() }) tb.railTooltip.isVisible = false
                }
            }
        }
    }

    private fun showRailTooltip(anchor: View) {
        if (!host.isHostActive) return
        val label = anchor.contentDescription?.takeIf { it.isNotBlank() } ?: return
        tb.railTooltip.text = label
        tb.railTooltip.isVisible = true
        if (anchor.height == 0) {
            anchor.post { if (host.isHostActive && anchor.hasFocus()) showRailTooltip(anchor) }
            return
        }
        val tipHeight = tb.railTooltip.height.takeIf { it > 0 } ?: run {
            tb.railTooltip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            tb.railTooltip.measuredHeight
        }
        tb.railTooltip.translationY = (anchor.top + anchor.height / 2f - tipHeight / 2f)
            .coerceAtLeast(dpToPx(BrowserUiConstants.TV_RAIL_TOOLTIP_MIN_TOP_DP).toFloat())
    }

    private fun wireRightRailFocus(fastJumpViews: List<View>) {
        val allViews = rightRailActionButtons() + fastJumpViews
        allViews.forEachIndexed { index, view ->
            view.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { focusContent(); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    KeyEvent.KEYCODE_DPAD_UP -> { if (index == 0) focusBreadcrumbs() else allViews[index - 1].requestFocus(); true }
                    KeyEvent.KEYCODE_DPAD_DOWN -> { if (index < allViews.lastIndex) allViews[index + 1].requestFocus(); true }
                    else -> false
                }
            }
        }
    }
}

internal class PhoneBrowserChrome(
    private val pb: FragmentRemoteBrowserPhoneBinding,
    host: BrowserChromeHost,
) : BrowserChrome(
    BrowserCommonViews(
        pb.root, pb.breadcrumbRecycler, pb.sortIndicatorView, pb.progressBar, pb.contentRecycler,
        pb.fastScrollHud, pb.emptyState, pb.emptyText, pb.emptyRetryBtn, pb.layoutToggleBtn, pb.sortBtn,
    ),
    host,
) {
    private var phoneFastJumpEntries: List<FastJumpEntry> = emptyList()
    private var lastSearchQuery: String = ""

    init {
        val ctx = views.root.context
        listOf(pb.upBtn, pb.searchBtn, pb.sortBtn, pb.layoutToggleBtn, pb.overflowBtn, pb.searchCloseBtn, pb.searchClearBtn)
            .forEach { TooltipCompat.setTooltipText(it, it.contentDescription) }
        TooltipCompat.setTooltipText(pb.searchRecurseToggle, ctx.getString(R.string.browser_search_subfolders))

        pb.upBtn.setOnClickListener { host.onNavigateUp() }
        pb.sortIndicatorView.setOnClickListener { host.onShowSortDialog() }
        pb.searchBtn.setOnClickListener { host.onOpenSearch() }
        pb.overflowBtn.setOnClickListener { showOverflowMenu(it) }
        pb.searchCloseBtn.setOnClickListener { host.onCloseSearch() }
        pb.searchClearBtn.setOnClickListener { pb.searchInput.setText(""); pb.searchInput.requestFocus() }
        pb.searchInput.doAfterTextChanged { editable ->
            val next = editable?.toString().orEmpty()
            pb.searchClearBtn.isVisible = next.isNotEmpty()
            if (pb.searchBar.isVisible && next != lastSearchQuery) {
                lastSearchQuery = next
                host.onSearchQueryChanged(next)
            }
        }
        pb.searchRecurseToggle.isSelected = false
        pb.searchRecurseToggle.setOnClickListener { host.onToggleSearchRecurse() }

        observeFastJumpSlots(pb.phoneFastJumpRail, BrowserUiConstants.PHONE_FAST_JUMP_MIN_SLOT_DP) {
            rebuildFastJump(host.displayedItems, host.currentSortSpec, searchActive = pb.searchBar.isVisible)
        }
        pb.phoneFastJumpRail.setOnTouchListener { v, event ->
            val entries = phoneFastJumpEntries
            if (entries.isEmpty() || v.height <= 0) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val fraction = (event.y / v.height.toFloat()).coerceIn(0f, 0.9999f)
                    val entry = entries[(fraction * entries.size).toInt().coerceIn(0, entries.lastIndex)]
                    host.lastFocusedContentPos = entry.targetIndex
                    views.contentRecycler.scrollToPositionAligned(entry.targetIndex)
                    showFastScrollHud(entry.targetIndex, host.displayedItems.size)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { scheduleHideFastScrollHud(); v.performClick(); true }
                else -> false
            }
        }
    }

    override val gridSpanCount: Int
        get() = max(BrowserUiConstants.MIN_GRID_SPANS, views.root.resources.configuration.screenWidthDp / BrowserUiConstants.PHONE_GRID_CELL_MIN_DP)

    override fun onLocationChanged(breadcrumb: List<BrowseLocation>) {
        pb.upBtn.isVisible = breadcrumb.size > 1
        pb.toolbarTitle.text = breadcrumb.last().label
    }

    override fun handleListCommitted(
        displayList: List<BrowseItem>,
        isLoading: Boolean,
        pendingFocusMode: PendingFocusMode,
        savedFocusId: String?,
        onFocusedPosUpdated: (Int) -> Unit,
    ): PendingFocusMode = PendingFocusMode.NONE

    override fun syncSearchUi(state: SearchState, statusText: String?) {
        when (state) {
            SearchState.Inactive -> {
                val wasVisible = pb.searchBar.isVisible
                pb.searchBar.isVisible = false
                pb.searchStatusBar.isVisible = false
                pb.phoneToolbar.isVisible = true
                pb.breadcrumbStrip.isVisible = true
                pb.searchRecurseToggle.isSelected = false
                lastSearchQuery = ""
                if (pb.searchInput.text?.isNotEmpty() == true) pb.searchInput.setText("")
                if (wasVisible) {
                    val imm = views.root.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(pb.searchInput.windowToken, 0)
                }
            }
            is SearchState.Active -> {
                if (!pb.searchBar.isVisible) {
                    pb.phoneToolbar.isVisible = false
                    pb.breadcrumbStrip.isVisible = false
                    pb.searchBar.isVisible = true
                    lastSearchQuery = state.query
                    if (pb.searchInput.text?.toString() != state.query) pb.searchInput.setText(state.query)
                    pb.searchClearBtn.isVisible = state.query.isNotEmpty()
                    pb.searchInput.requestFocus()
                    pb.searchInput.post {
                        if (!host.isHostActive) return@post
                        val imm = views.root.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showSoftInput(pb.searchInput, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
                pb.searchRecurseToggle.isSelected = state.scope is SearchScopeState.Recursive
                pb.searchStatusBar.isVisible = true
                pb.searchStatusBar.text = statusText.orEmpty()
            }
        }
    }

    override fun rebuildFastJump(items: List<BrowseItem>, sortSpec: SortSpec, searchActive: Boolean) {
        if (!host.isHostActive) return
        pb.phoneFastJumpRail.removeAllViews()
        val entries = if (searchActive) emptyList() else FastJumpIndex.build(items, sortSpec, lastFastJumpMaxSlots)
        phoneFastJumpEntries = entries
        val showRail = entries.isNotEmpty()
        pb.phoneFastJumpRail.isVisible = showRail
        val basePad = dpToPx(BrowserUiConstants.PHONE_CONTENT_BASE_PAD_DP)
        val endPad = if (showRail) dpToPx(BrowserUiConstants.PHONE_CONTENT_RAIL_END_PAD_DP) else basePad
        views.contentRecycler.setPadding(basePad, basePad, endPad, basePad)
        if (!showRail) return

        val ctx = views.root.context
        for (entry in entries) {
            val labelView = TextView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                gravity = Gravity.CENTER
                text = entry.label
                textSize = BrowserUiConstants.PHONE_FAST_JUMP_TEXT_SP
                setTypeface(null, Typeface.BOLD)
                setTextColor(BrowserUiConstants.PHONE_FAST_JUMP_TEXT_COLOR)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            pb.phoneFastJumpRail.addView(labelView)
        }
    }

    private fun showOverflowMenu(anchor: View) {
        val popup = PopupMenu(views.root.context, anchor)
        popup.menu.add(0, MENU_REFRESH, 0, R.string.browser_refresh)
        popup.menu.add(0, MENU_REFRESH_THUMBS, 1, R.string.browser_refresh_with_thumbs)
        popup.menu.add(0, MENU_OPEN_URL, 2, R.string.action_open_url)
        popup.menu.add(0, MENU_SETTINGS, 3, R.string.action_settings)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_REFRESH -> { host.onRefreshRequested(false); true }
                MENU_REFRESH_THUMBS -> { host.onRefreshRequested(true); true }
                MENU_OPEN_URL -> { host.onShowOpenUrlDialog(); true }
                MENU_SETTINGS -> { host.onOpenSettings(); true }
                else -> false
            }
        }
        popup.show()
    }

    companion object {
        private const val MENU_REFRESH = 1
        private const val MENU_REFRESH_THUMBS = 2
        private const val MENU_OPEN_URL = 3
        private const val MENU_SETTINGS = 4
    }
}
