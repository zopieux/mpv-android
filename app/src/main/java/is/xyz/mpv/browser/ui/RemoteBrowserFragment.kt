package `is`.xyz.mpv.browser.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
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
import `is`.xyz.mpv.browser.local.LocalStoragePermissions
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.BrowseSorter
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.BrowserUiMode
import `is`.xyz.mpv.browser.prefs.BrowserUiModeResolver
import `is`.xyz.mpv.browser.prefs.FavoritesStore
import `is`.xyz.mpv.browser.prefs.LayoutMode
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.prefs.VideoRotationStore
import `is`.xyz.mpv.browser.smb.SmbAuthException
import `is`.xyz.mpv.databinding.DialogSmbAuthBinding
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserBinding
import `is`.xyz.mpv.databinding.FragmentRemoteBrowserPhoneBinding
import `is`.xyz.mpv.preferences.PreferenceActivity
import `is`.xyz.mpv.sync.DiscoveredSyncSession
import `is`.xyz.mpv.sync.SyncMediaSource
import `is`.xyz.mpv.sync.SyncPlayCoordinator
import `is`.xyz.mpv.sync.SyncWireCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

class RemoteBrowserFragment : Fragment(), BrowserChromeHost {
    private sealed interface FolderLoadState {
        val generation: Long
        val location: BrowseLocation
        val items: List<BrowseItem>

        data class Loading(override val generation: Long, override val location: BrowseLocation, override val items: List<BrowseItem>) : FolderLoadState
        data class AwaitingAccess(override val generation: Long, override val location: BrowseLocation, override val items: List<BrowseItem>) : FolderLoadState
        data class Ready(override val generation: Long, override val location: BrowseLocation, override val items: List<BrowseItem>) : FolderLoadState
        data class Failed(override val generation: Long, override val location: BrowseLocation, override val items: List<BrowseItem> = emptyList()) : FolderLoadState
    }

    private var uiMode: BrowserUiMode = BrowserUiMode.TV
    private var _chrome: BrowserChrome? = null
    private val chrome: BrowserChrome get() = _chrome!!
    private val views: BrowserCommonViews get() = chrome.views

    private lateinit var searchController: BrowserSearchController
    private lateinit var breadcrumbAdapter: BreadcrumbAdapter
    private lateinit var itemAdapter: BrowseItemAdapter
    private lateinit var playerLauncher: ActivityResultLauncher<Intent>
    private lateinit var storagePermissionLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var allFilesPermissionLauncher: ActivityResultLauncher<Intent>
    private var pendingPermissionLocation: BrowseLocation.LocalFolder? = null

    override val breadcrumb = mutableListOf<BrowseLocation>(BrowseLocation.Root)
    override val isHostActive: Boolean get() = isAdded
    override var currentSortSpec: SortSpec = SortSpec.DEFAULT
        private set
    override var displayedItems: List<BrowseItem> = emptyList()
        private set
    override var lastFocusedContentPos: Int = 0

    private var loadGeneration: Long = 0L
    private var loadState: FolderLoadState = FolderLoadState.Ready(0L, BrowseLocation.Root, emptyList())
    private var activeLoadJob: Job? = null
    private var discoveredSyncSessions: List<DiscoveredSyncSession> = emptyList()
    private var syncDiscoveryJob: Job? = null
    private var joinSyncJob: Job? = null
    private var lastDisplayWasLoading: Boolean = false
    private val savedFocusItemIdByPath = HashMap<String, String>()
    private var pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
    private var pendingScrollToTopOnSearch: Boolean = false

