package `is`.xyz.mpv.browser

import android.content.Context
import `is`.xyz.mpv.browser.cache.BrowserMetadataDatabase
import `is`.xyz.mpv.browser.cache.DirectoryCache
import `is`.xyz.mpv.browser.cache.SqliteKeyValueStore
import `is`.xyz.mpv.browser.cache.UserDataDatabase
import `is`.xyz.mpv.browser.cache.VideoDurationCache
import `is`.xyz.mpv.browser.discovery.AndroidMdnsDiscoverer
import `is`.xyz.mpv.browser.discovery.LanDiscoveryManager
import `is`.xyz.mpv.browser.discovery.MulticastLockHelper
import `is`.xyz.mpv.browser.discovery.SmbDiscovery
import `is`.xyz.mpv.browser.discovery.UpnpDiscovery
import `is`.xyz.mpv.browser.local.LocalFileClient
import `is`.xyz.mpv.browser.prefs.AndroidKeystoreCipher
import `is`.xyz.mpv.browser.prefs.BrowserPrefs
import `is`.xyz.mpv.browser.prefs.FavoritesStore
import `is`.xyz.mpv.browser.prefs.FolderSortStore
import `is`.xyz.mpv.browser.prefs.SharedPreferencesKeyValueStore
import `is`.xyz.mpv.browser.prefs.SmbCredentialStore
import `is`.xyz.mpv.browser.prefs.VideoRotationStore
import `is`.xyz.mpv.browser.smb.SmbClient
import `is`.xyz.mpv.browser.smb.SmbHttpProxy
import `is`.xyz.mpv.browser.ui.BrowserWorkCoordinator
import `is`.xyz.mpv.browser.ui.DefaultFolderListingSource
import `is`.xyz.mpv.browser.ui.DirectorySearchEngine
import `is`.xyz.mpv.browser.ui.FfmpegVideoThumbnailGenerator
import `is`.xyz.mpv.browser.ui.FolderCountLoader
import `is`.xyz.mpv.browser.ui.PriorityGate
import `is`.xyz.mpv.browser.ui.ThumbnailFetcher
import `is`.xyz.mpv.browser.ui.ThumbnailLoader
import `is`.xyz.mpv.browser.ui.ThumbnailPrefetcher
import `is`.xyz.mpv.browser.ui.VideoPreviewLoader
import `is`.xyz.mpv.browser.upnp.UpnpClient
import `is`.xyz.mpv.sync.SyncDeviceIdentity
import `is`.xyz.mpv.sync.SyncDiscoveryService
import `is`.xyz.mpv.sync.SyncPlayCoordinator
import java.io.File

object BrowserServices {
    @Volatile
    private var initialized = false

    lateinit var directoryCache: DirectoryCache
        private set
    lateinit var folderSortStore: FolderSortStore
        private set
    lateinit var smbCredentialStore: SmbCredentialStore
        private set
    lateinit var browserPrefs: BrowserPrefs
        private set
    lateinit var favoritesStore: FavoritesStore
        private set
    lateinit var videoRotationStore: VideoRotationStore
        private set
    lateinit var upnpClient: UpnpClient
        private set
    lateinit var smbClient: SmbClient
        private set
    lateinit var localFileClient: LocalFileClient
        private set
    lateinit var smbHttpProxy: SmbHttpProxy
        private set
    lateinit var thumbnailFetcher: ThumbnailFetcher
        private set
    lateinit var thumbnailLoader: ThumbnailLoader
        private set
    lateinit var videoDurationCache: VideoDurationCache
        private set
    lateinit var thumbnailPrefetcher: ThumbnailPrefetcher
        private set
    lateinit var folderCountLoader: FolderCountLoader
        private set
    lateinit var videoPreviewLoader: VideoPreviewLoader
        private set
    lateinit var directorySearchEngine: DirectorySearchEngine
        private set
    lateinit var workCoordinator: BrowserWorkCoordinator
        private set
    lateinit var syncDiscovery: SyncDiscoveryService
        private set
    lateinit var syncCoordinator: SyncPlayCoordinator
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            directoryCache = DirectoryCache()
            folderSortStore = FolderSortStore(
                SharedPreferencesKeyValueStore(
                    appCtx.getSharedPreferences("browser_sorts", Context.MODE_PRIVATE),
                ),
            )
            smbCredentialStore = SmbCredentialStore(
                SharedPreferencesKeyValueStore(
                    appCtx.getSharedPreferences("browser_smb_creds", Context.MODE_PRIVATE),
                ),
                AndroidKeystoreCipher(),
            )
            browserPrefs = BrowserPrefs(
                SharedPreferencesKeyValueStore(
                    appCtx.getSharedPreferences("browser_prefs", Context.MODE_PRIVATE),
                ),
            )
            favoritesStore = FavoritesStore(
                SharedPreferencesKeyValueStore(
                    appCtx.getSharedPreferences("browser_favorites", Context.MODE_PRIVATE),
                ),
            )
            upnpClient = UpnpClient()
            smbClient = SmbClient()
            localFileClient = LocalFileClient()
            smbHttpProxy = SmbHttpProxy(smbClient)
            thumbnailFetcher = ThumbnailFetcher(smbClient) { server ->
                smbCredentialStore.get(server)
            }
            val userDataDb = UserDataDatabase(appCtx)
            videoRotationStore = VideoRotationStore(SqliteKeyValueStore(userDataDb, "video_rotations"))
            val metadataDb = BrowserMetadataDatabase(appCtx)
            val durationStore = SqliteKeyValueStore(metadataDb, "video_durations")
            val failureStore = SqliteKeyValueStore(metadataDb, "thumb_failures")
            val folderCountStore = SqliteKeyValueStore(metadataDb, "folder_counts")

