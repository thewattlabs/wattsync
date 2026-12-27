package wattsync.core.sftp

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UserInfo
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import wattsync.core.net.Failure
import wattsync.core.net.FailureClassifier
import wattsync.core.net.RetryPolicy
import wattsync.core.net.isRetryable
import wattsync.core.net.retrying
import wattsync.core.paths.Paths
import wattsync.core.spi.Backend
import wattsync.core.spi.BackendException
import wattsync.core.spi.ByteSink
import wattsync.core.spi.ByteSource
import wattsync.core.spi.FileEntry
import wattsync.core.spi.FileMetadata
import wattsync.core.spi.NotFoundException
import wattsync.core.spi.STREAM_BUFFER_BYTES
import wattsync.core.spi.Streaming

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
    /**
     * How long one read from the socket may wait, which is JSch's session timeout.
     *
     * It is not a deadline by itself, and the difference is worth knowing: JSch answers a read that timed out with a
     * keep-alive message and goes back to waiting, so a server that keeps its transport alive while it never answers a
     * request leaves this untouched. It does its job on a peer that has stopped answering at all — reads that time out
     * without the keep-alives being answered disconnect the session — and it bounds the cost of a black-holed
     * connection.
     */
    val operationTimeoutMillis: Int = 60_000,
    /**
     * How long one [Backend] call may take before it is abandoned.
     *
     * This is the deadline the class KDoc promises, and it is enforced by disconnecting the session: nothing else
     * interrupts a blocking JSch read, and disconnecting wakes the request that is waiting on it. It has to be the
     * whole call rather than one request because a listing is many requests; the largest tree a run scans is what
     * sets the number, not the slowest single file.
     */
    val callTimeoutMillis: Int = 300_000,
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
        require(operationTimeoutMillis > 0) { "SFTP operation timeout must be positive" }
        require(callTimeoutMillis > 0) { "SFTP call timeout must be positive" }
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

/**
 * What a JSch failure means to the retry policy.
 *
 * There is no status code here, so the two shapes a retry decision needs are read off the exception: a connection
 * that dropped or a socket that gave up says nothing about whether the request was applied, while the server
 * answering `SSH_FX_NO_SUCH_FILE` or `SSH_FX_PERMISSION_DENIED` is an answer, and repeating the request would only
 * ask the same question again. `SSH_FX_FAILURE` is the one worth repeating — it is the code servers use for a
 * failure they could not name, which is what a half-open connection looks like.
 *
 * The two classifiers differ in what they will repeat, not in what they can recognise. [repeatable] is for the
 * operations a second attempt cannot damage; [beforeRequest] is for the ones it can, and repeats only a failure that
 * happened before anything was sent ([SftpNotConnected]).
 */
object SftpFailures {

    /** For an operation a second attempt is safe on: a lost connection does not say the request was not applied. */
    val repeatable: FailureClassifier = FailureClassifier { failure -> classification(failure) }

    /**
     * For `delete`, `move` and `createDirectory`, where a repeat can invent a different outcome.
     *
     * A `move` whose rename ran on the server and whose answer was lost must be reported: retrying it would find no
     * source and fail the run with "not found" for a move that had already succeeded.
     */
    val beforeRequest: FailureClassifier = FailureClassifier { failure ->
        when (val classified = classification(failure)) {
            is Failure.Transport ->
                if (failure is SftpNotConnected) classified else Failure.Fatal(failure)
            else -> classified
        }
    }

    private fun classification(failure: Throwable): Failure = when (failure) {
        is SftpTimedOut -> Failure.Transport(failure)
        is SftpNotConnected ->
            if (failure.looksPermanent()) Failure.Fatal(failure) else Failure.Transport(failure)
        is SftpException -> when (failure.id) {
            ChannelSftp.SSH_FX_FAILURE,
            ChannelSftp.SSH_FX_CONNECTION_LOST,
            ChannelSftp.SSH_FX_NO_CONNECTION,
            -> Failure.Transport(failure)
            else -> Failure.Fatal(failure)
        }
        is JSchException -> Failure.Transport(failure)
        is IOException -> Failure.Transport(failure)
        else -> Failure.Fatal(failure)
    }