    private val folderCountListener: (String, FolderCount) -> Unit = { pathKey, _ ->
        if (isAdded) itemAdapter.notifyFolderCountUpdated(pathKey)
    }
    private val videoDurationListener: (String, Int) -> Unit = { durationKey, _ ->
        if (isAdded) itemAdapter.notifyVideoDurationUpdated(durationKey)
    }
    private lateinit var backCallback: OnBackPressedCallback

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrowserServices.init(requireContext())
        playerLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { refreshDisplayedSort() }
        storagePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { onLocalStoragePermissionResult() }
        allFilesPermissionLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { onLocalStoragePermissionResult() }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        uiMode = BrowserUiModeResolver.resolve(requireContext())
        _chrome = if (uiMode == BrowserUiMode.PHONE) {
            PhoneBrowserChrome(FragmentRemoteBrowserPhoneBinding.inflate(inflater, container, false), this)
        } else {
            TvBrowserChrome(FragmentRemoteBrowserBinding.inflate(inflater, container, false), this)
        }
        return views.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        Utils.handleInsetsAsPadding(views.root)

        searchController = BrowserSearchController(
            searchEngine = BrowserServices.directorySearchEngine,
            coroutineScope = viewLifecycleOwner.lifecycleScope,
            isHostActive = { isAdded },
            currentLocationKey = { currentLocation().pathKey },
        ) { scrollToTop ->
            if (scrollToTop) pendingScrollToTopOnSearch = true
            updateBackCallbackEnabled()
            refreshDisplayedSort()
        }

        breadcrumbAdapter = BreadcrumbAdapter(
            onCrumbClick = { idx -> navigateToCrumb(idx) },
            onMoveDownToContent = { uiMode == BrowserUiMode.TV && chrome.focusContent() },
            onMoveRightToRightBar = { chrome.focusRightRail() },
        )
        views.breadcrumbRecycler.layoutManager = LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
        views.breadcrumbRecycler.adapter = breadcrumbAdapter

