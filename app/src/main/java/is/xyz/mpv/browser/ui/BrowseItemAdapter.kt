package `is`.xyz.mpv.browser.ui

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.format.Formatter
import android.text.style.ImageSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.cache.VideoDurationCache
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FolderCount
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.prefs.FavoritesStore
import `is`.xyz.mpv.browser.prefs.LayoutMode
import `is`.xyz.mpv.databinding.ItemBrowseGridBinding
import `is`.xyz.mpv.databinding.ItemBrowseListBinding
import java.text.DateFormat
import java.util.Date
import kotlin.math.roundToInt

class BrowseItemAdapter(
    private val thumbnailLoader: ThumbnailLoader,
    private val folderCountLoader: FolderCountLoader,
    private val onItemClick: (BrowseItem) -> Unit,
    private val onItemFocused: (Int, BrowseItem) -> Unit = { _, _ -> },
    private val onItemLongClick: ((BrowseItem) -> Boolean)? = null,
    private val isFavorite: (BrowseItem) -> Boolean = { false },
    private val videoDurationProvider: (BrowseItem) -> Int? = { null },
    private val enablePreviewCycling: Boolean = false,
) : ListAdapter<BrowseItem, BrowseItemAdapter.ItemHolder>(DIFF) {

    var layoutMode: LayoutMode = LayoutMode.GRID
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    private val dateFormatter = DateFormat.getDateInstance(DateFormat.MEDIUM)

    override fun getItemViewType(position: Int): Int =
        if (layoutMode == LayoutMode.GRID) VIEW_TYPE_GRID else VIEW_TYPE_LIST

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ItemHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == VIEW_TYPE_GRID) {
            val b = ItemBrowseGridBinding.inflate(inflater, parent, false)
            ItemHolder(b.root, b.thumbView, b.placeholderIcon, b.badgeView, b.titleView, b.metaView, b.favoriteStarView, 320, 180)
        } else {
            val b = ItemBrowseListBinding.inflate(inflater, parent, false)
            ItemHolder(b.root, b.thumbView, b.placeholderIcon, b.badgeView, b.titleView, b.metaView, null, 144, 96)
        }
    }

    override fun onBindViewHolder(holder: ItemHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_FOLDER_COUNT) ||
            payloads.contains(PAYLOAD_FAVORITE) ||
            payloads.contains(PAYLOAD_VIDEO_DURATION)
        ) {
            bindFolderMetaAndState(holder, getItem(position), triggerRequest = false)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: ItemHolder, position: Int) {
        val item = getItem(position)
        stopPreviewCycling(holder, restoreResting = false)
        holder.boundItem = item
        holder.titleView.text = item.name

        holder.placeholderIcon.setImageResource(
            when (item.kind) {
                ItemKind.SERVER -> R.drawable.ic_dns_24
                ItemKind.STORAGE -> R.drawable.ic_sd_card_white_24dp
                ItemKind.FOLDER -> R.drawable.ic_folder_white_48dp
                ItemKind.AUDIO -> R.drawable.ic_music_note_24
                ItemKind.VIDEO, ItemKind.PLAYLIST -> R.drawable.ic_movie_24
            },
        )

        // Register in-view thumbnails before queueing background folder counts so priority gating sees them.
        thumbnailLoader.load(
            imageView = holder.thumbView,
            placeholder = holder.placeholderIcon,
            ref = item.thumbnail,
            targetWidth = holder.thumbWidth,
            targetHeight = holder.thumbHeight,
            fallbackVideoRef = item.fallbackVideoThumbnail(),
        )
        bindBadge(holder, item)
        bindFolderMetaAndState(holder, item, triggerRequest = true)

        holder.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onItemClick(getItem(pos))
            }
        }
        val longClickHandler = onItemLongClick
        if (longClickHandler != null) {
            holder.root.setOnLongClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    longClickHandler(getItem(pos))
                } else {
                    false
                }
            }
        } else {
            holder.root.setOnLongClickListener(null)
        }
        holder.root.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    val focusedItem = getItem(pos)
                    onItemFocused(pos, focusedItem)
                    if (enablePreviewCycling) {
                        startPreviewCycling(holder, focusedItem)
                    }
                }
            } else {
                stopPreviewCycling(holder, restoreResting = true)
            }
        }
        if (enablePreviewCycling && holder.root.hasFocus()) {
            startPreviewCycling(holder, item)
        }
    }

    override fun onViewRecycled(holder: ItemHolder) {
        super.onViewRecycled(holder)
        stopPreviewCycling(holder, restoreResting = false)
        holder.boundItem = null
        thumbnailLoader.cancel(holder.thumbView)
        holder.boundFolderPathKey?.let { oldKey ->
            folderCountLoader.cancelLocation(oldKey)
            holder.boundFolderPathKey = null
        }
    }

    private fun startPreviewCycling(holder: ItemHolder, item: BrowseItem) {
        stopPreviewCycling(holder, restoreResting = false)
        val previewRefs = item.previewVideoThumbnails()
        if (previewRefs.isEmpty()) return

        holder.cycleIndex = 0
        holder.didCycle = false
        val runnable = object : Runnable {
            override fun run() {
                if (!holder.root.isAttachedToWindow || !holder.root.hasFocus() || holder.boundItem?.id != item.id) {
                    return
                }
                val candidates = availablePreviewRefs(item)
                if (candidates.size > 1) {
                    holder.cycleIndex = (holder.cycleIndex + 1) % candidates.size
                    holder.didCycle = true
                    thumbnailLoader.loadCachedOnly(
                        imageView = holder.thumbView,
                        placeholder = holder.placeholderIcon,
                        ref = candidates[holder.cycleIndex],
                        targetWidth = holder.thumbWidth,
                        targetHeight = holder.thumbHeight,
                    )
                }
                holder.root.postDelayed(this, PREVIEW_CYCLE_INTERVAL_MS)
            }
        }
        holder.cycleRunnable = runnable
        holder.root.postDelayed(runnable, PREVIEW_CYCLE_START_DELAY_MS)
    }

    private fun stopPreviewCycling(holder: ItemHolder, restoreResting: Boolean) {
        holder.cycleRunnable?.let { holder.root.removeCallbacks(it) }
        holder.cycleRunnable = null
        val wasCycled = holder.didCycle
        holder.didCycle = false
        holder.cycleIndex = 0
        if (restoreResting && wasCycled) {
            val item = holder.boundItem ?: return
            thumbnailLoader.load(
                imageView = holder.thumbView,
                placeholder = holder.placeholderIcon,
                ref = item.thumbnail,
                targetWidth = holder.thumbWidth,
                targetHeight = holder.thumbHeight,
                fallbackVideoRef = item.fallbackVideoThumbnail(),
            )
        }
    }

    private fun availablePreviewRefs(item: BrowseItem): List<`is`.xyz.mpv.browser.model.ThumbnailRef> {
        val result = ArrayList<`is`.xyz.mpv.browser.model.ThumbnailRef>(6)
        val seenKeys = HashSet<String>(6)
        item.thumbnail?.let { primary ->
            if (thumbnailLoader.isCachedOnDisk(primary)) {
                val key = thumbnailLoader.cacheKey(primary)
                if (seenKeys.add(key)) result += primary
            }
        }
        for (frame in item.previewVideoThumbnails()) {
            if (thumbnailLoader.isCachedOnDisk(frame)) {
                val key = thumbnailLoader.cacheKey(frame)
                if (seenKeys.add(key)) result += frame
            }
        }
        return result
    }

    fun notifyFolderCountUpdated(pathKey: String) {
        val idx = currentList.indexOfFirst { it.childLocation?.pathKey == pathKey }
        if (idx >= 0) {
            notifyItemChanged(idx, PAYLOAD_FOLDER_COUNT)
        }
    }

    fun notifyFavoriteUpdated(favoriteKey: String) {
        currentList.forEachIndexed { idx, item ->
            if (FavoritesStore.keyOf(item) == favoriteKey) {
                notifyItemChanged(idx, PAYLOAD_FAVORITE)
            }
        }
    }

    fun notifyVideoDurationUpdated(durationKey: String) {
        currentList.forEachIndexed { idx, item ->
            val target = item.playbackTarget ?: return@forEachIndexed
            if (VideoDurationCache.keyOf(target) == durationKey) {
                notifyItemChanged(idx, PAYLOAD_VIDEO_DURATION)
            }
        }
    }

    fun requestVisibleFolderCounts(recyclerView: RecyclerView) {
        val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
        val first = lm.findFirstVisibleItemPosition()
        val last = lm.findLastVisibleItemPosition()
        if (first < 0 || last < first) return
        val list = currentList
        for (pos in first..minOf(last, list.lastIndex)) {
            val item = list[pos]
            val loc = countableLocationOf(item) ?: continue
            if (folderCountLoader.getCached(loc.pathKey) == null &&
                !folderCountLoader.isKnownUnavailable(loc.pathKey)
            ) {
                folderCountLoader.request(loc)
            }
        }
    }

    private fun countableLocationOf(item: BrowseItem): BrowseLocation? {
        if (item.kind != ItemKind.FOLDER) return null
        val loc = item.childLocation
        return if (loc is BrowseLocation.SmbFolder ||
            loc is BrowseLocation.UpnpFolder ||
            loc is BrowseLocation.LocalFolder
        ) loc else null
    }

    private fun bindBadge(holder: ItemHolder, item: BrowseItem) {
        if (item.kind == ItemKind.STORAGE) {
            holder.badgeView.setText(R.string.browser_badge_local)
            holder.badgeView.visibility = View.VISIBLE
            return
        }

        val serverLoc = item.childLocation
        val protocolBadge = when (serverLoc) {
            is BrowseLocation.UpnpFolder -> serverLoc.server.protocol.name
            is BrowseLocation.SmbServer -> serverLoc.server.protocol.name
            else -> null
        }
        if (item.kind == ItemKind.SERVER && protocolBadge != null) {
            holder.badgeView.text = protocolBadge
            holder.badgeView.visibility = View.VISIBLE
        } else {
            holder.badgeView.visibility = View.GONE
        }
    }

    private fun bindFolderMetaAndState(holder: ItemHolder, item: BrowseItem, triggerRequest: Boolean) {
        val countableLoc = countableLocationOf(item)
        val newFolderKey = countableLoc?.pathKey
        val prevKey = holder.boundFolderPathKey
        if (prevKey != null && prevKey != newFolderKey) {
            folderCountLoader.cancelLocation(prevKey)
        }
        holder.boundFolderPathKey = newFolderKey

        var folderCount: FolderCount? = null
        if (countableLoc != null && newFolderKey != null) {
            folderCount = folderCountLoader.getCached(newFolderKey)
            if (folderCount == null && triggerRequest && !folderCountLoader.isKnownUnavailable(newFolderKey)) {
                folderCountLoader.request(countableLoc)
            }
        }

        val favorited = isFavorite(item)
        holder.favoriteStarView?.visibility = if (favorited) View.VISIBLE else View.GONE

        val contentAlpha = if (folderCount?.isUseless == true) USELESS_FOLDER_ALPHA else 1.0f
        // Apply dimming to child views rather than itemView because DefaultItemAnimator overwrites itemView.alpha on add.
        holder.thumbView.alpha = contentAlpha
        holder.placeholderIcon.alpha = contentAlpha
        holder.badgeView.alpha = contentAlpha
        holder.titleView.alpha = contentAlpha
        holder.metaView.alpha = contentAlpha
        holder.favoriteStarView?.alpha = contentAlpha

        val showInlineStar = favorited && holder.favoriteStarView == null
        val metaText = buildMetadata(holder.root.context, item, folderCount, holder.metaView.textSize, showInlineStar)
        holder.metaView.text = metaText
        holder.metaView.visibility = if (metaText.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun buildMetadata(
        ctx: android.content.Context,
        item: BrowseItem,
        folderCount: FolderCount?,
        textSizePx: Float,
        showInlineStar: Boolean,
    ): CharSequence {
        if (item.kind == ItemKind.SERVER || item.kind == ItemKind.STORAGE) {
            return item.subtitle.orEmpty()
        }
        val sb = SpannableStringBuilder()
        fun appendSep() {
            if (sb.isNotEmpty()) sb.append(" · ")
        }

        item.subtitle?.takeIf { it.isNotBlank() }?.let {
            appendSep()
            sb.append(it)
        }
        if (folderCount != null) {
            appendSep()
            appendCompactFolderCount(sb, ctx, folderCount, textSizePx)
        }
        if (!item.isContainer) {
            videoDurationProvider(item)?.takeIf { it > 0 }?.let { dur ->
                appendSep()
                sb.append(VideoDurationCache.formatDuration(dur))
            }
        }
        if (!item.isContainer && item.sizeBytes > 0L) {
            appendSep()
            sb.append(Formatter.formatShortFileSize(ctx, item.sizeBytes))
        }
        if (item.lastModifiedMs > 0L) {
            appendSep()
            sb.append(dateFormatter.format(Date(item.lastModifiedMs)))
        }
        if (showInlineStar) {
            if (sb.isNotEmpty()) sb.append("  ")
            appendInlineIcon(sb, ctx, R.drawable.ic_meta_star_12, textSizePx, withLeadingThinSpace = false)
        }
        return sb
    }

    private fun appendCompactFolderCount(
        sb: SpannableStringBuilder,
        ctx: android.content.Context,
        count: FolderCount,
        textSizePx: Float,
    ) {
        if (!count.truncated && count.fileCount == 0 && count.folderCount == 0) {
            sb.append("Empty")
            return
        }
        if (count.truncated) {
            sb.append(">")
        }
        var wrotePart = false
        if (count.fileCount > 0 || (count.truncated && count.folderCount == 0)) {
            sb.append(count.fileCount.toString())
            appendInlineIcon(sb, ctx, R.drawable.ic_meta_file_12, textSizePx)
            wrotePart = true
        }
        if (count.folderCount > 0) {
            if (wrotePart) sb.append(", ")
            sb.append(count.folderCount.toString())
            appendInlineIcon(sb, ctx, R.drawable.ic_meta_folder_12, textSizePx)
        }
    }

    private fun appendInlineIcon(
        sb: SpannableStringBuilder,
        ctx: android.content.Context,
        drawableRes: Int,
        textSizePx: Float,
        withLeadingThinSpace: Boolean = true,
    ) {
        val drawable = ContextCompat.getDrawable(ctx, drawableRes)?.mutate() ?: return
        val size = (textSizePx * 0.95f).roundToInt().coerceAtLeast(1)
        drawable.setBounds(0, 0, size, size)
        if (withLeadingThinSpace) {
            sb.append('\u2009')
        }
        val start = sb.length
        sb.append('\uFFFC')
        sb.setSpan(ImageSpan(drawable, ImageSpan.ALIGN_BASELINE), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    class ItemHolder(
        val root: View,
        val thumbView: ImageView,
        val placeholderIcon: ImageView,
        val badgeView: TextView,
        val titleView: TextView,
        val metaView: TextView,
        val favoriteStarView: ImageView?,
        val thumbWidth: Int,
        val thumbHeight: Int,
        var boundFolderPathKey: String? = null,
        var boundItem: BrowseItem? = null,
        var cycleRunnable: Runnable? = null,
        var cycleIndex: Int = 0,
        var didCycle: Boolean = false,
    ) : RecyclerView.ViewHolder(root)

    companion object {
        private const val VIEW_TYPE_GRID = 1
        private const val VIEW_TYPE_LIST = 2
        private const val PAYLOAD_FOLDER_COUNT = "folder_count"
        private const val PAYLOAD_FAVORITE = "favorite"
        private const val PAYLOAD_VIDEO_DURATION = "video_duration"
        private const val PREVIEW_CYCLE_START_DELAY_MS = 600L
        private const val PREVIEW_CYCLE_INTERVAL_MS = 1_500L
        private const val USELESS_FOLDER_ALPHA = 0.42f

        private val DIFF = object : DiffUtil.ItemCallback<BrowseItem>() {
            override fun areItemsTheSame(oldItem: BrowseItem, newItem: BrowseItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: BrowseItem, newItem: BrowseItem): Boolean =
                oldItem == newItem
        }
    }
}
