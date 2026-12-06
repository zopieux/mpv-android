package `is`.xyz.mpv.browser

import `is`.xyz.mpv.VideoRotation
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.prefs.VideoRotationStore
import `is`.xyz.mpv.sync.SyncMediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRotationStoreTest {
    @Test
    fun savesListsAndForgetsNonNormalRotations() {
        val backing = InMemoryKeyValueStore()
        backing.putString("other:key", "keep-me")
        val store = VideoRotationStore(backing)

        store.set("file:smb:nas:Media:b.mkv", "NAS / Media / b.mkv", VideoRotation.CW_90)
        store.set("file:local:/sdcard/a.mp4", "/sdcard/a.mp4", VideoRotation.CCW_90)
        assertEquals(VideoRotation.CW_90, store.get("file:smb:nas:Media:b.mkv"))
        assertEquals(VideoRotation.CCW_90, store.get("file:local:/sdcard/a.mp4"))

        val listed = store.listEntries()
        assertEquals(2, listed.size)
        assertEquals("/sdcard/a.mp4", listed[0].displayPath)
        assertEquals("NAS / Media / b.mkv", listed[1].displayPath)

        store.set("file:smb:nas:Media:b.mkv", "NAS / Media / b.mkv", VideoRotation.NORMAL)
        assertNull(store.get("file:smb:nas:Media:b.mkv"))
        assertEquals(1, store.listEntries().size)

        store.forget("file:local:/sdcard/a.mp4")
        assertTrue(store.listEntries().isEmpty())

        store.set("k1", "Alpha", VideoRotation.CW_90)
        store.set("k2", "Beta", VideoRotation.CCW_90)
        store.forgetAll()
        assertTrue(store.listEntries().isEmpty())
        assertEquals("keep-me", backing.getString("other:key"))
    }

    @Test
    fun derivesMatchingCanonicalKeysAcrossEntryPoints() {
        val smbServer = RemoteServer("smb:nas:445", "NAS", Protocol.SMB, "192.168.1.20", 445)
        val smbTarget = PlaybackTarget.SmbFile(smbServer, "Media", "Clips/Portrait.mp4", "Portrait.mp4", 100L)
        val smbSync = SyncMediaSource.Smb(smbServer, "Media", "Clips/Portrait.mp4", 100L, "Portrait.mp4", emptyList(), SmbCredentials.GUEST)
        val fromTarget = VideoRotationStore.fromPlaybackTarget(smbTarget)
        val fromSync = VideoRotationStore.fromSyncMediaSource(smbSync)
        assertEquals(fromTarget.key, fromSync.key)
        assertEquals("NAS / Media / Clips/Portrait.mp4", fromTarget.displayPath)

        val localTarget = PlaybackTarget.LocalFile("/storage/emulated/0/Movies/Clip.mp4", "Clip.mp4")
        assertEquals(
            VideoRotationStore.fromPlaybackTarget(localTarget).key,
            VideoRotationStore.fromDirectFilepath("/storage/emulated/0/Movies/Clip.mp4")?.key,
        )

        val urlTarget = PlaybackTarget.DirectUrl("http://192.168.1.30:8200/clip.mkv", "clip.mkv")
        assertEquals(
            VideoRotationStore.fromPlaybackTarget(urlTarget, "MediaServer / Videos").key,
            VideoRotationStore.fromDirectFilepath("http://192.168.1.30:8200/clip.mkv", "clip.mkv")?.key,
        )

        assertNull(VideoRotationStore.fromDirectFilepath("http://127.0.0.1:41234/smb/tok/clip.mp4"))
        assertNull(VideoRotationStore.fromDirectFilepath("http://localhost:8080/video.mkv"))
    }
}
