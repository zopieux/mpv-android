package `is`.xyz.mpv.browser.smb

import android.util.Log
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ImpersonationLevel
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import com.hierynomus.smbj.share.NamedPipe
import com.hierynomus.smbj.share.PipeShare
import com.rapid7.client.dcerpc.Interface
import com.rapid7.client.dcerpc.mssrvs.ServerService
import com.rapid7.client.dcerpc.transport.RPCTransport
import com.rapid7.helper.smbj.io.SMB2Exception
import `is`.xyz.mpv.browser.model.BrowseItem
import `is`.xyz.mpv.browser.model.BrowseLocation
import `is`.xyz.mpv.browser.model.ItemKind
import `is`.xyz.mpv.browser.model.MediaFileFilter
import `is`.xyz.mpv.browser.model.PlaybackTarget
import `is`.xyz.mpv.browser.model.RemoteServer
import `is`.xyz.mpv.browser.model.ThumbnailRef
import `is`.xyz.mpv.browser.prefs.SmbCredentials
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SmbAuthException(message: String, cause: Throwable? = null) : IOException(message, cause)

data class OpenedSmbFile(
    val file: File,
    val sizeBytes: Long,
) : Closeable {
    override fun close() {
        runCatching { file.close() }
    }
}

data class SmbFolderScan(
    val playableFileCount: Int,
    val childFolderNames: List<String>,
)

class SmbClient : Closeable {
    // Explicit BCSecurityProvider avoids Android's stripped platform BC JCE provider.
    private val smbClient = SMBClient(
        SmbConfig.builder()
            .withSecurityProvider(BCSecurityProvider())
            .withTimeout(15, TimeUnit.SECONDS)
            .withSoTimeout(20, TimeUnit.SECONDS)
            .build(),
    )

    private data class SessionKey(val host: String, val port: Int, val credSig: String)
    private class PooledSession(
        val connection: Connection,
        val session: Session,
    ) {
        val shareLock = Any()
        val diskShares = ConcurrentHashMap<String, DiskShare>()
    }

    private val sessions = ConcurrentHashMap<SessionKey, PooledSession>()
    private val sessionLock = Any()
    internal val sessionCreateCount = AtomicInteger(0)

    suspend fun listShares(server: RemoteServer, creds: SmbCredentials): List<BrowseItem> =
        withContext(Dispatchers.IO) {
            withSession(server, creds) { pooled ->
                val shareInfos = try {
                    val pipeShare = pooled.session.connectShare("IPC$") as? PipeShare
                        ?: throw IOException("IPC$ is not a pipe share")
                    // Open srvsvc with FILE_OPEN rather than FILE_OPEN_IF to support strict read-only IPC$ servers.
                    pipeShare.open(
                        "srvsvc",
                        SMB2ImpersonationLevel.Impersonation,
                        EnumSet.of(AccessMask.MAXIMUM_ALLOWED),
                        null,
                        EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                        SMB2CreateDisposition.FILE_OPEN,
                        null,
                    ).use { pipe ->
                        val transport = SmbjPipeRpcTransport(pipe).apply {
                            bind(Interface.SRVSVC_V3_0, Interface.NDR_32BIT_V2)
                        }
                        val srv = ServerService(transport)
                        try {
                            srv.shares1.map { it.netName to it.type }
                        } catch (_: Throwable) {
                            srv.shares0.map { it.netName to STYPE_DISKTREE }
                        }
                    }
                } catch (e: Throwable) {
                    throw rethrowIfAuth(e)
                }

                val rootLoc = BrowseLocation.SmbServer(server)
                shareInfos.asSequence()
                    .filter { (name, type) ->
                        name.isNotBlank() &&
                            !name.endsWith("$") &&
                            (type and STYPE_MASK) == STYPE_DISKTREE
                    }
                    .distinctBy { it.first }
                    .map { (name, _) ->
                        BrowseItem(
                            id = "${server.id}:share:$name",
                            name = name,
                            kind = ItemKind.FOLDER,
                            childLocation = rootLoc.share(name),
                        )
                    }
                    .toList()
            }
        }

