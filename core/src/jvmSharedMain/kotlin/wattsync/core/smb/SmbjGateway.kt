package wattsync.core.smb

import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileAllInformation
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.protocol.commons.EnumWithValue
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig as SmbjLibraryConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource

/**
 * The SMB statuses as the kinds [SmbBackend] and its tests agree on.
 *
 * It lives beside the transport rather than in `commonMain` because it needs smbj's enum and a `commonMain` file must
 * not: the translation happens once, here, and everything downstream speaks [SmbFailureKind]. `STATUS_BAD_NETWORK_NAME`
 * is the share itself not existing, which is a wrong configuration rather than a transient condition, so it is fatal
 * like the rest of the refusals and never retried.
 */
internal fun smbFailureKind(status: NtStatus?): SmbFailureKind = when (status) {
    null -> SmbFailureKind.OTHER
    NtStatus.STATUS_OBJECT_NAME_NOT_FOUND -> SmbFailureKind.OBJECT_NAME_NOT_FOUND
    NtStatus.STATUS_OBJECT_PATH_NOT_FOUND -> SmbFailureKind.OBJECT_PATH_NOT_FOUND
    NtStatus.STATUS_OBJECT_NAME_COLLISION -> SmbFailureKind.OBJECT_NAME_COLLISION
    NtStatus.STATUS_ACCESS_DENIED -> SmbFailureKind.ACCESS_DENIED
    NtStatus.STATUS_SHARING_VIOLATION -> SmbFailureKind.SHARING_VIOLATION
    NtStatus.STATUS_DELETE_PENDING -> SmbFailureKind.DELETE_PENDING
    NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> SmbFailureKind.DIRECTORY_NOT_EMPTY
    NtStatus.STATUS_NOT_A_DIRECTORY -> SmbFailureKind.NOT_A_DIRECTORY
    NtStatus.STATUS_FILE_IS_A_DIRECTORY -> SmbFailureKind.FILE_IS_A_DIRECTORY
    NtStatus.STATUS_OBJECT_NAME_INVALID,
    NtStatus.STATUS_INVALID_PARAMETER,
    -> SmbFailureKind.OBJECT_NAME_INVALID
    NtStatus.STATUS_NETWORK_NAME_DELETED,
    NtStatus.STATUS_BAD_NETWORK_NAME,
    -> SmbFailureKind.NETWORK_NAME_DELETED
    NtStatus.STATUS_USER_SESSION_DELETED -> SmbFailureKind.USER_SESSION_DELETED
    NtStatus.STATUS_CONNECTION_DISCONNECTED,
    NtStatus.STATUS_CONNECTION_RESET,
    NtStatus.STATUS_CONNECTION_IN_USE,
    -> SmbFailureKind.CONNECTION_LOST
    else -> SmbFailureKind.OTHER
}

/**
 * smbj's client for one [SmbConfig], with the three things this project asks of a socket transport: a connection it can
 * tear down, one request at a time, and a deadline that ends a request whose answer never came.
 *
 * **One mutex, deliberately.** A `DiskShare` is not thread-safe and every call here is one request or a short sequence
 * of them; a second concurrency limiter would add no throughput and would break the ordering the park-and-move rename
 * depends on. The mutex is released between attempts, because the retry loop lives in [SmbBackend] and wraps the lock
 * rather than the other way round — which is also why the retry backoff never holds it.
 *
 * **The deadline closes the connection.** smbj blocks the calling thread on a response that a reader thread delivers,
 * so no coroutine deadline can interrupt it. A watchdog therefore closes the connection when
 * [SmbConfig.callTimeoutMillis] runs out, which is what wakes the blocked call; the call is then reported as
 * [SmbCallTimedOutException], a transport failure the retry policy may repeat where repeating is safe.
 *
 * **Failures are translated once.** A server's status becomes [SmbApiException] with an [SmbFailureKind]; a socket, a
 * dialect or a logon failure that never reached the share becomes [SmbNotConnectedException]; a request that was sent and
 * lost becomes [SmbTransportException]. Nothing here returns a short list or a `null` to mean "failed".
 *
 * **SMB1 cannot be negotiated.** The dialect set starts at SMB 2.0.2 because smbj has no SMB1 to offer, and smbj
 * refuses a configuration that disables signing while allowing SMB 3.x — which is why [SmbConfig.requireSigning] also
 * decides how wide the dialect set is.
 */
class SmbjGateway(private val config: SmbConfig) : SmbGateway {