        itemAdapter = BrowseItemAdapter(
            thumbnailLoader = BrowserServices.thumbnailLoader,
            folderCountLoader = BrowserServices.folderCountLoader,
            onItemClick = { onBrowseItemClicked(it) },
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
                    ItemPreviewDialog.show(requireContext(), viewLifecycleOwner.lifecycleScope, item, { toggleFavorite(it, showToast = false) }, ::onBrowseItemClicked)
                    true
                } else {
                    toggleFavorite(item, showToast = true)
                    true
                }
            },
            isFavorite = { BrowserServices.favoritesStore.isFavorite(it) },
            videoDurationProvider = { item -> item.playbackTarget?.let(BrowserServices.videoDurationCache::get) },
            enablePreviewCycling = uiMode == BrowserUiMode.TV,
        )
        BrowserServices.folderCountLoader.addListener(folderCountListener)
        BrowserServices.videoDurationCache.addListener(videoDurationListener)
        views.contentRecycler.adapter = itemAdapter

        applyLayoutMode(BrowserServices.browserPrefs.getLayoutMode())

        views.layoutToggleBtn.setOnClickListener {
            val next = if (BrowserServices.browserPrefs.getLayoutMode() == LayoutMode.GRID) LayoutMode.LIST else LayoutMode.GRID
            BrowserServices.browserPrefs.setLayoutMode(next)
            applyLayoutMode(next)
        }
        views.sortBtn.setOnClickListener { showSortDialog() }
        views.emptyRetryBtn.setOnClickListener { pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED; refreshCurrentLocation(clearThumbCache = false) }
        views.emptyRetryBtn.setOnLongClickListener { pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED; refreshCurrentLocation(clearThumbCache = true); true }

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                if (searchController.isActive) searchController.close() else if (breadcrumb.size > 1) navigateToCrumb(breadcrumb.lastIndex - 1)
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)
        loadCurrentLocation(forceRefresh = false)
    }

    override fun onResume() {
        super.onResume()
        if (BrowserUiModeResolver.resolve(requireContext()) != uiMode) {
            requireActivity().recreate()
            return
        }
        syncDiscoveryJob?.cancel()
        syncDiscoveryJob = viewLifecycleOwner.lifecycleScope.launch {
            BrowserServices.syncDiscovery.observeSessions().collect { sessions ->
                discoveredSyncSessions = sessions
                if (isAdded && currentLocation() is BrowseLocation.Root) {
                    refreshDisplayedSort()
                }
            }
        }
        refreshDisplayedSort()
        itemAdapter.requestVisibleFolderCounts(views.contentRecycler)
    }

    override fun onPause() {
        syncDiscoveryJob?.cancel()
        syncDiscoveryJob = null
        joinSyncJob?.cancel()
        joinSyncJob = null
        BrowserServices.workCoordinator.cancelBackgroundWork()
        super.onPause()
    }

    override fun onDestroyView() {
        BrowserServices.folderCountLoader.removeListener(folderCountListener)
        BrowserServices.videoDurationCache.removeListener(videoDurationListener)
        BrowserServices.workCoordinator.shutdown()
        searchController.cancelScan()
        chrome.cleanup()
        _chrome = null
        super.onDestroyView()
    }

    override fun onNavigateUp() { if (breadcrumb.size > 1) navigateToCrumb(breadcrumb.lastIndex - 1) }
    override fun onShowSortDialog() = showSortDialog()
    override fun onOpenSearch() = searchController.open()
    override fun onCloseSearch() = searchController.close()
    override fun onSearchQueryChanged(query: String) = searchController.updateQuery(query)
    override fun onToggleSearchRecurse() = searchController.toggleRecursive(currentLocation(), loadState.items)
    override fun onRefreshRequested(clearThumbs: Boolean) { pendingFocusMode = PendingFocusMode.KEEP_CURRENT; refreshCurrentLocation(clearThumbs) }
    override fun onShowOpenUrlDialog() = showOpenUrlDialog()
    override fun onOpenSettings() = startActivity(Intent(requireContext(), PreferenceActivity::class.java))

    private fun updateBackCallbackEnabled() {
        if (::backCallback.isInitialized) backCallback.isEnabled = searchController.isActive || breadcrumb.size > 1
    }

    private fun transitionLoadState(next: FolderLoadState) {
        loadState = next
        val isLoading = next is FolderLoadState.Loading
        views.progressBar.isVisible = isLoading
        BrowserServices.workCoordinator.setFolderLoadActive(isLoading)
        refreshDisplayedSort()
    }

    private fun applyLayoutMode(mode: LayoutMode) {
        itemAdapter.layoutMode = mode
        views.layoutToggleBtn.setImageResource(if (mode == LayoutMode.GRID) R.drawable.ic_view_list_24 else R.drawable.ic_view_grid_24)
        val desc = getString(if (mode == LayoutMode.GRID) R.string.browser_switch_to_list else R.string.browser_switch_to_grid)
        views.layoutToggleBtn.contentDescription = desc
        TooltipCompat.setTooltipText(views.layoutToggleBtn, desc)
        chrome.onLayoutModeApplied(mode)
        views.contentRecycler.layoutManager = if (mode == LayoutMode.GRID) {
            GridLayoutManager(requireContext(), chrome.gridSpanCount)
        } else {
            LinearLayoutManager(requireContext())
        }
    }

    private fun currentLocation(): BrowseLocation = breadcrumb.last()
    private fun currentDisplayPath(): String = breadcrumb.joinToString(" / ") { it.label }

    private fun navigateToCrumb(index: Int) {
        if (index < 0 || index >= breadcrumb.size) return
        if (searchController.isActive) searchController.close()
        val wasBreadcrumbFocused = uiMode == BrowserUiMode.TV && views.breadcrumbRecycler.hasFocus()
        views.contentRecycler.clearHoldState()
        pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
        while (breadcrumb.size - 1 > index) breadcrumb.removeAt(breadcrumb.lastIndex)
        loadCurrentLocation(forceRefresh = false)
        if (wasBreadcrumbFocused) chrome.focusBreadcrumbs()
    }

    private fun refreshCurrentLocation(clearThumbCache: Boolean = false) {
        val loc = currentLocation()
        val cachedItems = if (loc is BrowseLocation.Root) null else BrowserServices.directoryCache.getFolder(loc.pathKey)
        if (loc is BrowseLocation.Root) BrowserServices.directoryCache.invalidateServers() else BrowserServices.directoryCache.invalidateSubtree(loc.pathKey)
        BrowserServices.folderCountLoader.invalidateRelated(loc.pathKey)
        searchController.clearLocationCache()
        if (clearThumbCache) {
            val folderItems = loadState.items + cachedItems.orEmpty()
            BrowserServices.thumbnailLoader.invalidateRefs(folderItems.flatMap { it.allThumbnailRefs() }.distinct())
            BrowserServices.videoDurationCache.removeTargets(folderItems.mapNotNull { it.playbackTarget })
            Toast.makeText(requireContext(), R.string.browser_refresh_thumbs_cleared, Toast.LENGTH_SHORT).show()
        }
        loadCurrentLocation(forceRefresh = true)
    }

    private fun startLoadJob(
        loc: BrowseLocation,
        initialItems: List<BrowseItem> = emptyList(),
        finalizeOnLoading: (gen: Long) -> List<BrowseItem>? = { loadState.items },
        block: suspend (gen: Long) -> Unit,
    ) {
        val gen = ++loadGeneration
        transitionLoadState(FolderLoadState.Loading(gen, loc, initialItems))
        activeLoadJob = viewLifecycleOwner.lifecycleScope.launch {
            try {
                block(gen)
            } finally {
                if (isAdded && loadState.generation == gen && loadState is FolderLoadState.Loading) {
                    finalizeOnLoading(gen)?.let { transitionLoadState(FolderLoadState.Ready(gen, loc, it)) }
                }
            }
        }
    }

    private fun loadCurrentLocation(forceRefresh: Boolean) {
        activeLoadJob?.cancel()
        searchController.clearLocationCache()
        BrowserServices.workCoordinator.cancelAllForNavigation()
        chrome.cancelFastScrollHud()
        views.contentRecycler.clearHoldState()
        updateBackCallbackEnabled()
        breadcrumbAdapter.submitList(breadcrumb)
        views.breadcrumbRecycler.scrollToPosition(breadcrumb.lastIndex)
        chrome.onLocationChanged(breadcrumb)

        val loc = currentLocation()
        if (loc is BrowseLocation.Root) {
            loadRootServers(forceRefresh)
            return
        }
        if (!forceRefresh) {
            BrowserServices.directoryCache.getFolder(loc.pathKey)?.let { cached ->
                transitionLoadState(FolderLoadState.Ready(++loadGeneration, loc, cached))
                return
            }
        }
        startLoadJob(loc) { gen -> loadFolderFromNetwork(loc, explicitCreds = null, isRetryAfterPrompt = false, loadGen = gen) }
    }

    private fun loadRootServers(forceRefresh: Boolean) {
        val localRoots = BrowserServices.localFileClient.discoverRoots(requireContext())
        if (!forceRefresh) {
            BrowserServices.directoryCache.getServers()?.let { cached ->
                transitionLoadState(FolderLoadState.Ready(++loadGeneration, BrowseLocation.Root, localRoots + cached.map(::serverToBrowseItem)))
                return
            }
        }
        val discovery = BrowserServices.createDiscoveryManager(requireContext())
        var latestServers: List<RemoteServer> = emptyList()
        var latestItems = localRoots
        startLoadJob(BrowseLocation.Root, localRoots, finalizeOnLoading = { latestItems.takeIf { currentLocation() is BrowseLocation.Root } }) { gen ->
            try {
                discovery.discover().collect { snapshot ->
                    if (!isAdded || loadState.generation != gen || currentLocation() !is BrowseLocation.Root) return@collect
                    latestServers = snapshot
                    latestItems = localRoots + snapshot.map(::serverToBrowseItem)
                    transitionLoadState(FolderLoadState.Loading(gen, BrowseLocation.Root, latestItems))
                }
                BrowserServices.directoryCache.putServers(latestServers)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isAdded && loadState.generation == gen && currentLocation() is BrowseLocation.Root) {
                    Toast.makeText(requireContext(), getString(R.string.browser_error_load, t.localizedMessage ?: t.javaClass.simpleName), Toast.LENGTH_SHORT).show()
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
        val pending = pendingPermissionLocation.also { pendingPermissionLocation = null }
        if (!isAdded || pending == null) return
        if (LocalStoragePermissions.hasPermission(requireContext())) {
            if (currentLocation() == pending) loadCurrentLocation(forceRefresh = true)
        } else {
            Toast.makeText(requireContext(), R.string.browser_storage_permission_denied, Toast.LENGTH_LONG).show()
            if (breadcrumb.size > 1 && currentLocation() == pending) navigateToCrumb(breadcrumb.lastIndex - 1)
        }
    }

    private suspend fun loadFolderFromNetwork(loc: BrowseLocation, explicitCreds: SmbCredentials?, isRetryAfterPrompt: Boolean, loadGen: Long) {
        try {
            val items = when (loc) {
                is BrowseLocation.LocalFolder -> {
                    if (!LocalStoragePermissions.hasPermission(requireContext())) {
                        if (isAdded && loadState.generation == loadGen && currentLocation() == loc) {
                            transitionLoadState(FolderLoadState.AwaitingAccess(loadGen, loc, emptyList()))
                            requestLocalStoragePermission(loc)
                        }
                        return
                    }
                    BrowserServices.localFileClient.listDirectory(loc)
                }
                is BrowseLocation.UpnpFolder -> BrowserServices.upnpClient.browse(loc)
                is BrowseLocation.SmbServer -> loadSmbWithAuth(loc.server, loc, explicitCreds, isRetryAfterPrompt, loadGen) { BrowserServices.smbClient.listShares(loc.server, it) } ?: return
                is BrowseLocation.SmbFolder -> loadSmbWithAuth(loc.server, loc, explicitCreds, isRetryAfterPrompt, loadGen) { BrowserServices.smbClient.listDirectory(loc, it) } ?: return
                BrowseLocation.Root -> emptyList()
            }
            BrowserServices.directoryCache.putFolder(loc.pathKey, items)
            if (!isAdded || loadState.generation != loadGen || currentLocation() != loc) return
            transitionLoadState(FolderLoadState.Ready(loadGen, loc, items))
        } catch (ce: CancellationException) {
            throw ce
        } catch (auth: SmbAuthException) {
            if (!isAdded || loadState.generation != loadGen || currentLocation() != loc) return
            transitionLoadState(FolderLoadState.AwaitingAccess(loadGen, loc, emptyList()))
            val server = smbServerOf(loc) ?: return
            promptSmbCredentials(loc, previousCreds = explicitCreds ?: BrowserServices.smbCredentialStore.get(server), authFailed = true)
        } catch (t: Throwable) {
            if (!isAdded || loadState.generation != loadGen || currentLocation() != loc) return
            transitionLoadState(FolderLoadState.Failed(loadGen, loc))
            Toast.makeText(requireContext(), getString(R.string.browser_error_load, t.localizedMessage ?: t.javaClass.simpleName), Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun loadSmbWithAuth(
        server: RemoteServer,
        loc: BrowseLocation,
        explicitCreds: SmbCredentials?,
        isRetryAfterPrompt: Boolean,
        loadGen: Long,
        fetch: suspend (SmbCredentials) -> List<BrowseItem>,
    ): List<BrowseItem>? {
        val creds = explicitCreds ?: BrowserServices.smbCredentialStore.get(server)
        if (creds == null) {
            if (isAdded && loadState.generation == loadGen && currentLocation() == loc) {
                transitionLoadState(FolderLoadState.AwaitingAccess(loadGen, loc, emptyList()))
                promptSmbCredentials(loc, previousCreds = null, authFailed = false)
            }
            return null
        }
        return fetch(creds).also {
            if (explicitCreds != null || isRetryAfterPrompt) BrowserServices.smbCredentialStore.save(server, creds)
        }
    }

    private fun promptSmbCredentials(loc: BrowseLocation, previousCreds: SmbCredentials?, authFailed: Boolean) {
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
                    SmbCredentials(dlgBinding.usernameInput.text.toString().trim(), dlgBinding.passwordInput.text.toString(), dlgBinding.domainInput.text.toString().trim(), false)
                }
                startLoadJob(loc) { gen -> loadFolderFromNetwork(loc, explicitCreds = creds, isRetryAfterPrompt = true, loadGen = gen) }
            }
            .setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
            .setOnCancelListener {
                if (breadcrumb.size > 1 && currentLocation() == loc && BrowserServices.directoryCache.getFolder(loc.pathKey) == null) {
                    navigateToCrumb(breadcrumb.lastIndex - 1)
                }
            }
            .show()
    }

    private fun onBrowseItemClicked(item: BrowseItem) {
        if (item.kind == ItemKind.SYNC_SESSION) {
            val sid = item.id.removePrefix("sync:")
            val session = discoveredSyncSessions.firstOrNull { it.sessionId == sid } ?: return
            joinSyncSession(session)
            return
        }
        val child = item.childLocation
        if (child != null) {
            val searchAncestors = searchController.ancestorsFor(item.id)
            val ancestors = when {
                searchAncestors.isNotEmpty() -> searchAncestors
                currentLocation() is BrowseLocation.Root && FavoritesStore.isFavoritable(item) -> BrowserServices.favoritesStore.ancestorTrailFor(item)
                else -> emptyList()
            }
            if (searchController.isActive) searchController.close()
            savedFocusItemIdByPath[currentLocation().pathKey] = item.id
            views.contentRecycler.clearHoldState()
            pendingFocusMode = PendingFocusMode.FIRST_OR_SAVED
            for (ancestor in ancestors) {
                if (breadcrumb.lastOrNull()?.pathKey != ancestor.pathKey && ancestor.pathKey != child.pathKey) breadcrumb += ancestor
            }
            if (breadcrumb.lastOrNull()?.pathKey != child.pathKey) breadcrumb += child
            loadCurrentLocation(forceRefresh = false)
            return
        }
        item.playbackTarget?.let(::launchPlayer)
    }

    private fun joinSyncSession(session: DiscoveredSyncSession) {
        if (joinSyncJob?.isActive == true) return
        joinSyncJob = viewLifecycleOwner.lifecycleScope.launch {
            views.progressBar.isVisible = true
            try {
                val (source, startPosSec) = BrowserServices.syncCoordinator.prepareJoin(session)
                val intent = when (source) {
                    is SyncMediaSource.DirectUrl -> playerIntent(Uri.parse(source.url), source.title, source.subtitleUrls.map(Uri::parse))
                    is SyncMediaSource.Smb -> intentForSmb(
                        source.server, source.share, source.path, source.sizeBytes, source.title, source.subtitlePaths, source.credentials,
                    )
                }
                val startMs = (startPosSec * 1000.0).toInt().coerceAtLeast(0)
                if (startMs > 0) intent.putExtra("position", startMs)
                val rotationIdentity = VideoRotationStore.fromSyncMediaSource(source)
                intent.putExtra(VideoRotationStore.EXTRA_MEDIA_KEY, rotationIdentity.key)
                intent.putExtra(VideoRotationStore.EXTRA_MEDIA_DISPLAY_PATH, rotationIdentity.displayPath)
                intent.putExtra(SyncPlayCoordinator.EXTRA_JOINED_SESSION_ID, session.sessionId)
                playerLauncher.launch(intent)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                BrowserServices.syncCoordinator.cancelPendingJoin(session.sessionId)
                if (isAdded) {
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.sync_join_failed, session.deviceName, t.localizedMessage ?: t.javaClass.simpleName),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            } finally {
                if (isAdded) views.progressBar.isVisible = loadState is FolderLoadState.Loading
            }
        }
    }

    private fun launchPlayer(target: PlaybackTarget) {
        val (intent, syncSource) = when (target) {
            is PlaybackTarget.DirectUrl -> playerIntent(Uri.parse(target.url), target.title, emptyList()) to
                SyncMediaSource.DirectUrl(target.url, target.title)
            is PlaybackTarget.LocalFile -> Intent(requireContext(), MPVActivity::class.java).apply {
                putExtra("filepath", target.path)
                putExtra("title", target.title)
                val subUris = target.subtitlePaths.map { Uri.fromFile(File(it)) }
                if (subUris.isNotEmpty()) putExtra("subs", subUris.toTypedArray())
            } to null
            is PlaybackTarget.SmbFile -> {
                val creds = BrowserServices.smbCredentialStore.get(target.server) ?: SmbCredentials.GUEST
                intentForSmb(target.server, target.share, target.path, target.sizeBytes, target.title, target.subtitlePaths, creds) to
                    SyncMediaSource.Smb(target.server, target.share, target.path, target.sizeBytes, target.title, target.subtitlePaths, creds)
            }
        }
        val rotationIdentity = VideoRotationStore.fromPlaybackTarget(
            target,
            if (currentLocation() is BrowseLocation.Root) null else currentDisplayPath(),
        )
        intent.putExtra(VideoRotationStore.EXTRA_MEDIA_KEY, rotationIdentity.key)
        intent.putExtra(VideoRotationStore.EXTRA_MEDIA_DISPLAY_PATH, rotationIdentity.displayPath)
        syncSource?.let { intent.putExtra(SyncPlayCoordinator.EXTRA_MEDIA_SOURCE, SyncWireCodec.encodeMediaSource(it)) }
        playerLauncher.launch(intent)
    }

    private fun intentForSmb(
        server: RemoteServer,
        share: String,
        path: String,
        sizeBytes: Long,
        title: String,
        subtitlePaths: List<String>,
        creds: SmbCredentials,
    ): Intent {
        val target = PlaybackTarget.SmbFile(server, share, path, title, sizeBytes, subtitlePaths)
        val streamUrl = BrowserServices.smbHttpProxy.register(target, creds)
        val subUris = subtitlePaths.map { Uri.parse(BrowserServices.smbHttpProxy.registerPath(server, share, it, 0L, creds)) }
        return playerIntent(Uri.parse(streamUrl), title, subUris)
    }

    private fun playerIntent(uri: Uri, title: String, subtitleUris: List<Uri>): Intent =
        Intent(Intent.ACTION_VIEW, uri).apply {
            setClass(requireContext(), MPVActivity::class.java)
            putExtra("title", title)
            if (subtitleUris.isNotEmpty()) putExtra("subs", subtitleUris.toTypedArray())
        }

    private fun refreshDisplayedSort() {
        if (!isAdded) return
        val resolved = BrowserServices.folderSortStore.resolveSort(breadcrumb)
        currentSortSpec = resolved.spec

        val sortLabel = getString(resolved.spec.labelRes)
        views.sortIndicatorView.text = if (resolved.inherited) getString(R.string.browser_sort_inherited, sortLabel) else sortLabel

        val isRoot = currentLocation() is BrowseLocation.Root
        val syncItems = if (isRoot) discoveredSyncSessions.map(::syncSessionToBrowseItem) else emptyList()
        val favoritesAtRoot = if (isRoot) BrowserServices.favoritesStore.listItems() else emptyList()
        val displayList = searchController.buildDisplayItems(syncItems + favoritesAtRoot, BrowseSorter.sort(loadState.items, resolved.spec))

        val isLoading = loadState is FolderLoadState.Loading || searchController.isScanning
        val structureChanged = displayedItems.map { it.id } != displayList.map { it.id } || lastDisplayWasLoading != isLoading
        displayedItems = displayList
        lastDisplayWasLoading = isLoading
        chrome.syncSearchUi(searchController.state, searchController.statusText(requireContext(), displayList.size))

        val showEmpty = displayList.isEmpty() && !isLoading && loadState !is FolderLoadState.AwaitingAccess
        views.emptyState.isVisible = showEmpty
        if (showEmpty) {
            views.emptyText.setText(when {
                searchController.isActive -> R.string.browser_empty_search
                isRoot -> R.string.browser_empty_servers
                else -> R.string.browser_empty_folder
            })
            views.emptyRetryBtn.isVisible = !searchController.isActive
        }

        if (structureChanged) {
            chrome.rebuildFastJump(displayList, currentSortSpec, searchController.isActive)
            BrowserServices.workCoordinator.onDisplayListReady(displayList, isLoading)
        }

        val locKey = currentLocation().pathKey
        itemAdapter.submitList(displayList) {
            if (!isAdded || locKey != currentLocation().pathKey) return@submitList
            if (pendingScrollToTopOnSearch) {
                pendingScrollToTopOnSearch = false
                if (displayList.isNotEmpty()) views.contentRecycler.scrollToPosition(0)
            }
            pendingFocusMode = chrome.handleListCommitted(
                displayList, isLoading, pendingFocusMode, savedFocusItemIdByPath[locKey],
            ) { lastFocusedContentPos = it }
        }
    }

    private fun showSortDialog() {
        val options = SortSpec.ALL_OPTIONS
        val checkedIdx = options.indexOf(BrowserServices.folderSortStore.resolveSort(breadcrumb).spec).coerceAtLeast(0)
        val labels = options.map { getString(it.labelRes) }.toTypedArray()

        AlertDialog.Builder(requireContext())
            .setTitle(R.string.browser_sort)
            .setSingleChoiceItems(labels, checkedIdx) { dialog, idx ->
                BrowserServices.folderSortStore.setSort(currentLocation(), currentDisplayPath(), options[idx])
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
                SyncMediaSource.fromDirectPathIfShareable(helper.text, null)?.let {
                    putExtra(SyncPlayCoordinator.EXTRA_MEDIA_SOURCE, SyncWireCodec.encodeMediaSource(it))
                }
            }
            playerLauncher.launch(intent)
        }
        helper.builder.setNegativeButton(R.string.dialog_cancel) { dialog, _ -> dialog.cancel() }
        helper.create().show()
    }

    private fun toggleFavorite(item: BrowseItem, showToast: Boolean): Boolean {
        val ancestorTrail = if (currentLocation() is BrowseLocation.Root) emptyList() else breadcrumb.drop(1) + searchController.ancestorsFor(item.id)
        val nowFavorited = BrowserServices.favoritesStore.toggle(item, ancestorTrail)
        if (showToast) {
            Toast.makeText(requireContext(), if (nowFavorited) R.string.browser_favorite_added else R.string.browser_favorite_removed, Toast.LENGTH_SHORT).show()
        }
        if (currentLocation() is BrowseLocation.Root) {
            pendingFocusMode = PendingFocusMode.KEEP_CURRENT
            refreshDisplayedSort()
        } else {
            itemAdapter.notifyFavoriteUpdated(FavoritesStore.keyOf(item))
        }
        return nowFavorited
    }

    private fun syncSessionToBrowseItem(s: DiscoveredSyncSession): BrowseItem {
        val timeStr = when {
            s.paused -> getString(R.string.browser_sync_paused)
            s.durationSec > 0.0 -> "${Utils.prettyTime(s.posSec.toInt())} / ${Utils.prettyTime(s.durationSec.toInt())}"
            else -> Utils.prettyTime(s.posSec.toInt())
        }
        return BrowseItem(
            id = "sync:${s.sessionId}",
            name = getString(R.string.browser_play_along_title, s.deviceName),
            kind = ItemKind.SYNC_SESSION,
            subtitle = "${s.title} · $timeStr",
        )
    }

    private fun serverToBrowseItem(server: RemoteServer): BrowseItem {
        val childLoc = when (server.protocol) {
            Protocol.UPNP -> BrowseLocation.UpnpFolder.serverRoot(server)
            Protocol.SMB -> BrowseLocation.SmbServer(server)
        }
        return BrowseItem("${server.id}:${server.host}:${server.port}", server.name, ItemKind.SERVER, thumbnail = server.iconUrl?.let(ThumbnailRef::HttpUrl), childLocation = childLoc, subtitle = "${server.protocol.name} · ${server.host}")
    }

    private fun smbServerOf(loc: BrowseLocation): RemoteServer? = when (loc) {
        is BrowseLocation.SmbServer -> loc.server
        is BrowseLocation.SmbFolder -> loc.server
        else -> null
    }
}
