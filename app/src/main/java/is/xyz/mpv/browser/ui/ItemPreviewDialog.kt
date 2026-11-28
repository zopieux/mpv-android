package `is`.xyz.mpv.browser.ui

import android.content.Context
import android.text.format.Formatter
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.TooltipCompat
import androidx.core.view.isVisible
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.BrowserServices
import `is`.xyz.mpv.browser.cache.VideoDurationCache
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.FolderCountFormatter
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.databinding.DialogFilePreviewBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean

internal object ItemPreviewDialog {
    fun show(
        context: Context,
        coroutineScope: CoroutineScope,
        item: BrowseItem,
        onToggleFavorite: (BrowseItem) -> Boolean,
        onPrimaryAction: (BrowseItem) -> Unit,
    ) {
        val dlgBinding = DialogFilePreviewBinding.inflate(LayoutInflater.from(context))
        dlgBinding.previewTitleView.text = item.name
        dlgBinding.previewPlaceholderIcon.setImageResource(item.kind.placeholderIconRes)

        fun updateFavoriteButton(isFav: Boolean) {
            dlgBinding.previewFavoriteBtn.setImageResource(if (isFav) R.drawable.ic_star_filled_24 else R.drawable.ic_star_outline_24)
            val desc = context.getString(if (isFav) R.string.browser_favorite_remove else R.string.browser_favorite_add)
            dlgBinding.previewFavoriteBtn.contentDescription = desc
            TooltipCompat.setTooltipText(dlgBinding.previewFavoriteBtn, desc)
        }
        updateFavoriteButton(BrowserServices.favoritesStore.isFavorite(item))
        dlgBinding.previewFavoriteBtn.setOnClickListener { updateFavoriteButton(onToggleFavorite(item)) }

        val metaLines = buildMetadataLines(context, item)
        dlgBinding.previewMetaView.text = metaLines.joinToString("\n")
        dlgBinding.previewMetaView.isVisible = metaLines.isNotEmpty()

        val thumbLoader = BrowserServices.thumbnailLoader
        thumbLoader.load(
            dlgBinding.previewThumbView,
            dlgBinding.previewPlaceholderIcon,
            item.thumbnail,
            BrowserUiConstants.PREVIEW_MODAL_THUMB_WIDTH,
            BrowserUiConstants.PREVIEW_MODAL_THUMB_HEIGHT,
            item.fallbackVideoThumbnail(),
        )

        val cancelFlag = AtomicBoolean(false)
        var cycleIndex = 0
        var previewJob: Job? = null

        fun showFrame(frames: List<ThumbnailRef>, idx: Int) {
            if (frames.isEmpty()) return
            cycleIndex = idx % frames.size
            thumbLoader.loadCachedOnly(
                dlgBinding.previewThumbView,
                dlgBinding.previewPlaceholderIcon,
                frames[cycleIndex],
                BrowserUiConstants.PREVIEW_MODAL_THUMB_WIDTH,
                BrowserUiConstants.PREVIEW_MODAL_THUMB_HEIGHT,
            )
            dlgBinding.previewFrameIndicator.text = "${cycleIndex + 1} / ${frames.size}"
            dlgBinding.previewFrameIndicator.isVisible = frames.size > 1
        }

        val previewFrames = item.previewVideoThumbnails()
        if (previewFrames.isNotEmpty()) {
            dlgBinding.previewFrame.setOnClickListener {
                val available = thumbLoader.availablePreviewRefs(item)
                if (available.size > 1) showFrame(available, cycleIndex + 1)
            }
            previewJob = coroutineScope.launch {
                val genJob = launch(Dispatchers.IO) {
                    for (frame in previewFrames) {
                        if (!isActive || cancelFlag.get()) break
                        thumbLoader.generateVideoFrameToDisk(frame, cancelFlag)
                    }
                }
                delay(BrowserUiConstants.PREVIEW_CYCLE_START_DELAY_MS)
                while (isActive && !cancelFlag.get()) {
                    val available = thumbLoader.availablePreviewRefs(item)
                    if (available.size > 1) {
                        showFrame(available, cycleIndex + 1)
                    } else if (available.size == 1 && !dlgBinding.previewFrameIndicator.isVisible) {
                        showFrame(available, 0)
                    }
                    delay(BrowserUiConstants.PREVIEW_CYCLE_INTERVAL_MS)
                }
                genJob.cancel()
            }
        }

        dlgBinding.previewActionBtn.setText(if (item.isContainer) R.string.browser_preview_open else R.string.browser_preview_play)
        val dialog = AlertDialog.Builder(context).setView(dlgBinding.root).create()
        dlgBinding.previewCloseBtn.setOnClickListener { dialog.dismiss() }
        dlgBinding.previewActionBtn.setOnClickListener { dialog.dismiss(); onPrimaryAction(item) }
        dialog.setOnDismissListener {
            cancelFlag.set(true)
            previewJob?.cancel()
            thumbLoader.cancel(dlgBinding.previewThumbView)
        }
        dialog.show()
    }

    private fun buildMetadataLines(context: Context, item: BrowseItem): List<String> {
        val metaLines = mutableListOf<String>()
        item.subtitle?.takeIf { it.isNotBlank() }?.let { metaLines += it }

        val details = mutableListOf<String>()
        if (item.kind == ItemKind.FOLDER) {
            item.childLocation?.pathKey?.let { key ->
                BrowserServices.folderCountLoader.getCached(key)?.let { details += FolderCountFormatter.format(it) }
            }
        }
        if (!item.isContainer) {
            item.playbackTarget?.let(BrowserServices.videoDurationCache::get)?.takeIf { it > 0 }?.let {
                details += VideoDurationCache.formatDuration(it)
            }
            if (item.sizeBytes > 0L) details += Formatter.formatShortFileSize(context, item.sizeBytes)
        }
        if (item.lastModifiedMs > 0L) {
            details += DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(item.lastModifiedMs))
        }
        if (details.isNotEmpty()) metaLines += details.joinToString(" · ")
        val subCount = item.playbackTarget?.subtitleCount ?: 0
        if (subCount > 0) metaLines += "$subCount subtitle(s)"
        return metaLines
    }
}