    private val mutex = Mutex()
    private var client: SMBClient? = null
    private var connection: Connection? = null
    private var session: Session? = null
    private var share: DiskShare? = null

    override suspend fun children(path: String): List<SmbEntry> = call { disk ->
        if (path.isNotEmpty()) {
            val self = disk.getFileInformation(path)
            if (!self.standardInformation.isDirectory) {
                throw SmbApiException(SmbFailureKind.NOT_A_DIRECTORY, "not a directory: $path")
            }
        }
        disk.list(path).mapNotNull { info ->
            val name = info.fileName
            if (name == "." || name == "..") return@mapNotNull null
            val child = if (path.isEmpty()) name else "$path/$name"
            entryOf(child, info)
        }
    }

    override suspend fun stat(path: String): SmbEntry? = call { disk ->
        if (path.isEmpty()) return@call SmbEntry("", isDirectory = true, sizeBytes = null, modifiedAtEpochMillis = null)
        try {
            val info = disk.getFileInformation(path)
            SmbEntry(
                path = path,
                isDirectory = info.standardInformation.isDirectory,
                sizeBytes = if (info.standardInformation.isDirectory) null else info.standardInformation.endOfFile,
                modifiedAtEpochMillis = epochMillis(info.basicInformation.lastWriteTime?.toEpochMillis()),
                isReparsePoint = isReparsePoint(info.basicInformation.fileAttributes),
            )
        } catch (e: SMBApiException) {
            if (smbFailureKind(e.status).isMissing()) null else throw e
        }
    }

    override suspend fun read(path: String): ByteArray = call { disk ->
        val info = disk.getFileInformation(path)
        if (info.standardInformation.isDirectory) {
            throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        }
        disk.openFile(
            path,
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
        ).use { file -> file.inputStream.use { it.readBytes() } }
    }

    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray = call { disk ->
        if (length <= 0) return@call ByteArray(0)
        val info = disk.getFileInformation(path)
        if (info.standardInformation.isDirectory) {
            throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
        }
        disk.openFile(
            path,
            setOf(AccessMask.GENERIC_READ),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
        ).use { file ->
            val buffer = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = file.read(buffer, offset + read, read, length - read)
                if (n <= 0) break
                read += n
            }
            if (read == length) buffer else buffer.copyOf(read)
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        call { disk ->
            disk.openFile(
                path,
                setOf(AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            ).use { file ->
                file.outputStream.use { it.write(content) }
            }
        }
    }

    /**
     * One open handle, read at an offset as the caller asks.
     *
     * smbj reads at an offset on the handle, so a source costs one open request and then one request per buffer — not
     * a re-open per buffer, which is what a ranged read amounts to. Every read still goes through [call], which is
     * what keeps the share's requests serialized, translates the failures and bounds the wait with the deadline.
     */
    override suspend fun openSource(path: String): ByteSource {
        val file = call { disk ->
            val info = disk.getFileInformation(path)
            if (info.standardInformation.isDirectory) {
                throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
            }
            disk.openFile(
                path,
                setOf(AccessMask.GENERIC_READ),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            )
        }
        var position = 0L
        var closed = false
        return object : ByteSource {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (closed || length <= 0) return 0
                val read = call { _ -> file.read(buffer, position, offset, length) }
                if (read <= 0) return 0
                position += read
                return read
            }

            override suspend fun close() {
                if (closed) return
                closed = true
                call { _ -> file.close() }
            }
        }
    }

