package `is`.xyz.mpv.browser.prefs

import `is`.xyz.mpv.browser.model.RemoteServer

data class SmbCredentials(
    val username: String,
    val password: String,
    val domain: String = "",
    val isGuest: Boolean = false,
) {
    companion object {
        val GUEST = SmbCredentials(username = "", password = "", domain = "", isGuest = true)
    }
}

data class SavedSmbCredentialEntry(
    val serverKey: String,
    val displayName: String,
    val username: String,
    val domain: String,
    val isGuest: Boolean,
)

class SmbCredentialStore(
    private val store: KeyValueStore,
    private val cipher: SecretCipher,
) {
    fun get(server: RemoteServer): SmbCredentials? {
        return readCreds(server.id) ?: readCreds("smb:${server.host}")
    }

    fun save(server: RemoteServer, creds: SmbCredentials) {
        val encPass = if (creds.isGuest || creds.password.isEmpty()) "" else cipher.encrypt(creds.password)
        val encoded = KvMapCodec.encode(
            mapOf(
                "displayName" to "${server.name} (${server.host})",
                "username" to creds.username,
                "password" to encPass,
                "domain" to creds.domain,
                "guest" to creds.isGuest.toString(),
            ),
        )
        store.putString(KEY_PREFIX + server.id, encoded)
    }

    fun listEntries(): List<SavedSmbCredentialEntry> =
        store.allKeys()
            .filter { it.startsWith(KEY_PREFIX) }
            .mapNotNull { fullKey ->
                val serverKey = fullKey.removePrefix(KEY_PREFIX)
                val fields = decodeFields(serverKey) ?: return@mapNotNull null
                SavedSmbCredentialEntry(
                    serverKey = serverKey,
                    displayName = fields["displayName"] ?: serverKey,
                    username = fields["username"].orEmpty(),
                    domain = fields["domain"].orEmpty(),
                    isGuest = fields["guest"] == "true",
                )
            }
            .sortedBy { it.displayName.lowercase() }

    fun forget(serverKey: String) {
        store.remove(KEY_PREFIX + serverKey)
    }

    fun forgetAll() {
        for (key in store.allKeys().filter { it.startsWith(KEY_PREFIX) }) {
            store.remove(key)
        }
    }

    private fun readCreds(serverKey: String): SmbCredentials? {
        val fields = decodeFields(serverKey) ?: return null
        val isGuest = fields["guest"] == "true"
        val encPass = fields["password"].orEmpty()
        val password = if (isGuest || encPass.isEmpty()) {
            ""
        } else {
            runCatching { cipher.decrypt(encPass) }.getOrNull() ?: return null
        }
        return SmbCredentials(
            username = fields["username"].orEmpty(),
            password = password,
            domain = fields["domain"].orEmpty(),
            isGuest = isGuest,
        )
    }

    private fun decodeFields(serverKey: String): Map<String, String>? {
        val raw = store.getString(KEY_PREFIX + serverKey) ?: return null
        return KvMapCodec.decode(raw)
    }

    companion object {
        private const val KEY_PREFIX = "smb_cred:"
    }
}
