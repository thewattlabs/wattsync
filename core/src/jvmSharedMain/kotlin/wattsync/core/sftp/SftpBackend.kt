package wattsync.core.sftp

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.UserInfo
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import wattsync.core.hash.Hasher
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.BackendInputStream
import wattsync.core.spi.BackendOutputStream
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.InputStreamBackendInputStream
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.OutputStreamBackendOutputStream
import wattsync.core.spi.StreamCopyResult
import wattsync.core.spi.streamCopy

class SftpConfig(
    val host: String,
    val port: Int = 22,
    val username: String,
    val password: String? = null,
    val privateKeyPem: String? = null,
    val privateKeyPassphrase: String? = null,
    val hostKeyFingerprint: String,
    val rootPath: String = "/",
    val connectTimeoutMillis: Int = 30_000,
) {
    val normalizedFingerprint: String = normalizeFingerprint(hostKeyFingerprint)

    init {
        require(host.isNotBlank()) { "SFTP host must not be blank" }
        require(port in 1..65535) { "SFTP port must be between 1 and 65535" }
        require(username.isNotBlank()) { "SFTP username must not be blank" }
        require(!password.isNullOrEmpty() || !privateKeyPem.isNullOrEmpty()) {
            "SFTP password or private key is required"
        }
        require(connectTimeoutMillis > 0) { "SFTP connect timeout must be positive" }
    }

    companion object {
        fun normalizeFingerprint(fingerprint: String): String {
            val normalized = fingerprint.replace(":", "").replace(" ", "").lowercase()
            require(normalized.length == 64 && normalized.all { it in '0'..'9' || it in 'a'..'f' }) {
                "SFTP host key fingerprint must be 64 SHA-256 hex characters"
            }
            return normalized
        }

        fun fingerprintSha256(hostKey: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(hostKey).joinToString("") {
                "%02x".format(it)
            }
    }
}

class SftpBackend(private val config: SftpConfig) : Backend {

    private companion object {
        const val PARKED_SUFFIX = ".wattsync-parked"
    }

    private val mutex = Mutex()
    private var activeTransfers = 0
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private val rootPath = Paths.normalize(config.rootPath)
    private val remoteRoot = if (rootPath.isEmpty()) "/" else "/$rootPath"

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        return withChannel { sftp ->
            val remote = resolve(normalized)
            val attrs = try {
                sftp.lstat(remote)
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("not found: $path", e) else throw e
            }
            if (attrs.isLink || !attrs.isDir) throw BackendException("not a directory: $path")
            val out = mutableListOf<FileEntry>()
            collect(sftp, remote, out)
            out
        }
    }

    private fun collect(sftp: ChannelSftp, remoteDirectory: String, out: MutableList<FileEntry>) {
        for (entry in sftp.ls(remoteDirectory)) {
            if (entry.filename == "." || entry.filename == "..") continue
            val remote = joinRemote(remoteDirectory, entry.filename)
            if (entry.attrs.isLink) continue
            val relative = relativePath(remote)
            out.add(
                FileEntry(
                    relative,
                    entry.attrs.isDir,
                    if (entry.attrs.isDir) null else entry.attrs.size,
                    entry.attrs.mTime.toLong() * 1000,
                    null,
                ),
            )
            if (entry.attrs.isDir) collect(sftp, remote, out)
        }
    }

    override suspend fun metadata(path: String): FileMetadata {
        val normalized = Paths.normalize(path)
        return withChannel { sftp ->
            val attrs = try {
                sftp.lstat(resolve(normalized))
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("not found: $path", e) else throw e
            }
            if (attrs.isLink) throw BackendException("symlinks are not supported: $path")
            FileMetadata(
                if (attrs.isDir) 0 else attrs.size,
                attrs.mTime.toLong() * 1000,
                null,
                attrs.isDir,
            )
        }
    }

    override suspend fun read(path: String): ByteArray {
        val normalized = Paths.normalize(path)
        return withChannel { sftp ->
            val remote = resolve(normalized)
            val attrs = try {
                sftp.lstat(remote)
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("not found: $path", e) else throw e
            }
            if (attrs.isLink || attrs.isDir) throw BackendException("not a file: $path")
            sftp.get(remote).use { it.readBytes() }
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        withChannel { sftp ->
            val remote = resolve(normalized)
            mkdirs(sftp, remoteParent(remote))
            sftp.put(ByteArrayInputStream(content), remote, ChannelSftp.OVERWRITE)
        }
    }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the backend root")
        withChannel { sftp ->
            val remote = resolve(normalized)
            try {
                deleteRemote(sftp, remote, recursive)
            } catch (e: SftpException) {
                if (!e.isMissing()) throw e
            }
        }
    }

    private fun deleteRemote(sftp: ChannelSftp, remote: String, recursive: Boolean) {
        val attrs = sftp.lstat(remote)
        if (attrs.isLink) {
            sftp.rm(remote)
            return
        }
        if (!attrs.isDir) {
            sftp.rm(remote)
            return
        }
        if (recursive) {
            for (entry in sftp.ls(remote)) {
                if (entry.filename == "." || entry.filename == "..") continue
                deleteRemote(sftp, joinRemote(remote, entry.filename), recursive = true)
            }
        }
        sftp.rmdir(remote)
    }

    override suspend fun move(sourcePath: String, targetPath: String) {
        val source = Paths.normalize(sourcePath)
        val target = Paths.normalize(targetPath)
        if (source.isEmpty() || target.isEmpty()) {
            throw BackendException("cannot move the backend root")
        }
        if (source == target) return
        withChannel { sftp ->
            val src = resolve(source)
            val dst = resolve(target)
            try {
                sftp.lstat(src)
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("move source not found: $sourcePath", e) else throw e
            }
            mkdirs(sftp, remoteParent(dst))
            val hadTarget = try {
                sftp.lstat(dst)
                true
            } catch (e: SftpException) {
                if (!e.isMissing()) throw e
                false
            }
            if (!hadTarget) {
                sftp.rename(src, dst)
            } else {
                val parked = "$dst$PARKED_SUFFIX"
                try {
                    sftp.rm(parked)
                } catch (e: SftpException) {
                    if (!e.isMissing()) throw e
                }
                sftp.rename(dst, parked)
                try {
                    sftp.rename(src, dst)
                } catch (e: Exception) {
                    try {
                        sftp.rename(parked, dst)
                    } catch (restoreFailure: Exception) {
                        e.addSuppressed(restoreFailure)
                    }
                    throw e
                }
                try {
                    deleteRemote(sftp, parked, recursive = true)
                } catch (e: Exception) {
                    // The new file is already in place; a leftover parked entry is harmless.
                }
            }
        }
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        withChannel { sftp -> mkdirs(sftp, resolve(normalized)) }
    }

    override suspend fun openInputStream(path: String): BackendInputStream {
        val normalized = Paths.normalize(path)
        return beginTransfer {
            val sftp = connectedChannel()
            val remote = resolve(normalized)
            val attrs = try {
                sftp.lstat(remote)
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("not found: $path", e) else throw e
            }
            if (attrs.isLink || attrs.isDir) throw BackendException("not a file: $path")
            TrackedBackendInputStream(InputStreamBackendInputStream(sftp.get(remote)))
        }
    }

    override suspend fun openOutputStream(path: String, sizeBytes: Long?): BackendOutputStream {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        return beginTransfer {
            val sftp = connectedChannel()
            val remote = resolve(normalized)
            mkdirs(sftp, remoteParent(remote))
            TrackedBackendOutputStream(OutputStreamBackendOutputStream(sftp.put(remote, ChannelSftp.OVERWRITE)))
        }
    }

    /**
     * JSch allows one operation per channel at a time, so a copy inside this backend runs through a
     * second connection instead of interleaving a read and a write on the channel above.
     */
    override suspend fun duplicate(
        sourcePath: String,
        targetPath: String,
        hasher: Hasher,
        sizeBytes: Long?,
    ): StreamCopyResult {
        val writer = SftpBackend(config)
        return try {
            streamCopy(this, sourcePath, writer, targetPath, hasher, sizeBytes)
        } finally {
            writer.close()
        }
    }

    private suspend fun <T> beginTransfer(open: suspend () -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            if (activeTransfers > 0) {
                throw BackendException(
                    "SFTP allows one transfer at a time; use duplicate() for a copy inside this backend",
                )
            }
            activeTransfers++
            try {
                open()
            } catch (e: Throwable) {
                activeTransfers--
                throw e
            }
        }
    }

    private suspend fun endTransfer() {
        mutex.withLock { activeTransfers-- }
    }

    private inner class TrackedBackendInputStream(private val inner: BackendInputStream) : BackendInputStream {
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            inner.read(buffer, offset, length)

        override suspend fun close() {
            try {
                inner.close()
            } finally {
                endTransfer()
            }
        }
    }

    private inner class TrackedBackendOutputStream(private val inner: BackendOutputStream) : BackendOutputStream {
        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            inner.write(buffer, offset, length)
        }

        override suspend fun close() {
            try {
                inner.close()
            } finally {
                endTransfer()
            }
        }
    }

    fun closeNow() {
        disconnect()
    }

    suspend fun close() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                disconnect()
            }
        }
    }

    private suspend fun <T> withChannel(block: (ChannelSftp) -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                block(connectedChannel())
            } catch (e: BackendException) {
                throw e
            } catch (e: Exception) {
                disconnect()
                throw BackendException("SFTP operation failed: ${e.message ?: e.javaClass.simpleName}", e)
            }
        }
    }

    private fun connectedChannel(): ChannelSftp {
        channel?.let { if (it.isConnected) return it }
        disconnect()
        try {
            val jsch = JSch()
            if (!config.privateKeyPem.isNullOrEmpty()) {
                jsch.addIdentity(
                    "wattsync-sftp",
                    config.privateKeyPem.encodeToByteArray(),
                    null,
                    config.privateKeyPassphrase?.encodeToByteArray(),
                )
            }
            val newSession = jsch.getSession(config.username, config.host, config.port)
            newSession.setHostKeyRepository(PinnedHostKeyRepository(config.normalizedFingerprint))
            newSession.setConfig("StrictHostKeyChecking", "yes")
            newSession.setConfig(
                "PreferredAuthentications",
                if (config.privateKeyPem.isNullOrEmpty()) "password" else "publickey,password",
            )
            if (config.password != null) newSession.setPassword(config.password)
            newSession.connect(config.connectTimeoutMillis)
            val newChannel = newSession.openChannel("sftp") as ChannelSftp
            try {
                newChannel.connect(config.connectTimeoutMillis)
            } catch (e: Exception) {
                newChannel.disconnect()
                newSession.disconnect()
                throw e
            }
            session = newSession
            channel = newChannel
            return newChannel
        } catch (e: Exception) {
            disconnect()
            throw BackendException(
                "SFTP connection failed; verify the host key fingerprint and credentials: " +
                    (e.message ?: e.javaClass.simpleName),
                e,
            )
        }
    }

    private fun disconnect() {
        channel?.disconnect()
        session?.disconnect()
        channel = null
        session = null
    }

    private fun mkdirs(sftp: ChannelSftp, remote: String) {
        if (remote == "/" || remote.isEmpty()) return
        try {
            val attrs = sftp.lstat(remote)
            if (attrs.isDir && !attrs.isLink) return
            throw BackendException("not a directory: $remote")
        } catch (e: SftpException) {
            if (!e.isMissing()) throw e
        }
        mkdirs(sftp, remoteParent(remote).ifEmpty { "/" })
        try {
            sftp.mkdir(remote)
        } catch (e: SftpException) {
            val attrs = sftp.lstat(remote)
            if (!attrs.isDir || attrs.isLink) throw e
        }
    }

    private fun resolve(path: String): String {
        val normalized = Paths.normalize(path)
        return when {
            remoteRoot == "/" && normalized.isEmpty() -> "/"
            remoteRoot == "/" -> "/$normalized"
            normalized.isEmpty() -> remoteRoot
            else -> "$remoteRoot/$normalized"
        }
    }

    private fun relativePath(remote: String): String = when {
        remote == remoteRoot -> ""
        remoteRoot == "/" && remote.startsWith("/") -> Paths.normalize(remote.removePrefix("/"))
        remote.startsWith("$remoteRoot/") -> Paths.normalize(remote.removePrefix("$remoteRoot/"))
        else -> throw BackendException("server returned a path outside the configured root")
    }

    private fun joinRemote(parent: String, name: String): String =
        if (parent == "/") "/$name" else "$parent/$name"

    private fun remoteParent(remote: String): String {
        val parent = remote.substringBeforeLast('/', "")
        return parent.ifEmpty { "/" }
    }

    private fun SftpException.isMissing(): Boolean = id == ChannelSftp.SSH_FX_NO_SUCH_FILE
}

private class PinnedHostKeyRepository(private val expectedFingerprint: String) : HostKeyRepository {
    override fun check(host: String, key: ByteArray): Int =
        if (MessageDigest.isEqual(
                expectedFingerprint.encodeToByteArray(),
                SftpConfig.fingerprintSha256(key).encodeToByteArray(),
            )
        ) {
            HostKeyRepository.OK
        } else {
            HostKeyRepository.CHANGED
        }

    override fun add(hostkey: HostKey?, ui: UserInfo?) = Unit

    override fun remove(host: String?, type: String?) = Unit

    override fun remove(host: String?, type: String?, key: ByteArray?) = Unit

    override fun getKnownHostsRepositoryID(): String = "wattsync-pinned-sha256"

    override fun getHostKey(): Array<HostKey> = emptyArray()

    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()
}
