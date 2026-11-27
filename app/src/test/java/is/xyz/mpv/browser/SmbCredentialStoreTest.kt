package `is`.xyz.mpv.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import `is`.xyz.mpv.browser.model.Protocol
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.InMemoryKeyValueStore
import `is`.xyz.mpv.browser.prefs.NoopSecretCipher
import `is`.xyz.mpv.browser.prefs.SmbCredentialStore
import `is`.xyz.mpv.browser.prefs.SmbCredentials

class SmbCredentialStoreTest {
    private val nas = RemoteServer("smb:nas:445", "NAS", Protocol.SMB, "192.168.1.10", 445)

    @Test
    fun saveListDecryptAndForgetCredentials() {
        val kv = InMemoryKeyValueStore()
        val store = SmbCredentialStore(kv, NoopSecretCipher())

        assertNull(store.get(nas))
        val creds = SmbCredentials("alex", "s3cr3t!", "WORKGROUP", isGuest = false)
        store.save(nas, creds)

        val rawValue = kv.getString(kv.allKeys().single())!!
        assertNotEquals(-1, rawValue.indexOf("alex"))
        assertEquals(-1, rawValue.indexOf("s3cr3t!"))

        assertEquals(creds, store.get(nas))
        val entries = store.listEntries()
        assertEquals(1, entries.size)
        assertEquals("alex", entries[0].username)
        assertEquals("WORKGROUP", entries[0].domain)

        store.forget(entries[0].serverKey)
        assertNull(store.get(nas))
        assertTrue(store.listEntries().isEmpty())
    }
}
