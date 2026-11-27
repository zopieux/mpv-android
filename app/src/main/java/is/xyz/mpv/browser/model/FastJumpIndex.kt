package `is`.xyz.mpv.browser.model

import java.text.Normalizer
import java.util.Calendar
import java.util.TimeZone

data class FastJumpEntry(
    val label: String,
    val targetIndex: Int,
)

object FastJumpIndex {
    private const val MB = 1024L * 1024L
    private const val GB = 1024L * MB

    private val MONTH_ABBR = arrayOf(
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec",
    )

    private val SIZE_BUCKETS = listOf(
        1L * MB to "<1M",
        10L * MB to "1M",
        100L * MB to "10M",
        500L * MB to "100M",
        1L * GB to "500M",
        2L * GB to "1G",
        5L * GB to "2G",
        10L * GB to "5G",
        20L * GB to "10G",
        Long.MAX_VALUE to "20G+",
    )

    private data class DateGranularity(
        val byMonth: Boolean,
        val includeYearWithMonth: Boolean,
    )

    fun build(
        sortedItems: List<BrowseItem>,
        sortSpec: SortSpec,
        maxSlots: Int,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): List<FastJumpEntry> {
        if (sortedItems.isEmpty() || maxSlots <= 0) return emptyList()

        val rawEntries = when (sortSpec.field) {
            SortField.NAME -> buildNameEntries(sortedItems, sortSpec.order)
            SortField.DATE_MODIFIED -> buildDateEntries(sortedItems, sortSpec.order, timeZone)
            SortField.SIZE -> buildSizeEntries(sortedItems, sortSpec.order)
        }

        if (rawEntries.size < 2) return emptyList()
        return sampleBuckets(rawEntries, maxSlots)
    }

    fun labelForItem(
        item: BrowseItem,
        sortSpec: SortSpec,
        sortedItems: List<BrowseItem>,
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String = when (sortSpec.field) {
        SortField.NAME -> nameBucket(item.name)
        SortField.DATE_MODIFIED -> {
            if (item.lastModifiedMs <= 0L) {
                "—"
            } else {
                val gran = detectDateGranularity(sortedItems, timeZone) ?: return "—"
                val cal = Calendar.getInstance(timeZone)
                dateBucket(item.lastModifiedMs, gran, cal).second
            }
        }
        SortField.SIZE -> {
            if (item.isContainer) {
                "Dir"
            } else {
                SIZE_BUCKETS[sizeBucketIndex(item.sizeBytes)].second
            }
        }
    }

    private fun buildNameEntries(sortedItems: List<BrowseItem>, order: SortOrder): List<FastJumpEntry> {
        val firstIndexByBucket = HashMap<String, Int>()
        sortedItems.forEachIndexed { index, item ->
            firstIndexByBucket.putIfAbsent(nameBucket(item.name), index)
        }
        val canonical = listOf("#") + ('A'..'Z').map { it.toString() }
        val ordered = if (order == SortOrder.DESC) canonical.asReversed() else canonical
        return ordered.mapNotNull { label ->
            firstIndexByBucket[label]?.let { idx -> FastJumpEntry(label, idx) }
        }
    }

    private fun nameBucket(name: String): String {
        val trimmed = name.trimStart()
        if (trimmed.isEmpty()) return "#"
        val normalized = Normalizer.normalize(trimmed.substring(0, 1), Normalizer.Form.NFD)
        val ch = normalized.firstOrNull()?.uppercaseChar() ?: return "#"
        return if (ch in 'A'..'Z') ch.toString() else "#"
    }

    private fun detectDateGranularity(sortedItems: List<BrowseItem>, timeZone: TimeZone): DateGranularity? {
        val cal = Calendar.getInstance(timeZone)
        val distinctYears = HashSet<Int>()
        val distinctYearMonths = HashSet<Int>()
        for (item in sortedItems) {
            if (item.lastModifiedMs <= 0L) continue
            cal.timeInMillis = item.lastModifiedMs
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH)
            distinctYears += year
            distinctYearMonths += year * 12 + month
        }
        if (distinctYears.isEmpty()) return null
        return when {
            distinctYears.size == 1 -> DateGranularity(byMonth = true, includeYearWithMonth = false)
            distinctYears.size == 2 && distinctYearMonths.size >= 3 ->
                DateGranularity(byMonth = true, includeYearWithMonth = true)
            else -> DateGranularity(byMonth = false, includeYearWithMonth = false)
        }
    }