    private val PERMANENT_CONNECT_MARKERS = listOf("auth", "hostkey", "host key", "reject")

    /**
     * Whether a failure to connect is one no amount of reconnecting can fix.
     *
     * JSch reports a refused host key and a refused password through the same exception type as a refused socket, so
     * the distinction is in its message. The markers are JSch's own wording, which is why they are listed here and
     * asserted by a test rather than left to a guess: the alternative is a backend that spends its backoff budget
     * re-presenting a password the server already rejected.
     */
    private fun SftpNotConnected.looksPermanent(): Boolean {
        val text = (cause?.message ?: message.orEmpty()).lowercase()
        return PERMANENT_CONNECT_MARKERS.any { it in text }
    }
}

/**
 * A connection or channel that could not be established at all.
 *
 * It exists so an operation that may not be repeated can tell "the request never left this machine" from "the request
 * went out and the answer never came back"; only the first is safe to try again.
 */
internal class SftpNotConnected(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * A call that ran out of [SftpConfig.callTimeoutMillis] and was abandoned.
 *
 * It is a transport failure: nothing answered, so repeating a read or an atomic write is safe, while a `move` or a
 * `delete` that may have been applied is reported by [SftpFailures.beforeRequest] rather than guessed at.
 */
internal class SftpTimedOut(message: String, cause: Throwable? = null) : BackendException(message, cause)

/**
 * SFTP over JSch, with the three things a sync engine needs before it can rely on the answer: writes that cannot be
 * seen half-finished, retries that only repeat what is safe to repeat, and a deadline that unblocks a wedged server.
 *
 * **Writes are atomic.** [write] uploads to a sibling `<name>.wattsync-tmp-<random>` and renames it over the target,
 * parking an existing target the way [move] does, which is what SFTP's own rename needs: the version 3 request does
 * not overwrite, so the replacement is a park-and-restore rename. The target therefore never holds a partial file,
 * and a failed write leaves the previous content in place. It is not one atomic replace: the target is absent for the
 * two renames in between, which only a reader outside this process can observe, because every call here is serialised
 * by the one mutex. That is also the precondition for repeating a write at all.
 *
 * **Retries are gated on idempotency.** [list], [metadata], [read] and [write] are repeated after a transport failure,
 * with the backoff [RetryPolicy] owns. [delete], [move] and [createDirectory] are repeated only when the connection
 * could not be established ([SftpFailures.beforeRequest]); a request that may have been applied and whose answer was
 * lost is reported, never guessed at.
 *
 * **The deadline disconnects.** [SftpConfig.callTimeoutMillis] is enforced by tearing the session down when it runs
 * out, because that is what unblocks a request whose answer never came: a coroutine deadline cannot interrupt a
 * blocking read, and JSch turns a socket timeout into a keep-alive rather than a failure. The request that was in
 * flight is then reported through the idempotency gate below — repeated where repeating is safe, reported where the
 * outcome is unknown — instead of being guessed at.
 *
 * **One mutex, deliberately.** A JSch session is not thread-safe and drives one channel, so every call holds [mutex]
 * for its duration; a second concurrency limiter would add no throughput and would break the ordering the parked
 * rename depends on. The mutex is released for the backoff wait, since the retry loop wraps the lock rather than the
 * other way round, and a call that fails its deadline releases it too.
 */
class SftpBackend(
    private val config: SftpConfig,
    private val retry: RetryPolicy = RetryPolicy(
        attempts = 2,
        initialDelay = 400.milliseconds,
        maxDelay = 8.seconds,
    ),
    private val retrySleep: (suspend (Long) -> Unit)? = null,
) : Backend {

    private companion object {
        const val PARKED_SUFFIX = ".wattsync-parked"
        const val TEMPORARY_INFIX = ".wattsync-tmp-"
    }

    private val mutex = Mutex()
    private var session: Session? = null
    private var channel: ChannelSftp? = null
    private val rootPath = Paths.normalize(config.rootPath)
    private val remoteRoot = if (rootPath.isEmpty()) "/" else "/$rootPath"

    override suspend fun list(path: String): List<FileEntry> {
        val normalized = Paths.normalize(path)
        return withChannel(SftpFailures.repeatable) { sftp ->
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
        return withChannel(SftpFailures.repeatable) { sftp ->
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
        return withChannel(SftpFailures.repeatable) { sftp ->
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

    /**
     * A read from [offset], which SFTP supports as a skip on the same `get`.
     *
     * SFTP version 3 has no checksum request, so this is the only evidence a sample can gather from a server: the
     * bytes it serves, at the place asked for. The stream is closed on the shorter side too — a server that answers
     * with less than was asked for returns what it sent, and the caller decides what that means.
     */
    override suspend fun readRange(path: String, offset: Long, length: Int): ByteArray? {
        if (length <= 0) return ByteArray(0)
        val normalized = Paths.normalize(path)
        return withChannel(SftpFailures.repeatable) { sftp ->
            val remote = resolve(normalized)
            val attrs = try {
                sftp.lstat(remote)
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("not found: $path", e) else throw e
            }
            if (attrs.isLink || attrs.isDir) throw BackendException("not a file: $path")
            sftp.get(remote, null as SftpProgressMonitor?, offset).use { stream ->
                val buffer = ByteArray(length)
                var read = 0
                while (read < length) {
                    val n = stream.read(buffer, read, length - read)
                    if (n <= 0) break
                    read += n
                }
                if (read == length) buffer else buffer.copyOf(read)
            }
        }
    }

    override suspend fun write(path: String, content: ByteArray) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
        val remote = resolve(normalized)
        val temporary = remote + TEMPORARY_INFIX + randomSuffix()
        try {
            withChannel(SftpFailures.repeatable) { sftp ->
                mkdirs(sftp, remoteParent(remote))
                sftp.put(ByteArrayInputStream(content), temporary, ChannelSftp.OVERWRITE)
                renameOver(sftp, temporary, remote)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            discardTemporary(temporary, e)
            throw e
        }
    }

    /**
     * Best-effort removal of what a failed [write] left behind, on a fresh connection.
     *
     * It runs after the retry loop rather than inside it because the failure that ends the loop is usually the one
     * that killed the session: cleaning up on the channel that just died is how a `.wattsync-tmp-*` entry survives to
     * be listed as a file of its own on the next scan.
     */
    private suspend fun discardTemporary(temporary: String, failure: Exception) {
        try {
            withChannel(SftpFailures.beforeRequest) { sftp -> removeIfPresent(sftp, temporary) }
        } catch (e: CancellationException) {
            throw e
        } catch (cleanup: Exception) {
            failure.addSuppressed(cleanup)
        }
    }

    /**
     * SFTP's own transfer, one direction at a time.
     *
     * **Reads hold the channel's request.** JSch's `get` is a stream the caller pulls from, so a source keeps the
     * channel's request id for as long as it is open and each read is one request, taken under [mutex] like every other
     * operation on this session — the channel is not thread-safe, and a read that ran beside a listing would corrupt
     * both. A read that fails is reported, not repeated: a stream has an offset and a replayed request cannot be told
     * from a fresh one, which is why [read] keeps the ranged path it can retry.
     *
     * **Writes go through a local scratch file.** JSch's `put` pulls from a stream the caller owns, so a push-style
     * sink has nothing to hand it; the sink therefore buffers to a scratch file in the temporary directory and uploads
     * it at [ByteSink.close]. Memory stays bounded at [STREAM_BUFFER_BYTES], and the upload keeps [write]'s two-step
     * rename, so an interrupted transfer never leaves a half file under the real name.
     */
    override val streaming: Streaming = object : Streaming {

        override suspend fun openSource(path: String): ByteSource {
            val normalized = Paths.normalize(path)
            val remote = resolve(normalized)
            val stream = withChannel(SftpFailures.repeatable) { sftp ->
                val attrs = try {
                    sftp.lstat(remote)
                } catch (e: SftpException) {
                    if (e.isMissing()) throw NotFoundException("not found: $path", e) else throw e
                }
                if (attrs.isLink || attrs.isDir) throw BackendException("not a file: $path")
                sftp.get(remote)
            }
            return object : ByteSource {
                override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = onChannel {
                    stream.read(buffer, offset, length).let { if (it < 0) 0 else it }
                }

                override suspend fun close() {
                    onChannel { runCatching { stream.close() } }
                }
            }
        }

        override suspend fun openSink(path: String): ByteSink {
            val normalized = Paths.normalize(path)
            if (normalized.isEmpty()) throw BackendException("cannot write the backend root")
            val remote = resolve(normalized)
            val scratch = Files.createTempFile("wattsync-sftp-", ".part")
            val stream = BufferedOutputStream(Files.newOutputStream(scratch), STREAM_BUFFER_BYTES)
            var finished = false
            return object : ByteSink {
                override suspend fun write(buffer: ByteArray, offset: Int, length: Int) =
                    stream.write(buffer, offset, length)

                override suspend fun flush() = stream.flush()

                override suspend fun close() {
                    if (finished) return
                    finished = true
                    stream.close()
                    try {
                        uploadScratch(scratch, remote)
                    } finally {
                        runCatching { Files.deleteIfExists(scratch) }
                    }
                }

                override suspend fun abort() {
                    if (finished) return
                    finished = true
                    runCatching { stream.close() }
                    runCatching { Files.deleteIfExists(scratch) }
                }
            }
        }
    }

    /**
     * The scratch file to [remote], under the temporary name [write] uses and the same parked-copy rename.
     *
     * [scratch] is deleted by the caller whatever happens, so a failed upload leaves nothing on this machine either.
     */
    private suspend fun uploadScratch(scratch: Path, remote: String) {
        val temporary = remote + TEMPORARY_INFIX + randomSuffix()
        try {
            withChannel(SftpFailures.repeatable) { sftp ->
                mkdirs(sftp, remoteParent(remote))
                sftp.put(scratch.toAbsolutePath().toString(), temporary, ChannelSftp.OVERWRITE)
                renameOver(sftp, temporary, remote)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            discardTemporary(temporary, e)
            throw e
        }
    }

    /**
     * One stream operation on the shared channel: the mutex this session lives under, off the caller's thread.
     *
     * No retry loop, and that is the difference from [withChannel]: the request that failed belongs to an open handle,
     * and a repeated request would answer about a stream whose offset has already moved.
     */
    private suspend fun <T> onChannel(block: () -> T): T =
        mutex.withLock { withContext(Dispatchers.IO) { block() } }

    override suspend fun delete(path: String, recursive: Boolean) {
        val normalized = Paths.normalize(path)
        if (normalized.isEmpty()) throw BackendException("cannot delete the backend root")
        withChannel(SftpFailures.beforeRequest) { sftp ->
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
        withChannel(SftpFailures.beforeRequest) { sftp ->
            val src = resolve(source)
            val dst = resolve(target)
            try {
                sftp.lstat(src)
            } catch (e: SftpException) {
                if (e.isMissing()) throw NotFoundException("move source not found: $sourcePath", e) else throw e
            }
            mkdirs(sftp, remoteParent(dst))
            renameOver(sftp, src, dst)
        }
    }

    override suspend fun createDirectory(path: String) {
        val normalized = Paths.normalize(path)
        withChannel(SftpFailures.beforeRequest) { sftp -> mkdirs(sftp, resolve(normalized)) }
    }

    suspend fun close() {
        mutex.withLock {
            withContext(Dispatchers.IO) {
                disconnect()
            }
        }
    }

    private suspend fun <T> withChannel(
        classifier: FailureClassifier,
        block: (ChannelSftp) -> T,
    ): T = try {
        retrying(policy = retry, classify = classifier, sleep = retrySleep ?: { millis -> delay(millis) }) {
            mutex.withLock {
                withContext(Dispatchers.IO) {
                    attemptWithinDeadline(block)
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: BackendException) {
        throw e
    } catch (e: Exception) {
        disconnectQuietly()
        throw BackendException("SFTP operation failed: ${e.message ?: e.javaClass.simpleName}", e)
    }

    /**
     * One attempt, abandoned when [SftpConfig.callTimeoutMillis] runs out.
     *
     * The watchdog disconnects the session, which is what makes the blocked request throw: JSch waits for its answer
     * on a socket it reads from another thread, so closing the session is the only way to end the wait without
     * leaving the caller hanging. What the caller then sees is a failure that says what happened, not the
     * "session is down" the disconnection produced on the way out.
     */
    private suspend fun <T> attemptWithinDeadline(block: (ChannelSftp) -> T): T {
        val expired = AtomicBoolean(false)
        return coroutineScope {
            val watchdog = launch {
                delay(config.callTimeoutMillis.toLong())
                expired.set(true)
                disconnectQuietly()
            }
            try {
                attempt(block)
            } catch (e: Exception) {
                if (expired.get()) {
                    throw SftpTimedOut(
                        "SFTP operation exceeded its ${config.callTimeoutMillis} ms deadline",
                        e,
                    )
                }
                throw e
            } finally {
                watchdog.cancel()
            }
        }
    }

    /**
     * One attempt on the shared channel, disconnecting first when the failure proves the session is gone.
     *
     * A server answering "no such file" leaves a perfectly good session behind, so only a failure that is a transport
     * failure tears it down; anything else keeps the connection for the next call instead of re-authenticating for a
     * question the server already answered.
     */
    private fun <T> attempt(block: (ChannelSftp) -> T): T = try {
        block(connectedChannel())
    } catch (e: Exception) {
        if (SftpFailures.repeatable.classify(e).isRetryable()) disconnectQuietly()
        throw e
    }

    private fun disconnectQuietly() {
        try {
            disconnect()
        } catch (e: Exception) {
            // Already gone; nothing to unwind.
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
            newSession.timeout = config.operationTimeoutMillis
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
            throw SftpNotConnected(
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

    /**
     * Puts [source] at [target], parking whatever [target] held.
     *
     * The park-and-restore shape is what SFTP version 3 rename needs — the request does not overwrite — so the target
     * is either the old content, absent for the two round trips in between, or the new content, and never a mix. An
     * interrupted attempt can leave the old content parked: it is put back before anything else, because "target
     * absent, parked present" is the one state where the only copy is under the scratch name.
     */
    private fun renameOver(sftp: ChannelSftp, source: String, target: String) {
        val parked = "$target$PARKED_SUFFIX"
        if (!exists(sftp, target) && exists(sftp, parked)) sftp.rename(parked, target)
        if (!exists(sftp, target)) {
            sftp.rename(source, target)
            return
        }
        removeIfPresent(sftp, parked)
        sftp.rename(target, parked)
        try {
            sftp.rename(source, target)
        } catch (e: Exception) {
            try {
                sftp.rename(parked, target)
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

    private fun exists(sftp: ChannelSftp, remote: String): Boolean = try {
        sftp.lstat(remote)
        true
    } catch (e: SftpException) {
        if (!e.isMissing()) throw e
        false
    }

    private fun removeIfPresent(sftp: ChannelSftp, remote: String) {
        try {
            sftp.rm(remote)
        } catch (e: SftpException) {
            if (!e.isMissing()) throw e
        }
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

    private fun randomSuffix(): String = Random.nextLong().toULong().toString(16).padStart(16, '0')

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