    /**
     * One open handle, written at an offset as the caller asks.
     *
     * [ByteSink.abort] closes the handle and then removes the file through the same `remove` a delete uses, because an
     * SMB write cannot be taken back once the server has acknowledged it.
     */
    override suspend fun openSink(path: String): ByteSink {
        val file = call { disk ->
            if (disk.folderExists(path)) {
                throw SmbApiException(SmbFailureKind.FILE_IS_A_DIRECTORY, "not a file: $path")
            }
            disk.openFile(
                path,
                setOf(AccessMask.GENERIC_WRITE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OVERWRITE_IF,
                setOf(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
            )
        }
        var position = 0L
        var finished = false
        return object : ByteSink {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                position = writeFully(path, buffer, offset, length, position) { at, from, left ->
                    call { _ -> file.write(buffer, at, from, left) }.toInt()
                }
            }

            override suspend fun flush() = Unit

            override suspend fun close() {
                if (finished) return
                finished = true
                call { _ -> file.close() }
            }

            override suspend fun abort() {
                if (finished) return
                finished = true
                runCatching { call { _ -> file.close() } }
                remove(path, recursive = false)
            }
        }
    }

    override suspend fun rename(sourcePath: String, targetPath: String, replaceExisting: Boolean): Boolean = call { disk ->
        val source = disk.open(
            sourcePath,
            setOf(AccessMask.DELETE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        try {
            try {
                source.rename(targetPath, replaceExisting)
                true
            } catch (e: SMBApiException) {
                if (replaceExisting && refusesToReplace(smbFailureKind(e.status))) false else throw e
            }
        } finally {
            source.close()
        }
    }

    override suspend fun remove(path: String, recursive: Boolean) {
        if (path.isEmpty()) {
            throw SmbApiException(SmbFailureKind.ACCESS_DENIED, "the share root cannot be deleted")
        }
        call { disk ->
            if (disk.folderExists(path)) disk.rmdir(path, recursive) else disk.rm(path)
        }
    }

    override suspend fun mkdir(path: String) {
        call { disk -> disk.mkdir(path) }
    }

    override suspend fun close() {
        mutex.withLock {
            withContext(Dispatchers.IO) { disconnect() }
        }
    }

    /**
     * One call, under the mutex, off the caller's thread, bounded by the deadline.
     *
     * The watchdog is a coroutine that closes the connection when the deadline runs out; the flag it sets is what turns
     * whatever the teardown made smbj throw into [SmbCallTimedOutException], so the caller sees "nothing answered"
     * rather than "the session is down", which is what the disconnection produced on its way out.
     */
    private suspend fun <T> call(block: (DiskShare) -> T): T = mutex.withLock {
        withContext(Dispatchers.IO) {
            val expired = AtomicBoolean(false)
            coroutineScope {
                val watchdog = launch {
                    delay(config.callTimeoutMillis.toLong())
                    expired.set(true)
                    disconnect()
                }
                try {
                    block(share())
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (expired.get()) {
                        throw SmbCallTimedOutException(
                            "the SMB call exceeded its ${config.callTimeoutMillis} ms deadline",
                            e,
                        )
                    }
                    if (smbFailureKind(e.statusOrNull()).isTransportWorthReconnecting()) disconnect()
                    throw translate(e)
                } finally {
                    watchdog.cancel()
                }
            }
        }
    }

    /**
     * The share, connecting first when there is none.
     *
     * A failure to connect is [SmbNotConnectedException] — the one failure a `move` may be repeated after, because
     * nothing was sent — except when the server answered, which is a `SMBApiException` and an answer about the request.
     * A wrong share name and a wrong password both land here, and both are reported rather than retried.
     */
    private fun share(): DiskShare {
        share?.let { return it }
        disconnect()
        val newClient = SMBClient(libraryConfig())
        try {
            val newConnection = newClient.connect(config.host, config.port)
            val authentication = AuthenticationContext(
                config.username,
                config.password.orEmpty().toCharArray(),
                config.domain.orEmpty(),
            )
            val newSession = newConnection.authenticate(authentication)
            val newShare = newSession.connectShare(config.share) as? DiskShare
                ?: throw SmbNotConnectedException("the share ${config.share} is not a disk share")
            client = newClient
            connection = newConnection
            session = newSession
            share = newShare
            return newShare
        } catch (e: SMBApiException) {
            disconnect()
            throw translate(e)
        } catch (e: Exception) {
            disconnect()
            throw SmbNotConnectedException(
                "SMB connection to ${config.host}:${config.port} failed: " +
                    (e.message ?: e.javaClass.simpleName),
                e,
            )
        }
    }

    private fun libraryConfig(): SmbjLibraryConfig {
        val builder = SmbjLibraryConfig.builder()
            // The provider is named rather than left to smbj's default because NTLM needs MD4, and Android's platform
            // crypto does not expose it: without Bouncy Castle on the classpath every logon fails with
            // "no such algorithm: MD4 for provider BC", which reads like a server problem and is not one.
            .withSecurityProvider(BCSecurityProvider())
            .withTimeout(config.operationTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .withSoTimeout(config.operationTimeoutMillis.toLong(), TimeUnit.MILLISECONDS)
            .withSigningRequired(config.requireSigning)
            .withSigningEnabled(true)
            .withEncryptData(config.requireEncryption)
            .withDfsEnabled(false)
        builder.withDialects(*dialects())
        return builder.build()
    }

    /**
     * The dialects this pair may negotiate.
     *
     * smbj refuses signing-disabled configurations that allow SMB 3.x, and rightly: SMB 3 has no unencrypted-unsigned
     * mode. So a pair that turns signing off is confined to SMB 2.0.2 and 2.1, and [SmbConfig] already refuses
     * encryption without signing, because such a pair describes nothing a server can honour.
     */
    private fun dialects(): Array<SMB2Dialect> = if (config.requireSigning) {
        arrayOf(SMB2Dialect.SMB_2_0_2, SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_1_1)
    } else {
        arrayOf(SMB2Dialect.SMB_2_0_2, SMB2Dialect.SMB_2_1)
    }

    private fun disconnect() {
        try {
            share?.close()
        } catch (e: Exception) {
            // Already gone.
        }
        try {
            session?.close()
        } catch (e: Exception) {
            // Already gone.
        }
        try {
            connection?.close()
        } catch (e: Exception) {
            // Already gone.
        }
        try {
            client?.close()
        } catch (e: Exception) {
            // Already gone.
        }
        share = null
        session = null
        connection = null
        client = null
    }

    private fun entryOf(path: String, info: FileIdBothDirectoryInformation): SmbEntry {
        val name = info.fileName
        if (name.isEmpty() || name.contains('/') || name.contains('\\') || name == "." || name == "..") {
            throw SmbApiException(SmbFailureKind.OBJECT_NAME_INVALID, "the server returned an unusable name at $path")
        }
        val directory = EnumWithValue.EnumUtils.isSet(info.fileAttributes, FileAttributes.FILE_ATTRIBUTE_DIRECTORY)
        return SmbEntry(
            path = path,
            isDirectory = directory,
            sizeBytes = if (directory) null else info.endOfFile,
            modifiedAtEpochMillis = epochMillis(info.lastWriteTime?.toEpochMillis()),
            isReparsePoint = isReparsePoint(info.fileAttributes),
        )
    }

    private fun isReparsePoint(attributes: Long): Boolean =
        EnumWithValue.EnumUtils.isSet(attributes, FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT)

    /** A timestamp the server did not set is absent, not 1970: the engines compare these against a baseline. */
    private fun epochMillis(value: Long?): Long? = if (value == null || value <= 0) null else value

    /**
     * Failures worth tearing the connection down for.
     *
     * A server answering "not found" leaves a perfectly good session behind, and disconnecting for it would cost a logon
     * per missing file. Only the failures that prove the session is gone disconnect; everything else keeps the
     * connection for the next call.
     */
    private fun SmbFailureKind.isTransportWorthReconnecting(): Boolean = when (this) {
        SmbFailureKind.NETWORK_NAME_DELETED,
        SmbFailureKind.USER_SESSION_DELETED,
        SmbFailureKind.CONNECTION_LOST,
        -> true
        else -> false
    }

    /**
     * An smbj failure as this project's own.
     *
     * The status becomes a [SmbApiException]; a dropped socket or a transport-level failure becomes
     * [SmbTransportException], which is the "it may have been applied" case the retry gate needs to see; anything else
     * is passed through unchanged, so a bug in this adapter is reported as the bug it is instead of being retried as a
     * network problem.
     */
    private fun translate(failure: Exception): Exception = when (failure) {
        is SMBApiException -> SmbApiException(
            smbFailureKind(failure.status),
            describe(failure),
            failure,
        )
        is IOException -> SmbTransportException(
            "the SMB connection dropped: ${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
        is BackendException -> failure
        else -> failure
    }

    private fun describe(failure: SMBApiException): String {
        val status = failure.status
        val name = status?.name ?: "status ${failure.statusCode}"
        return "$name: ${failure.message ?: "the server refused the request"}"
    }

    private fun Throwable.statusOrNull(): NtStatus? = (this as? SMBApiException)?.status

    private fun SmbFailureKind.isMissing(): Boolean =
        this == SmbFailureKind.OBJECT_NAME_NOT_FOUND || this == SmbFailureKind.OBJECT_PATH_NOT_FOUND
}

/**
 * Whether a refusal is the server saying it cannot replace an existing target in one request.
 *
 * Every one of these is a reason to fall back to parking the old copy and moving the new one in, which is what SFTP has
 * to do for every rename. The list stays narrow on purpose: a refusal this build does not recognise is reported, and
 * parking is attempted only where a server is known to answer this way.
 */
internal fun refusesToReplace(kind: SmbFailureKind): Boolean = when (kind) {
    SmbFailureKind.OBJECT_NAME_COLLISION,
    SmbFailureKind.ACCESS_DENIED,
    SmbFailureKind.SHARING_VIOLATION,
    SmbFailureKind.OTHER,
    -> true
    else -> false
}