    suspend fun listDirectory(
        location: BrowseLocation.SmbFolder,
        creds: SmbCredentials,
    ): List<BrowseItem> = withContext(Dispatchers.IO) {
        withSession(location.server, creds) { pooled ->
            val diskShare = openDiskShare(pooled, location.share)
            val smbDir = toSmbPath(location.relativePath)
            val rawEntries = try {
                diskShare.list(smbDir)
            } catch (e: Throwable) {
                throw rethrowIfAuth(e)
            }

            val dirs = mutableListOf<com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation>()
            val playableFiles = mutableListOf<com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation>()
            val thumbByLowerName = HashMap<String, String>()
            val subsByPrefix = HashMap<String, MutableList<String>>()
            var hasEaDir = false

            for (entry in rawEntries) {
                val name = entry.fileName ?: continue
                if (name == "." || name == "..") continue
                if (name.equals("@eaDir", ignoreCase = true)) {
                    hasEaDir = true
                }

                val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                if (isDir) {
                    dirs += entry
                    continue
                }

                val childRelPath = joinRelative(location.relativePath, name)
                when {
                    MediaFileFilter.isThumbnailFile(name) -> {
                        thumbByLowerName[name.lowercase()] = childRelPath
                    }
                    MediaFileFilter.isSubtitleFile(name) -> {
                        val lowerName = name.lowercase()
                        val subBase = MediaFileFilter.baseNameOf(lowerName)
                        subsByPrefix.getOrPut(subBase) { mutableListOf() }.add(childRelPath)
                        val dotBeforeLang = subBase.lastIndexOf('.')
                        if (dotBeforeLang > 0) {
                            subsByPrefix.getOrPut(subBase.substring(0, dotBeforeLang)) { mutableListOf() }
                                .add(childRelPath)
                        }
                    }
                    MediaFileFilter.classifyPlayableKind(name) != null -> {
                        playableFiles += entry
                    }
                }
            }

            val items = ArrayList<BrowseItem>(dirs.size + playableFiles.size)
            for (dir in dirs) {
                val name = dir.fileName
                val childLoc = location.child(name)
                items += BrowseItem(
                    id = childLoc.pathKey,
                    name = name,
                    kind = ItemKind.FOLDER,
                    lastModifiedMs = dir.lastWriteTime.toEpochMillis().coerceAtLeast(0L),
                    thumbnail = ThumbnailRef.SmbFolderArt(location.server, location.share, childLoc.relativePath),
                    childLocation = childLoc,
                )
            }

            for (file in playableFiles) {
                val name = file.fileName
                val kind = MediaFileFilter.classifyPlayableKind(name) ?: continue
                val childRelPath = joinRelative(location.relativePath, name)
                val baseLower = MediaFileFilter.baseNameOf(name).lowercase()
                val sidecarThumb = findSidecarThumbnail(baseLower, thumbByLowerName)
                    ?: if (hasEaDir) {
                        joinRelative(location.relativePath, "@eaDir/$name/SYNOFILE_THUMB_M.jpg")
                    } else null
                val matchingSubs = subsByPrefix[baseLower]?.distinct().orEmpty()

                items += BrowseItem(
                    id = "${location.pathKey}/$name",
                    name = name,
                    kind = kind,
                    sizeBytes = file.endOfFile,
                    lastModifiedMs = file.lastWriteTime.toEpochMillis().coerceAtLeast(0L),
                    thumbnail = sidecarThumb?.let { ThumbnailRef.SmbFile(location.server, location.share, it) },
                    playbackTarget = PlaybackTarget.SmbFile(
                        server = location.server,
                        share = location.share,
                        path = childRelPath,
                        title = name,
                        sizeBytes = file.endOfFile,
                        subtitlePaths = matchingSubs,
                    ),
                )
            }
            items
        }
    }

