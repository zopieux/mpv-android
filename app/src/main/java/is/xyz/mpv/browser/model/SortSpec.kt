package `is`.xyz.mpv.browser.model

enum class SortField {
    NAME,
    DATE_MODIFIED,
    SIZE,
}

enum class SortOrder {
    ASC,
    DESC,
}

data class SortSpec(
    val field: SortField = SortField.DATE_MODIFIED,
    val order: SortOrder = SortOrder.DESC,
) {
    companion object {
        val DEFAULT = SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC)

        val ALL_OPTIONS: List<SortSpec> = listOf(
            SortSpec(SortField.NAME, SortOrder.ASC),
            SortSpec(SortField.NAME, SortOrder.DESC),
            SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC),
            SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC),
            SortSpec(SortField.SIZE, SortOrder.ASC),
            SortSpec(SortField.SIZE, SortOrder.DESC),
        )
    }
}

object BrowseSorter {
    private val byNameComparator = Comparator<BrowseItem> { a, b ->
        val ci = a.name.lowercase().compareTo(b.name.lowercase())
        if (ci != 0) ci else a.name.compareTo(b.name)
    }

    fun sort(items: List<BrowseItem>, spec: SortSpec): List<BrowseItem> {
        val comparator = itemComparator(spec)
        val folders = items.filter { it.isContainer }.sortedWith(comparator)
        val files = items.filter { !it.isContainer }.sortedWith(comparator)
        return folders + files
    }

    private fun itemComparator(spec: SortSpec): Comparator<BrowseItem> {
        val primary = when (spec.field) {
            SortField.NAME -> byNameComparator
            SortField.DATE_MODIFIED -> Comparator<BrowseItem> { a, b ->
                a.lastModifiedMs.compareTo(b.lastModifiedMs)
            }
            SortField.SIZE -> Comparator<BrowseItem> { a, b ->
                a.sizeBytes.compareTo(b.sizeBytes)
            }
        }
        val ordered = if (spec.order == SortOrder.DESC) primary.reversed() else primary
        return if (spec.field == SortField.NAME) ordered else ordered.thenComparing(byNameComparator)
    }
}
