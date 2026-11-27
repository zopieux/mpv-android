package `is`.xyz.mpv.browser.cache

import java.io.File
import java.security.MessageDigest

data class DiskSpaceInfo(
    val totalBytes: Long,
    val usableBytes: Long,
)

interface DiskSpaceProvider {
    fun query(dir: File): DiskSpaceInfo?
}

object FileDiskSpaceProvider : DiskSpaceProvider {
    override fun query(dir: File): DiskSpaceInfo? {
        val total = dir.totalSpace
        val usable = dir.usableSpace
        return if (total > 0L && usable >= 0L) DiskSpaceInfo(total, usable) else null
    }
}

class ThumbnailDiskCache(
    private val cacheDir: File,
    private val fallbackMaxBytes: Long = DEFAULT_FALLBACK_MAX_BYTES,
    private val spaceProvider: DiskSpaceProvider = FileDiskSpaceProvider,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()

    init {
        cacheDir.mkdirs()
    }

    fun contains(key: String): Boolean = synchronized(lock) {
        val file = fileForKey(key)
        file.isFile && file.length() > 0L
    }

    fun get(key: String): ByteArray? = synchronized(lock) {
        val file = fileForKey(key)
        if (!file.isFile || file.length() <= 0L) return null
        val bytes = runCatching { file.readBytes() }.getOrNull() ?: return null
        runCatching { file.setLastModified(clockMs()) }
        bytes
    }

    fun put(key: String, bytes: ByteArray): Boolean = synchronized(lock) {
        if (bytes.isEmpty()) return false
        cacheDir.mkdirs()
        val dest = fileForKey(key)
        val tmp = File(cacheDir, "${dest.name}.tmp")

        val existingFiles = listCacheFiles().filter { it.name != dest.name }
        val existingCacheBytes = existingFiles.sumOf { it.length() } + if (dest.isFile) dest.length() else 0L
        val limit = computeMaxCacheBytes(existingCacheBytes)
        if (bytes.size.toLong() > limit) {
            // Do not keep a thumbnail if storing it would violate the 10% free-space reserve or cap.
            runCatching { dest.delete() }
            evictToLimit(existingFiles, limit)
            return false
        }

        val candidates = existingFiles.sortedBy { it.lastModified() }.toMutableList()
        var currentOtherBytes = existingFiles.sumOf { it.length() }
        while (currentOtherBytes + bytes.size.toLong() > limit && candidates.isNotEmpty()) {
            val oldest = candidates.removeAt(0)
            val len = oldest.length()
            if (oldest.delete()) {
                currentOtherBytes -= len
            }
        }
        if (currentOtherBytes + bytes.size.toLong() > limit) {
            return false
        }

        return runCatching {
            tmp.writeBytes(bytes)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest.setLastModified(clockMs())
            true
        }.getOrElse {
            runCatching { tmp.delete() }
            false
        }
    }

    fun remove(key: String) = synchronized(lock) {
        runCatching { fileForKey(key).delete() }
        Unit
    }

    fun removeAll(keys: Collection<String>) = synchronized(lock) {
        for (key in keys) {
            runCatching { fileForKey(key).delete() }
        }
    }

    fun totalSizeBytes(): Long = synchronized(lock) {
        listCacheFiles().sumOf { it.length() }
    }

    fun effectiveMaxBytes(): Long = synchronized(lock) {
        val current = listCacheFiles().sumOf { it.length() }
        computeMaxCacheBytes(current)
    }

    private fun computeMaxCacheBytes(currentCacheBytes: Long): Long {
        val info = spaceProvider.query(cacheDir)
            ?: return fallbackMaxBytes.coerceAtLeast(0L)
        if (info.totalBytes <= 0L || info.usableBytes < 0L) {
            return fallbackMaxBytes.coerceAtLeast(0L)
        }
        val minFreeReserve = info.totalBytes / 10L
        val allowed = (info.usableBytes + currentCacheBytes) - minFreeReserve
        return allowed.coerceAtLeast(0L)
    }

    private fun evictToLimit(files: List<File>, limit: Long) {
        val sorted = files.sortedBy { it.lastModified() }.toMutableList()
        var total = sorted.sumOf { it.length() }
        while (total > limit && sorted.isNotEmpty()) {
            val oldest = sorted.removeAt(0)
            val len = oldest.length()
            if (oldest.delete()) {
                total -= len
            }
        }
    }

    private fun listCacheFiles(): List<File> =
        cacheDir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") }.orEmpty()

    private fun fileForKey(key: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return File(cacheDir, hex)
    }

    companion object {
        const val DEFAULT_FALLBACK_MAX_BYTES = 2L * 1024L * 1024L * 1024L
    }
}
