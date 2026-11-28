package `is`.xyz.mpv.browser.smb

import android.util.Log
import `is`.xyz.mpv.browser.model.MediaFileFilter
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

class SmbHttpProxy(
    private val smbClient: SmbClient,
) : Closeable {
    class TemporaryStream(
        val url: String,
        private val onClose: () -> Unit,
    ) : Closeable {
        override fun close() {
            onClose()
        }
    }

    private data class RegisteredEntry(
        val server: RemoteServer,
        val share: String,
        val path: String,
        val sizeBytes: Long,
        val creds: SmbCredentials,
        val maxTotalBytes: Long = Long.MAX_VALUE,
        val bytesServed: AtomicLong = AtomicLong(0L),
    )

    private enum class CrLfState { NONE, CR1, LF1, CR2 }

    private val entries = object : LinkedHashMap<String, RegisteredEntry>(INITIAL_LRU_CAPACITY, LRU_LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RegisteredEntry>?): Boolean =
            size > MAX_ENTRIES
    }
    private val tempEntries = ConcurrentHashMap<String, RegisteredEntry>()
    private val lock = Any()
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "smb-http-proxy").apply { isDaemon = true }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var closed = false

    val port: Int
        get() = ensureStarted()

    fun register(target: PlaybackTarget.SmbFile, creds: SmbCredentials): String =
        registerPath(target.server, target.share, target.path, target.sizeBytes, creds)

    fun registerPath(
        server: RemoteServer,
        share: String,
        path: String,
        sizeBytes: Long,
        creds: SmbCredentials,
    ): String {
        val token = UUID.randomUUID().toString()
        synchronized(lock) {
            entries[token] = RegisteredEntry(server, share, path, sizeBytes, creds)
        }
        return buildStreamUrl(ensureStarted(), token, path)
    }

    // Isolated map so transient thumbnail extractions never evict active player URLs,
    // and cap total bytes so malformed containers cannot force a full-file download over SMB.
    fun registerTemporary(
        target: PlaybackTarget.SmbFile,
        creds: SmbCredentials,
        maxTotalBytes: Long = MAX_TEMP_STREAM_BYTES,
    ): TemporaryStream {
        val token = UUID.randomUUID().toString()
        tempEntries[token] = RegisteredEntry(
            server = target.server,
            share = target.share,
            path = target.path,
            sizeBytes = target.sizeBytes,
            creds = creds,
            maxTotalBytes = maxTotalBytes,
        )
        val url = try {
            buildStreamUrl(ensureStarted(), token, target.path)
        } catch (t: Throwable) {
            tempEntries.remove(token)
            throw t
        }
        return TemporaryStream(url) { tempEntries.remove(token) }
    }

    private fun buildStreamUrl(listenPort: Int, token: String, path: String): String {
        val fileName = path.substringAfterLast('/')
        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        return "http://$LOOPBACK_HOST:$listenPort/smb/$token/$encodedName"
    }

    private fun ensureStarted(): Int {
        serverSocket?.let { if (!it.isClosed) return it.localPort }
        synchronized(lock) {
            serverSocket?.let { if (!it.isClosed) return it.localPort }
            check(!closed) { "SmbHttpProxy already closed" }
            val ss = ServerSocket(0, SERVER_ACCEPT_BACKLOG, InetAddress.getByName(LOOPBACK_HOST))
            serverSocket = ss
            val acceptThread = Thread({ acceptLoop(ss) }, "smb-proxy-accept").apply { isDaemon = true }
            acceptThread.start()
            return ss.localPort
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!closed && !ss.isClosed) {
            val client = runCatching { ss.accept() }.getOrNull() ?: break
            executor.execute { handleClient(client) }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            sock.soTimeout = CLIENT_SO_TIMEOUT_MS
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val headerText = readHttpHeaders(input) ?: return
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.split(' ') ?: return
            if (requestLine.size < 2) {
                writeSimpleStatus(out, 400, "Bad Request")
                return
            }
            val method = requestLine[0].uppercase()
            if (method != "GET" && method != "HEAD") {
                writeSimpleStatus(out, 405, "Method Not Allowed")
                return
            }

            val rawPath = requestLine[1].substringBefore('?')
            val segments = rawPath.trimStart('/').split('/')
            if (segments.size < 2 || segments[0] != "smb") {
                writeSimpleStatus(out, 404, "Not Found")
                return
            }
            val entry = tempEntries[segments[1]] ?: synchronized(lock) { entries[segments[1]] }
            if (entry == null) {
                writeSimpleStatus(out, 404, "Not Found")
                return
            }

            val rangeHeader = lines.drop(1)
                .firstOrNull { it.startsWith("Range:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()

            try {
                smbClient.openFile(entry.server, entry.share, entry.path, entry.creds).use { opened ->
                    val totalSize = if (opened.sizeBytes > 0L) opened.sizeBytes else entry.sizeBytes
                    val parsedRange = parseByteRange(rangeHeader, totalSize)
                    if (rangeHeader != null && parsedRange == null) {
                        val hdr = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                            "Content-Range: bytes */$totalSize\r\n" +
                            "Content-Length: 0\r\n" +
                            "Connection: close\r\n\r\n"
                        out.write(hdr.toByteArray(Charsets.US_ASCII))
                        out.flush()
                        return
                    }

                    val start = parsedRange?.first ?: 0L
                    val end = parsedRange?.second ?: (totalSize - 1L).coerceAtLeast(-1L)
                    val contentLength = if (totalSize <= 0L) 0L else (end - start + 1L)
                    val statusLine = if (parsedRange != null) "HTTP/1.1 206 Partial Content" else "HTTP/1.1 200 OK"
                    val contentType = guessContentType(entry.path)

                    val headers = buildString {
                        append(statusLine).append("\r\n")
                        append("Accept-Ranges: bytes\r\n")
                        append("Content-Type: ").append(contentType).append("\r\n")
                        append("Content-Length: ").append(contentLength).append("\r\n")
                        if (parsedRange != null) {
                            append("Content-Range: bytes ").append(start).append('-').append(end)
                                .append('/').append(totalSize).append("\r\n")
                        }
                        append("Connection: close\r\n\r\n")
                    }
                    out.write(headers.toByteArray(Charsets.US_ASCII))

                    if (method == "GET" && contentLength > 0L) {
                        val buf = ByteArray(STREAM_BUFFER_SIZE)
                        var pos = start
                        var remaining = contentLength
                        while (remaining > 0L) {
                            if (entry.maxTotalBytes < Long.MAX_VALUE && entry.bytesServed.get() >= entry.maxTotalBytes) {
                                break
                            }
                            val toRead = minOf(buf.size.toLong(), remaining).toInt()
                            val n = opened.file.read(buf, pos, 0, toRead)
                            if (n <= 0) break
                            if (entry.maxTotalBytes < Long.MAX_VALUE &&
                                entry.bytesServed.addAndGet(n.toLong()) > entry.maxTotalBytes
                            ) {
                                break
                            }
                            out.write(buf, 0, n)
                            pos += n
                            remaining -= n
                        }
                    }
                    out.flush()
                }
            } catch (t: Throwable) {
                if (!isExpectedDisconnect(t)) {
                    Log.w("SmbHttpProxy", "Proxy stream failed for ${entry.path}: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }
    }

    private fun readHttpHeaders(input: BufferedInputStream): String? {
        val baos = ByteArrayOutputStream()
        var state = CrLfState.NONE
        while (baos.size() < MAX_HTTP_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            baos.write(b)
            state = when {
                state == CrLfState.NONE && b == '\r'.code -> CrLfState.CR1
                state == CrLfState.CR1 && b == '\n'.code -> CrLfState.LF1
                state == CrLfState.LF1 && b == '\r'.code -> CrLfState.CR2
                state == CrLfState.CR2 && b == '\n'.code -> return baos.toString(Charsets.UTF_8.name())
                b == '\r'.code -> CrLfState.CR1
                else -> CrLfState.NONE
            }
        }
        return null
    }

    private fun writeSimpleStatus(out: OutputStream, code: Int, reason: String) {
        val resp = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching {
            out.write(resp.toByteArray(Charsets.US_ASCII))
            out.flush()
        }
    }

    override fun close() {
        closed = true
        tempEntries.clear()
        runCatching { serverSocket?.close() }
        executor.shutdownNow()
    }

    companion object {
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val INITIAL_LRU_CAPACITY = 64
        private const val LRU_LOAD_FACTOR = 0.75f
        private const val MAX_ENTRIES = 64
        private const val SERVER_ACCEPT_BACKLOG = 32
        private const val CLIENT_SO_TIMEOUT_MS = 30_000
        private const val MAX_HTTP_HEADER_BYTES = 16 * 1024
        private const val STREAM_BUFFER_SIZE = 131072
        private const val MAX_TEMP_STREAM_BYTES = 16L * 1024L * 1024L

        private fun isExpectedDisconnect(t: Throwable): Boolean {
            var cur: Throwable? = t
            while (cur != null) {
                if (cur is SocketException) {
                    val msg = cur.message?.lowercase().orEmpty()
                    if ("broken pipe" in msg ||
                        "connection reset" in msg ||
                        "socket closed" in msg ||
                        "socket is closed" in msg
                    ) {
                        return true
                    }
                }
                cur = cur.cause
            }
            return false
        }

        internal fun parseByteRange(header: String?, totalSize: Long): Pair<Long, Long>? {
            if (header == null || !header.startsWith("bytes=", ignoreCase = true)) return null
            if (totalSize <= 0L) return null
            val spec = header.substring(6).substringBefore(',').trim()
            val dash = spec.indexOf('-')
            if (dash < 0) return null
            val startStr = spec.substring(0, dash).trim()
            val endStr = spec.substring(dash + 1).trim()

            return if (startStr.isEmpty()) {
                val suffix = endStr.toLongOrNull() ?: return null
                if (suffix <= 0L) return null
                val start = (totalSize - suffix).coerceAtLeast(0L)
                start to (totalSize - 1L)
            } else {
                val start = startStr.toLongOrNull() ?: return null
                if (start < 0L || start >= totalSize) return null
                val end = if (endStr.isEmpty()) {
                    totalSize - 1L
                } else {
                    (endStr.toLongOrNull() ?: return null).coerceAtMost(totalSize - 1L)
                }
                if (end < start) return null
                start to end
            }
        }

        private fun guessContentType(path: String): String {
            return when (MediaFileFilter.extensionOf(path)) {
                "mp4", "m4v" -> "video/mp4"
                "mkv" -> "video/x-matroska"
                "webm" -> "video/webm"
                "avi" -> "video/x-msvideo"
                "mov" -> "video/quicktime"
                "ts", "m2ts" -> "video/mp2t"
                "mp3" -> "audio/mpeg"
                "flac" -> "audio/flac"
                "ogg", "opus" -> "audio/ogg"
                "m4a" -> "audio/mp4"
                "srt" -> "application/x-subrip"
                "vtt" -> "text/vtt"
                "ass", "ssa" -> "text/x-ssa"
                else -> "application/octet-stream"
            }
        }
    }
}
