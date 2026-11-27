package `is`.xyz.mpv.browser.ui

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import `is`.xyz.mpv.MPVActivity
import `is`.xyz.mpv.R
import `is`.xyz.mpv.Utils
import `is`.xyz.mpv.browser.BrowserServices
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.BrowseSorter
import `is`.xyz.mpv.browser.model.FastJumpIndex
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.prefs.LayoutMode
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.smb.SmbAuthException
import `is`.xyz.mpv.databinding.DialogSmbAuthBinding
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserBinding
import `is`.xyz.mpv.preferences.PreferenceActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.roundToInt

class RemoteBrowserFragment : Fragment(R.layout.fragment_remote_browser) {
    private enum class PendingFocusMode {
        NONE,
        FIRST_OR_SAVED,
        KEEP_CURRENT,
    }

    private sealed class RailFocusTarget {
        data class Action(val viewId: Int) : RailFocusTarget()
        data class FastJump(val label: String) : RailFocusTarget()
    }

    private lateinit var binding: FragmentRemoteBrowserBinding
    private lateinit var breadcrumbAdapter: BreadcrumbAdapter
    private lateinit var itemAdapter: BrowseItemAdapter
    private lateinit var playerLauncher: ActivityResultLauncher<Intent>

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
    private val hideHudRunnable = Runnable { if (isAdded) binding.fastScrollHud.isVisible = false }
    private var folderLoadGeneration: Long = 0L
    private val folderCountListener: (String, FolderCount) -> Unit = { pathKey, _ ->
        if (isAdded) {
            itemAdapter.notifyFolderCountUpdated(pathKey)
        }
    }

    private lateinit var backCallback: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrowserServices.init(requireContext())
        playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            // Re-apply sort/UI cleanly on return from player.
            refreshDisplayedSort()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding = FragmentRemoteBrowserBinding.bind(view)
        Utils.handleInsetsAsPadding(binding.root)

        breadcrumbAdapter = BreadcrumbAdapter(
            onCrumbClick = { idx -> navigateToCrumb(idx) },
            onMoveDownToContent = { focusFileNavigator() },
            onMoveRightToRightBar = { focusRightBar() },
        )
        binding.breadcrumbRecycler.layoutManager =
            LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        binding.breadcrumbRecycler.adapter = breadcrumbAdapter

        itemAdapter = BrowseItemAdapter(
            thumbnailLoader = BrowserServices.thumbnailLoader,
            folderCountLoader = BrowserServices.folderCountLoader,
            onItemClick = { item -> onBrowseItemClicked(item) },
            onItemFocused = { pos, item ->
                lastFocusedContentPos = pos
                savedFocusItemIdByPath[currentLocation().pathKey] = item.id
            },
        )
        BrowserServices.folderCountLoader.addListener(folderCountListener)
        binding.contentRecycler.adapter = itemAdapter
        binding.contentRecycler.onExitToRightBar = { focusRightBar() }
        binding.contentRecycler.onExitToBreadcrumbs = { focusBreadcrumbBar() }
        binding.contentRecycler.onFastScrollStep = { pos, total, accelerated ->
            if (accelerated && pos in displayedItems.indices) {
                showFastScrollHud(pos, total)
            }
        }
        binding.contentRecycler.onFastScrollEnd = { scheduleHideFastScrollHud() }
        applyLayoutMode(BrowserServices.browserPrefs.getLayoutMode())

        binding.layoutToggleBtn.setOnClickListener {
            val next = if (BrowserServices.browserPrefs.getLayoutMode() == LayoutMode.GRID) {
                LayoutMode.LIST
            } else {
                LayoutMode.GRID
            }
            BrowserServices.browserPrefs.setLayoutMode(next)
            applyLayoutMode(next)
        }