            videoDurationCache = VideoDurationCache(durationStore)
            val videoThumbnailGenerator = FfmpegVideoThumbnailGenerator(
                smbHttpProxy = smbHttpProxy,
                credsProvider = { server -> smbCredentialStore.get(server) },
            )
            thumbnailLoader = ThumbnailLoader(
                fetcher = thumbnailFetcher,
                diskCacheDir = File(appCtx.cacheDir, "remote_thumbs"),
                videoGenerator = videoThumbnailGenerator,
                videoDurationCache = videoDurationCache,
                failureStore = failureStore,
            )
            val thumbsIdleGate = PriorityGate.of({ thumbnailLoader.isIdle }, { thumbnailLoader.awaitIdle(it) })
            val visibleCountsIdleGate = PriorityGate.of({ folderCountLoader.isVisibleIdle }, { folderCountLoader.awaitVisibleIdle(it) })
            val allCountsIdleGate = PriorityGate.of({ folderCountLoader.isIdle }, { folderCountLoader.awaitIdle(it) })
            val prefetchIdleGate = PriorityGate.of({ thumbnailPrefetcher.isIdle }, { thumbnailPrefetcher.awaitIdle(it) })
            val focusedPreviewGate = thumbsIdleGate + visibleCountsIdleGate
            val backgroundPreviewGate = thumbsIdleGate + prefetchIdleGate + allCountsIdleGate

            val directorySource = DefaultFolderListingSource(
                smbClient = smbClient,
                upnpClient = upnpClient,
                directoryCache = directoryCache,
                credsProvider = { server -> smbCredentialStore.get(server) },
                localFileClient = localFileClient,
            )
            folderCountLoader = FolderCountLoader(
                listingSource = directorySource,
                isThumbsIdle = { thumbnailLoader.isIdle },
                awaitThumbsIdle = { ms -> thumbnailLoader.awaitIdle(ms) },
                isBackgroundPriorityIdle = { thumbnailPrefetcher.isIdle },
                awaitBackgroundPriorityIdle = { ms -> thumbnailPrefetcher.awaitIdle(ms) },
                store = folderCountStore,
            )
            thumbnailPrefetcher = ThumbnailPrefetcher(
                prefetchItem = { primary, fallback, cancelFlag ->
                    thumbnailLoader.prefetchToDisk(primary, fallback, cancelFlag)
                },
                isAlreadyCachedOrDone = { primary, fallback ->
                    thumbnailLoader.isPrimaryOrFallbackCachedOrExhausted(primary, fallback)
                },
                isHigherPriorityIdle = focusedPreviewGate.isOpen,
                awaitHigherPriorityIdle = { ms -> focusedPreviewGate.awaitOpen(ms) },
            )
            videoPreviewLoader = VideoPreviewLoader(
                generateFrame = { ref, cancelFlag -> thumbnailLoader.generateVideoFrameToDisk(ref, cancelFlag) },
                isFrameCached = { ref -> thumbnailLoader.isCachedOnDisk(ref) },
                isFrameSuppressed = { ref -> thumbnailLoader.isVideoFrameSuppressed(ref) },
                isFocusedPriorityIdle = focusedPreviewGate.isOpen,
                awaitFocusedPriorityIdle = { ms -> focusedPreviewGate.awaitOpen(ms) },
                isHigherPriorityIdle = backgroundPreviewGate.isOpen,
                awaitHigherPriorityIdle = { ms -> backgroundPreviewGate.awaitOpen(ms) },
            )
            workCoordinator = BrowserWorkCoordinator(
                thumbnailLoader = thumbnailLoader,
                thumbnailPrefetcher = thumbnailPrefetcher,
                folderCountLoader = folderCountLoader,
                videoPreviewLoader = videoPreviewLoader,
            )
            directorySearchEngine = DirectorySearchEngine(itemsSource = directorySource)
            syncDiscovery = SyncDiscoveryService(
                selfDeviceId = { SyncDeviceIdentity.deviceId(appCtx) },
                multicastLock = MulticastLockHelper(appCtx),
            )
            syncCoordinator = SyncPlayCoordinator(discovery = syncDiscovery)
            initialized = true
        }
    }

    fun createDiscoveryManager(context: Context): LanDiscoveryManager {
        val appCtx = context.applicationContext
        return LanDiscoveryManager(
            upnpDiscovery = UpnpDiscovery(),
            smbDiscovery = SmbDiscovery(mdnsDiscoverer = AndroidMdnsDiscoverer(appCtx)),
            multicastLock = MulticastLockHelper(appCtx),
        )
    }
}