    private fun dateBucket(lastModifiedMs: Long, gran: DateGranularity, cal: Calendar): Pair<Int, String> {
        cal.timeInMillis = lastModifiedMs
        val year = cal.get(Calendar.YEAR)
        if (!gran.byMonth) return year to year.toString()
        val month = cal.get(Calendar.MONTH)
        val key = year * 12 + month
        val monthLabel = MONTH_ABBR[month]
        val label = if (gran.includeYearWithMonth) {
            "$monthLabel'${(year % 100).toString().padStart(2, '0')}"
        } else {
            monthLabel
        }
        return key to label
    }

    private fun buildDateEntries(
        sortedItems: List<BrowseItem>,
        order: SortOrder,
        timeZone: TimeZone,
    ): List<FastJumpEntry> {
        val gran = detectDateGranularity(sortedItems, timeZone) ?: return emptyList()
        val cal = Calendar.getInstance(timeZone)
        val firstIndexByKey = HashMap<Int, Int>()
        val labelByKey = HashMap<Int, String>()
        var firstUndatedIndex: Int? = null

        sortedItems.forEachIndexed { index, item ->
            if (item.lastModifiedMs <= 0L) {
                if (firstUndatedIndex == null) firstUndatedIndex = index
            } else {
                val (key, label) = dateBucket(item.lastModifiedMs, gran, cal)
                firstIndexByKey.putIfAbsent(key, index)
                labelByKey.putIfAbsent(key, label)
            }
        }

        // Sort keys chronologically so the rail remains monotonic even when folders precede newer files.
        val orderedKeys = if (order == SortOrder.DESC) {
            firstIndexByKey.keys.sortedDescending()
        } else {
            firstIndexByKey.keys.sorted()
        }

        val entries = orderedKeys.mapTo(ArrayList(orderedKeys.size + 1)) { key ->
            FastJumpEntry(labelByKey.getValue(key), firstIndexByKey.getValue(key))
        }
        if (firstUndatedIndex != null) {
            entries += FastJumpEntry("—", firstUndatedIndex!!)
        }
        return entries
    }

    private fun sizeBucketIndex(sizeBytes: Long): Int {
        val idx = SIZE_BUCKETS.indexOfFirst { sizeBytes < it.first }
        return if (idx >= 0) idx else SIZE_BUCKETS.lastIndex
    }

    private fun buildSizeEntries(sortedItems: List<BrowseItem>, order: SortOrder): List<FastJumpEntry> {
        var firstDirIndex: Int? = null
        val firstByBucket = HashMap<Int, Int>()
        sortedItems.forEachIndexed { index, item ->
            if (item.isContainer) {
                if (firstDirIndex == null) firstDirIndex = index
            } else {
                firstByBucket.putIfAbsent(sizeBucketIndex(item.sizeBytes), index)
            }
        }
        val bucketRange = if (order == SortOrder.DESC) {
            SIZE_BUCKETS.lastIndex downTo 0
        } else {
            0..SIZE_BUCKETS.lastIndex
        }
        val entries = ArrayList<FastJumpEntry>()
        if (firstDirIndex != null && firstByBucket.isNotEmpty()) {
            entries += FastJumpEntry("Dir", firstDirIndex!!)
        }
        for (idx in bucketRange) {
            firstByBucket[idx]?.let { pos ->
                entries += FastJumpEntry(SIZE_BUCKETS[idx].second, pos)
            }
        }
        return entries
    }

    internal fun sampleBuckets(entries: List<FastJumpEntry>, maxSlots: Int): List<FastJumpEntry> {
        if (entries.size <= maxSlots) return entries
        if (maxSlots <= 0) return emptyList()
        if (maxSlots == 1) return listOf(entries.first())

        val last = entries.lastIndex.toLong()
        val denom = (maxSlots - 1).toLong()
        return List(maxSlots) { k ->
            val idx = (((k.toLong() * last) + denom / 2L) / denom).toInt()
            entries[idx]
        }
    }
}
