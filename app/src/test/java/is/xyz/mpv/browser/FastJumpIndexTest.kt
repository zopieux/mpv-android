package `is`.xyz.mpv.browser

import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseSorter
import `is`.xyz.mpv.browser.model.FastJumpIndex
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class FastJumpIndexTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun item(
        name: String,
        kind: ItemKind = ItemKind.VIDEO,
        size: Long = 0L,
        modifiedMs: Long = 0L,
    ) = BrowseItem(
        id = name,
        name = name,
        kind = kind,
        sizeBytes = size,
        lastModifiedMs = modifiedMs,
    )

    private fun utcMs(year: Int, monthOneBased: Int, day: Int = 10): Long =
        Calendar.getInstance(utc).apply {
            clear()
            set(year, monthOneBased - 1, day, 12, 0, 0)
        }.timeInMillis

    @Test
    fun nameSortBuildsPresentBucketsNormalizesAccentsAndSamplesToFitHeight() {
        val raw = listOf(
            item("2001.mkv"),
            item("_intro.mp4"),
            item("Alpha.mkv"),
            item("Épisode.mkv"),
            item("zebra.mkv"),
            item("Archive", kind = ItemKind.FOLDER),
        )
        val ascSorted = BrowseSorter.sort(raw, SortSpec(SortField.NAME, SortOrder.ASC))
        val ascEntries = FastJumpIndex.build(ascSorted, SortSpec(SortField.NAME, SortOrder.ASC), maxSlots = 27)
        assertEquals(listOf("#", "A", "E", "Z"), ascEntries.map { it.label })
        assertEquals(ascSorted.indexOfFirst { it.name == "Archive" }, ascEntries[1].targetIndex)
        assertEquals(ascSorted.indexOfFirst { it.name == "Épisode.mkv" }, ascEntries[2].targetIndex)

        val descSorted = BrowseSorter.sort(raw, SortSpec(SortField.NAME, SortOrder.DESC))
        val descEntries = FastJumpIndex.build(descSorted, SortSpec(SortField.NAME, SortOrder.DESC), maxSlots = 27)
        assertEquals(listOf("Z", "E", "A", "#"), descEntries.map { it.label })

        val fullAlphabet = listOf(item("007.mkv")) + ('A'..'Z').map { item("${it}_movie.mkv") }
        val sortedFull = BrowseSorter.sort(fullAlphabet, SortSpec(SortField.NAME, SortOrder.ASC))
        val sampled = FastJumpIndex.build(sortedFull, SortSpec(SortField.NAME, SortOrder.ASC), maxSlots = 12)
        assertEquals(12, sampled.size)
        assertEquals("#", sampled.first().label)
        assertEquals("Z", sampled.last().label)
        for (i in 1 until sampled.size) {
            assertTrue(sampled[i].targetIndex > sampled[i - 1].targetIndex)
        }
    }

    @Test
    fun dateModifiedAdaptsGranularityAndKeepsChronologicalOrderAcrossFolders() {
        val singleYearRaw = listOf(
            item("a.mkv", modifiedMs = utcMs(2025, 2)),
            item("b.mkv", modifiedMs = utcMs(2025, 10)),
            item("c.mkv", modifiedMs = utcMs(2025, 12)),
        )
        val singleYearSpec = SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC)
        val singleYearSorted = BrowseSorter.sort(singleYearRaw, singleYearSpec)
        val singleYearEntries = FastJumpIndex.build(singleYearSorted, singleYearSpec, maxSlots = 20, timeZone = utc)
        assertEquals(listOf("Dec", "Oct", "Feb"), singleYearEntries.map { it.label })

        val twoYearRaw = listOf(
            item("p1.mkv", modifiedMs = utcMs(2024, 1)),
            item("p2.mkv", modifiedMs = utcMs(2024, 11)),
            item("p3.mkv", modifiedMs = utcMs(2025, 3)),
        )
        val twoYearSorted = BrowseSorter.sort(twoYearRaw, SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC))
        val twoYearEntries = FastJumpIndex.build(twoYearSorted, SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC), maxSlots = 20, timeZone = utc)
        assertEquals(listOf("Jan'24", "Nov'24", "Mar'25"), twoYearEntries.map { it.label })

        val multiYearRaw = listOf(
            item("OldFolder", kind = ItemKind.FOLDER, modifiedMs = utcMs(2022, 6)),
            item("f2024.mkv", modifiedMs = utcMs(2024, 5)),
            item("f2025.mkv", modifiedMs = utcMs(2025, 8)),
            item("undated.mkv", modifiedMs = 0L),
        )
        val multiYearSorted = BrowseSorter.sort(multiYearRaw, singleYearSpec)
        val multiYearEntries = FastJumpIndex.build(multiYearSorted, singleYearSpec, maxSlots = 20, timeZone = utc)
        assertEquals(listOf("2025", "2024", "2022", "—"), multiYearEntries.map { it.label })
        assertEquals(multiYearSorted.indexOfFirst { it.name == "OldFolder" }, multiYearEntries[2].targetIndex)
        assertEquals("2025", FastJumpIndex.labelForItem(multiYearSorted.first { it.name == "f2025.mkv" }, singleYearSpec, multiYearSorted, utc))
        assertEquals("—", FastJumpIndex.labelForItem(multiYearSorted.first { it.name == "undated.mkv" }, singleYearSpec, multiYearSorted, utc))
    }

    @Test
    fun sizeSortBuildsDirectoryAndSizeBucketsAndHandlesEmptyOrSingleBucket() {
        val mb = 1024L * 1024L
        val gb = 1024L * mb
        val raw = listOf(
            item("Extras", kind = ItemKind.FOLDER, size = 0L),
            item("tiny.mp4", size = 500_000L),
            item("small.mp4", size = 5L * mb),
            item("med.mkv", size = 50L * mb),
            item("hd.mkv", size = 200L * mb),
            item("subgb.mkv", size = 700L * mb),
            item("f1g.mkv", size = (1.5 * gb).toLong()),
            item("f2g.mkv", size = 3L * gb),
            item("f5g.mkv", size = 7L * gb),
            item("f10g.mkv", size = 15L * gb),
            item("remux.mkv", size = 25L * gb),
        )

        val descSpec = SortSpec(SortField.SIZE, SortOrder.DESC)
        val descSorted = BrowseSorter.sort(raw, descSpec)
        val descEntries = FastJumpIndex.build(descSorted, descSpec, maxSlots = 20)
        assertEquals(
            listOf("Dir", "20G+", "10G", "5G", "2G", "1G", "500M", "100M", "10M", "1M", "<1M"),
            descEntries.map { it.label },
        )
        assertEquals("Dir", FastJumpIndex.labelForItem(descSorted.first(), descSpec, descSorted))
        assertEquals("20G+", FastJumpIndex.labelForItem(descSorted.first { it.name == "remux.mkv" }, descSpec, descSorted))

        val ascSpec = SortSpec(SortField.SIZE, SortOrder.ASC)
        val ascSorted = BrowseSorter.sort(raw, ascSpec)
        val ascEntries = FastJumpIndex.build(ascSorted, ascSpec, maxSlots = 20)
        assertEquals(
            listOf("Dir", "<1M", "1M", "10M", "100M", "500M", "1G", "2G", "5G", "10G", "20G+"),
            ascEntries.map { it.label },
        )

        assertEquals(emptyList<Any>(), FastJumpIndex.build(emptyList(), descSpec, maxSlots = 10))
        val singleBucket = listOf(item("Alpha.mkv"), item("Avocado.mkv"))
        assertEquals(emptyList<Any>(), FastJumpIndex.build(singleBucket, SortSpec(SortField.NAME, SortOrder.ASC), maxSlots = 10))
    }
}
