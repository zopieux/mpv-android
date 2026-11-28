package `is`.xyz.mpv.browser.prefs

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
    fun allKeys(): Set<String>

    fun getAll(): Map<String, String> = buildMap {
        for (k in allKeys()) {
            getString(k)?.let { put(k, it) }
        }
    }

    fun putAll(entries: Map<String, String>) {
        for ((k, v) in entries) {
            putString(k, v)
        }
    }

    fun removeAll(keys: Collection<String>) {
        for (k in keys) {
            remove(k)
        }
    }

    fun clear() {
        removeAll(allKeys().toList())
    }
}

class SharedPreferencesKeyValueStore(
    private val prefs: SharedPreferences,
) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun allKeys(): Set<String> = prefs.all.keys.toSet()

    override fun getAll(): Map<String, String> = buildMap {
        for ((k, v) in prefs.all) {
            if (v is String) put(k, v)
        }
    }

    override fun putAll(entries: Map<String, String>) {
        if (entries.isEmpty()) return
        val editor = prefs.edit()
        for ((k, v) in entries) {
            editor.putString(k, v)
        }
        editor.apply()
    }

    override fun removeAll(keys: Collection<String>) {
        if (keys.isEmpty()) return
        val editor = prefs.edit()
        for (k in keys) {
            editor.remove(k)
        }
        editor.apply()
    }

    override fun clear() {
        prefs.edit().clear().apply()
    }
}

class InMemoryKeyValueStore : KeyValueStore {
    private val map = ConcurrentHashMap<String, String>()

    override fun getString(key: String): String? = map[key]

    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun remove(key: String) {
        map.remove(key)
    }

    override fun allKeys(): Set<String> = map.keys.toSet()

    override fun getAll(): Map<String, String> = map.toMap()

    override fun putAll(entries: Map<String, String>) {
        map.putAll(entries)
    }

    override fun removeAll(keys: Collection<String>) {
        for (k in keys) {
            map.remove(k)
        }
    }

    override fun clear() {
        map.clear()
    }
}

interface SecretCipher {
    fun encrypt(plainText: String): String
    fun decrypt(cipherText: String): String
}

class AndroidKeystoreCipher(
    private val alias: String = "mpv_smb_cred_key",
) : SecretCipher {
    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    override fun encrypt(plainText: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val encrypted = cipher.doFinal(plainText.toByteArray(StandardCharsets.UTF_8))
        val ivB64 = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val dataB64 = Base64.encodeToString(encrypted, Base64.NO_WRAP)
        return "$PREFIX:$ivB64:$dataB64"
    }

    override fun decrypt(cipherText: String): String {
        val parts = cipherText.split(':')
        require(parts.size == 3 && parts[0] == PREFIX) { "Unsupported ciphertext format" }
        val iv = Base64.decode(parts[1], Base64.NO_WRAP)
        val data = Base64.decode(parts[2], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(data), StandardCharsets.UTF_8)
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFIX = "v1"
    }
}

class NoopSecretCipher : SecretCipher {
    override fun encrypt(plainText: String): String =
        java.util.Base64.getEncoder().encodeToString(plainText.toByteArray(StandardCharsets.UTF_8))

    override fun decrypt(cipherText: String): String =
        String(java.util.Base64.getDecoder().decode(cipherText), StandardCharsets.UTF_8)
}

internal object KvMapCodec {
    fun encode(fields: Map<String, String>): String =
        fields.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    fun decode(raw: String): Map<String, String> {
        if (raw.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            if (eq <= 0) continue
            val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
            val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
            out[k] = v
        }
        return out
    }
}
