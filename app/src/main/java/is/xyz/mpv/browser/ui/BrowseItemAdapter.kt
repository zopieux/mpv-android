package `is`.xyz.mpv.browser.ui

import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import `is`.xyz.mpv.R
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.FolderCountFormatter
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.prefs.LayoutMode
import `is`.xyz.mpv.databinding.ItemBrowseGridBinding
import `is`.xyz.mpv.databinding.ItemBrowseListBinding
import java.text.DateFormat
import java.util.Date

class BrowseItemAdapter(
    private val thumbnailLoader: ThumbnailLoader,
    private val folderCountLoader: FolderCountLoader,
    private val onItemClick: (BrowseItem) -> Unit,
    private val onItemFocused: (Int, BrowseItem) -> Unit = { _, _ -> },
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
            ItemHolder(b.root, b.thumbView, b.placeholderIcon, b.badgeView, b.titleView, b.metaView, 320, 180)
        } else {
            val b = ItemBrowseListBinding.inflate(inflater, parent, false)
            ItemHolder(b.root, b.thumbView, b.placeholderIcon, b.badgeView, b.titleView, b.metaView, 144, 96)
        }
    }

    override fun onBindViewHolder(holder: ItemHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.contains(PAYLOAD_FOLDER_COUNT)) {
            bindBadge(holder, getItem(position), triggerRequest = false)
            return
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun onBindViewHolder(holder: ItemHolder, position: Int) {
        val item = getItem(position)
        val ctx = holder.root.context
        holder.titleView.text = item.name

        holder.placeholderIcon.setImageResource(
            when (item.kind) {
                ItemKind.SERVER -> R.drawable.ic_dns_24
                ItemKind.FOLDER -> R.drawable.ic_folder_white_48dp
                ItemKind.AUDIO -> R.drawable.ic_music_note_24
                ItemKind.VIDEO, ItemKind.PLAYLIST -> R.drawable.ic_movie_24
            },
        )

        holder.metaView.text = buildMetadata(ctx, item)
        holder.metaView.visibility = if (holder.metaView.text.isEmpty()) View.GONE else View.VISIBLE

        // Register in-view thumbnails before queueing background folder counts so priority gating sees them.
        thumbnailLoader.load(
            imageView = holder.thumbView,
            placeholder = holder.placeholderIcon,
            ref = item.thumbnail,
            targetWidth = holder.thumbWidth,
            targetHeight = holder.thumbHeight,
            fallbackVideoRef = item.fallbackVideoThumbnail(),
        )
        bindBadge(holder, item, triggerRequest = true)

        holder.root.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onItemClick(getItem(pos))
            }
        }
        holder.root.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onItemFocused(pos, getItem(pos))
                }
            }
        }
    }

    override fun onViewRecycled(holder: ItemHolder) {
        super.onViewRecycled(holder)
        thumbnailLoader.cancel(holder.thumbView)
        holder.boundFolderPathKey?.let { oldKey ->
            folderCountLoader.cancelLocation(oldKey)
            holder.boundFolderPathKey = null
        }
    }

    fun notifyFolderCountUpdated(pathKey: String) {
        val idx = currentList.indexOfFirst { it.childLocation?.pathKey == pathKey }
        if (idx >= 0) {
            notifyItemChanged(idx, PAYLOAD_FOLDER_COUNT)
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
        return if (loc is BrowseLocation.SmbFolder || loc is BrowseLocation.UpnpFolder) loc else null
    }

    private fun bindBadge(holder: ItemHolder, item: BrowseItem, triggerRequest: Boolean) {
        val countableLoc = countableLocationOf(item)
        val newFolderKey = countableLoc?.pathKey
        val prevKey = holder.boundFolderPathKey
        if (prevKey != null && prevKey != newFolderKey) {
            folderCountLoader.cancelLocation(prevKey)
        }
        holder.boundFolderPathKey = newFolderKey

        val serverLoc = item.childLocation
        val protocolBadge = when (serverLoc) {
            is BrowseLocation.UpnpFolder -> serverLoc.server.protocol.name
            is BrowseLocation.SmbServer -> serverLoc.server.protocol.name
            else -> null
        }
        if (item.kind == ItemKind.SERVER && protocolBadge != null) {
            holder.badgeView.text = protocolBadge
            holder.badgeView.visibility = View.VISIBLE
            return
        }

        if (countableLoc != null && newFolderKey != null) {
            val cached = folderCountLoader.getCached(newFolderKey)
            if (cached != null) {
                holder.badgeView.text = FolderCountFormatter.format(cached)
                holder.badgeView.visibility = View.VISIBLE
            } else {
                holder.badgeView.visibility = View.GONE
                if (triggerRequest && !folderCountLoader.isKnownUnavailable(newFolderKey)) {
                    folderCountLoader.request(countableLoc)
                }
            }
        } else {
            holder.badgeView.visibility = View.GONE
        }
    }

    private fun buildMetadata(ctx: android.content.Context, item: BrowseItem): String {
        if (item.kind == ItemKind.SERVER) {
            return item.subtitle.orEmpty()
        }
        val parts = mutableListOf<String>()
        if (!item.isContainer && item.sizeBytes > 0L) {
            parts += Formatter.formatShortFileSize(ctx, item.sizeBytes)
        }
        if (item.lastModifiedMs > 0L) {
            parts += dateFormatter.format(Date(item.lastModifiedMs))
        }
        return parts.joinToString(" · ")
    }

    class ItemHolder(
        val root: View,
        val thumbView: ImageView,
        val placeholderIcon: ImageView,
        val badgeView: TextView,
        val titleView: TextView,
        val metaView: TextView,
        val thumbWidth: Int,
        val thumbHeight: Int,
        var boundFolderPathKey: String? = null,
    ) : RecyclerView.ViewHolder(root)

    companion object {
        private const val VIEW_TYPE_GRID = 1
        private const val VIEW_TYPE_LIST = 2
        private const val PAYLOAD_FOLDER_COUNT = "folder_count"

        private val DIFF = object : DiffUtil.ItemCallback<BrowseItem>() {
            override fun areItemsTheSame(oldItem: BrowseItem, newItem: BrowseItem): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: BrowseItem, newItem: BrowseItem): Boolean =
                oldItem == newItem
        }
    }
}
