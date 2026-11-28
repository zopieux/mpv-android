package `is`.xyz.mpv.browser.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.text.format.Formatter
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import `is`.xyz.mpv.MPVActivity
import `is`.xyz.mpv.R
import `is`.xyz.mpv.Utils
import `is`.xyz.mpv.browser.BrowserServices
import `is`.xyz.mpv.browser.cache.VideoDurationCache
import `is`.xyz.mpv.browser.local.LocalStoragePermissions
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.BrowseSorter
import `is`.xyz.mpv.browser.model.FastJumpEntry
import `is`.xyz.mpv.browser.model.FastJumpIndex
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.FolderCountFormatter
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.BrowserUiMode
import `is`.xyz.mpv.browser.prefs.BrowserUiModeResolver
import `is`.xyz.mpv.browser.prefs.FavoritesStore
import `is`.xyz.mpv.browser.prefs.LayoutMode
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbAuthException
import `is`.xyz.mpv.databinding.DialogFilePreviewBinding
import `is`.xyz.mpv.databinding.DialogSmbAuthBinding
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserBinding
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserPhoneBinding
import `is`.xyz.mpv.preferences.PreferenceActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.roundToInt

class RemoteBrowserFragment : Fragment() {
    private enum class PendingFocusMode {
        NONE,
        FIRST_OR_SAVED,
        KEEP_CURRENT,
    }

    private sealed class RailFocusTarget {
        data class Action(val viewId: Int) : RailFocusTarget()
        data class FastJump(val label: String) : RailFocusTarget()
    }

