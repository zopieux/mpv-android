package `is`.xyz.mpv.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.SortField
import `is`.xyz.mpv.browser.model.SortOrder
import `is`.xyz.mpv.browser.model.SortSpec
import `is`.xyz.mpv.browser.prefs.FolderSortStore
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore

class FolderSortStoreTest {
    private val server = RemoteServer("smb:nas:445", "NAS", Protocol.SMB, "192.168.1.10", 445)
    private val smbRoot = BrowseLocation.SmbServer(server)
    private val share = smbRoot.share("Media")
    private val parentDir = share.child("Movies")
    private val childDir = parentDir.child("Action")

    @Test
    fun sortAppliesToChildrenAndCanBeOverriddenAndForgotten() {
        val store = FolderSortStore(InMemoryKeyValueStore())
        val childCrumb = listOf(BrowseLocation.Root, smbRoot, share, parentDir, childDir)

        val initial = store.resolveSort(childCrumb)
        assertEquals(SortSpec.DEFAULT, initial.spec)
        assertFalse(initial.inherited)

        val parentSort = SortSpec(SortField.NAME, SortOrder.ASC)
        store.setSort(parentDir, "Browse / NAS / Media / Movies", parentSort)

        val inherited = store.resolveSort(childCrumb)
        assertEquals(parentSort, inherited.spec)
        assertTrue(inherited.inherited)
        assertEquals(parentDir.pathKey, inherited.ownerPathKey)

        val childOverride = SortSpec(SortField.SIZE, SortOrder.DESC)
        store.setSort(childDir, "Browse / NAS / Media / Movies / Action", childOverride)
        val overridden = store.resolveSort(childCrumb)
        assertEquals(childOverride, overridden.spec)
        assertFalse(overridden.inherited)

        assertEquals(2, store.listEntries().size)
        store.forget(childDir.pathKey)
        val afterForgetChild = store.resolveSort(childCrumb)
        assertEquals(parentSort, afterForgetChild.spec)
        assertTrue(afterForgetChild.inherited)

        store.forgetAll()
        assertTrue(store.listEntries().isEmpty())
        assertEquals(SortSpec.DEFAULT, store.resolveSort(childCrumb).spec)
    }
}
