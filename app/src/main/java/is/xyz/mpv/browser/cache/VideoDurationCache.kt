package `is`.xyz.mpv.browser.cache

import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.prefs.KeyValueStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

class VideoDurationCache(
    private val store: KeyValueStore,
    private val callbackDispatcher: CoroutineDispatcher = Dispatchers.Main,
) {
    private val memory = ConcurrentHashMap<String, Int>()
    private val listeners = CopyOnWriteArrayList<(String, Int) -> Unit>()

    init {
        for ((fullKey, rawVal) in store.getAll()) {
            if (!fullKey.startsWith(KEY_PREFIX)) continue
            val sec = rawVal.toIntOrNull() ?: continue
            if (sec > 0 || sec == DURATION_UNAVAILABLE) {
                memory[fullKey.removePrefix(KEY_PREFIX)] = sec
            }
        }
    }

    fun get(target: PlaybackTarget): Int? = memory[keyOf(target)]?.takeIf { it > 0 }

    fun getByKey(key: String): Int? = memory[key]?.takeIf { it > 0 }

    fun hasRecord(target: PlaybackTarget): Boolean = memory.containsKey(keyOf(target))

    fun addListener(listener: (key: String, durationSeconds: Int) -> Unit) {
        listeners += listener
    }

    fun removeListener(listener: (key: String, durationSeconds: Int) -> Unit) {
        listeners -= listener
    }

    suspend fun put(target: PlaybackTarget, durationSeconds: Int) {
        if (durationSeconds <= 0) {
            markUnavailable(target)
            return
        }
        val key = keyOf(target)
        val prev = memory.put(key, durationSeconds)
        if (prev != durationSeconds) {
            store.putString(KEY_PREFIX + key, durationSeconds.toString())
            if (listeners.isNotEmpty()) {
                withContext(callbackDispatcher) {
                    for (listener in listeners) {
                        listener(key, durationSeconds)
                    }
                }
            }
        }
    }

    fun markUnavailable(target: PlaybackTarget) {
        val key = keyOf(target)
        val prev = memory.putIfAbsent(key, DURATION_UNAVAILABLE)
        if (prev == null) {
            store.putString(KEY_PREFIX + key, DURATION_UNAVAILABLE.toString())
        }
    }

    fun removeTargets(targets: Collection<PlaybackTarget>) {
        if (targets.isEmpty()) return
        val storeKeys = ArrayList<String>(targets.size)
        for (target in targets) {
            val key = keyOf(target)
            memory.remove(key)
            storeKeys += KEY_PREFIX + key
        }
        store.removeAll(storeKeys)
    }

    companion object {
        private const val KEY_PREFIX = "vdur:"
        private const val DURATION_UNAVAILABLE = -1

        fun keyOf(target: PlaybackTarget): String = when (target) {
            is PlaybackTarget.DirectUrl -> "http:${target.url}"
            is PlaybackTarget.LocalFile -> "local:${target.path}:${target.sizeBytes}"
            is PlaybackTarget.SmbFile -> "smb:${target.server.id}:${target.share}:${target.path}:${target.sizeBytes}"
        }

        fun formatDuration(seconds: Int): String {
            if (seconds <= 0) return ""
            val totalMinutes = ((seconds + 30) / 60).coerceAtLeast(1)
            val hours = totalMinutes / 60
            val minutes = totalMinutes % 60
            return String.format("%02d:%02d", hours, minutes)
        }
    }
}
