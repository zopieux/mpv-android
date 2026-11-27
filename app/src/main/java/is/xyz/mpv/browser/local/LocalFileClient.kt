package `is`.xyz.mpv.browser.local

import android.content.Context
import android.os.Build
import android.os.Environment
import `is`.xyz.mpv.Utils
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.MediaFileFilter
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.ThumbnailRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class LocalCountScan(
    val playableFileCount: Int,
    val childFolderNames: List<String>,
)

class LocalFileClient {
    fun discoverRoots(context: Context): List<BrowseItem> {
        val volumes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            runCatching { Utils.getStorageVolumes(context) }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val roots = if (volumes.isNotEmpty()) {
            volumes
        } else {
            val primary = Environment.getExternalStorageDirectory()
            if (primary != null && primary.exists()) {
                listOf(Utils.StoragePath(primary, "Internal Storage"))
            } else {
                emptyList()
            }
        }

        return roots.map { vol ->
            val path = vol.path.absolutePath
            val loc = BrowseLocation.LocalFolder(
                absolutePath = path,
                title = vol.description,
                rootPath = path,
            )
            BrowseItem(
                id = loc.pathKey,
                name = vol.description,
                kind = ItemKind.STORAGE,
                childLocation = loc,
                subtitle = path,
            )
        }
    }

    suspend fun listDirectory(location: BrowseLocation.LocalFolder): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            val dir = File(location.absolutePath)
            val rawFiles = dir.listFiles() ?: return@withContext emptyList()

            val folders = mutableListOf<File>()
            val playableFiles = mutableListOf<Pair<File, ItemKind>>()
            val thumbByLowerName = HashMap<String, File>()
            val subtitleFiles = mutableListOf<File>()

            for (entry in rawFiles) {
                val name = entry.name
                if (name.isEmpty()) continue
                if (entry.isDirectory) {
                    folders += entry
                } else if (entry.isFile) {
                    val kind = MediaFileFilter.classifyPlayableKind(name)
                    if (kind != null) {
                        playableFiles += entry to kind
                    } else if (MediaFileFilter.isThumbnailFile(name)) {
                        thumbByLowerName[name.lowercase()] = entry
                    } else if (MediaFileFilter.isSubtitleFile(name)) {
                        subtitleFiles += entry
                    }
                }
            }

            val result = ArrayList<BrowseItem>(folders.size + playableFiles.size)

            for (folder in folders) {
                val childLoc = location.child(folder.name)
                result += BrowseItem(
                    id = childLoc.pathKey,
                    name = folder.name,
                    kind = ItemKind.FOLDER,
                    lastModifiedMs = folder.lastModified(),
                    thumbnail = ThumbnailRef.LocalFolderArt(folder.absolutePath),
                    childLocation = childLoc,
                )
            }

            for ((file, kind) in playableFiles) {
                val baseLower = MediaFileFilter.baseNameOf(file.name).lowercase()
                val sidecarThumb = findSidecarThumbnail(baseLower, thumbByLowerName)
                val sidecarSubs = findSidecarSubtitles(baseLower, subtitleFiles)
                val size = file.length().coerceAtLeast(0L)
                result += BrowseItem(
                    id = "localfile:${file.absolutePath}",
                    name = file.name,
                    kind = kind,
                    sizeBytes = size,
                    lastModifiedMs = file.lastModified(),
                    thumbnail = sidecarThumb?.let { ThumbnailRef.LocalFile(it.absolutePath) },
                    playbackTarget = PlaybackTarget.LocalFile(
                        path = file.absolutePath,
                        title = file.name,
                        sizeBytes = size,
                        subtitlePaths = sidecarSubs.map { it.absolutePath },
                    ),
                )
            }

            result
        }

    suspend fun scanDirectoryForCount(location: BrowseLocation.LocalFolder): LocalCountScan? =
        withContext(Dispatchers.IO) {
            val dir = File(location.absolutePath)
            val rawFiles = dir.listFiles() ?: return@withContext null
            var playableCount = 0
            val childFolders = mutableListOf<String>()
            for (entry in rawFiles) {
                val name = entry.name
                if (name.isEmpty()) continue
                if (entry.isDirectory) {
                    childFolders += name
                } else if (entry.isFile && MediaFileFilter.classifyPlayableKind(name) != null) {
                    playableCount++
                }
            }
            LocalCountScan(playableCount, childFolders)
        }

    private fun findSidecarThumbnail(baseLower: String, thumbByLowerName: Map<String, File>): File? {
        if (thumbByLowerName.isEmpty()) return null
        val prefixes = listOf(baseLower, "$baseLower-thumb", "$baseLower-poster")
        for (prefix in prefixes) {
            for (ext in MediaFileFilter.THUMBNAIL_EXTS) {
                thumbByLowerName["$prefix.$ext"]?.let { return it }
            }
        }
        return null
    }

    private fun findSidecarSubtitles(baseLower: String, subtitleFiles: List<File>): List<File> {
        if (subtitleFiles.isEmpty()) return emptyList()
        return subtitleFiles.filter { sub ->
            val subBase = MediaFileFilter.baseNameOf(sub.name).lowercase()
            subBase == baseLower || subBase.startsWith("$baseLower.")
        }
    }
}