    suspend fun scanDirectoryForCount(
        location: BrowseLocation.SmbFolder,
        creds: SmbCredentials,
    ): SmbFolderScan? = withContext(Dispatchers.IO) {
        withSession(location.server, creds) { pooled ->
            val diskShare = openDiskShare(pooled, location.share)
            val smbDir = toSmbPath(location.relativePath)
            val rawEntries = try {
                diskShare.list(smbDir)
            } catch (e: SMBApiException) {
                if (isNonFatalReadStatus(e)) return@withSession null else throw e
            }
            var playableFiles = 0
            val childFolders = mutableListOf<String>()
            for (entry in rawEntries) {
                val name = entry.fileName ?: continue
                if (name == "." || name == "..") continue
                val isDir = (entry.fileAttributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value) != 0L
                if (isDir) {
                    childFolders += name
                } else if (MediaFileFilter.classifyPlayableKind(name) != null) {
                    playableFiles++
                }
            }
            SmbFolderScan(playableFiles, childFolders)
        }
    }

    fun readFileBytes(
        server: RemoteServer,
        share: String,
        relativePath: String,
        creds: SmbCredentials,
        maxBytes: Int = 2 * 1024 * 1024,
    ): ByteArray? = withSession(server, creds) { pooled ->
        val diskShare = openDiskShare(pooled, share)
        val smbPath = toSmbPath(relativePath)
        // Missing/unreadable probes must return null inside withSession so they do not reset the shared connection.
        try {
            diskShare.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                null,
            ).use { file ->
                val fileSize = runCatching { file.fileInformation.standardInformation.endOfFile }.getOrDefault(0L)
                val targetLimit = if (fileSize > 0L) minOf(fileSize, maxBytes.toLong()).toInt() else maxBytes
                val out = ByteArrayOutputStream()
                val buf = ByteArray(65536)
                var offset = 0L
                while (out.size() < targetLimit) {
                    val toRead = minOf(buf.size, targetLimit - out.size())
                    val read = file.read(buf, offset, 0, toRead)
                    if (read <= 0) break
                    out.write(buf, 0, read)
                    offset += read
                }
                out.toByteArray()
            }
        } catch (e: SMBApiException) {
            if (isNonFatalReadStatus(e)) null else throw e
        }
    }

    fun openFile(
        server: RemoteServer,
        share: String,
        relativePath: String,
        creds: SmbCredentials,
    ): OpenedSmbFile {
        return withSession(server, creds) { pooled ->
            val diskShare = openDiskShare(pooled, share)
            val smbPath = toSmbPath(relativePath)
            val file = try {
                diskShare.openFile(
                    smbPath,
                    EnumSet.of(AccessMask.GENERIC_READ),
                    null,
                    SMB2ShareAccess.ALL,
                    SMB2CreateDisposition.FILE_OPEN,
                    null,
                )
            } catch (e: Throwable) {
                throw rethrowIfAuth(e)
            }
            val size = runCatching { file.fileInformation.standardInformation.endOfFile }.getOrDefault(0L)
            OpenedSmbFile(file, size)
        }
    }

    fun invalidateServer(host: String, port: Int) {
        val toClose = mutableListOf<PooledSession>()
        synchronized(sessionLock) {
            val it = sessions.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.key.host == host && entry.key.port == port) {
                    toClose += entry.value
                    it.remove()
                }
            }
        }
        toClose.forEach(::closePooled)
    }

    fun invalidateAllSessions() {
        val toClose = synchronized(sessionLock) {
            sessions.values.toList().also { sessions.clear() }
        }
        toClose.forEach(::closePooled)
    }

    override fun close() {
        invalidateAllSessions()
        runCatching { smbClient.close() }
    }

    private fun <T> withSession(
        server: RemoteServer,
        creds: SmbCredentials,
        block: (PooledSession) -> T,
    ): T {
        val key = SessionKey(
            server.host,
            server.port,
            "${creds.isGuest}|${creds.domain}|${creds.username}|${creds.password.hashCode()}",
        )
        var lastError: Throwable? = null
        for (attempt in 0..1) {
            val pooled = getOrCreateSession(key, server, creds)
            try {
                return block(pooled)
            } catch (e: Throwable) {
                val mapped = rethrowIfAuth(e)
                val reset = shouldResetSession(e, pooled)
                if (mapped is SmbAuthException) {
                    if (reset) dropSession(key, pooled)
                    throw mapped
                }
                if (!reset) throw mapped
                lastError = mapped
                Log.w(TAG, "Resetting SMB session for ${server.host}:${server.port} (attempt=$attempt): ${e.message}")
                dropSession(key, pooled)
                if (attempt == 1) throw mapped
            }
        }
        throw lastError ?: IOException("SMB operation failed")
    }

    private fun getOrCreateSession(
        key: SessionKey,
        server: RemoteServer,
        creds: SmbCredentials,
    ): PooledSession {
        var stale: PooledSession? = null
        synchronized(sessionLock) {
            val existing = sessions[key]
            if (existing != null && existing.connection.isConnected) {
                return existing
            }
            if (existing != null) {
                sessions.remove(key)
                stale = existing
            }
        }
        stale?.let(::closePooled)

        synchronized(sessionLock) {
            sessions[key]?.takeIf { it.connection.isConnected }?.let { return it }
            val staleSecondCheck = sessions.remove(key)
            staleSecondCheck?.let(::closePooled)

            val connection = smbClient.connect(server.host, server.port)
            val authCtx = if (creds.isGuest) {
                AuthenticationContext.guest()
            } else {
                AuthenticationContext(
                    creds.username,
                    creds.password.toCharArray(),
                    creds.domain.ifBlank { null },
                )
            }
            val session = try {
                connection.authenticate(authCtx)
            } catch (e: Throwable) {
                runCatching { connection.close() }
                throw rethrowIfAuth(e)
            }
            return PooledSession(connection, session).also {
                sessions[key] = it
                sessionCreateCount.incrementAndGet()
            }
        }
    }

    private fun dropSession(key: SessionKey, expected: PooledSession) {
        val removed = synchronized(sessionLock) {
            if (sessions[key] === expected) {
                sessions.remove(key)
                true
            } else {
                false
            }
        }
        if (removed) {
            closePooled(expected)
        }
    }

    private fun openDiskShare(pooled: PooledSession, shareName: String): DiskShare {
        pooled.diskShares[shareName]?.takeIf { it.isConnected }?.let { return it }
        synchronized(pooled.shareLock) {
            pooled.diskShares[shareName]?.takeIf { it.isConnected }?.let { return it }
            val share = try {
                pooled.session.connectShare(shareName)
            } catch (e: Throwable) {
                throw rethrowIfAuth(e)
            }
            val diskShare = share as? DiskShare ?: throw IOException("Share '$shareName' is not a disk share")
            pooled.diskShares[shareName] = diskShare
            return diskShare
        }
    }

    private fun closePooled(pooled: PooledSession) {
        pooled.diskShares.clear()
        runCatching { pooled.session.close() }
        runCatching { pooled.connection.close() }
    }

    private fun shouldResetSession(t: Throwable, pooled: PooledSession): Boolean {
        if (!pooled.connection.isConnected) return true
        var cur: Throwable? = t
        while (cur != null) {
            when (cur) {
                is SMBApiException -> return cur.status in SESSION_RESET_STATUSES || cur.statusCode in SESSION_RESET_CODES
                is SMB2Exception -> return cur.status in SESSION_RESET_STATUSES || cur.statusCode in SESSION_RESET_CODES
            }
            cur = cur.cause
        }
        return true
    }

    private fun isNonFatalReadStatus(e: SMBApiException): Boolean =
        e.status in NON_FATAL_READ_STATUSES || e.statusCode in NON_FATAL_READ_CODES

    private fun rethrowIfAuth(t: Throwable): Throwable {
        var cur: Throwable? = t
        while (cur != null) {
            when (cur) {
                is SMBApiException -> {
                    if (cur.status in AUTH_ERROR_STATUSES || cur.statusCode in AUTH_ERROR_CODES) {
                        return SmbAuthException(cur.message ?: "SMB authentication failed", t)
                    }
                }
                is SMB2Exception -> {
                    if (cur.status in AUTH_ERROR_STATUSES || cur.statusCode in AUTH_ERROR_CODES) {
                        return SmbAuthException(cur.message ?: "SMB authentication failed", t)
                    }
                }
            }
            cur = cur.cause
        }
        return t
    }

    private class SmbjPipeRpcTransport(
        private val pipe: NamedPipe,
    ) : RPCTransport() {
        override fun transact(packetOut: ByteArray, packetIn: ByteArray): Int =
            pipe.transact(packetOut, packetIn)

        override fun write(packetOut: ByteArray) {
            pipe.write(packetOut)
        }

        override fun read(packetIn: ByteArray): Int =
            pipe.read(packetIn)
    }

    private fun findSidecarThumbnail(baseLower: String, thumbByLowerName: Map<String, String>): String? {
        val prefixes = listOf(baseLower, "$baseLower-thumb", "$baseLower-poster")
        for (prefix in prefixes) {
            for (ext in MediaFileFilter.THUMBNAIL_EXTS) {
                thumbByLowerName["$prefix.$ext"]?.let { return it }
            }
        }
        return null
    }

    private fun joinRelative(base: String, child: String): String {
        val cleanBase = base.trim('/')
        val cleanChild = child.trim('/')
        return if (cleanBase.isEmpty()) cleanChild else "$cleanBase/$cleanChild"
    }

    private fun toSmbPath(relativePath: String): String =
        relativePath.replace('/', '\\').trim('\\')

    companion object {
        private const val TAG = "SmbClient"
        private const val STYPE_MASK = 0x0FFFFFFF
        private const val STYPE_DISKTREE = 0

        private val AUTH_ERROR_STATUSES = setOf(
            NtStatus.STATUS_LOGON_FAILURE,
            NtStatus.STATUS_ACCESS_DENIED,
            NtStatus.STATUS_ACCOUNT_DISABLED,
            NtStatus.STATUS_PASSWORD_EXPIRED,
            NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED,
        )

        private val AUTH_ERROR_CODES = setOf(
            0xC0000064L, // STATUS_NO_SUCH_USER
            0xC000006AL, // STATUS_WRONG_PASSWORD
            0xC0000234L, // STATUS_ACCOUNT_LOCKED_OUT
        )

        private val SESSION_RESET_STATUSES = setOf(
            NtStatus.STATUS_USER_SESSION_DELETED,
            NtStatus.STATUS_NETWORK_SESSION_EXPIRED,
            NtStatus.STATUS_NETWORK_NAME_DELETED,
            NtStatus.STATUS_CONNECTION_DISCONNECTED,
            NtStatus.STATUS_CONNECTION_RESET,
        )

        private val SESSION_RESET_CODES = setOf(
            0xC0000203L, // STATUS_USER_SESSION_DELETED
            0xC000035CL, // STATUS_NETWORK_SESSION_EXPIRED
            0xC00000C9L, // STATUS_NETWORK_NAME_DELETED
            0xC000020CL, // STATUS_CONNECTION_DISCONNECTED
            0xC000020DL, // STATUS_CONNECTION_RESET
        )

        private val NON_FATAL_READ_STATUSES = setOf(
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
            NtStatus.STATUS_OBJECT_NAME_INVALID,
            NtStatus.STATUS_NO_SUCH_FILE,
            NtStatus.STATUS_NOT_A_DIRECTORY,
            NtStatus.STATUS_FILE_IS_A_DIRECTORY,
            NtStatus.STATUS_ACCESS_DENIED,
            NtStatus.STATUS_SHARING_VIOLATION,
        )

        private val NON_FATAL_READ_CODES = setOf(
            0xC000000FL, // STATUS_NO_SUCH_FILE
            0xC0000022L, // STATUS_ACCESS_DENIED
            0xC0000033L, // STATUS_OBJECT_NAME_INVALID
            0xC0000034L, // STATUS_OBJECT_NAME_NOT_FOUND
            0xC000003AL, // STATUS_OBJECT_PATH_NOT_FOUND
            0xC0000043L, // STATUS_SHARING_VIOLATION
            0xC00000BAL, // STATUS_FILE_IS_A_DIRECTORY
            0xC0000103L, // STATUS_NOT_A_DIRECTORY
        )
    }
}
