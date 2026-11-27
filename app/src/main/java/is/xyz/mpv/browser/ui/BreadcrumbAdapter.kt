package `is`.xyz.mpv.browser.ui

import android.graphics.Typeface
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.databinding.ItemBreadcrumbBinding

class BreadcrumbAdapter(
    private val onCrumbClick: (Int) -> Unit,
    private val onMoveDownToContent: () -> Boolean = { false },
    private val onMoveRightToRightBar: () -> Boolean = { false },
) : RecyclerView.Adapter<BreadcrumbAdapter.Holder>() {
    private var crumbs: List<BrowseLocation> = emptyList()

    fun submitList(newCrumbs: List<BrowseLocation>) {
        crumbs = newCrumbs.toList()
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = crumbs.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemBreadcrumbBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val loc = crumbs[position]
        val isLast = position == crumbs.lastIndex
        val isSelectable = !isLast
        val isFocusableCrumb = isSelectable || crumbs.size == 1
        with(holder.binding) {
            crumbSeparator.visibility = if (position == 0) View.GONE else View.VISIBLE
            crumbLabel.text = loc.label
            crumbLabel.setTypeface(null, if (isLast) Typeface.BOLD else Typeface.NORMAL)
            crumbLabel.alpha = if (isLast) 1.0f else 0.78f
            crumbLabel.isFocusable = isFocusableCrumb
            crumbLabel.isClickable = isSelectable
            crumbLabel.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION && pos < crumbs.lastIndex) {
                    onCrumbClick(pos)
                }
            }
            crumbLabel.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val pos = holder.bindingAdapterPosition
                val deepestFocusable = (crumbs.lastIndex - 1).coerceAtLeast(0)
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        onMoveDownToContent()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> true
                    KeyEvent.KEYCODE_DPAD_LEFT -> pos <= 0
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (pos != RecyclerView.NO_POSITION && pos >= deepestFocusable) {
                            onMoveRightToRightBar()
                            true
                        } else {
                            false
                        }
                    }
                    else -> false
                }
            }
        }
    }

    class Holder(val binding: ItemBreadcrumbBinding) : RecyclerView.ViewHolder(binding.root)
}