        binding.sortBtn.setOnClickListener { showSortDialog() }
        binding.refreshBtn.setOnClickListener {
            pendingFocusMode = PendingFocusMode.KEEP_CURRENT
            refreshCurrentLocation()
        }
        binding.emptyRetryBtn.setOnClickListener {
            pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
            refreshCurrentLocation()
        }
        binding.emptyRetryBtn.setOnKeyListener { _, keyCode, event ->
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
        binding.openUrlBtn.setOnClickListener { showOpenUrlDialog() }
        binding.settingsBtn.setOnClickListener {
            startActivity(Intent(requireContext(), PreferenceActivity::class.java))
        }

        wireRightRailFocus(emptyList())
        bindRightRailTooltips()
        binding.fastJumpContainer.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val minSlotPx = dpToPx(22).coerceAtLeast(1)
            val maxSlots = ((bottom - top).coerceAtLeast(0)) / minSlotPx
            if (maxSlots != lastFastJumpMaxSlots) {
                lastFastJumpMaxSlots = maxSlots
                rebuildFastJumpRail()
            }
        }

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (breadcrumb.size > 1) {
                    navigateToCrumb(breadcrumb.lastIndex - 1)
                }
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)

        loadCurrentLocation(forceRefresh = false)
    }

    override fun onResume() {
        super.onResume()
        refreshDisplayedSort()
        itemAdapter.requestVisibleFolderCounts(binding.contentRecycler)
    }

    override fun onPause() {
        BrowserServices.folderCountLoader.cancelPending()
        super.onPause()
    }

    override fun onDestroyView() {
        BrowserServices.folderCountLoader.removeListener(folderCountListener)
        BrowserServices.folderCountLoader.cancelPending()
        BrowserServices.folderCountLoader.setFolderLoadActive(false)
        binding.fastScrollHud.removeCallbacks(hideHudRunnable)
        binding.contentRecycler.clearHoldState()
        super.onDestroyView()
    }

    private fun applyLayoutMode(mode: LayoutMode) {
        itemAdapter.layoutMode = mode
        binding.layoutToggleBtn.setImageResource(
            if (mode == LayoutMode.GRID) R.drawable.ic_view_list_24 else R.drawable.ic_view_grid_24,
        )
        val desc = getString(
            if (mode == LayoutMode.GRID) R.string.browser_switch_to_list else R.string.browser_switch_to_grid,
        )
        binding.layoutToggleBtn.contentDescription = desc
        TooltipCompat.setTooltipText(binding.layoutToggleBtn, desc)
        if (binding.layoutToggleBtn.hasFocus()) {
            showRailTooltip(binding.layoutToggleBtn)
        }
        binding.contentRecycler.layoutManager = if (mode == LayoutMode.GRID) {
            val widthDp = resources.configuration.screenWidthDp
            val spans = max(2, (widthDp - 64) / 170)
            GridLayoutManager(requireContext(), spans)
        } else {
            LinearLayoutManager(requireContext())
        }
    }

    private fun currentLocation(): BrowseLocation = breadcrumb.last()

    private fun currentDisplayPath(): String = breadcrumb.joinToString(" / ") { it.label }

    private fun navigateToCrumb(index: Int) {
        if (index < 0 || index >= breadcrumb.size) return
        binding.contentRecycler.clearHoldState()
        pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
        while (breadcrumb.size - 1 > index) {
            breadcrumb.removeAt(breadcrumb.lastIndex)
        }
        loadCurrentLocation(forceRefresh = false)
    }

    private fun refreshCurrentLocation() {
        val loc = currentLocation()
        val cachedItems = if (loc is BrowseLocation.Root) null else BrowserServices.directoryCache.getFolder(loc.pathKey)
        if (loc is BrowseLocation.Root) {
            BrowserServices.directoryCache.invalidateServers()
        } else {
            BrowserServices.directoryCache.invalidateSubtree(loc.pathKey)
        }
        BrowserServices.folderCountLoader.invalidateRelated(loc.pathKey)
        val refs = (rawItems + cachedItems.orEmpty()).flatMap { it.allThumbnailRefs() }.distinct()
        BrowserServices.thumbnailLoader.invalidateRefs(refs)
        loadCurrentLocation(forceRefresh = true)
    }

    private fun loadCurrentLocation(forceRefresh: Boolean) {
        activeLoadJob?.cancel()
        BrowserServices.thumbnailLoader.cancelPending()
        BrowserServices.folderCountLoader.cancelPending()
        binding.contentRecycler.clearHoldState()
        binding.fastScrollHud.removeCallbacks(hideHudRunnable)
        binding.fastScrollHud.isVisible = false
        backCallback.isEnabled = breadcrumb.size > 1
        breadcrumbAdapter.submitList(breadcrumb)
        binding.breadcrumbRecycler.scrollToPosition(breadcrumb.lastIndex)

        val loc = currentLocation()
        if (loc is BrowseLocation.Root) {
            loadRootServers(forceRefresh)
            return
        }

        if (!forceRefresh) {
            val cached = BrowserServices.directoryCache.getFolder(loc.pathKey)
            if (cached != null) {
                folderLoadGeneration++
                BrowserServices.folderCountLoader.setFolderLoadActive(false)
                binding.progressBar.isVisible = false
                rawItems = cached
                refreshDisplayedSort()
                return
            }
        }

        binding.progressBar.isVisible = true
        binding.emptyState.isVisible = false
        val loadGen = ++folderLoadGeneration
        BrowserServices.folderCountLoader.setFolderLoadActive(true)
        activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                loadFolderFromNetwork(loc, explicitCreds = null, isRetryAfterPrompt = false)
            } finally {
                if (folderLoadGeneration == loadGen) {
                    BrowserServices.folderCountLoader.setFolderLoadActive(false)
                }
            }
        }
    }

    private fun loadRootServers(forceRefresh: Boolean) {
        if (!forceRefresh) {
            val cached = BrowserServices.directoryCache.getServers()
            if (cached != null) {
                folderLoadGeneration++
                BrowserServices.folderCountLoader.setFolderLoadActive(false)
                binding.progressBar.isVisible = false
                rawItems = cached.map(::serverToBrowseItem)
                refreshDisplayedSort()
                return
            }
        }

        binding.progressBar.isVisible = true
        binding.emptyState.isVisible = false
        rawItems = emptyList()
        refreshDisplayedSort()

        val discovery = BrowserServices.createDiscoveryManager(requireContext())
        val loadGen = ++folderLoadGeneration
        BrowserServices.folderCountLoader.setFolderLoadActive(true)
        activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            var latestServers: List<RemoteServer> = emptyList()
            try {
                discovery.discover().collect { snapshot ->
                    latestServers = snapshot
                    rawItems = snapshot.map(::serverToBrowseItem)
                    refreshDisplayedSort()
                }
                BrowserServices.directoryCache.putServers(latestServers)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Toast.makeText(
                    requireContext(),
                    getString(R.string.browser_error_load, t.localizedMessage ?: t.javaClass.simpleName),
                    Toast.LENGTH_SHORT,
                ).show()
            } finally {
                binding.progressBar.isVisible = false
                if (folderLoadGeneration == loadGen) {
                    BrowserServices.folderCountLoader.setFolderLoadActive(false)
                }
                refreshDisplayedSort()
            }
        }
    }

    private suspend fun loadFolderFromNetwork(
        loc: BrowseLocation,
        explicitCreds: SmbCredentials?,
        isRetryAfterPrompt: Boolean,
    ) {
        try {
            val items = when (loc) {
                is BrowseLocation.UpnpFolder -> BrowserServices.upnpClient.browse(loc)
                is BrowseLocation.SmbServer -> {
                    val creds = explicitCreds ?: BrowserServices.smbCredentialStore.get(loc.server)
                    if (creds == null) {
                        binding.progressBar.isVisible = false
                        promptSmbCredentials(loc, previousCreds = null, authFailed = false)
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
                        binding.progressBar.isVisible = false
                        promptSmbCredentials(loc, previousCreds = null, authFailed = false)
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
            rawItems = items
            binding.progressBar.isVisible = false
            refreshDisplayedSort()
        } catch (ce: CancellationException) {
            throw ce
        } catch (auth: SmbAuthException) {
            binding.progressBar.isVisible = false
            val server = smbServerOf(loc) ?: return
            val failedCreds = explicitCreds ?: BrowserServices.smbCredentialStore.get(server)
            promptSmbCredentials(loc, previousCreds = failedCreds, authFailed = true)
        } catch (t: Throwable) {
            binding.progressBar.isVisible = false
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
                binding.progressBar.isVisible = true
                val loadGen = ++folderLoadGeneration
                BrowserServices.folderCountLoader.setFolderLoadActive(true)
                activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
                    try {
                        loadFolderFromNetwork(loc, explicitCreds = creds, isRetryAfterPrompt = true)
                    } finally {
                        if (folderLoadGeneration == loadGen) {
                            BrowserServices.folderCountLoader.setFolderLoadActive(false)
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
            savedFocusItemIdByPath[currentLocation().pathKey] = item.id
            binding.contentRecycler.clearHoldState()
            pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
            breadcrumb += child
            loadCurrentLocation(forceRefresh = false)
            return
        }

        val target = item.playbackTarget ?: return
        when (target) {
            is PlaybackTarget.DirectUrl -> launchPlayer(target.url, target.title, emptyList())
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
        val sorted = BrowseSorter.sort(rawItems, resolved.spec)
        currentSortSpec = resolved.spec
        displayedItems = sorted

        val sortLabel = formatSortSpec(resolved.spec)
        binding.sortIndicatorView.text = if (resolved.inherited) {
            getString(R.string.browser_sort_inherited, sortLabel)
        } else {
            sortLabel
        }

        val showEmpty = sorted.isEmpty() && !binding.progressBar.isVisible
        binding.emptyState.isVisible = showEmpty
        if (showEmpty) {
            binding.emptyText.setText(
                if (currentLocation() is BrowseLocation.Root) {
                    R.string.browser_empty_servers
                } else {
                    R.string.browser_empty_folder
                },
            )
        }

        rebuildFastJumpRail()

        val locKey = currentLocation().pathKey
        itemAdapter.submitList(sorted) {
            if (!isAdded || locKey != currentLocation().pathKey) return@submitList
            if (pendingFocusMode == PendingFocusMode.KEEP_CURRENT) {
                if (!binding.progressBar.isVisible) {
                    pendingFocusMode = PendingFocusMode.NONE
                }
                return@submitList
            }
            if (pendingFocusMode == PendingFocusMode.FIRST_OR_SAVED) {
                val userFocusedControls = binding.rightRail.hasFocus() || binding.breadcrumbRecycler.hasFocus()
                if (sorted.isNotEmpty()) {
                    val savedId = savedFocusItemIdByPath[locKey]
                    val targetPos = savedId?.let { id -> sorted.indexOfFirst { it.id == id } }
                        ?.takeIf { it >= 0 }
                        ?: 0
                    lastFocusedContentPos = targetPos
                    if (!userFocusedControls) {
                        binding.contentRecycler.scrollToAndFocus(targetPos, alignTop = false)
                    }
                    pendingFocusMode = PendingFocusMode.NONE
                } else if (!binding.progressBar.isVisible) {
                    if (!userFocusedControls && binding.emptyRetryBtn.isVisible) {
                        binding.emptyRetryBtn.requestFocus()
                    }
                    pendingFocusMode = PendingFocusMode.NONE
                }
            }
        }
    }

    private fun focusRightBar(): Boolean {
        if (!isAdded) return false
        val targetView = when (val target = lastFocusedRailTarget) {
            is RailFocusTarget.Action -> rightRailActionButtons().firstOrNull { it.id == target.viewId } ?: binding.sortBtn
            is RailFocusTarget.FastJump -> fastJumpViewsByLabel[target.label] ?: run {
                lastFocusedRailTarget = RailFocusTarget.Action(R.id.sortBtn)
                binding.sortBtn
            }
        }
        return targetView.requestFocus()
    }

    private fun focusBreadcrumbBar(): Boolean {
        if (!isAdded || breadcrumb.isEmpty()) return false
        val targetIndex = breadcrumb.lastIndex
        binding.breadcrumbRecycler.scrollToPosition(targetIndex)
        val holder = binding.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
        if (holder is BreadcrumbAdapter.Holder) {
            return holder.binding.crumbLabel.requestFocus()
        }
        binding.breadcrumbRecycler.post {
            if (!isAdded) return@post
            val deferred = binding.breadcrumbRecycler.findViewHolderForAdapterPosition(targetIndex)
            if (deferred is BreadcrumbAdapter.Holder) {
                deferred.binding.crumbLabel.requestFocus()
            }
        }
        return true
    }

    private fun focusFileNavigator(): Boolean {
        if (!isAdded) return false
        if (displayedItems.isEmpty()) {
            return binding.emptyRetryBtn.isVisible && binding.emptyRetryBtn.requestFocus()
        }
        val lm = binding.contentRecycler.layoutManager as? LinearLayoutManager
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
        binding.contentRecycler.scrollToAndFocus(target, alignTop = false)
        return true
    }

    private fun rebuildFastJumpRail() {
        if (!isAdded) return
        val maxSlots = lastFastJumpMaxSlots
        val entries = FastJumpIndex.build(displayedItems, currentSortSpec, maxSlots)
        val hadFastJumpFocus = binding.fastJumpContainer.hasFocus()
        val prevFocusedFastJump = if (hadFastJumpFocus) lastFocusedRailTarget as? RailFocusTarget.FastJump else null
        if (hadFastJumpFocus) {
            binding.sortBtn.requestFocus()
        }
        fastJumpViewsByLabel.clear()
        binding.fastJumpContainer.removeAllViews()
        if (entries.isEmpty()) {
            binding.fastJumpDivider.isVisible = false
            wireRightRailFocus(emptyList())
            return
        }

        binding.fastJumpDivider.isVisible = true
        val minSlotPx = dpToPx(22).coerceAtLeast(1)
        val maxSlotPx = dpToPx(30).coerceAtLeast(minSlotPx)
        val availHeight = binding.fastJumpContainer.height.coerceAtLeast(minSlotPx * entries.size)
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
                    binding.contentRecycler.scrollToPositionAligned(entry.targetIndex)
                }
            }
            binding.fastJumpContainer.addView(labelView)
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

    private fun rightRailActionButtons(): List<View> = listOf(
        binding.sortBtn,
        binding.refreshBtn,
        binding.layoutToggleBtn,
        binding.openUrlBtn,
        binding.settingsBtn,
    )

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
        if (!isAdded) return
        val label = anchor.contentDescription?.takeIf { it.isNotBlank() } ?: return
        binding.railTooltip.text = label
        binding.railTooltip.isVisible = true
        if (anchor.height == 0) {
            anchor.post {
                if (isAdded && anchor.hasFocus()) {
                    showRailTooltip(anchor)
                }
            }
            return
        }
        val tipHeight = binding.railTooltip.height.takeIf { it > 0 } ?: run {
            binding.railTooltip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
            binding.railTooltip.measuredHeight
        }
        binding.railTooltip.translationY =
            (anchor.top + anchor.height / 2f - tipHeight / 2f).coerceAtLeast(dpToPx(4).toFloat())
    }

    private fun hideRailTooltipIfUnfocused() {
        if (isAdded && rightRailActionButtons().none { it.hasFocus() }) {
            binding.railTooltip.isVisible = false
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
        binding.fastScrollHud.text = "$bucket · ${pos + 1}/$total"
        binding.fastScrollHud.isVisible = true
        binding.fastScrollHud.removeCallbacks(hideHudRunnable)
        binding.fastScrollHud.postDelayed(hideHudRunnable, 900L)
    }

    private fun scheduleHideFastScrollHud() {
        binding.fastScrollHud.removeCallbacks(hideHudRunnable)
        binding.fastScrollHud.postDelayed(hideHudRunnable, 700L)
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
}
