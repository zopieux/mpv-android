package `is`.xyz.mpv.browser

import org.junit.Assert.assertEquals
import org.junit.Test
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.model.BrowseSorter

class BrowseSorterTest {
    private val items = listOf(
        BrowseItem("f1", "beta.mkv", ItemKind.VIDEO, sizeBytes = 500, lastModifiedMs = 2000),
        BrowseItem("d1", "ZFolder", ItemKind.FOLDER, sizeBytes = 0, lastModifiedMs = 1000),
        BrowseItem("f2", "Alpha.mp4", ItemKind.VIDEO, sizeBytes = 1500, lastModifiedMs = 1000),
        BrowseItem("d2", "aFolder", ItemKind.FOLDER, sizeBytes = 0, lastModifiedMs = 3000),
        BrowseItem("f3", "gamma.flac", ItemKind.AUDIO, sizeBytes = 100, lastModifiedMs = 3000),
    )

    @Test
    fun defaultSortIsDateModifiedDescWithFoldersFirst() {
        val sorted = BrowseSorter.sort(items, SortSpec.DEFAULT)
        assertEquals(listOf("aFolder", "ZFolder", "gamma.flac", "beta.mkv", "Alpha.mp4"), sorted.map { it.name })
    }

    @Test
    fun allSixSortModesKeepFoldersFirst() {
        assertEquals(
            listOf("aFolder", "ZFolder", "Alpha.mp4", "beta.mkv", "gamma.flac"),
            BrowseSorter.sort(items, SortSpec(SortField.NAME, SortOrder.ASC)).map { it.name },
        )
        assertEquals(
            listOf("ZFolder", "aFolder", "gamma.flac", "beta.mkv", "Alpha.mp4"),
            BrowseSorter.sort(items, SortSpec(SortField.NAME, SortOrder.DESC)).map { it.name },
        )
        assertEquals(
            listOf("ZFolder", "aFolder", "Alpha.mp4", "beta.mkv", "gamma.flac"),
            BrowseSorter.sort(items, SortSpec(SortField.DATE_MODIFIED, SortOrder.ASC)).map { it.name },
        )
        assertEquals(
            listOf("aFolder", "ZFolder", "gamma.flac", "beta.mkv", "Alpha.mp4"),
            BrowseSorter.sort(items, SortSpec(SortField.DATE_MODIFIED, SortOrder.DESC)).map { it.name },
        )
        assertEquals(
            listOf("aFolder", "ZFolder", "gamma.flac", "beta.mkv", "Alpha.mp4"),
            BrowseSorter.sort(items, SortSpec(SortField.SIZE, SortOrder.ASC)).map { it.name },
        )
        assertEquals(
            listOf("aFolder", "ZFolder", "Alpha.mp4", "beta.mkv", "gamma.flac"),
            BrowseSorter.sort(items, SortSpec(SortField.SIZE, SortOrder.DESC)).map { it.name },
        )
    }
}