    private class CommonViews(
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

    private var uiMode: BrowserUiMode = BrowserUiMode.TV
    private var tvBinding: FragmentRemoteBrowserBinding? = null
    private var phoneBinding: FragmentRemoteBrowserPhoneBinding? = null
    private lateinit var views: CommonViews

    private lateinit var breadcrumbAdapter: BreadcrumbAdapter
    private lateinit var itemAdapter: BrowseItemAdapter
    private lateinit var playerLauncher: ActivityResultLauncher<Intent>
    private lateinit var storagePermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var allFilesPermissionLauncher: ActivityResultLauncher<Intent>
    private var pendingPermissionLocation: BrowseLocation.LocalFolder? = null

    private val breadcrumb = mutableListOf<BrowseLocation>(BrowseLocation.Root)
    private var rawItems: List<BrowseItem> = emptyList()
    private var displayedItems: List<BrowseItem> = emptyList()
    private var currentSortSpec: SortSpec = SortSpec.DEFAULT
    private var activeLoadJob: Job? = null
    private var lastFocusedContentPos: Int = 0
    private val savedFocusItemIdByPath = HashMap<String, String>()
    private var pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
    private var lastFastJumpMaxSlots: Int = -1
    private var lastFocusedRailTarget: RailFocusTarget = RailFocusTarget.Action(R.id.sortBtn)
    private val fastJumpViewsByLabel = LinkedHashMap<String, View>()
    private var phoneFastJumpEntries: List<FastJumpEntry> = emptyList()
    private val hideHudRunnable = Runnable { if (isAdded) views.fastScrollHud.isVisible = false }
    private var folderLoadGeneration: Long = 0L

    private var searchActive: Boolean = false
    private var searchQuery: String = ""
    private var searchRecurse: Boolean = false
    private var pendingScrollToTopOnSearch: Boolean = false
    private var recursiveScanJob: Job? = null
    private var recursiveScanLocationKey: String? = null
    private var recursiveEntries: List<SearchableEntry> = emptyList()
    private var recursiveScanInProgress: Boolean = false
    private var recursiveScanTruncated: Boolean = false
    private val searchEntryAncestorsByItemId = HashMap<String, List<BrowseLocation>>()

    private val folderCountListener: (String, FolderCount) -> Unit = { pathKey, _ ->
        if (isAdded) {
            itemAdapter.notifyFolderCountUpdated(pathKey)
        }
    }
    private val videoDurationListener: (String, Int) -> Unit = { durationKey, _ ->
        if (isAdded) {
            itemAdapter.notifyVideoDurationUpdated(durationKey)
        }
    }

    private lateinit var backCallback: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrowserServices.init(requireContext())
        playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            refreshDisplayedSort()
        }
        storagePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            onLocalStoragePermissionResult()
        }
        allFilesPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            onLocalStoragePermissionResult()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        uiMode = BrowserUiModeResolver.resolve(requireContext())
        return if (uiMode == BrowserUiMode.PHONE) {
            val pb = FragmentRemoteBrowserPhoneBinding.inflate(inflater, container, false)
            phoneBinding = pb
            tvBinding = null
            views = CommonViews(
                root = pb.root,
                breadcrumbRecycler = pb.breadcrumbRecycler,
                sortIndicatorView = pb.sortIndicatorView,
                progressBar = pb.progressBar,
                contentRecycler = pb.contentRecycler,
                fastScrollHud = pb.fastScrollHud,
                emptyState = pb.emptyState,
                emptyText = pb.emptyText,
                emptyRetryBtn = pb.emptyRetryBtn,
                layoutToggleBtn = pb.layoutToggleBtn,
                sortBtn = pb.sortBtn,
            )
            pb.root
        } else {
            val tb = FragmentRemoteBrowserBinding.inflate(inflater, container, false)
            tvBinding = tb
            phoneBinding = null
            views = CommonViews(
                root = tb.root,
                breadcrumbRecycler = tb.breadcrumbRecycler,
                sortIndicatorView = tb.sortIndicatorView,
                progressBar = tb.progressBar,
                contentRecycler = tb.contentRecycler,
                fastScrollHud = tb.fastScrollHud,
                emptyState = tb.emptyState,
                emptyText = tb.emptyText,
                emptyRetryBtn = tb.emptyRetryBtn,
                layoutToggleBtn = tb.layoutToggleBtn,
                sortBtn = tb.sortBtn,
            )
            tb.root
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        Utils.handleInsetsAsPadding(views.root)

        breadcrumbAdapter = BreadcrumbAdapter(
            onCrumbClick = { idx -> navigateToCrumb(idx) },
            onMoveDownToContent = { if (uiMode == BrowserUiMode.TV) focusFileNavigator() else false },
            onMoveRightToRightBar = { if (uiMode == BrowserUiMode.TV) focusRightBar() else false },
        )
        views.breadcrumbRecycler.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        views.breadcrumbRecycler.adapter = breadcrumbAdapter

        itemAdapter = BrowseItemAdapter(
            thumbnailLoader = BrowserServices.thumbnailLoader,
            folderCountLoader = BrowserServices.folderCountLoader,
            onItemClick = { item -> onBrowseItemClicked(item) },
            onItemFocused = { pos, item ->
                lastFocusedContentPos = pos
                savedFocusItemIdByPath[currentLocation().pathKey] = item.id
                if (uiMode == BrowserUiMode.TV && item.kind == ItemKind.VIDEO) {
                    BrowserServices.videoPreviewLoader.prioritize(item.id)
                }
            },
            onItemLongClick = { item ->
                if (!FavoritesStore.isFavoritable(item)) {
                    false
                } else if (uiMode == BrowserUiMode.PHONE) {
                    showFilePreviewModal(item)
                    true
                } else {
                    toggleFavorite(item, showToast = true)
                    true
                }
            },
            isFavorite = { item -> BrowserServices.favoritesStore.isFavorite(item) },
            videoDurationProvider = { item ->
                item.playbackTarget?.let { BrowserServices.videoDurationCache.get(it) }
            },
            enablePreviewCycling = uiMode == BrowserUiMode.TV,
        )
        BrowserServices.folderCountLoader.addListener(folderCountListener)
        BrowserServices.videoDurationCache.addListener(videoDurationListener)
        views.contentRecycler.adapter = itemAdapter

        if (uiMode == BrowserUiMode.TV) {
            setupTvChrome(tvBinding!!)
        } else {
            setupPhoneChrome(phoneBinding!!)
        }

        applyLayoutMode(BrowserServices.browserPrefs.getLayoutMode())

        views.layoutToggleBtn.setOnClickListener {
            val next = if (BrowserServices.browserPrefs.getLayoutMode() == LayoutMode.GRID) {
                LayoutMode.LIST
            } else {
                LayoutMode.GRID
            }
            BrowserServices.browserPrefs.setLayoutMode(next)
            applyLayoutMode(next)
        }
        views.sortBtn.setOnClickListener { showSortDialog() }
        views.emptyRetryBtn.setOnClickListener {
            pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
            refreshCurrentLocation(clearThumbCache = false)
        }
        views.emptyRetryBtn.setOnLongClickListener {
            pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
            refreshCurrentLocation(clearThumbCache = true)
            true
        }

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (searchActive) {
                    closeSearch()
                } else if (breadcrumb.size > 1) {
                    navigateToCrumb(breadcrumb.lastIndex - 1)
                }
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        loadCurrentLocation(forceRefresh = false)
    }

    private fun setupTvChrome(tb: FragmentRemoteBrowserBinding) {
        views.contentRecycler.onExitToRightBar = { focusRightBar() }
        views.contentRecycler.onExitToBreadcrumbs = { focusBreadcrumbBar() }
        views.contentRecycler.onFastScrollStep = { pos, total, accelerated ->
            if (accelerated && pos in displayedItems.indices) {
                showFastScrollHud(pos, total)
            }
        }
        views.contentRecycler.onFastScrollEnd = { scheduleHideFastScrollHud() }

        tb.refreshBtn.setOnClickListener {
            pendingFocusMode = PendingFocusMode.KEEP_CURRENT
            refreshCurrentLocation(clearThumbCache = false)
        }
        tb.refreshBtn.setOnLongClickListener {
            pendingFocusMode = PendingFocusMode.KEEP_CURRENT
            refreshCurrentLocation(clearThumbCache = true)
            true
        }
        tb.openUrlBtn.setOnClickListener { showOpenUrlDialog() }
        tb.settingsBtn.setOnClickListener {
            startActivity(Intent(requireContext(), PreferenceActivity::class.java))
        }
        tb.emptyRetryBtn.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    focusRightBar()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> focusBreadcrumbBar()
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }

        wireRightRailFocus(emptyList())
        bindRightRailTooltips()
        tb.fastJumpContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val minSlotPx = dpToPx(22).coerceAtLeast(1)
            val maxSlots = ((bottom - top).coerceAtLeast(0)) / minSlotPx
            if (maxSlots != lastFastJumpMaxSlots) {
                lastFastJumpMaxSlots = maxSlots
                rebuildFastJumpRail()
            }
        }
    }

    private fun setupPhoneChrome(pb: FragmentRemoteBrowserPhoneBinding) {
        val tooltipButtons = listOf(
            pb.upBtn,
            pb.searchBtn,
            pb.sortBtn,
            pb.layoutToggleBtn,
            pb.overflowBtn,
            pb.searchCloseBtn,
            pb.searchClearBtn,
        )
        for (btn in tooltipButtons) {
            TooltipCompat.setTooltipText(btn, btn.contentDescription)
        }
        TooltipCompat.setTooltipText(pb.searchRecurseToggle, getString(R.string.browser_search_subfolders))

        pb.upBtn.setOnClickListener {
            if (breadcrumb.size > 1) {
                navigateToCrumb(breadcrumb.lastIndex - 1)
            }
        }
        pb.sortIndicatorView.setOnClickListener { showSortDialog() }
        pb.searchBtn.setOnClickListener { openSearch() }
        pb.overflowBtn.setOnClickListener { showPhoneOverflowMenu(it) }

        pb.searchCloseBtn.setOnClickListener { closeSearch() }
        pb.searchClearBtn.setOnClickListener {
            pb.searchInput.setText("")
            pb.searchInput.requestFocus()
        }
        pb.searchInput.doAfterTextChanged { editable ->
            val next = editable?.toString().orEmpty()
            pb.searchClearBtn.isVisible = next.isNotEmpty()
            if (next != searchQuery) {
                searchQuery = next
                if (searchActive) {
                    pendingScrollToTopOnSearch = true
                    refreshDisplayedSort()
                }
            }
        }
        pb.searchRecurseToggle.isSelected = false
        pb.searchRecurseToggle.setOnClickListener {
            searchRecurse = !searchRecurse
            pb.searchRecurseToggle.isSelected = searchRecurse
            pendingScrollToTopOnSearch = true
            if (searchRecurse) {
                startRecursiveScanIfNeeded()
            } else {
                recursiveScanJob?.cancel()
                recursiveScanInProgress = false
                refreshDisplayedSort()
            }
        }

        pb.phoneFastJumpRail.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val minSlotPx = dpToPx(18).coerceAtLeast(1)
            val maxSlots = ((bottom - top).coerceAtLeast(0)) / minSlotPx
            if (maxSlots != lastFastJumpMaxSlots) {
                lastFastJumpMaxSlots = maxSlots
                rebuildFastJumpRail()
            }
        }
        pb.phoneFastJumpRail.setOnTouchListener { v, event ->
            val entries = phoneFastJumpEntries
            if (entries.isEmpty() || v.height <= 0) return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val fraction = (event.y / v.height.toFloat()).coerceIn(0f, 0.9999f)
                    val idx = (fraction * entries.size).toInt().coerceIn(0, entries.lastIndex)
                    val entry = entries[idx]
                    lastFocusedContentPos = entry.targetIndex
                    views.contentRecycler.scrollToPositionAligned(entry.targetIndex)
                    showFastScrollHud(entry.targetIndex, displayedItems.size)
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    scheduleHideFastScrollHud()
                    v.performClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun showPhoneOverflowMenu(anchor: View) {
        val popup = PopupMenu(requireContext(), anchor)
        popup.menu.add(0, MENU_REFRESH, 0, R.string.browser_refresh)
        popup.menu.add(0, MENU_REFRESH_THUMBS, 1, R.string.browser_refresh_with_thumbs)
        popup.menu.add(0, MENU_OPEN_URL, 2, R.string.action_open_url)
        popup.menu.add(0, MENU_SETTINGS, 3, R.string.action_settings)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                MENU_REFRESH -> {
                    pendingFocusMode = PendingFocusMode.KEEP_CURRENT
                    refreshCurrentLocation(clearThumbCache = false)
                    true
                }
                MENU_REFRESH_THUMBS -> {
                    pendingFocusMode = PendingFocusMode.KEEP_CURRENT
                    refreshCurrentLocation(clearThumbCache = true)
                    true
                }
                MENU_OPEN_URL -> {
                    showOpenUrlDialog()
                    true
                }
                MENU_SETTINGS -> {
                    startActivity(Intent(requireContext(), PreferenceActivity::class.java))
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun openSearch() {
        val pb = phoneBinding ?: return
        if (searchActive) return
        searchActive = true
        searchQuery = ""
        searchRecurse = false
        pb.searchRecurseToggle.isSelected = false
        pb.searchInput.setText("")
        pb.searchClearBtn.isVisible = false
        pb.phoneToolbar.isVisible = false
        pb.breadcrumbStrip.isVisible = false
        pb.searchBar.isVisible = true
        pb.searchStatusBar.isVisible = true
        updateBackCallbackEnabled()
        refreshDisplayedSort()

        pb.searchInput.requestFocus()
        pb.searchInput.post {
            if (!isAdded) return@post
            val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(pb.searchInput, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun closeSearch() {
        val pb = phoneBinding ?: return
        if (!searchActive) return
        searchActive = false
        searchQuery = ""
        searchRecurse = false
        recursiveScanJob?.cancel()
        recursiveScanInProgress = false
        pb.searchRecurseToggle.isSelected = false
        pb.searchInput.setText("")
        pb.searchBar.isVisible = false
        pb.searchStatusBar.isVisible = false
        pb.phoneToolbar.isVisible = true
        pb.breadcrumbStrip.isVisible = true
        hideSoftKeyboard(pb.searchInput)
        updateBackCallbackEnabled()
        refreshDisplayedSort()
    }

    private fun hideSoftKeyboard(target: View) {
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(target.windowToken, 0)
    }

    private fun startRecursiveScanIfNeeded() {
        val loc = currentLocation()
        if (recursiveScanLocationKey == loc.pathKey && recursiveEntries.isNotEmpty() && !recursiveScanInProgress) {
            refreshDisplayedSort()
            return
        }
        recursiveScanJob?.cancel()
        recursiveScanLocationKey = loc.pathKey
        recursiveEntries = rawItems.map { SearchableEntry(it) }
        recursiveScanTruncated = false
        recursiveScanInProgress = true
        refreshDisplayedSort()

        recursiveScanJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                BrowserServices.directorySearchEngine.scanSubtree(loc, rawItems).collect { snapshot ->
                    if (!isAdded || loc.pathKey != currentLocation().pathKey) return@collect
                    recursiveEntries = snapshot.entries
                    recursiveScanInProgress = snapshot.inProgress
                    recursiveScanTruncated = snapshot.truncated
                    if (searchActive && searchRecurse) {
                        refreshDisplayedSort()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } finally {
                if (isAdded && loc.pathKey == currentLocation().pathKey) {
                    recursiveScanInProgress = false
                    if (searchActive && searchRecurse) {
                        refreshDisplayedSort()
                    }
                }
            }
        }
    }

    private fun clearRecursiveScanCache() {
        recursiveScanJob?.cancel()
        recursiveScanLocationKey = null
        recursiveEntries = emptyList()
        recursiveScanInProgress = false
        recursiveScanTruncated = false
        searchEntryAncestorsByItemId.clear()
    }

    private fun updateBackCallbackEnabled() {
        if (::backCallback.isInitialized) {
            backCallback.isEnabled = searchActive || breadcrumb.size > 1
        }
    }

    override fun onResume() {
        super.onResume()
        val resolvedMode = BrowserUiModeResolver.resolve(requireContext())
        if (resolvedMode != uiMode) {
            requireActivity().recreate()
            return
        }
        refreshDisplayedSort()
        itemAdapter.requestVisibleFolderCounts(views.contentRecycler)
    }

    override fun onPause() {
        BrowserServices.thumbnailPrefetcher.cancelPending()
        BrowserServices.folderCountLoader.cancelPending()
        BrowserServices.videoPreviewLoader.cancelPending()
        super.onPause()
    }

    override fun onDestroyView() {
        BrowserServices.folderCountLoader.removeListener(folderCountListener)
        BrowserServices.videoDurationCache.removeListener(videoDurationListener)
        BrowserServices.thumbnailPrefetcher.cancelPending()
        BrowserServices.thumbnailPrefetcher.setFolderLoadActive(false)
        BrowserServices.folderCountLoader.cancelPending()
        BrowserServices.folderCountLoader.setFolderLoadActive(false)
        BrowserServices.videoPreviewLoader.cancelPending()
        BrowserServices.videoPreviewLoader.setFolderLoadActive(false)
        recursiveScanJob?.cancel()
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.contentRecycler.clearHoldState()
        tvBinding = null
        phoneBinding = null
        super.onDestroyView()
    }

    private fun setFolderLoadActive(active: Boolean) {
        BrowserServices.thumbnailPrefetcher.setFolderLoadActive(active)
        BrowserServices.folderCountLoader.setFolderLoadActive(active)
        BrowserServices.videoPreviewLoader.setFolderLoadActive(active)
    }

    private fun applyLayoutMode(mode: LayoutMode) {
        itemAdapter.layoutMode = mode
        views.layoutToggleBtn.setImageResource(
            if (mode == LayoutMode.GRID) R.drawable.ic_view_list_24 else R.drawable.ic_view_grid_24,
        )
        val desc = getString(
            if (mode == LayoutMode.GRID) R.string.browser_switch_to_list else R.string.browser_switch_to_grid,
        )
        views.layoutToggleBtn.contentDescription = desc
        TooltipCompat.setTooltipText(views.layoutToggleBtn, desc)
        if (uiMode == BrowserUiMode.TV && views.layoutToggleBtn.hasFocus()) {
            showRailTooltip(views.layoutToggleBtn)
        }
        views.contentRecycler.layoutManager = if (mode == LayoutMode.GRID) {
            val widthDp = resources.configuration.screenWidthDp
            val spans = if (uiMode == BrowserUiMode.TV) {
                max(2, (widthDp - 64) / 170)
            } else {
                max(2, widthDp / 160)
            }
            GridLayoutManager(requireContext(), spans)
        } else {
            LinearLayoutManager(requireContext())
        }
    }

    private fun currentLocation(): BrowseLocation = breadcrumb.last()

    private fun currentDisplayPath(): String = breadcrumb.joinToString(" / ") { it.label }

    private fun navigateToCrumb(index: Int) {
        if (index < 0 || index >= breadcrumb.size) return
        if (searchActive) {
            closeSearch()
        }
        val wasBreadcrumbFocused = uiMode == BrowserUiMode.TV && views.breadcrumbRecycler.hasFocus()
        views.contentRecycler.clearHoldState()
        pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
        while (breadcrumb.size - 1 > index) {
            breadcrumb.removeAt(breadcrumb.lastIndex)
        }
        loadCurrentLocation(forceRefresh = false)
        if (wasBreadcrumbFocused) {
            focusBreadcrumbBar()
        }
    }

    private fun refreshCurrentLocation(clearThumbCache: Boolean = false) {
        val loc = currentLocation()
        val cachedItems = if (loc is BrowseLocation.Root) null else BrowserServices.directoryCache.getFolder(loc.pathKey)
        if (loc is BrowseLocation.Root) {
            BrowserServices.directoryCache.invalidateServers()
        } else {
            BrowserServices.directoryCache.invalidateSubtree(loc.pathKey)
        }
        BrowserServices.folderCountLoader.invalidateRelated(loc.pathKey)
        clearRecursiveScanCache()
        if (clearThumbCache) {
            val folderItems = rawItems + cachedItems.orEmpty()
            val refs = folderItems.flatMap { it.allThumbnailRefs() }.distinct()
            BrowserServices.thumbnailLoader.invalidateRefs(refs)
            BrowserServices.videoDurationCache.removeTargets(folderItems.mapNotNull { it.playbackTarget })
            Toast.makeText(requireContext(), R.string.browser_refresh_thumbs_cleared, Toast.LENGTH_SHORT).show()
        }
        loadCurrentLocation(forceRefresh = true)
    }

    private fun loadCurrentLocation(forceRefresh: Boolean) {
        activeLoadJob?.cancel()
        clearRecursiveScanCache()
        BrowserServices.thumbnailLoader.cancelPending()
        BrowserServices.thumbnailPrefetcher.cancelPending()
        BrowserServices.folderCountLoader.cancelPending()
        BrowserServices.videoPreviewLoader.cancelPending()
        views.contentRecycler.clearHoldState()
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.fastScrollHud.isVisible = false
        updateBackCallbackEnabled()
        breadcrumbAdapter.submitList(breadcrumb)
        views.breadcrumbRecycler.scrollToPosition(breadcrumb.lastIndex)
        phoneBinding?.let { pb ->
            pb.upBtn.isVisible = breadcrumb.size > 1
            pb.toolbarTitle.text = currentLocation().label
        }

        val loc = currentLocation()
        if (loc is BrowseLocation.Root) {
            loadRootServers(forceRefresh)
            return
        }

        if (!forceRefresh) {
            val cached = BrowserServices.directoryCache.getFolder(loc.pathKey)
            if (cached != null) {
                folderLoadGeneration++
                setFolderLoadActive(false)
                views.progressBar.isVisible = false
                rawItems = cached
                refreshDisplayedSort()
                return
            }
        }

        views.progressBar.isVisible = true
        views.emptyState.isVisible = false
        rawItems = emptyList()
        displayedItems = emptyList()
        itemAdapter.submitList(emptyList())
        rebuildFastJumpRail()
        val loadGen = ++folderLoadGeneration
        setFolderLoadActive(true)
        activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                loadFolderFromNetwork(loc, explicitCreds = null, isRetryAfterPrompt = false, loadGen = loadGen)
            } finally {
                if (folderLoadGeneration == loadGen) {
                    setFolderLoadActive(false)
                }
            }
        }
    }

    private fun loadRootServers(forceRefresh: Boolean) {
        val localRoots = BrowserServices.localFileClient.discoverRoots(requireContext())
        if (!forceRefresh) {
            val cached = BrowserServices.directoryCache.getServers()
            if (cached != null) {
                folderLoadGeneration++
                setFolderLoadActive(false)
                views.progressBar.isVisible = false
                rawItems = localRoots + cached.map(::serverToBrowseItem)
                refreshDisplayedSort()
                return
            }
        }

        views.progressBar.isVisible = true
        views.emptyState.isVisible = false
        rawItems = localRoots
        refreshDisplayedSort()

        val discovery = BrowserServices.createDiscoveryManager(requireContext())
        val loadGen = ++folderLoadGeneration
        setFolderLoadActive(true)
        activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            var latestServers: List<RemoteServer> = emptyList()
            try {
                discovery.discover().collect { snapshot ->
                    if (!isAdded || folderLoadGeneration != loadGen || currentLocation() !is BrowseLocation.Root) {
                        return@collect
                    }
                    latestServers = snapshot
                    rawItems = localRoots + snapshot.map(::serverToBrowseItem)
                    refreshDisplayedSort()
                }
                BrowserServices.directoryCache.putServers(latestServers)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isAdded && folderLoadGeneration == loadGen && currentLocation() is BrowseLocation.Root) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.browser_error_load, t.localizedMessage ?: t.javaClass.simpleName),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                if (isAdded && folderLoadGeneration == loadGen && currentLocation() is BrowseLocation.Root) {
                    views.progressBar.isVisible = false
                    setFolderLoadActive(false)
                    refreshDisplayedSort()
                }
            }
        }
    }

    private fun requestLocalStoragePermission(loc: BrowseLocation.LocalFolder) {
        pendingPermissionLocation = loc
        if (LocalStoragePermissions.usesAllFilesAccess()) {
            allFilesPermissionLauncher.launch(LocalStoragePermissions.buildAllFilesAccessIntent(requireContext()))
        } else {
            storagePermissionLauncher.launch(LocalStoragePermissions.runtimePermissionsToRequest())
        }
    }

    private fun onLocalStoragePermissionResult() {
        val pending = pendingPermissionLocation
        pendingPermissionLocation = null
        if (!isAdded || pending == null) return
        if (LocalStoragePermissions.hasPermission(requireContext())) {
            if (currentLocation() == pending) {
                loadCurrentLocation(forceRefresh = true)
            }
        } else {
            Toast.makeText(requireContext(), R.string.browser_storage_permission_denied, Toast.LENGTH_LONG).show()
            if (breadcrumb.size > 1 && currentLocation() == pending) {
                navigateToCrumb(breadcrumb.lastIndex - 1)
            }
        }
    }

    private suspend fun loadFolderFromNetwork(
        loc: BrowseLocation,
        explicitCreds: SmbCredentials?,
        isRetryAfterPrompt: Boolean,
        loadGen: Long,
    ) {
        try {
            val items = when (loc) {
                is BrowseLocation.LocalFolder -> {
                    if (!LocalStoragePermissions.hasPermission(requireContext())) {
                        if (isAdded && folderLoadGeneration == loadGen && currentLocation() == loc) {
                            views.progressBar.isVisible = false
                            requestLocalStoragePermission(loc)
                        }
                        return
                    }
                    BrowserServices.localFileClient.listDirectory(loc)
                }
                is BrowseLocation.UpnpFolder -> BrowserServices.upnpClient.browse(loc)
                is BrowseLocation.SmbServer -> {
                    val creds = explicitCreds ?: BrowserServices.smbCredentialStore.get(loc.server)
                    if (creds == null) {
                        if (isAdded && folderLoadGeneration == loadGen && currentLocation() == loc) {
                            views.progressBar.isVisible = false
                            promptSmbCredentials(loc, previousCreds = null, authFailed = false)
                        }
                        return
                    }
                    val shares = BrowserServices.smbClient.listShares(loc.server, creds)
                    if (explicitCreds != null || isRetryAfterPrompt) {
                        BrowserServices.smbCredentialStore.save(loc.server, creds)
                    }
                    shares
                }
                is BrowseLocation.SmbFolder -> {
                    val creds = explicitCreds ?: BrowserServices.smbCredentialStore.get(loc.server)
                    if (creds == null) {
                        if (isAdded && folderLoadGeneration == loadGen && currentLocation() == loc) {
                            views.progressBar.isVisible = false
                            promptSmbCredentials(loc, previousCreds = null, authFailed = false)
                        }
                        return
                    }
                    val entries = BrowserServices.smbClient.listDirectory(loc, creds)
                    if (explicitCreds != null || isRetryAfterPrompt) {
                        BrowserServices.smbCredentialStore.save(loc.server, creds)
                    }
                    entries
                }
                BrowseLocation.Root -> emptyList()
            }

            BrowserServices.directoryCache.putFolder(loc.pathKey, items)
            if (!isAdded || folderLoadGeneration != loadGen || currentLocation() != loc) return
            rawItems = items
            views.progressBar.isVisible = false
            refreshDisplayedSort()
        } catch (ce: CancellationException) {
            throw ce
        } catch (auth: SmbAuthException) {
            if (!isAdded || folderLoadGeneration != loadGen || currentLocation() != loc) return
            views.progressBar.isVisible = false
            val server = smbServerOf(loc) ?: return
            val failedCreds = explicitCreds ?: BrowserServices.smbCredentialStore.get(server)
            promptSmbCredentials(loc, previousCreds = failedCreds, authFailed = true)
        } catch (t: Throwable) {
            if (!isAdded || folderLoadGeneration != loadGen || currentLocation() != loc) return
            views.progressBar.isVisible = false
            rawItems = emptyList()
            refreshDisplayedSort()
            Toast.makeText(
                requireContext(),
                getString(R.string.browser_error_load, t.localizedMessage ?: t.javaClass.simpleName),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun promptSmbCredentials(
        loc: BrowseLocation,
        previousCreds: SmbCredentials?,
        authFailed: Boolean,
    ) {
        val server = smbServerOf(loc) ?: return
        val dlgBinding = DialogSmbAuthBinding.inflate(LayoutInflater.from(requireContext()))

        if (authFailed) {
            dlgBinding.authErrorText.isVisible = true
            dlgBinding.authErrorText.setText(R.string.smb_auth_failed)
        }
        if (previousCreds != null) {
            dlgBinding.guestCheckbox.isChecked = previousCreds.isGuest
            dlgBinding.usernameInput.setText(previousCreds.username)
            dlgBinding.domainInput.setText(previousCreds.domain)
        }

        fun updateGuestFields(isGuest: Boolean) {
            dlgBinding.usernameInput.isEnabled = !isGuest
            dlgBinding.passwordInput.isEnabled = !isGuest
            dlgBinding.domainInput.isEnabled = !isGuest
        }
        updateGuestFields(dlgBinding.guestCheckbox.isChecked)
        dlgBinding.guestCheckbox.setOnCheckedChangeListener { _, checked -> updateGuestFields(checked) }

        AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.smb_auth_title, server.name))
            .setView(dlgBinding.root)
            .setPositiveButton(R.string.dialog_ok) { _, _ ->
                val creds = if (dlgBinding.guestCheckbox.isChecked) {
                    SmbCredentials.GUEST
                } else {
                    SmbCredentials(
                        username = dlgBinding.usernameInput.text.toString().trim(),
                        password = dlgBinding.passwordInput.text.toString(),
                        domain = dlgBinding.domainInput.text.toString().trim(),
                        isGuest = false,
                    )
                }
                views.progressBar.isVisible = true
                val loadGen = ++folderLoadGeneration
                setFolderLoadActive(true)
                activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        loadFolderFromNetwork(loc, explicitCreds = creds, isRetryAfterPrompt = true, loadGen = loadGen)
                    } finally {
                        if (folderLoadGeneration == loadGen) {
                            setFolderLoadActive(false)
                        }
                    }
                }
            }
            .setNegativeButton(R.string.dialog_cancel) { dialog, _ ->
                dialog.cancel()
            }
            .setOnCancelListener {
                if (breadcrumb.size > 1 && currentLocation() == loc && BrowserServices.directoryCache.getFolder(loc.pathKey) == null) {
                    navigateToCrumb(breadcrumb.lastIndex - 1)
                }
            }
            .show()
    }

    private fun onBrowseItemClicked(item: BrowseItem) {
        val child = item.childLocation
        if (child != null) {
            val searchAncestors = searchEntryAncestorsByItemId[item.id].orEmpty()
            val ancestors = if (searchAncestors.isNotEmpty()) {
                searchAncestors
            } else if (currentLocation() is BrowseLocation.Root && FavoritesStore.isFavoritable(item)) {
                BrowserServices.favoritesStore.ancestorTrailFor(item)
            } else {
                emptyList()
            }
            if (searchActive) {
                closeSearch()
            }
            savedFocusItemIdByPath[currentLocation().pathKey] = item.id
            views.contentRecycler.clearHoldState()
            pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
            for (ancestor in ancestors) {
                if (breadcrumb.lastOrNull()?.pathKey != ancestor.pathKey && ancestor.pathKey != child.pathKey) {
                    breadcrumb += ancestor
                }
            }
            if (breadcrumb.lastOrNull()?.pathKey != child.pathKey) {
                breadcrumb += child
            }
            loadCurrentLocation(forceRefresh = false)
            return
        }

        val target = item.playbackTarget ?: return
        when (target) {
            is PlaybackTarget.DirectUrl -> launchPlayer(target.url, target.title, emptyList())
            is PlaybackTarget.LocalFile -> {
                val intent = Intent(requireContext(), MPVActivity::class.java).apply {
                    putExtra("filepath", target.path)
                    putExtra("title", target.title)
                    if (target.subtitlePaths.isNotEmpty()) {
                        putExtra("subs", target.subtitlePaths.map { Uri.fromFile(File(it)) }.toTypedArray())
                    }
                }
                playerLauncher.launch(intent)
            }
            is PlaybackTarget.SmbFile -> {
                val creds = BrowserServices.smbCredentialStore.get(target.server) ?: SmbCredentials.GUEST
                val streamUrl = BrowserServices.smbHttpProxy.register(target, creds)
                val subUris = target.subtitlePaths.map { subPath ->
                    Uri.parse(
                        BrowserServices.smbHttpProxy.registerPath(
                            target.server,
                            target.share,
                            subPath,
                            0L,
                            creds,
                        ),
                    )
                }
                launchPlayer(streamUrl, target.title, subUris)
            }
        }
    }

    private fun launchPlayer(url: String, title: String, subtitleUris: List<Uri>) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            setClass(requireContext(), MPVActivity::class.java)
            putExtra("title", title)
            if (subtitleUris.isNotEmpty()) {
                putExtra("subs", subtitleUris.toTypedArray())
            }
        }
        playerLauncher.launch(intent)
    }

    private fun refreshDisplayedSort() {
        if (!isAdded) return
        val resolved = BrowserServices.folderSortStore.resolveSort(breadcrumb)
        currentSortSpec = resolved.spec

        val sortLabel = formatSortSpec(resolved.spec)
        views.sortIndicatorView.text = if (resolved.inherited) {
            getString(R.string.browser_sort_inherited, sortLabel)
        } else {
            sortLabel
        }

        searchEntryAncestorsByItemId.clear()
        val isRoot = currentLocation() is BrowseLocation.Root
        val favoritesAtRoot = if (isRoot) BrowserServices.favoritesStore.listItems() else emptyList()
        val displayList: List<BrowseItem> = if (searchActive) {
            val baseEntries = if (searchRecurse) {
                recursiveEntries
            } else {
                (favoritesAtRoot + BrowseSorter.sort(rawItems, resolved.spec)).map { SearchableEntry(it) }
            }
            val matched = DirectorySearchEngine.filterAndRank(baseEntries, searchQuery)
            matched.map { entry ->
                if (entry.ancestorPath.isNotEmpty()) {
                    searchEntryAncestorsByItemId[entry.item.id] = entry.ancestorPath
                }
                if (entry.relativePath.isNotEmpty()) {
                    entry.item.copy(subtitle = entry.relativePath)
                } else {
                    entry.item
                }
            }
        } else if (isRoot) {
            favoritesAtRoot + BrowseSorter.sort(rawItems, resolved.spec)
        } else {
            BrowseSorter.sort(rawItems, resolved.spec)
        }

        displayedItems = displayList
        updateSearchStatusUi(displayList.size)

        val loading = views.progressBar.isVisible || (searchActive && searchRecurse && recursiveScanInProgress)
        val showEmpty = displayList.isEmpty() && !loading
        views.emptyState.isVisible = showEmpty
        if (showEmpty) {
            views.emptyText.setText(
                when {
                    searchActive -> R.string.browser_empty_search
                    currentLocation() is BrowseLocation.Root -> R.string.browser_empty_servers
                    else -> R.string.browser_empty_folder
                },
            )
            views.emptyRetryBtn.isVisible = !searchActive
        }

        rebuildFastJumpRail()

        if (!loading && displayList.isNotEmpty()) {
            BrowserServices.thumbnailPrefetcher.setFolderItems(displayList)
            BrowserServices.folderCountLoader.setBackgroundLocations(
                displayList.mapNotNull { if (it.kind == ItemKind.FOLDER) it.childLocation else null },
            )
            BrowserServices.videoPreviewLoader.setFolderItems(displayList)
        } else {
            BrowserServices.thumbnailPrefetcher.cancelPending()
            BrowserServices.videoPreviewLoader.cancelPending()
        }

        val locKey = currentLocation().pathKey
        itemAdapter.submitList(displayList) {
            if (!isAdded || locKey != currentLocation().pathKey) return@submitList
            if (pendingScrollToTopOnSearch) {
                pendingScrollToTopOnSearch = false
                if (displayList.isNotEmpty()) {
                    views.contentRecycler.scrollToPosition(0)
                }
            }
            if (uiMode != BrowserUiMode.TV) {
                pendingFocusMode = PendingFocusMode.NONE
                return@submitList
            }
            if (pendingFocusMode == PendingFocusMode.KEEP_CURRENT) {
                if (!views.progressBar.isVisible) {
                    pendingFocusMode = PendingFocusMode.NONE
                }
                return@submitList
            }
            if (pendingFocusMode == PendingFocusMode.FIRST_OR_SAVED) {
                val tb = tvBinding ?: return@submitList
                val userFocusedControls = tb.rightRail.hasFocus() || tb.breadcrumbRecycler.hasFocus()
                if (displayList.isNotEmpty()) {
                    val savedId = savedFocusItemIdByPath[locKey]
                    val targetPos = savedId?.let { id -> displayList.indexOfFirst { it.id == id } }
                        ?.takeIf { it >= 0 }
                        ?: 0
                    lastFocusedContentPos = targetPos
                    if (!userFocusedControls) {
                        views.contentRecycler.scrollToAndFocus(targetPos, alignTop = false)
                    }
                    pendingFocusMode = PendingFocusMode.NONE
                } else if (!views.progressBar.isVisible) {
                    if (!userFocusedControls && views.emptyRetryBtn.isVisible) {
                        views.emptyRetryBtn.requestFocus()
                    }
                    pendingFocusMode = PendingFocusMode.NONE
                }
            }
        }
    }

    private fun updateSearchStatusUi(matchCount: Int) {
        val pb = phoneBinding ?: return
        if (!searchActive) {
            pb.searchStatusBar.isVisible = false
            return
        }
        pb.searchStatusBar.isVisible = true
        pb.searchStatusBar.text = when {
            searchRecurse && recursiveScanInProgress -> getString(R.string.browser_search_scanning, matchCount)
            searchRecurse && recursiveScanTruncated -> getString(R.string.browser_search_results_partial, matchCount)
            else -> getString(R.string.browser_search_results, matchCount)
        }
    }

    private fun focusRightBar(): Boolean {
        val tb = tvBinding ?: return false
        if (!isAdded) return false
        val targetView = when (val target = lastFocusedRailTarget) {
            is RailFocusTarget.Action -> rightRailActionButtons().firstOrNull { it.id == target.viewId } ?: tb.sortBtn
            is RailFocusTarget.FastJump -> fastJumpViewsByLabel[target.label] ?: run {
                lastFocusedRailTarget = RailFocusTarget.Action(R.id.sortBtn)
                tb.sortBtn
            }
        }
        return targetView.requestFocus()
    }

    private fun focusBreadcrumbBar(): Boolean {
        if (!isAdded || breadcrumb.isEmpty()) return false
        val targetIndex = (breadcrumb.lastIndex - 1).coerceAtLeast(0)
        views.breadcrumbRecycler.scrollToPosition(breadcrumb.lastIndex)
        views.breadcrumbRecycler.post {
            if (!isAdded || targetIndex >= breadcrumb.size) return@post
            val holder = views.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
            if (holder is BreadcrumbAdapter.Holder) {
                holder.binding.crumbLabel.requestFocus()
            } else {
                views.breadcrumbRecycler.scrollToPosition(targetIndex)
                views.breadcrumbRecycler.post {
                    if (!isAdded) return@post
                    val deferred = views.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
                    if (deferred is BreadcrumbAdapter.Holder) {
                        deferred.binding.crumbLabel.requestFocus()
                    }
                }
            }
        }
        val immediate = views.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
        if (immediate is BreadcrumbAdapter.Holder && immediate.binding.crumbLabel.isFocusable) {
            return immediate.binding.crumbLabel.requestFocus()
        }
        return true
    }

    private fun focusFileNavigator(): Boolean {
        if (!isAdded) return false
        if (displayedItems.isEmpty()) {
            return views.emptyRetryBtn.isVisible && views.emptyRetryBtn.requestFocus()
        }
        val lm = views.contentRecycler.layoutManager as? LinearLayoutManager
        val target = if (lm != null) {
            val firstVisible = lm.findFirstCompletelyVisibleItemPosition()
                .takeIf { it >= 0 }
                ?: lm.findFirstVisibleItemPosition().coerceAtLeast(0)
            val lastVisible = lm.findLastVisibleItemPosition().coerceAtLeast(firstVisible)
            if (lastFocusedContentPos in firstVisible..lastVisible && lastFocusedContentPos in displayedItems.indices) {
                lastFocusedContentPos
            } else {
                firstVisible.coerceIn(0, displayedItems.lastIndex)
            }
        } else {
            lastFocusedContentPos.coerceIn(0, displayedItems.lastIndex)
        }
        lastFocusedContentPos = target
        views.contentRecycler.scrollToAndFocus(target, alignTop = false)
        return true
    }

    private fun rebuildFastJumpRail() {
        if (!isAdded) return
        if (uiMode == BrowserUiMode.PHONE) {
            rebuildPhoneFastJumpRail()
            return
        }
        val tb = tvBinding ?: return
        val maxSlots = lastFastJumpMaxSlots
        val entries = FastJumpIndex.build(displayedItems, currentSortSpec, maxSlots)
        val hadFastJumpFocus = tb.fastJumpContainer.hasFocus()
        val prevFocusedFastJump = if (hadFastJumpFocus) lastFocusedRailTarget as? RailFocusTarget.FastJump else null
        if (hadFastJumpFocus) {
            tb.sortBtn.requestFocus()
        }
        fastJumpViewsByLabel.clear()
        tb.fastJumpContainer.removeAllViews()
        if (entries.isEmpty()) {
            tb.fastJumpDivider.isVisible = false
            wireRightRailFocus(emptyList())
            return
        }

        tb.fastJumpDivider.isVisible = true
        val minSlotPx = dpToPx(22).coerceAtLeast(1)
        val maxSlotPx = dpToPx(30).coerceAtLeast(minSlotPx)
        val availHeight = tb.fastJumpContainer.height.coerceAtLeast(minSlotPx * entries.size)
        val slotHeightPx = (availHeight / entries.size).coerceIn(minSlotPx, maxSlotPx)

        val createdViews = ArrayList<View>(entries.size)
        val padH = dpToPx(2)
        for (entry in entries) {
            val labelView = TextView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    slotHeightPx,
                )
                setBackgroundResource(R.drawable.bg_fast_jump_item)
                isFocusable = true
                isClickable = true
                gravity = Gravity.CENTER
                text = entry.label
                contentDescription = entry.label
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.WHITE)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(padH, 0, padH, 0)
                setOnFocusChangeListener { _, hasFocus ->
                    if (hasFocus) {
                        lastFocusedRailTarget = RailFocusTarget.FastJump(entry.label)
                    }
                }
                setOnClickListener {
                    lastFocusedContentPos = entry.targetIndex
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

    private fun rebuildPhoneFastJumpRail() {
        val pb = phoneBinding ?: return
        pb.phoneFastJumpRail.removeAllViews()
        val entries = if (searchActive) {
            emptyList()
        } else {
            FastJumpIndex.build(displayedItems, currentSortSpec, lastFastJumpMaxSlots)
        }
        phoneFastJumpEntries = entries
        val showRail = entries.isNotEmpty()
        pb.phoneFastJumpRail.isVisible = showRail
        val basePad = dpToPx(6)
        val endPad = if (showRail) dpToPx(28) else basePad
        views.contentRecycler.setPadding(basePad, basePad, endPad, basePad)
        if (!showRail) return

        for (entry in entries) {
            val labelView = TextView(requireContext()).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                )
                gravity = Gravity.CENTER
                text = entry.label
                textSize = 9f
                setTypeface(null, Typeface.BOLD)
                setTextColor(0xCCFFFFFF.toInt())
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            pb.phoneFastJumpRail.addView(labelView)
        }
    }

    private fun rightRailActionButtons(): List<View> {
        val tb = tvBinding ?: return emptyList()
        return listOf(
            tb.sortBtn,
            tb.refreshBtn,
            tb.layoutToggleBtn,
            tb.openUrlBtn,
            tb.settingsBtn,
        )
    }

    private fun bindRightRailTooltips() {
        for (btn in rightRailActionButtons()) {
            TooltipCompat.setTooltipText(btn, btn.contentDescription)
            btn.setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    lastFocusedRailTarget = RailFocusTarget.Action(v.id)
                    showRailTooltip(v)
                } else {
                    hideRailTooltipIfUnfocused()
                }
            }
        }
    }

    private fun showRailTooltip(anchor: View) {
        val tb = tvBinding ?: return
        if (!isAdded) return
        val label = anchor.contentDescription?.takeIf { it.isNotBlank() } ?: return
        tb.railTooltip.text = label
        tb.railTooltip.isVisible = true
        if (anchor.height == 0) {
            anchor.post {
                if (isAdded && anchor.hasFocus()) {
                    showRailTooltip(anchor)
                }
            }
            return
        }
        val tipHeight = tb.railTooltip.height.takeIf { it > 0 } ?: run {
            tb.railTooltip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            tb.railTooltip.measuredHeight
        }
        tb.railTooltip.translationY =
            (anchor.top + anchor.height / 2f - tipHeight / 2f).coerceAtLeast(dpToPx(4).toFloat())
    }

    private fun hideRailTooltipIfUnfocused() {
        val tb = tvBinding ?: return
        if (isAdded && rightRailActionButtons().none { it.hasFocus() }) {
            tb.railTooltip.isVisible = false
        }
    }

    private fun wireRightRailFocus(fastJumpViews: List<View>) {
        val allViews = rightRailActionButtons() + fastJumpViews

        allViews.forEachIndexed { index, view ->
            view.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        focusFileNavigator()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> true
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        if (index == 0) {
                            focusBreadcrumbBar()
                        } else {
                            allViews[index - 1].requestFocus()
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (index < allViews.lastIndex) {
                            allViews[index + 1].requestFocus()
                        }
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun showFastScrollHud(pos: Int, total: Int) {
        val item = displayedItems.getOrNull(pos) ?: return
        val bucket = FastJumpIndex.labelForItem(item, currentSortSpec, displayedItems)
        views.fastScrollHud.text = "$bucket · ${pos + 1}/$total"
        views.fastScrollHud.isVisible = true
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.fastScrollHud.postDelayed(hideHudRunnable, 900L)
    }

    private fun scheduleHideFastScrollHud() {
        views.fastScrollHud.removeCallbacks(hideHudRunnable)
        views.fastScrollHud.postDelayed(hideHudRunnable, 700L)
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).roundToInt()

    private fun showSortDialog() {
        val options = listOf(
            SortSpec(SortField.NAME, SortOrder.ASC) to getString(R.string.browser_sort_name_asc),
            SortSpec(SortField.NAME, SortOrder.DESC) to getString(R.string.browser_sort_name_desc),
            SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC) to getString(R.string.browser_sort_date_asc),
            SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC) to getString(R.string.browser_sort_date_desc),
            SortSpec(SortField.SIZE, SortOrder.ASC) to getString(R.string.browser_sort_size_asc),
            SortSpec(SortField.SIZE, SortOrder.DESC) to getString(R.string.browser_sort_size_desc),
        )
        val current = BrowserServices.folderSortStore.resolveSort(breadcrumb).spec
        val checkedIdx = options.indexOfFirst { it.first == current }.coerceAtLeast(0)
        val labels = options.map { it.second }.toTypedArray()

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.browser_sort)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, idx ->
                val chosen = options[idx].first
                BrowserServices.folderSortStore.setSort(currentLocation(), currentDisplayPath(), chosen)
                refreshDisplayedSort()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .show()
    }

    private fun showOpenUrlDialog() {
        val helper = Utils.OpenUrlDialog(requireContext())
        helper.builder.setPositiveButton(R.string.dialog_ok) { _, _ ->
            val intent = Intent(requireContext(), MPVActivity::class.java).apply {
                putExtra("filepath", helper.text)
            }
            playerLauncher.launch(intent)
        }
        helper.builder.setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
        helper.create().show()
    }

    private fun toggleFavorite(item: BrowseItem, showToast: Boolean): Boolean {
        val ancestorTrail = if (currentLocation() is BrowseLocation.Root) {
            emptyList()
        } else {
            breadcrumb.drop(1) + searchEntryAncestorsByItemId[item.id].orEmpty()
        }
        val nowFavorited = BrowserServices.favoritesStore.toggle(item, ancestorTrail)
        if (showToast) {
            Toast.makeText(
                requireContext(),
                if (nowFavorited) R.string.browser_favorite_added else R.string.browser_favorite_removed,
                Toast.LENGTH_SHORT,
            ).show()
        }
        if (currentLocation() is BrowseLocation.Root) {
            pendingFocusMode = PendingFocusMode.KEEP_CURRENT
            refreshDisplayedSort()
        } else {
            itemAdapter.notifyFavoriteUpdated(FavoritesStore.keyOf(item))
        }
        return nowFavorited
    }

    private fun showFilePreviewModal(item: BrowseItem) {
        val ctx = requireContext()
        val dlgBinding = DialogFilePreviewBinding.inflate(LayoutInflater.from(ctx))
        dlgBinding.previewTitleView.text = item.name
        dlgBinding.previewPlaceholderIcon.setImageResource(
            when (item.kind) {
                ItemKind.FOLDER -> R.drawable.ic_folder_white_48dp
                ItemKind.AUDIO -> R.drawable.ic_music_note_24
                else -> R.drawable.ic_movie_24
            },
        )

        fun updateFavoriteButton(isFav: Boolean) {
            dlgBinding.previewFavoriteBtn.setImageResource(
                if (isFav) R.drawable.ic_star_filled_24 else R.drawable.ic_star_outline_24,
            )
            val desc = getString(if (isFav) R.string.browser_favorite_remove else R.string.browser_favorite_add)
            dlgBinding.previewFavoriteBtn.contentDescription = desc
            TooltipCompat.setTooltipText(dlgBinding.previewFavoriteBtn, desc)
        }
        updateFavoriteButton(BrowserServices.favoritesStore.isFavorite(item))
        dlgBinding.previewFavoriteBtn.setOnClickListener {
            val nowFav = toggleFavorite(item, showToast = false)
            updateFavoriteButton(nowFav)
        }

        val metaLines = mutableListOf<String>()
        item.subtitle?.takeIf { it.isNotBlank() }?.let { metaLines += it }
        val details = mutableListOf<String>()
        if (item.kind == ItemKind.FOLDER) {
            item.childLocation?.pathKey?.let { key ->
                BrowserServices.folderCountLoader.getCached(key)?.let { count ->
                    details += FolderCountFormatter.format(count)
                }
            }
        }
        if (!item.isContainer) {
            item.playbackTarget?.let { BrowserServices.videoDurationCache.get(it) }?.takeIf { it > 0 }?.let { dur ->
                details += VideoDurationCache.formatDuration(dur)
            }
        }
        if (!item.isContainer && item.sizeBytes > 0L) {
            details += Formatter.formatShortFileSize(ctx, item.sizeBytes)
        }
        if (item.lastModifiedMs > 0L) {
            val fmt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            details += fmt.format(Date(item.lastModifiedMs))
        }
        if (details.isNotEmpty()) {
            metaLines += details.joinToString(" · ")
        }
        val subCount = when (val t = item.playbackTarget) {
            is PlaybackTarget.SmbFile -> t.subtitlePaths.size
            is PlaybackTarget.LocalFile -> t.subtitlePaths.size
            else -> 0
        }
        if (subCount > 0) {
            metaLines += "$subCount subtitle(s)"
        }
        dlgBinding.previewMetaView.text = metaLines.joinToString("\n")
        dlgBinding.previewMetaView.isVisible = metaLines.isNotEmpty()

        val thumbLoader = BrowserServices.thumbnailLoader
        thumbLoader.load(
            imageView = dlgBinding.previewThumbView,
            placeholder = dlgBinding.previewPlaceholderIcon,
            ref = item.thumbnail,
            targetWidth = 640,
            targetHeight = 360,
            fallbackVideoRef = item.fallbackVideoThumbnail(),
        )

        fun collectAvailableFrames(): List<ThumbnailRef> {
            val out = ArrayList<ThumbnailRef>(6)
            val seen = HashSet<String>(6)
            item.thumbnail?.let { primary ->
                if (thumbLoader.isCachedOnDisk(primary) && seen.add(thumbLoader.cacheKey(primary))) {
                    out += primary
                }
            }
            for (frame in item.previewVideoThumbnails()) {
                if (thumbLoader.isCachedOnDisk(frame) && seen.add(thumbLoader.cacheKey(frame))) {
                    out += frame
                }
            }
            return out
        }

        val cancelFlag = AtomicBoolean(false)
        var cycleIndex = 0
        var previewJob: Job? = null

        fun showFrame(frames: List<ThumbnailRef>, idx: Int) {
            if (frames.isEmpty()) return
            val clamped = idx % frames.size
            cycleIndex = clamped
            thumbLoader.loadCachedOnly(
                imageView = dlgBinding.previewThumbView,
                placeholder = dlgBinding.previewPlaceholderIcon,
                ref = frames[clamped],
                targetWidth = 640,
                targetHeight = 360,
            )
            dlgBinding.previewFrameIndicator.text = "${clamped + 1} / ${frames.size}"
            dlgBinding.previewFrameIndicator.isVisible = frames.size > 1
        }

        val previewFrames = item.previewVideoThumbnails()
        if (previewFrames.isNotEmpty()) {
            dlgBinding.previewFrame.setOnClickListener {
                val available = collectAvailableFrames()
                if (available.size > 1) {
                    showFrame(available, cycleIndex + 1)
                }
            }
            previewJob = viewLifecycleOwner.lifecycleScope.launch {
                val genJob = launch(Dispatchers.IO) {
                    for (frame in previewFrames) {
                        if (!isActive || cancelFlag.get()) break
                        thumbLoader.generateVideoFrameToDisk(frame, cancelFlag)
                    }
                }
                delay(600L)
                while (isActive && !cancelFlag.get()) {
                    val available = collectAvailableFrames()
                    if (available.size > 1) {
                        showFrame(available, cycleIndex + 1)
                    } else if (available.size == 1 && !dlgBinding.previewFrameIndicator.isVisible) {
                        showFrame(available, 0)
                    }
                    delay(1_500L)
                }
                genJob.cancel()
            }
        }

        val actionLabel = if (item.isContainer) R.string.browser_preview_open else R.string.browser_preview_play
        dlgBinding.previewActionBtn.setText(actionLabel)
        val dialog = AlertDialog.Builder(ctx)
            .setView(dlgBinding.root)
            .create()
        dlgBinding.previewCloseBtn.setOnClickListener {
            dialog.dismiss()
        }
        dlgBinding.previewActionBtn.setOnClickListener {
            dialog.dismiss()
            onBrowseItemClicked(item)
        }
        dialog.setOnDismissListener {
            cancelFlag.set(true)
            previewJob?.cancel()
            thumbLoader.cancel(dlgBinding.previewThumbView)
        }
        dialog.show()
    }

    private fun formatSortSpec(spec: SortSpec): String = when (spec) {
        SortSpec(SortField.NAME, SortOrder.ASC) -> getString(R.string.browser_sort_name_asc)
        SortSpec(SortField.NAME, SortOrder.DESC) -> getString(R.string.browser_sort_name_desc)
        SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC) -> getString(R.string.browser_sort_date_asc)
        SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC) -> getString(R.string.browser_sort_date_desc)
        SortSpec(SortField.SIZE, SortOrder.ASC) -> getString(R.string.browser_sort_size_asc)
        SortSpec(SortField.SIZE, SortOrder.DESC) -> getString(R.string.browser_sort_size_desc)
        else -> getString(R.string.browser_sort_date_desc)
    }

    private fun serverToBrowseItem(server: RemoteServer): BrowseItem {
        val childLoc = when (server.protocol) {
            Protocol.UPNP -> BrowseLocation.UpnpFolder.serverRoot(server)
            Protocol.SMB -> BrowseLocation.SmbServer(server)
        }
        return BrowseItem(
            id = "${server.id}:${server.host}:${server.port}",
            name = server.name,
            kind = ItemKind.SERVER,
            thumbnail = server.iconUrl?.let { `is`.xyz.mpv.browser.model.ThumbnailRef.HttpUrl(it) },
            childLocation = childLoc,
            subtitle = "${server.protocol.name} · ${server.host}",
        )
    }

    private fun smbServerOf(loc: BrowseLocation): RemoteServer? = when (loc) {
        is BrowseLocation.SmbServer -> loc.server
        is BrowseLocation.SmbFolder -> loc.server
        else -> null
    }

    companion object {
        private const val MENU_REFRESH = 1
        private const val MENU_REFRESH_THUMBS = 2
        private const val MENU_OPEN_URL = 3
        private const val MENU_SETTINGS = 4
    }
}
