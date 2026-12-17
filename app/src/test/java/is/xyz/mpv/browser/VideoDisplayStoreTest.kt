package `is`.xyz.mpv.browser

import `is`.xyz.mpv.VideoDisplayMode
import `is`.xyz.mpv.VideoFitMode
import `is`.xyz.mpv.VideoRotation
import `is`.xyz.mpv.VideoViewportScale
import `is`.xyz.mpv.VideoZoomLevel
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import `is`.xyz.mpv.browser.prefs.VideoDisplayStore
import `is`.xyz.mpv.sync.SyncMediaSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoDisplayStoreTest {
    @Test
    fun savesUpdatesListsAndForgetsVideoDisplayModes() {
        val backing = InMemoryKeyValueStore()
        backing.putString("other:key", "keep-me")
        val store = VideoDisplayStore(backing)

        val smbKey = "file:smb:nas:Media:b.mkv"
        val localKey = "file:local:/sdcard/a.mp4"
        store.updateRotation(smbKey, "NAS / Media / b.mkv", VideoRotation.CW_90)
        store.updateScale(smbKey, "NAS / Media / b.mkv", VideoViewportScale.Fit(VideoFitMode.COVER_START))
        store.updateScale(localKey, "/sdcard/a.mp4", VideoViewportScale.Zoom(VideoZoomLevel.STEP_3))

        assertEquals(
            VideoDisplayMode(VideoRotation.CW_90, VideoViewportScale.Fit(VideoFitMode.COVER_START)),
            store.get(smbKey),
        )
        assertEquals(
            VideoDisplayMode(VideoRotation.NORMAL, VideoViewportScale.Zoom(VideoZoomLevel.STEP_3)),
            store.get(localKey),
        )

        // Switching scale preserves rotation and mutating Fit/Zoom replaces the previous scale.
        store.updateScale(smbKey, "NAS / Media / b.mkv", VideoViewportScale.Zoom(VideoZoomLevel.STEP_2))
        assertEquals(
            VideoDisplayMode(VideoRotation.CW_90, VideoViewportScale.Zoom(VideoZoomLevel.STEP_2)),
            store.get(smbKey),
        )

        val listed = store.listEntries()
        assertEquals(2, listed.size)
        assertEquals("/sdcard/a.mp4", listed[0].displayPath)
        assertEquals("NAS / Media / b.mkv", listed[1].displayPath)

        // Resetting rotation preserves saved scale.
        store.updateRotation(smbKey, "NAS / Media / b.mkv", VideoRotation.NORMAL)
        assertEquals(
            VideoDisplayMode(VideoRotation.NORMAL, VideoViewportScale.Zoom(VideoZoomLevel.STEP_2)),
            store.get(smbKey),
        )

        // Normalizing default scale removes the entry when rotation is also NORMAL.
        store.updateScale(smbKey, "NAS / Media / b.mkv", VideoViewportScale.Fit(VideoFitMode.NORMAL))
        assertNull(store.get(smbKey))
        assertEquals(1, store.listEntries().size)

        store.updateScale(localKey, "/sdcard/a.mp4", VideoViewportScale.Zoom(VideoZoomLevel.FIT))
        assertTrue(store.listEntries().isEmpty())

        store.set("k1", "Alpha", VideoDisplayMode(VideoRotation.CW_90, VideoViewportScale.Fit(VideoFitMode.COVER_END)))
        store.forget("k1")
        assertTrue(store.listEntries().isEmpty())

        store.set("k1", "Alpha", VideoDisplayMode(VideoRotation.CW_90))
        store.set("k2", "Beta", VideoDisplayMode(VideoRotation.CCW_90, VideoViewportScale.Zoom(VideoZoomLevel.COVER)))
        store.forgetAll()
        assertTrue(store.listEntries().isEmpty())
        assertEquals("keep-me", backing.getString("other:key"))
    }

    @Test
    fun derivesMatchingCanonicalKeysAcrossEntryPoints() {
        val smbServer = RemoteServer("smb:nas:445", "NAS", Protocol.SMB, "192.168.1.20", 445)
        val smbTarget = PlaybackTarget.SmbFile(smbServer, "Media", "Clips/Portrait.mp4", "Portrait.mp4", 100L)
        val smbSync = SyncMediaSource.Smb(smbServer, "Media", "Clips/Portrait.mp4", 100L, "Portrait.mp4", emptyList(), SmbCredentials.GUEST)
        val fromTarget = VideoDisplayStore.fromPlaybackTarget(smbTarget)
        val fromSync = VideoDisplayStore.fromSyncMediaSource(smbSync)
        assertEquals(fromTarget.key, fromSync.key)
        assertEquals("NAS / Media / Clips/Portrait.mp4", fromTarget.displayPath)

        val localTarget = PlaybackTarget.LocalFile("/storage/emulated/0/Movies/Clip.mp4", "Clip.mp4")
        assertEquals(
            VideoDisplayStore.fromPlaybackTarget(localTarget).key,
            VideoDisplayStore.fromDirectFilepath("/storage/emulated/0/Movies/Clip.mp4")?.key,
        )

        val urlTarget = PlaybackTarget.DirectUrl("http://192.168.1.30:8200/clip.mkv", "clip.mkv")
        assertEquals(
            VideoDisplayStore.fromPlaybackTarget(urlTarget, "MediaServer / Videos").key,
            VideoDisplayStore.fromDirectFilepath("http://192.168.1.30:8200/clip.mkv", "clip.mkv")?.key,
        )

        assertNull(VideoDisplayStore.fromDirectFilepath("http://127.0.0.1:41234/smb/tok/clip.mp4"))
        assertNull(VideoDisplayStore.fromDirectFilepath("http://localhost:8080/video.mkv"))
    }
}
